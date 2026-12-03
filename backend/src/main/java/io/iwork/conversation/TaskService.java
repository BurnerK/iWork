package io.iwork.conversation;

import io.iwork.artifacts.DocumentService.PublishedVersion;
import io.iwork.conversation.TaskRunner.ToolProgress;
import io.iwork.identity.ApiFailure;
import io.iwork.identity.Caller;
import io.iwork.identity.IdentityService;
import io.iwork.model.ContextBreakdown;
import io.iwork.model.ModelAuthorization;
import io.iwork.prompts.IWorkPrompts;
import jakarta.annotation.PreDestroy;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.jspecify.annotations.NonNull;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.ObjectMapper;

@Service
@org.springframework.core.annotation.Order(0)
public class TaskService implements ApplicationRunner {
    private static final int MAX_INPUT_LENGTH = 20_000;
    private static final int MAX_REPLY_LENGTH = 200000;

    private static final int QUEUE_SUMMARY_LENGTH = 160;
    private static final int MAX_CONVERSATION_QUEUE_LIMIT = 20;

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final IdentityService identity;
    private final ModelAuthorization models;
    private final io.iwork.artifacts.MaterialService materials;
    private final ObjectProvider<TaskRunner> runners;
    private final io.iwork.artifacts.DocumentService documents;
    private final io.iwork.agent.PersonalAgentService agents;
    private final ProjectService projects;
    private final ObjectMapper json;
    private final Semaphore capacity;
    private final int conversationQueueLimit;
    private final int accountQueueLimit;
    private final ScheduledExecutorService dispatcher =
            Executors.newSingleThreadScheduledExecutor(
                    Thread.ofPlatform().daemon().name("task-queue").factory());
    private final ConcurrentMap<String, Thread> workers = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, LiveReply> liveReplies = new ConcurrentHashMap<>();
    private volatile boolean stopping;

    private static final class LiveReply {
        private record Source(String replyId, String blockId, String kind) {}

        private final String taskId;
        private final TaskRunner.PendingInputs pending = new TaskRunner.PendingInputs();
        private final List<ReplyParts.Part> parts = new ArrayList<>();
        private final Map<Source, Integer> positions = new HashMap<>();
        private int total;
        private long revision;
        private long checkpointTime;
        private long checkpointRevision;
        private int checkpointParts;
        // 每次推送都带完整正文，晚订阅或错过中间更新的客户端也能恢复当前回复。
        private final Sinks.Many<ReplyParts> updates = Sinks.many().replay().latest();
        private final String prefix;
        private final StringBuilder content = new StringBuilder();
        private final Map<String, Integer> toolPositions = new HashMap<>();
        private String replyId;
        private boolean finished;

        LiveReply(String taskId, String prefix) {
            this.taskId = taskId;
            this.prefix = prefix;
            emit();
        }

        synchronized String snapshot() {
            return prefix + content;
        }

        synchronized String seal() {
            finished = true;
            return snapshot();
        }

        synchronized void append(String id, String blockId, String kind, String delta) {
            if (finished || delta.isEmpty()) return;
            if (kind.equals("text")) {
                if (!Objects.equals(id, replyId)) {
                    replyId = id;
                    content.setLength(0);
                }
                int length =
                        Math.min(
                                delta.length(),
                                MAX_REPLY_LENGTH - prefix.length() - content.length());
                content.append(delta, 0, length);
            }
            var key = new Source(id, blockId, kind);
            Integer position = positions.get(key);
            if (position == null) {
                if (atCapacity()) return;
                closeLast("completed");
                position = parts.size();
                positions.put(key, position);
                parts.add(
                        new ReplyParts.Part(taskId + "-" + position, kind, "streaming", "", false));
            }
            var part = parts.get(position);
            int keep =
                    Math.min(
                            delta.length(),
                            Math.min(64000 - part.text().length(), MAX_REPLY_LENGTH - total));
            if (keep > 0
                    && keep < delta.length()
                    && Character.isHighSurrogate(delta.charAt(keep - 1))) keep--;
            if (part.truncated()) return;
            total += keep;
            parts.set(
                    position,
                    new ReplyParts.Part(
                            part.id(),
                            part.kind(),
                            part.status(),
                            part.text() + delta.substring(0, keep),
                            keep < delta.length()));
            revision++;
            emit();
        }

        synchronized void tool(ToolProgress progress) {
            if (finished) return;
            Integer position = toolPositions.get(progress.id());
            if (position == null) {
                if (atCapacity()) return;
                closeLast("completed");
                position = parts.size();
                toolPositions.put(progress.id(), position);
            }
            var part =
                    new ReplyParts.Part(
                            progress.id(),
                            "tool",
                            progress.status().equals("RUNNING") ? "streaming" : "completed",
                            "",
                            position < parts.size() && parts.get(position).truncated(),
                            progress);
            if (position == parts.size()) parts.add(part);
            else parts.set(position, part);
            revision++;
            emit();
        }

        private boolean atCapacity() {
            if (parts.size() < 256) return false;
            var last = parts.getLast();
            if (!last.truncated()) {
                parts.set(parts.size() - 1, last.withTruncation());
                revision++;
                emit();
            }
            return true;
        }

        private void closeLast(String status) {
            if (!parts.isEmpty()
                    && parts.getLast().tool() == null
                    && parts.getLast().status().equals("streaming"))
                parts.set(parts.size() - 1, parts.getLast().withStatus(status));
        }

        synchronized ReplyParts terminal(String result) {
            if (result != null && parts.stream().noneMatch(part -> part.kind().equals("text")))
                append("final", "text", "text", result);
            var closed = new ArrayList<>(parts);
            for (int i = 0; i < closed.size(); i++) {
                var part = closed.get(i);
                if (part.status().equals("streaming"))
                    closed.set(
                            i,
                            part.withStatus(
                                    result != null && part.tool() == null
                                            ? "completed"
                                            : "interrupted"));
            }
            return new ReplyParts(taskId, revision + 1, closed);
        }

        private void emit() {
            updates.tryEmitNext(new ReplyParts(taskId, revision, List.copyOf(parts)));
        }

        record Checkpoint(ReplyParts parts, String reply) {}

        synchronized Checkpoint checkpoint(boolean boundary) {
            long now = System.nanoTime();
            if (finished
                    || revision == checkpointRevision
                    || (!boundary
                            && checkpointParts == parts.size()
                            && now - checkpointTime < TimeUnit.MILLISECONDS.toNanos(500)))
                return null;
            checkpointTime = now;
            checkpointParts = parts.size();
            return new Checkpoint(new ReplyParts(taskId, revision, List.copyOf(parts)), snapshot());
        }

        synchronized void checkpointSaved(long saved) {
            checkpointRevision = Math.max(checkpointRevision, saved);
        }

        synchronized void unseal() {
            finished = false;
        }

        synchronized void finish() {
            pending.close();
            finished = true;
            updates.tryEmitComplete();
        }
    }

    Task observedTask(Caller caller, String id) {
        if (identity.verify(caller, false).mustChangePassword())
            throw new ApiFailure(403, "password_change_required");
        return get(caller, id);
    }

    PublishedVersion savedVersion(Caller caller, Task task) {
        if (!task.status().equals("COMPLETED") || !task.outputMode().equals("DOCUMENT"))
            return null;
        return documents.publishedVersions(caller, List.of(task.id())).get(task.id());
    }

    String savedReply(Task task) {
        return db
                .queryForList(
                        """
                        SELECT m.content FROM messages m JOIN tasks t ON t.id=m.task_id
                        WHERE (t.id=? OR t.reply_task_id=?) AND t.created_at<=? AND m.role='assistant'
                        ORDER BY m.id DESC LIMIT 1
                        """,
                        String.class,
                        task.replyTaskId(),
                        task.replyTaskId(),
                        java.sql.Timestamp.from(task.createdAt()))
                .stream()
                .findFirst()
                .orElse("");
    }

    Flux<ReplyParts> liveUpdates(Caller caller, Task task) {
        var live = liveReplies.get(task.id());
        if (!task.status().equals("RUNNING") || live == null) return Flux.empty();
        return live.updates
                .asFlux()
                .sample(Duration.ofMillis(50))
                .onBackpressureLatest()
                .publishOn(Schedulers.boundedElastic(), 1)
                .takeWhile(
                        snapshot -> {
                            try {
                                return !identity.verify(caller, false).mustChangePassword();
                            } catch (ApiFailure revoked) {
                                return false;
                            }
                        });
    }

    private void finishReply(String id) {
        var live = liveReplies.remove(id);
        if (live != null) live.finish();
    }

    private TaskRunner.ReplyDelta recordReply(LiveReply live) {
        return (id, block, kind, delta) -> {
            live.append(id, block, kind, delta);
            saveCheckpoint(live, false);
        };
    }

    private void saveCheckpoint(LiveReply live, boolean boundary) {
        var snapshot = live.checkpoint(boundary);
        if (snapshot == null) return;
        var parts = snapshot.parts();
        db.update(
                "UPDATE tasks SET parts_snapshot=?,parts_revision=?,checkpoint_reply=? WHERE id=? AND parts_revision<? AND status='RUNNING'",
                json.writeValueAsString(parts),
                parts.revision(),
                snapshot.reply(),
                parts.taskId(),
                parts.revision());
        live.checkpointSaved(parts.revision());
    }

    private void recordTool(String taskId, LiveReply live, ToolProgress progress) {
        tx.executeWithoutResult(
                status -> {
                    if (db.update(
                                    "UPDATE tasks SET tool_progress=JSON_ARRAY_APPEND(COALESCE(tool_progress, JSON_ARRAY()), '$', CAST(? AS JSON)) WHERE id=? AND status='RUNNING'",
                                    json.writeValueAsString(progress),
                                    taskId)
                            > 0) {
                        live.tool(progress);
                        saveCheckpoint(live, true);
                    }
                });
    }

    private ReplyParts readParts(String stored) {
        return stored == null ? null : json.readValue(stored, ReplyParts.class);
    }

    private List<ToolProgress> toolProgress(String stored) {
        if (stored == null) return List.of();
        return json.readValue(stored, new tools.jackson.core.type.TypeReference<>() {});
    }

    public TaskService(
            JdbcTemplate db,
            TransactionTemplate tx,
            IdentityService identity,
            ModelAuthorization models,
            io.iwork.artifacts.MaterialService materials,
            io.iwork.artifacts.DocumentService documents,
            io.iwork.agent.PersonalAgentService agents,
            ProjectService projects,
            ObjectProvider<TaskRunner> runners,
            ObjectMapper json,
            @Value("${iwork.task-capacity:2}") int capacity,
            @Value("${iwork.task-conversation-queue-limit:20}") int conversationQueueLimit,
            @Value("${iwork.task-account-queue-limit:100}") int accountQueueLimit) {
        if (capacity < 1 || capacity > 16)
            throw new IllegalArgumentException("Task capacity must be 1 to 16");
        if (conversationQueueLimit < 1
                || conversationQueueLimit > MAX_CONVERSATION_QUEUE_LIMIT
                || accountQueueLimit < 1)
            throw new IllegalArgumentException("Invalid task queue limits");
        this.conversationQueueLimit = conversationQueueLimit;
        this.accountQueueLimit = accountQueueLimit;
        this.projects = projects;
        this.agents = agents;
        this.documents = documents;
        this.db = db;
        this.tx = tx;
        this.identity = identity;
        this.models = models;
        this.materials = materials;
        this.runners = runners;
        this.json = json;
        this.capacity = new Semaphore(capacity);
    }

    public record Task(
            String id,
            String conversationId,
            String replyTaskId,
            String modelId,
            String requestId,
            String status,
            String errorCode,
            String executionState,
            Instant createdAt,
            Instant updatedAt,
            String outputMode,
            String baseVersionId,
            String agentId,
            String agentName,
            String projectId,
            String projectName,
            PublishedVersion publishedVersion,
            List<ToolProgress> toolProgress,
            ReplyParts partsSnapshot) {}

    public record Message(
            long id,
            String taskId,
            String role,
            String content,
            Instant createdAt,
            PublishedVersion publishedVersion,
            ReplyParts partsSnapshot) {}

    private record StoredMessage(Message message, String replyTaskId, boolean historyNeeded) {}

    public record Page<T>(List<T> items, boolean hasMore) {}

    public record QueuedItem(String id, String summary) {}

    public record ContextUsage(
            String callId,
            String model,
            Integer window,
            Long inputTokens,
            long outputTokens,
            boolean outputEstimated,
            long sentMicros,
            long updatedMicros,
            ContextBreakdown breakdown) {}

    ContextUsage observedUsage(Caller caller, Task task) {
        if (identity.verify(caller, false).mustChangePassword())
            throw new ApiFailure(403, "password_change_required");
        return latestUsage(task.conversationId(), caller.id(), task.id());
    }

    private ContextUsage latestUsage(String conversationId, String ownerId, String taskId) {
        return db
                .query(
                        """
                SELECT c.*, CAST(UNIX_TIMESTAMP(c.sent_at)*1000000 AS UNSIGNED) AS sent_us,
                       CAST(UNIX_TIMESTAMP(COALESCE(c.usage_at,c.sent_at))*1000000 AS UNSIGNED) AS updated_us
                FROM model_calls c JOIN tasks t ON t.id=c.task_id
                WHERE t.conversation_id=? AND c.owner_id=? AND c.purpose='MAIN' AND c.sent_at IS NOT NULL
                AND (? IS NULL OR c.task_id=?) ORDER BY c.sent_at DESC,c.id DESC LIMIT 1
                """,
                        (r, n) ->
                                new ContextUsage(
                                        r.getString("id"),
                                        r.getString("request_model"),
                                        r.getObject("request_window", Integer.class),
                                        r.getObject("provider_input", Long.class),
                                        r.getObject("provider_output") == null
                                                ? (r.getLong("output_bytes") + 3) / 4
                                                : r.getLong("provider_output"),
                                        r.getObject("provider_output") == null,
                                        r.getLong("sent_us"),
                                        r.getLong("updated_us"),
                                        r.getObject("system_tokens") == null
                                                ? null
                                                : new ContextBreakdown(
                                                        r.getInt("system_tokens"),
                                                        r.getInt("definition_tokens"),
                                                        r.getInt("conversation_tokens"),
                                                        r.getInt("tool_tokens"),
                                                        r.getInt("summary_tokens"))),
                        conversationId,
                        ownerId,
                        taskId,
                        taskId)
                .stream()
                .findFirst()
                .orElse(null);
    }

    public record TaskPage(
            List<Task> items,
            boolean hasMore,
            int queuedCount,
            boolean queuePaused,
            long queuePauseVersion,
            List<QueuedItem> queuedItems,
            Map<String, ReplyParts> previousParts,
            String confirmedRequestId,
            ContextUsage contextUsage) {}

    private record QueueHead(String taskId, String conversationId, Caller caller) {}

    private List<Task> query(String condition, Object... args) {
        return query(false, condition, args);
    }

    private List<Task> query(boolean withVersions, String condition, Object... args) {
        String select =
                withVersions
                        ? "SELECT tasks.*, v.id AS published_id, v.title AS published_title, v.version_number AS published_number "
                                + "FROM tasks LEFT JOIN document_versions v ON v.task_id=tasks.id "
                        : "SELECT tasks.* FROM tasks ";
        return db.query(
                select + "WHERE " + condition,
                (r, n) ->
                        new Task(
                                r.getString("id"),
                                r.getString("conversation_id"),
                                Objects.requireNonNullElse(
                                        r.getString("reply_task_id"), r.getString("id")),
                                r.getString("model_id"),
                                r.getString("request_id"),
                                r.getString("status"),
                                r.getString("error_code"),
                                r.getString("execution_state"),
                                r.getTimestamp("created_at").toInstant(),
                                r.getTimestamp("updated_at").toInstant(),
                                r.getString("output_mode"),
                                r.getString("base_version_id"),
                                r.getString("agent_id"),
                                r.getString("agent_name"),
                                r.getString("project_id"),
                                r.getString("project_name"),
                                !withVersions || r.getString("published_id") == null
                                        ? null
                                        : new PublishedVersion(
                                                r.getString("published_id"),
                                                r.getString("published_title"),
                                                r.getInt("published_number")),
                                toolProgress(r.getString("tool_progress")),
                                readParts(r.getString("parts_snapshot"))),
                args);
    }

    @Override
    public void run(@NonNull ApplicationArguments args) {
        recoverInterruptedTasks();
        var resumableAttempts =
                db.queryForList(
                        """
                        SELECT t.id FROM tasks t
                        WHERE EXISTS (
                            SELECT 1 FROM tasks leaf
                            JOIN messages prompt ON prompt.task_id=COALESCE(leaf.reply_task_id,leaf.id) AND prompt.role='user'
                            WHERE prompt.task_id=COALESCE(t.reply_task_id,t.id)
                              AND leaf.status IN ('PAUSED','FAILED')
                              AND NOT EXISTS (SELECT 1 FROM tasks n WHERE n.continued_from_id=leaf.id)
                              AND NOT EXISTS (SELECT 1 FROM messages m WHERE m.conversation_id=t.conversation_id
                                              AND m.role='user' AND m.id>prompt.id))
                        """,
                        String.class);
        documents.cleanupAbandoned(Set.copyOf(resumableAttempts));
        dispatcher.scheduleWithFixedDelay(this::dispatch, 0, 250, TimeUnit.MILLISECONDS);
    }

    void recoverInterruptedTasks() {
        // 重启会丢失尚未落库的回复。先暂停受影响的队列，避免下一条消息接着不完整的对话运行。
        tx.executeWithoutResult(
                status -> {
                    db.update(
                            """
                    UPDATE conversations c SET queue_paused=TRUE,queue_pause_version=queue_pause_version+1
                    WHERE NOT c.queue_paused
                      AND EXISTS (SELECT 1 FROM tasks t WHERE t.conversation_id=c.id AND t.status='RUNNING')
                      AND EXISTS (SELECT 1 FROM tasks t WHERE t.conversation_id=c.id AND t.status='QUEUED')
                    """);
                    var interrupted =
                            query("status='RUNNING' AND parts_snapshot IS NOT NULL FOR UPDATE");
                    for (var task : interrupted) {
                        var snapshot = task.partsSnapshot();
                        var parts =
                                snapshot.parts().stream()
                                        .map(
                                                part ->
                                                        part.status().equals("streaming")
                                                                ? part.withStatus("interrupted")
                                                                : part)
                                        .toList();
                        String saved =
                                db.queryForObject(
                                        "SELECT checkpoint_reply FROM tasks WHERE id=?",
                                        String.class,
                                        task.id());
                        String prefix =
                                task.replyTaskId().equals(task.id()) ? "" : savedReply(task);
                        if (saved == null) {
                            saved =
                                    prefix
                                            + parts.stream()
                                                    .filter(part -> part.kind().equals("text"))
                                                    .map(ReplyParts.Part::text)
                                                    .collect(java.util.stream.Collectors.joining());
                        }
                        saveParts(
                                new ReplyParts(snapshot.taskId(), snapshot.revision() + 1, parts));
                        if (!saved.equals(prefix))
                            saveReply(task.id(), task.conversationId(), saved);
                    }
                    db.update(
                            "UPDATE tasks SET status='INTERRUPTED',execution_state='UNKNOWN',error_code='process_restarted',updated_at=CURRENT_TIMESTAMP(6) WHERE status='RUNNING'");
                });
        db.update(
                "UPDATE tasks SET execution_state='UNKNOWN' WHERE execution_state IN ('RUNNING','STOP_REQUESTED')");
    }

    public Task get(Caller caller, String id) {
        var rows = query("id=? AND owner_id=?", id, caller.id());
        if (rows.isEmpty()) throw new ApiFailure(404, "not_found");
        return rows.getFirst();
    }

    private void conversation(Caller caller, String id, boolean lock) {
        var rows =
                db.queryForList(
                        "SELECT id FROM conversations WHERE id=? AND owner_id=?"
                                + (lock ? " FOR UPDATE" : ""),
                        String.class,
                        id,
                        caller.id());
        if (rows.isEmpty()) throw new ApiFailure(404, "not_found");
    }

    public TaskPage list(Caller caller, String conversationId, int page, String requestId) {
        if (page < 0 || page > 100000) throw new ApiFailure(400, "invalid_pagination");
        return tx.execute(
                status -> {
                    conversation(caller, conversationId, false);
                    var rows =
                            query(
                                    true,
                                    "tasks.owner_id=? AND tasks.conversation_id=? AND tasks.status NOT IN ('QUEUED','REMOVED') AND NOT EXISTS (SELECT 1 FROM tasks successor WHERE successor.continued_from_id=tasks.id) ORDER BY tasks.created_at DESC,tasks.id DESC LIMIT 21 OFFSET ?",
                                    caller.id(),
                                    conversationId,
                                    page * 20);
                    var queuedItems =
                            db.query(
                                    """
                                    SELECT id, CASE WHEN CHAR_LENGTH(preview)>?
                                        THEN CONCAT(LEFT(preview,?),'…')
                                        ELSE preview END AS summary
                                    FROM (
                                        SELECT id,queue_order,
                                            REGEXP_REPLACE(queued_message,'^[[:space:]]+','') AS preview
                                        FROM tasks WHERE conversation_id=? AND status='QUEUED'
                                    ) queued
                                    ORDER BY queue_order
                                    """,
                                    (row, index) ->
                                            new QueuedItem(
                                                    row.getString("id"), row.getString("summary")),
                                    QUEUE_SUMMARY_LENGTH,
                                    QUEUE_SUMMARY_LENGTH,
                                    conversationId);
                    String confirmed = null;
                    if (requestId != null && requestId.matches("[A-Za-z0-9_-]{1,100}")) {
                        confirmed =
                                db
                                        .queryForList(
                                                """
                                SELECT request_id FROM tasks WHERE owner_id=? AND request_id=? AND conversation_id=?
                                """,
                                                String.class,
                                                caller.id(),
                                                requestId,
                                                conversationId)
                                        .stream()
                                        .findFirst()
                                        .orElse(null);
                    }
                    return new TaskPage(
                            rows.stream().limit(20).toList(),
                            rows.size() > 20,
                            queuedItems.size(),
                            !queuedItems.isEmpty() && queuePaused(conversationId),
                            Objects.requireNonNull(
                                    db.queryForObject(
                                            "SELECT queue_pause_version FROM conversations WHERE id=?",
                                            Long.class,
                                            conversationId)),
                            queuedItems,
                            replyHistory(
                                    conversationId,
                                    rows.stream()
                                            .limit(20)
                                            .filter(task -> !task.replyTaskId().equals(task.id()))
                                            .map(Task::replyTaskId)
                                            .toList(),
                                    true),
                            confirmed,
                            page == 0 ? latestUsage(conversationId, caller.id(), null) : null);
                });
    }

    public void resumeQueue(Caller caller, String conversationId, long pauseVersion) {
        if (pauseVersion < 0) throw new ApiFailure(400, "invalid_input");
        String interrupted =
                tx.execute(
                        status -> {
                            verifyExecutionCaller(caller);
                            conversation(caller, conversationId, true);
                            int resumed =
                                    db.update(
                                            "UPDATE conversations SET queue_paused=FALSE WHERE id=? AND queue_paused AND queue_pause_version=?",
                                            conversationId,
                                            pauseVersion);
                            if (resumed == 0) return null;
                            var paused =
                                    db.queryForList(
                                            """
                            SELECT t.id FROM tasks t
                            WHERE t.conversation_id=? AND t.status='PAUSED'
                              AND COALESCE(t.reply_task_id,t.id)=(
                                  SELECT m.task_id FROM messages m WHERE m.conversation_id=? AND m.role='user'
                                  ORDER BY m.id DESC LIMIT 1)
                              AND NOT EXISTS (SELECT 1 FROM tasks successor WHERE successor.continued_from_id=t.id)
                            """,
                                            String.class,
                                            conversationId,
                                            conversationId);
                            if (paused.isEmpty()) return null;
                            String taskId = paused.getFirst();
                            db.update(
                                    "UPDATE tasks SET status='INTERRUPTED',updated_at=CURRENT_TIMESTAMP(6) WHERE id=?",
                                    taskId);
                            return taskId;
                        });
        if (interrupted != null) documents.discardReplyDrafts(interrupted);
    }

    public void removeQueued(Caller caller, String conversationId, String taskId) {
        tx.executeWithoutResult(
                status -> {
                    verifyExecutionCaller(caller);
                    conversation(caller, conversationId, true);
                    var task = get(caller, taskId);
                    if (!task.conversationId().equals(conversationId))
                        throw new ApiFailure(404, "not_found");
                    if (task.status().equals("REMOVED")) return;
                    if (!task.status().equals("QUEUED"))
                        throw new ApiFailure(409, "task_not_queued");
                    // Keep the request identity so a retry cannot recreate the removed item.
                    db.update(
                            """
                            UPDATE tasks SET status='REMOVED',execution_state='STOPPED',queued_message=NULL,
                                queued_auth_version=NULL,base_version_id=NULL,updated_at=CURRENT_TIMESTAMP(6)
                            WHERE id=?
                            """,
                            taskId);
                    if (queuedCount(conversationId) == 0)
                        db.update(
                                "UPDATE conversations SET queue_paused=FALSE WHERE id=?",
                                conversationId);
                });
    }

    private int queuedCount(String conversationId) {
        return Objects.requireNonNull(
                db.queryForObject(
                        "SELECT COUNT(*) FROM tasks WHERE conversation_id=? AND status='QUEUED'",
                        Integer.class,
                        conversationId));
    }

    private int queuedForOwner(String ownerId) {
        return Objects.requireNonNull(
                db.queryForObject(
                        """
                SELECT COUNT(*) FROM (
                    SELECT 1 FROM tasks WHERE owner_id=? AND status='QUEUED' LIMIT ?
                ) waiting
                """,
                        Integer.class,
                        ownerId,
                        accountQueueLimit));
    }

    private boolean queuePaused(String conversationId) {
        return Objects.requireNonNull(
                db.queryForObject(
                        "SELECT queue_paused FROM conversations WHERE id=?",
                        Boolean.class,
                        conversationId));
    }

    private void pauseQueue(String conversationId) {
        db.update(
                """
                UPDATE conversations SET queue_paused=TRUE,queue_pause_version=queue_pause_version+1
                WHERE id=? AND NOT queue_paused
                AND EXISTS (SELECT 1 FROM tasks WHERE conversation_id=? AND status='QUEUED')
                """,
                conversationId,
                conversationId);
    }

    private Map<String, ReplyParts> replyHistory(
            String conversationId, List<String> roots, boolean predecessorsOnly) {
        if (roots.isEmpty()) return Map.of();
        var history = new HashMap<String, ReplyParts>();
        var prefixes = new HashMap<String, String>();
        var parameters = new ArrayList<Object>();
        parameters.add(conversationId);
        parameters.addAll(roots);
        parameters.addAll(roots);
        var placeholders = String.join(",", Collections.nCopies(roots.size(), "?"));
        db.query(
                """
                SELECT t.id,COALESCE(t.reply_task_id,t.id) AS root_id,t.parts_snapshot,t.tool_progress,m.content
                FROM tasks t LEFT JOIN messages m ON m.task_id=t.id AND m.role='assistant'
                WHERE t.conversation_id=? AND (t.id IN (%s) OR t.reply_task_id IN (%s))
                """
                                .formatted(placeholders, placeholders)
                        + (predecessorsOnly
                                ? " AND EXISTS (SELECT 1 FROM tasks n WHERE n.continued_from_id=t.id)"
                                : "")
                        + " ORDER BY t.created_at,t.id",
                row -> {
                    String root = row.getString("root_id");
                    String id = row.getString("id");
                    var snapshot = readParts(row.getString("parts_snapshot"));
                    String content = row.getString("content");
                    var previous = history.get(root);
                    var parts =
                            previous == null ? new ArrayList<ReplyParts.Part>() : previous.parts();
                    if (snapshot != null) parts.addAll(snapshot.parts());
                    else {
                        var tools = new LinkedHashMap<String, ToolProgress>();
                        for (var tool : toolProgress(row.getString("tool_progress")))
                            tools.put(tool.id(), tool);
                        for (var tool : tools.values())
                            parts.add(
                                    new ReplyParts.Part(
                                            tool.id(),
                                            "tool",
                                            tool.status().equals("RUNNING")
                                                    ? "interrupted"
                                                    : "completed",
                                            "",
                                            false,
                                            tool));
                        if (content != null) {
                            String prefix = prefixes.getOrDefault(root, "");
                            String added =
                                    content.startsWith(prefix)
                                            ? content.substring(prefix.length())
                                            : content;
                            if (!added.isEmpty())
                                parts.add(
                                        new ReplyParts.Part(
                                                id + "-legacy", "text", "completed", added, false));
                        }
                    }
                    if (content != null) prefixes.put(root, content);
                    long revision =
                            (previous == null ? 0 : previous.revision())
                                    + (snapshot == null ? 1 : snapshot.revision());
                    history.put(root, new ReplyParts(root, revision, parts));
                },
                parameters.toArray());
        return history;
    }

    public Page<Message> messages(Caller caller, String conversationId, long after) {
        if (after < 0) throw new ApiFailure(400, "invalid_pagination");
        conversation(caller, conversationId, false);
        // 继续生成会写入新的消息 ID，但前端仍按原回复的任务 ID 更新同一个气泡。
        var rows =
                db.query(
                        """
                        SELECT m.*, COALESCE(t.reply_task_id,t.id) AS reply_task_id,
                               CASE WHEN m.role='assistant' OR NOT EXISTS
                                     (SELECT 1 FROM messages a WHERE a.task_id=t.id AND a.role='assistant')
                                    THEN t.parts_snapshot END AS parts_snapshot,
                               EXISTS (SELECT 1 FROM tasks n WHERE n.continued_from_id=COALESCE(t.reply_task_id,t.id)) OR (t.parts_snapshot IS NULL AND t.tool_progress IS NOT NULL) AS history_needed
                        FROM messages m JOIN tasks t ON t.id=m.task_id
                        WHERE m.conversation_id=? AND m.id>? AND (
                            m.role='user' OR NOT EXISTS (
                                SELECT 1 FROM tasks n JOIN messages newer ON newer.task_id=n.id
                                WHERE n.reply_task_id=COALESCE(t.reply_task_id,t.id)
                                  AND newer.role='assistant' AND newer.id>m.id))
                        ORDER BY m.id LIMIT 101
                        """,
                        (r, n) ->
                                new StoredMessage(
                                        new Message(
                                                r.getLong("id"),
                                                r.getString("task_id"),
                                                r.getString("role"),
                                                r.getString("content"),
                                                r.getTimestamp("created_at").toInstant(),
                                                null,
                                                readParts(r.getString("parts_snapshot"))),
                                        r.getString("reply_task_id"),
                                        r.getBoolean("history_needed")),
                        conversationId,
                        after);
        var page = rows.stream().limit(100).toList();
        var history =
                replyHistory(
                        conversationId,
                        page.stream()
                                .filter(StoredMessage::historyNeeded)
                                .map(StoredMessage::replyTaskId)
                                .distinct()
                                .toList(),
                        false);
        var assistantRoots = new HashSet<String>();
        for (var stored : page)
            if (stored.message().role().equals("assistant"))
                assistantRoots.add(stored.replyTaskId());
        var versions =
                documents.publishedVersions(
                        caller,
                        page.stream()
                                .map(StoredMessage::message)
                                .filter(message -> message.role().equals("assistant"))
                                .map(Message::taskId)
                                .toList());
        return new Page<>(
                page.stream()
                        .map(
                                stored -> {
                                    var message = stored.message();
                                    return new Message(
                                            message.id(),
                                            stored.replyTaskId(),
                                            message.role(),
                                            message.content(),
                                            message.createdAt(),
                                            message.role().equals("assistant")
                                                    ? versions.get(message.taskId())
                                                    : null,
                                            message.role().equals("user")
                                                            && assistantRoots.contains(
                                                                    stored.replyTaskId())
                                                    ? null
                                                    : history.getOrDefault(
                                                            stored.replyTaskId(),
                                                            message.partsSnapshot()));
                                })
                        .toList(),
                rows.size() > 100);
    }

    public Task submit(
            Caller caller,
            String conversationId,
            String requestId,
            String modelId,
            String message,
            List<String> materialIds,
            String outputMode,
            String baseVersionId,
            String agentId) {
        if (agentId != null && (!agentId.matches("[a-f0-9-]{36}") || modelId != null))
            throw new ApiFailure(400, "invalid_task");
        if (baseVersionId != null
                && (!outputMode.equals("DOCUMENT")
                        || !baseVersionId.matches(
                                "[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")))
            throw new ApiFailure(400, "invalid_task");
        if (!Set.of("TEXT", "DOCUMENT").contains(outputMode))
            throw new ApiFailure(400, "invalid_task");
        if (requestId == null
                || !requestId.matches("[A-Za-z0-9_-]{1,100}")
                || agentId == null && (modelId == null || !modelId.matches("[a-fA-F0-9-]{36}"))
                || message == null
                || message.isBlank()
                || message.length() > MAX_INPUT_LENGTH) throw new ApiFailure(400, "invalid_task");
        if (materialIds.size() > 5
                || new HashSet<>(materialIds).size() != materialIds.size()
                || materialIds.stream()
                        .anyMatch(
                                id ->
                                        !id.matches(
                                                "[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")))
            throw new ApiFailure(400, "invalid_task");
        final String hash;
        try {
            hash =
                    HexFormat.of()
                            .formatHex(
                                    MessageDigest.getInstance("SHA-256")
                                            .digest(
                                                    json.writeValueAsBytes(
                                                            Arrays.asList(
                                                                    conversationId,
                                                                    modelId,
                                                                    agentId,
                                                                    outputMode,
                                                                    baseVersionId,
                                                                    message,
                                                                    materialIds))));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
        boolean[] acquired = {false};
        String[] initializedInstructions = {""};
        String id = UUID.randomUUID().toString();
        var replyBuffer = new LiveReply(id, "");
        Task accepted;
        try {
            accepted =
                    tx.execute(
                            status -> {
                                verifyExecutionCaller(caller);
                                conversation(caller, conversationId, true);
                                var existing =
                                        query(
                                                "owner_id=? AND request_id=?",
                                                caller.id(),
                                                requestId);
                                if (!existing.isEmpty()) {
                                    var old = existing.getFirst();
                                    var oldHash =
                                            db.queryForObject(
                                                    "SELECT request_hash FROM tasks WHERE id=?",
                                                    String.class,
                                                    old.id());
                                    if (!hash.equals(oldHash))
                                        throw new ApiFailure(409, "idempotency_conflict");
                                    return old;
                                }
                                materialIds.forEach(
                                        materialId -> materials.get(caller, materialId));
                                if (baseVersionId != null) documents.version(caller, baseVersionId);
                                if (runners.getIfAvailable() == null || stopping)
                                    throw new ApiFailure(503, "execution_unavailable");
                                var config = agentId == null ? null : agents.get(caller, agentId);
                                String selectedModel = config == null ? modelId : config.modelId();
                                String projectId =
                                        db.queryForObject(
                                                "SELECT project_id FROM conversations WHERE id=? AND owner_id=?",
                                                String.class,
                                                conversationId,
                                                caller.id());
                                var project =
                                        projectId == null ? null : projects.get(caller, projectId);
                                initializedInstructions[0] =
                                        IWorkPrompts.context(
                                                project == null ? null : project.instructions(),
                                                config == null ? null : config.instructions());
                                models.require(caller.id(), selectedModel);
                                int waiting = queuedCount(conversationId);
                                boolean busy = waiting > 0 || hasActiveTask(conversationId);
                                // The user and conversation locks above also cover queue admission.
                                if (busy
                                        && (waiting >= conversationQueueLimit
                                                || queuedForOwner(caller.id())
                                                        >= accountQueueLimit))
                                    throw new ApiFailure(429, "task_capacity_exceeded");
                                if (!busy && !capacity.tryAcquire())
                                    throw new ApiFailure(429, "task_capacity_exceeded");
                                acquired[0] = !busy;
                                db.update(
                                        """
                                        INSERT INTO tasks(id,owner_id,conversation_id,model_id,request_id,request_hash,
                                            status,execution_state,output_mode,base_version_id,agent_id,agent_name,agent_instructions,
                                            project_id,project_name,project_instructions,queued_message,queued_auth_version)
                                        VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                                        """,
                                        id,
                                        caller.id(),
                                        conversationId,
                                        selectedModel,
                                        requestId,
                                        hash,
                                        busy ? "QUEUED" : "RUNNING",
                                        busy ? "WAITING" : "RUNNING",
                                        outputMode,
                                        baseVersionId,
                                        agentId,
                                        config == null ? null : config.name(),
                                        config == null ? null : config.instructions(),
                                        projectId,
                                        project == null ? null : project.name(),
                                        project == null ? null : project.instructions(),
                                        busy ? message : null,
                                        busy ? caller.authVersion() : null);
                                for (int i = 0; i < materialIds.size(); i++)
                                    db.update(
                                            "INSERT INTO task_materials(task_id,material_id,position) VALUES(?,?,?)",
                                            id,
                                            materialIds.get(i),
                                            i);
                                if (!busy) recordSend(id, conversationId, message, replyBuffer);
                                return get(caller, id);
                            });
        } catch (RuntimeException failure) {
            finishReply(id);
            if (acquired[0]) capacity.release();
            throw failure;
        }
        if (acquired[0]) launch(accepted, caller, message, initializedInstructions[0], replyBuffer);
        return accepted;
    }

    private Caller verifyExecutionCaller(Caller caller) {
        var live = identity.verify(caller, true);
        if (live.mustChangePassword()) throw new ApiFailure(403, "password_change_required");
        return live;
    }

    private boolean hasActiveTask(String conversationId) {
        return Objects.requireNonNull(
                db.queryForObject(
                        """
                SELECT EXISTS (SELECT 1 FROM tasks WHERE conversation_id=?
                    AND (status='RUNNING' OR execution_state IN ('RUNNING','STOP_REQUESTED')))
                """,
                        Boolean.class,
                        conversationId));
    }

    private void recordSend(
            String id, String conversationId, String message, LiveReply replyBuffer) {
        db.update(
                "INSERT INTO messages(task_id,conversation_id,role,content) VALUES(?,?,'user',?)",
                id,
                conversationId,
                message);
        db.update(
                "UPDATE conversations SET updated_at=CURRENT_TIMESTAMP(6) WHERE id=?",
                conversationId);
        if (replyBuffer != null) liveReplies.put(id, replyBuffer);
    }

    private void launch(
            Task task, Caller caller, String message, String instructions, LiveReply replyBuffer) {
        var input =
                new TaskRunner.Input(
                        task.id(),
                        task.conversationId(),
                        caller,
                        task.modelId(),
                        message,
                        task.outputMode(),
                        instructions,
                        replyBuffer.prefix,
                        recordReply(replyBuffer),
                        progress -> recordTool(task.id(), replyBuffer, progress),
                        replyBuffer.pending,
                        new java.util.concurrent.atomic.AtomicReference<>());
        launch(input);
    }

    private void launch(TaskRunner.Input input) {
        Thread worker = Thread.ofVirtual().unstarted(() -> execute(input));
        workers.put(input.taskId(), worker);
        worker.start();
    }

    private void dispatch() {
        if (stopping) return;
        try {
            for (var live : liveReplies.values()) saveCheckpoint(live, false);
            if (capacity.availablePermits() == 0 || runners.getIfAvailable() == null) return;
            var heads =
                    db.query(
                            """
                    SELECT t.id,t.owner_id,t.conversation_id,t.queued_auth_version
                    FROM tasks t JOIN conversations c ON c.id=t.conversation_id
                    WHERE t.status='QUEUED' AND NOT c.queue_paused
                      AND NOT EXISTS (SELECT 1 FROM tasks active
                          WHERE active.conversation_id=t.conversation_id
                            AND active.execution_state IN ('RUNNING','STOP_REQUESTED'))
                      AND NOT EXISTS (SELECT 1 FROM tasks older
                          WHERE older.conversation_id=t.conversation_id AND older.status='QUEUED'
                            AND older.queue_order<t.queue_order)
                    ORDER BY t.queue_order LIMIT 16
                    """,
                            (r, n) ->
                                    new QueueHead(
                                            r.getString("id"),
                                            r.getString("conversation_id"),
                                            new Caller(
                                                    r.getString("owner_id"),
                                                    null,
                                                    null,
                                                    null,
                                                    false,
                                                    r.getLong("queued_auth_version"))));
            for (var head : heads) {
                if (stopping || !capacity.tryAcquire()) break;
                dispatch(head);
            }
        } catch (RuntimeException failure) {
            if (!stopping)
                org.slf4j.LoggerFactory.getLogger(TaskService.class)
                        .warn("Task queue dispatch failed", failure);
        }
    }

    private void dispatch(QueueHead head) {
        var replyBuffer = new LiveReply(head.taskId(), "");
        TaskRunner.Input input = null;
        try {
            input = tx.execute(status -> promote(head, replyBuffer));
            if (input != null) launch(input);
        } finally {
            if (input == null) {
                finishReply(head.taskId());
                capacity.release();
            }
        }
    }

    private TaskRunner.Input promote(QueueHead head, LiveReply replyBuffer) {
        Caller live = null;
        String error = null;
        try {
            live = verifyExecutionCaller(head.caller());
        } catch (ApiFailure denied) {
            error = denied.getMessage();
        }
        String cid = head.conversationId();
        conversation(head.caller(), cid, true);
        var task = get(head.caller(), head.taskId());
        if (!task.status().equals("QUEUED") || queuePaused(cid) || hasActiveTask(cid)) return null;
        var stored =
                db.queryForMap(
                        """
                        SELECT queued_message,project_instructions,agent_instructions
                        FROM tasks WHERE id=?
                        """,
                        task.id());
        String message = (String) stored.get("queued_message");
        if (live != null) {
            try {
                models.require(live.id(), task.modelId());
                if (task.agentId() != null) agents.get(live, task.agentId());
                if (task.projectId() != null) {
                    projects.get(live, task.projectId());
                } else if (stored.get("project_instructions") != null) {
                    // Project deletion clears the foreign key, not the
                    // snapshot.
                    throw new ApiFailure(404, "not_found");
                }
                if (task.baseVersionId() != null) documents.version(live, task.baseVersionId());
                materials(live, task.id());
            } catch (ApiFailure denied) {
                error = denied.getMessage();
            }
        }
        db.update(
                """
                        UPDATE tasks SET status=?,execution_state=?,error_code=?,queued_message=NULL,
                            queued_auth_version=NULL,updated_at=CURRENT_TIMESTAMP(6) WHERE id=?
                        """,
                error == null ? "RUNNING" : "FAILED",
                error == null ? "RUNNING" : "STOPPED",
                error,
                task.id());
        recordSend(task.id(), cid, message, error == null ? replyBuffer : null);
        if (error != null) {
            pauseQueue(cid);
            return null;
        }
        return new TaskRunner.Input(
                task.id(),
                cid,
                live,
                task.modelId(),
                message,
                task.outputMode(),
                IWorkPrompts.context(
                        (String) stored.get("project_instructions"),
                        (String) stored.get("agent_instructions")),
                replyBuffer.prefix,
                recordReply(replyBuffer),
                progress -> recordTool(task.id(), replyBuffer, progress),
                replyBuffer.pending,
                new java.util.concurrent.atomic.AtomicReference<>());
    }

    private void execute(TaskRunner.Input input) {
        try {
            if (!get(input.caller(), input.taskId()).status().equals("RUNNING") || stopping) return;
            String reply = runners.getObject().execute(input);
            acceptResult(input, reply);
        } catch (Exception failure) {
            String errorCode = executionError(failure);
            persist(
                    () ->
                            tx.executeWithoutResult(
                                    status -> {
                                        conversation(input.caller(), input.conversationId(), true);
                                        if (db.update(
                                                        "UPDATE tasks SET status=?,error_code=?,updated_at=CURRENT_TIMESTAMP(6) WHERE id=? AND status='RUNNING'",
                                                        stopping ? "INTERRUPTED" : "FAILED",
                                                        stopping ? "process_restarted" : errorCode,
                                                        input.taskId())
                                                > 0) {
                                            savePartial(
                                                    input.taskId(), input.conversationId(), true);
                                            pauseQueue(input.conversationId());
                                        }
                                    }));
        } finally {
            finishReply(input.taskId());
            try {
                persist(
                        () -> {
                            // 调度器看到 STOPPED 后就能启动同会话的下一项，文件清理必须先完成。
                            documents.cleanupExecution(
                                    input, get(input.caller(), input.taskId()).status());
                            workers.remove(input.taskId());
                            db.update(
                                    "UPDATE tasks SET execution_state='STOPPED',updated_at=CURRENT_TIMESTAMP(6) WHERE id=?",
                                    input.taskId());
                        });
            } finally {
                workers.remove(input.taskId());
                capacity.release();
            }
        }
    }

    private void savePartial(String taskId, String conversationId, boolean saveMessage) {
        var live = liveReplies.get(taskId);
        if (live == null) return;
        // 保存部分回复时先冻结正文。如果事务回滚，任务还在运行，需要继续接收增量。
        String snapshot = live.seal();
        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                        if (status == STATUS_ROLLED_BACK) live.unseal();
                    }
                });
        saveParts(live.terminal(null));
        if (saveMessage && !snapshot.equals(live.prefix))
            saveReply(taskId, conversationId, snapshot);
    }

    private void saveParts(ReplyParts snapshot) {
        db.update(
                "UPDATE tasks SET parts_snapshot=?,parts_revision=?,checkpoint_reply=NULL WHERE id=? AND parts_revision<?",
                json.writeValueAsString(snapshot),
                snapshot.revision(),
                snapshot.taskId(),
                snapshot.revision());
    }

    private void saveReply(String taskId, String conversationId, String reply) {
        db.update(
                "INSERT INTO messages(task_id,conversation_id,role,content) VALUES(?,?,'assistant',?)",
                taskId,
                conversationId,
                reply);
    }

    void acceptResult(TaskRunner.Input input, String reply) {
        if (reply == null
                || reply.isBlank()
                || (long) input.partialReply().length() + reply.length() > MAX_REPLY_LENGTH)
            throw new IllegalStateException("Invalid execution result");
        var draft = input.outputMode().equals("DOCUMENT") ? documents.prepareFinal(input) : null;
        tx.executeWithoutResult(
                status -> {
                    identity.verify(input.caller(), true);
                    conversation(input.caller(), input.conversationId(), true);
                    // 文件落盘期间用户仍可停止任务。拿锁后再确认状态，避免发布已停止任务的成果。
                    var current = query("id=? FOR UPDATE", input.taskId()).getFirst();
                    if (!current.status().equals("RUNNING")) return;
                    if (draft != null) documents.publish(input, draft);
                    var live = liveReplies.get(input.taskId());
                    if (live != null) saveParts(live.terminal(reply));
                    saveReply(input.taskId(), input.conversationId(), input.partialReply() + reply);
                    db.update(
                            "UPDATE tasks SET status='COMPLETED',updated_at=CURRENT_TIMESTAMP(6) WHERE id=?",
                            input.taskId());
                    var saveContext = input.saveContext().get();
                    if (saveContext != null) saveContext.run();
                    db.update(
                            "UPDATE conversations SET updated_at=CURRENT_TIMESTAMP(6) WHERE id=?",
                            input.conversationId());
                });
    }

    private static String executionError(Throwable failure) {
        for (int i = 0; i < 10 && failure != null; i++, failure = failure.getCause())
            if (failure instanceof ApiFailure) return failure.getMessage();
        return "execution_failed";
    }

    private void persist(Runnable write) {
        // 停止任务会中断工作线程，写入终态和清理文件前需要清除中断标记。
        //noinspection ResultOfMethodCallIgnored
        Thread.interrupted();
        while (true) {
            try {
                write.run();
                return;
            } catch (org.springframework.dao.DataAccessException
                    | org.springframework.transaction.TransactionException unavailable) {
                if (stopping) return;
                try {
                    // 数据库恢复前限制重试频率，关闭服务时允许中断等待。
                    //noinspection BusyWait
                    Thread.sleep(1000);
                } catch (InterruptedException interrupted) {
                    if (stopping) return;
                }
            }
        }
    }

    public List<io.iwork.artifacts.MaterialService.Material> materials(
            Caller caller, String taskId) {
        get(caller, taskId);
        return db
                .queryForList(
                        "SELECT material_id FROM task_materials WHERE task_id=? ORDER BY position",
                        String.class,
                        taskId)
                .stream()
                .map(id -> materials.get(caller, id))
                .toList();
    }

    public void offerInput(Caller caller, String id, TaskRunner.InputKind kind, String text) {
        if (kind == null || text == null || text.isBlank() || text.length() > MAX_INPUT_LENGTH)
            throw new ApiFailure(400, "invalid_task");
        tx.executeWithoutResult(
                status -> {
                    var live = verifyExecutionCaller(caller);
                    var owned = query("id=? AND owner_id=? FOR UPDATE", id, live.id());
                    if (owned.isEmpty()) throw new ApiFailure(404, "not_found");
                    var current = owned.getFirst();
                    var buffer = liveReplies.get(id);
                    if (!current.status().equals("RUNNING") || buffer == null)
                        throw new ApiFailure(409, "task_not_running");
                    authorizeContinuation(live, current);
                    if (!buffer.pending.offer(kind, text))
                        throw new ApiFailure(409, "task_not_running");
                });
    }

    public Task cancel(Caller caller, String id) {
        return cancel(caller, id, false);
    }

    public Task cancel(Caller caller, String id, boolean pausePending) {
        return stop(caller, id, "CANCELLED", pausePending);
    }

    public Task pause(Caller caller, String id) {
        return stop(caller, id, "PAUSED", false);
    }

    private Task stop(Caller caller, String id, String state, boolean pausePending) {
        return tx.execute(
                status -> {
                    identity.verify(caller, true);
                    var task = get(caller, id);
                    conversation(caller, task.conversationId(), true);
                    boolean changed =
                            db.update(
                                            "UPDATE tasks SET status=?,execution_state='STOP_REQUESTED',updated_at=CURRENT_TIMESTAMP(6) WHERE id=? AND owner_id=? AND status='RUNNING'",
                                            state,
                                            id,
                                            caller.id())
                                    > 0;
                    if (changed) {
                        savePartial(id, task.conversationId(), state.equals("PAUSED"));
                        TransactionSynchronizationManager.registerSynchronization(
                                new TransactionSynchronization() {
                                    @Override
                                    public void afterCommit() {
                                        finishReply(id);
                                        var worker = workers.get(id);
                                        if (worker != null) worker.interrupt();
                                    }
                                });
                    }
                    if (changed || pausePending) pauseQueue(task.conversationId());
                    return query("id=? FOR UPDATE", id).getFirst();
                });
    }

    public Task continueReply(Caller caller, String sourceId) {
        String cid = get(caller, sourceId).conversationId();
        String id = UUID.randomUUID().toString();
        boolean[] acquired = {false};
        TaskRunner.Input[] execution = {null};
        Task accepted;
        try {
            accepted =
                    tx.execute(
                            status -> {
                                var live = verifyExecutionCaller(caller);
                                conversation(live, cid, true);
                                var existing = query("continued_from_id=? FOR UPDATE", sourceId);
                                if (!existing.isEmpty()) return existing.getFirst();
                                var source = query("id=? FOR UPDATE", sourceId).getFirst();
                                if (!Set.of("PAUSED", "FAILED").contains(source.status()))
                                    throw new ApiFailure(409, "reply_not_resumable");
                                String root = source.replyTaskId();
                                var original =
                                        db.queryForMap(
                                                "SELECT task_id,content FROM messages WHERE conversation_id=? AND role='user' ORDER BY id DESC LIMIT 1",
                                                cid);
                                if (!root.equals(original.get("task_id")))
                                    throw new ApiFailure(409, "reply_not_resumable");
                                if (hasActiveTask(cid))
                                    throw new ApiFailure(409, "conversation_busy");
                                if (runners.getIfAvailable() == null || stopping)
                                    throw new ApiFailure(503, "execution_unavailable");
                                authorizeContinuation(live, source);
                                if (!capacity.tryAcquire())
                                    throw new ApiFailure(429, "task_capacity_exceeded");
                                acquired[0] = true;
                                var partial = savedReply(source);
                                if (partial.length() >= MAX_REPLY_LENGTH)
                                    throw new ApiFailure(409, "reply_not_resumable");
                                db.update(
                                        """
                        INSERT INTO tasks(id,owner_id,conversation_id,model_id,request_id,request_hash,
                            status,execution_state,output_mode,base_version_id,agent_id,agent_name,agent_instructions,
                            project_id,project_name,project_instructions,reply_task_id,continued_from_id)
                        SELECT ?,owner_id,conversation_id,model_id,?,request_hash,
                            'RUNNING','RUNNING',output_mode,base_version_id,agent_id,agent_name,agent_instructions,
                            project_id,project_name,project_instructions,?,?
                        FROM tasks WHERE id=?
                        """,
                                        id,
                                        "continue:" + id,
                                        root,
                                        source.id(),
                                        source.id());
                                db.update(
                                        """
                        INSERT INTO task_materials(task_id,material_id,position)
                        SELECT ?,material_id,position FROM task_materials WHERE task_id=?
                        """,
                                        id,
                                        source.id());
                                var stored =
                                        db.queryForMap(
                                                "SELECT project_instructions,agent_instructions FROM tasks WHERE id=?",
                                                id);
                                var buffer = new LiveReply(id, partial);
                                liveReplies.put(id, buffer);
                                execution[0] =
                                        new TaskRunner.Input(
                                                id,
                                                cid,
                                                live,
                                                source.modelId(),
                                                (String) original.get("content"),
                                                source.outputMode(),
                                                IWorkPrompts.context(
                                                        (String) stored.get("project_instructions"),
                                                        (String) stored.get("agent_instructions")),
                                                partial,
                                                recordReply(buffer),
                                                progress -> recordTool(id, buffer, progress),
                                                buffer.pending,
                                                new java.util.concurrent.atomic
                                                        .AtomicReference<>());
                                return get(live, id);
                            });
        } catch (RuntimeException failure) {
            finishReply(id);
            if (acquired[0]) capacity.release();
            throw failure;
        }
        if (execution[0] != null) launch(execution[0]);
        return accepted;
    }

    private void authorizeContinuation(Caller caller, Task source) {
        models.require(caller.id(), source.modelId());
        if (source.agentId() != null) agents.get(caller, source.agentId());
        else if (source.agentName() != null) throw new ApiFailure(404, "not_found");
        if (source.projectId() != null) projects.get(caller, source.projectId());
        else if (source.projectName() != null) throw new ApiFailure(404, "not_found");
        if (source.baseVersionId() != null) documents.version(caller, source.baseVersionId());
        materials(caller, source.id());
    }

    @PreDestroy
    void close() {
        stopping = true;
        dispatcher.shutdownNow();
        workers.values().forEach(Thread::interrupt);
    }
}
