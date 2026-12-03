package io.iwork.agent;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.*;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.*;
import io.agentscope.core.state.AgentState;
import io.agentscope.harness.agent.memory.compaction.*;
import io.iwork.conversation.TaskAttempts;
import io.iwork.conversation.TaskRunner;
import io.iwork.identity.ApiFailure;
import io.iwork.model.GovernedModel;
import io.iwork.model.ModelCallLedger;
import io.iwork.prompts.IWorkPrompts;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

@Service
public class ConversationContext {
    private final JdbcTemplate db;
    private final TaskAttempts attempts;
    private final io.iwork.model.GovernedModel models;

    public ConversationContext(
            JdbcTemplate db, TaskAttempts attempts, io.iwork.model.GovernedModel models) {
        this.db = db;
        this.attempts = attempts;
        this.models = models;
    }

    public record Prepared(AgentState state, Set<String> grants) {}

    private static final tools.jackson.databind.ObjectMapper JSON =
            new tools.jackson.databind.ObjectMapper();

    public Prepared load(TaskRunner.Input input, Set<String> currentGrants) {
        var snapshots =
                db.queryForList(
                        "SELECT c.* FROM conversation_contexts c JOIN tasks t ON t.id=c.task_id WHERE c.owner_id=? AND c.conversation_id=? AND t.owner_id=c.owner_id AND t.conversation_id=c.conversation_id AND t.status='COMPLETED' ORDER BY c.created_at DESC LIMIT 1",
                        input.caller().id(),
                        input.conversationId());
        var snapshot = snapshots.isEmpty() ? null : snapshots.getFirst();
        long mark =
                snapshot == null ? 0 : ((Number) snapshot.get("through_message_id")).longValue();
        var prefix = digest();
        var rebuilt = new ArrayList<Msg>();
        var tail = new ArrayList<Msg>();
        long[] rebuiltBytes = {0}, tailBytes = {0};
        boolean[] foundMark = {mark == 0};
        attempts.forEachCompletedMessage(
                input.caller().id(),
                input.conversationId(),
                message -> {
                    if (message.id() <= mark) add(prefix, message);
                    if (message.id() == mark) foundMark[0] = true;
                    var value =
                            Msg.builder()
                                    .name(message.role())
                                    .role(
                                            message.role().equals("user")
                                                    ? MsgRole.USER
                                                    : MsgRole.ASSISTANT)
                                    .textContent(message.content())
                                    .build();
                    long bytes = message.content().getBytes(StandardCharsets.UTF_8).length + 512L;
                    rebuiltBytes[0] += bytes;
                    if (rebuiltBytes[0] <= 2 * 1024 * 1024) rebuilt.add(value);
                    if (message.id() > mark) {
                        tailBytes[0] += bytes;
                        if (tailBytes[0] <= 2 * 1024 * 1024) tail.add(value);
                    }
                });
        var state =
                AgentState.builder()
                        .userId(input.caller().id())
                        .sessionId(input.conversationId())
                        .build();
        boolean restored = false;
        var grants = new HashSet<String>();
        // 快照已包含截至该消息的上下文。只有这段历史的校验值一致，才从下一条消息接着读。
        if (snapshot != null
                && foundMark[0]
                && hex(prefix.digest()).equals(snapshot.get("history_hash"))) {
            String encoded = (String) snapshot.get("context_json");
            if (encoded.length() <= 2 * 1024 * 1024
                    && hash(encoded).equals(snapshot.get("context_hash"))) {
                try {
                    var envelope = JSON.readTree(encoded);
                    boolean legacy = !envelope.has("version");
                    if (!legacy
                            && (envelope.path("version").asInt() != 2
                                    || !envelope.path("grants").isArray()))
                        throw new IllegalArgumentException("Invalid context format");
                    var required = new HashSet<String>();
                    if (!legacy)
                        for (var grant : envelope.path("grants")) required.add(grant.asString());
                    var saved =
                            AgentState.fromJsonString(
                                    legacy ? encoded : envelope.path("state").toString());
                    if (input.caller().id().equals(saved.getUserId())
                            && input.conversationId().equals(saved.getSessionId())
                            && currentGrants.containsAll(required)
                            && (!legacy || saved.getSummary().isEmpty())
                            && completeHistory(
                                    saved.getContext(), legacy ? Set.of() : currentGrants)) {
                        grants.addAll(required);
                        state.contextMutable().addAll(saved.getContext());
                        state.setSummary(saved.getSummary());
                        restored = true;
                    }
                } catch (RuntimeException invalidSnapshot) {
                    /* Rebuild from authoritative business messages. */
                }
            }
        }
        db.update(
                "UPDATE tasks SET context_state=?,context_at=CURRENT_TIMESTAMP(6) WHERE id=?",
                snapshot == null ? "BUSINESS_HISTORY" : restored ? "RESTORED" : "SNAPSHOT_REJECTED",
                input.taskId());
        if ((restored ? tailBytes[0] : rebuiltBytes[0]) > 2 * 1024 * 1024)
            throw new ApiFailure(413, "context_history_limit");
        state.contextMutable().addAll(restored ? tail : rebuilt);
        summaryState(input, "NOT_NEEDED");
        return new Prepared(state, grants);
    }

    private static boolean completeHistory(List<Msg> messages, Set<String> grants) {
        var pending = new LinkedHashMap<String, String>();
        for (var message : messages) {
            if (message.getRole() == MsgRole.TOOL) {
                if (message.getContent().size() != 1
                        || !(message.getContent().getFirst() instanceof ToolResultBlock result)
                        || pending.isEmpty()
                        || !pending.firstEntry().getKey().equals(result.getId())
                        || !pending.remove(result.getId()).equals(result.getName())
                        || result.isSuspended()
                        || result.getState() == ToolResultState.RUNNING
                        || result.getState() == ToolResultState.INTERRUPTED) return false;
            } else {
                if (!pending.isEmpty()
                        || (message.getRole() != MsgRole.USER
                                && message.getRole() != MsgRole.ASSISTANT)) return false;
                for (var block : message.getContent()) {
                    if (block instanceof TextBlock) continue;
                    if (!(block instanceof ToolUseBlock call)
                            || message.getRole() != MsgRole.ASSISTANT
                            || call.getId() == null
                            || !authorized(call, grants)
                            || pending.put(call.getId(), call.getName()) != null) return false;
                }
            }
        }
        return pending.isEmpty();
    }

    private static boolean authorized(ToolUseBlock call, Set<String> grants) {
        if (!grants.contains("tool/" + call.getName())) return false;
        if ("read_task_material".equals(call.getName())) {
            var material = call.getInput().get("materialId");
            if (material == null && call.getContent() != null) {
                try {
                    material = JSON.readTree(call.getContent()).path("materialId").asString();
                } catch (tools.jackson.core.JacksonException malformed) {
                    return false;
                }
            }
            if (!grants.contains("material/" + material)) return false;
        }
        return true;
    }

    private static List<Msg> snapshotMessages(List<Msg> history, Set<String> grants) {
        var messages = new ArrayList<Msg>();
        for (int i = 0; i < history.size(); i++) {
            var message = history.get(i);
            if (message.getRole() == MsgRole.TOOL) continue;
            var receipts = new LinkedHashMap<String, Msg>();
            while (i + 1 < history.size() && history.get(i + 1).getRole() == MsgRole.TOOL) {
                var receipt = history.get(++i);
                if (receipt.getContent().size() == 1
                        && receipt.getContent().getFirst() instanceof ToolResultBlock result
                        && !Boolean.TRUE.equals(result.getMetadata().get(TaskToolkit.UNEXECUTED))
                        && !result.isSuspended()
                        && result.getState() != ToolResultState.RUNNING
                        && result.getState() != ToolResultState.INTERRUPTED)
                    receipts.put(result.getId(), receipt);
            }
            var blocks = new ArrayList<ContentBlock>();
            var retained = new ArrayList<Msg>();
            var ids = new HashSet<String>();
            for (var call : message.getContentBlocks(ToolUseBlock.class))
                if (!ids.add(call.getId())) receipts.remove(call.getId());
            for (var block : message.getContent()) {
                if (block instanceof TextBlock) blocks.add(block);
                if (block instanceof ToolUseBlock call
                        && message.getRole() == MsgRole.ASSISTANT
                        && authorized(call, grants)) {
                    var receipt = receipts.remove(call.getId());
                    if (receipt != null
                            && Objects.equals(
                                    call.getName(),
                                    ((ToolResultBlock) receipt.getContent().getFirst())
                                            .getName())) {
                        blocks.add(call);
                        retained.add(receipt);
                    }
                }
            }
            if (!blocks.isEmpty())
                messages.add(
                        Msg.builder()
                                .id(message.getId())
                                .role(message.getRole())
                                .name(message.getName())
                                .content(blocks)
                                .build());
            messages.addAll(retained);
        }
        return messages;
    }

    private Flux<ChatResponse> summarize(Model model, String history, int limit) {
        var messages =
                List.of(
                        Msg.builder()
                                .role(MsgRole.SYSTEM)
                                .textContent(IWorkPrompts.historySummary())
                                .build(),
                        Msg.builder().role(MsgRole.USER).textContent(history).build());
        if (GovernedModel.inputBytes(messages, null) <= limit)
            return model.stream(messages, null, null)
                    .skipUntil(
                            response ->
                                    response.getContent() != null
                                            && response.getContent().stream()
                                                    .anyMatch(
                                                            block ->
                                                                    block instanceof TextBlock text
                                                                            && text.getText()
                                                                                    != null
                                                                            && !text.getText()
                                                                                    .isBlank()))
                    .switchIfEmpty(Flux.error(new ApiFailure(502, "context_compaction_failed")));
        // Split only the summary input; every part still uses the task's governed model.
        int middle = history.offsetByCodePoints(0, history.codePointCount(0, history.length()) / 2);
        if (middle == 0) return Flux.error(new ApiFailure(413, "context_limit"));
        return summarize(model, history.substring(0, middle), limit)
                .concatWith(Flux.defer(() -> summarize(model, history.substring(middle), limit)));
    }

    private int window(TaskRunner.Input input) {
        var window =
                db.queryForObject(
                        "SELECT context_window FROM models WHERE id=?",
                        Integer.class,
                        input.modelId());
        if (window == null) throw new ApiFailure(409, "context_window_not_configured");
        return window;
    }

    ReasoningInput compactRequest(
            TaskRunner.Input input,
            RuntimeContext runtime,
            ReasoningInput request,
            long estimatedTokens,
            boolean force) {
        int window = window(input);
        int byteLimit = ModelCallLedger.inputByteLimit(window);
        var messages = request.messages();
        int bytes = GovernedModel.inputBytes(messages, request.tools());
        boolean oversized = bytes > byteLimit;
        int reserve = Math.min(ModelCallLedger.MAX_OUTPUT, byteLimit / 4);
        if (!force && bytes < byteLimit - reserve && estimatedTokens < window - 4096L)
            return request;
        int first = messages.getFirst().getRole() == MsgRole.SYSTEM ? 1 : 0;
        var history = messages.subList(first, messages.size());
        int available =
                byteLimit
                        - reserve
                        - GovernedModel.inputBytes(messages.subList(0, first), request.tools());
        int keepTokens = Math.min(20000, window - 4096);
        int cutoff = history.size();
        while (cutoff > 1) {
            int start = cutoff - 1;
            while (start > 0 && history.get(start).getRole() == MsgRole.TOOL) start--;
            if (start == 0) break;
            var group = history.subList(start, cutoff);
            available -= GovernedModel.inputBytes(group, null);
            keepTokens -= TokenCounterUtil.calculateToken(group);
            if (available < 0 || keepTokens < 0) break;
            cutoff = start;
        }
        var candidate = summarizePrefix(input, history, window, history.size() - cutoff);
        if (candidate != null) {
            var next = new ArrayList<>(messages.subList(0, first));
            next.addAll(candidate.getContext());
            if (GovernedModel.inputBytes(next, request.tools()) <= byteLimit) {
                apply(runtime.getAgentState(), candidate);
                AtomicInteger boundary = runtime.get(TurnCompaction.USAGE_START);
                if (boundary != null) boundary.set(next.size());
                summaryState(input, "COMPACTED");
                return new ReasoningInput(next, request.tools(), request.options());
            }
        }
        summaryState(input, force || oversized ? "FAILED" : "FALLBACK");
        if (force || oversized) throw new ApiFailure(413, "context_compaction_failed");
        return request;
    }

    private void apply(AgentState state, AgentState candidate) {
        state.contextMutable().clear();
        state.contextMutable().addAll(candidate.getContext());
        state.setSummary(candidate.getSummary());
    }

    private AgentState summarizePrefix(
            TaskRunner.Input input, List<Msg> history, int window, int keep) {
        summaryState(input, "RUNNING");
        var completed = new java.util.concurrent.atomic.AtomicBoolean();
        var summary = new StringBuilder();
        var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        var governed = models.forTask(input, "SUMMARY");
        Model guarded =
                new Model() {
                    public String getModelName() {
                        return governed.getModelName();
                    }

                    public reactor.core.publisher.Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        return summarize(
                                        governed,
                                        messages.getFirst().getTextContent(),
                                        ModelCallLedger.inputByteLimit(window))
                                .doOnNext(
                                        response -> {
                                            if (response.getContent() != null)
                                                for (var block : response.getContent())
                                                    if (block instanceof TextBlock text)
                                                        summary.append(text.getText());
                                            if (summary.toString()
                                                            .getBytes(StandardCharsets.UTF_8)
                                                            .length
                                                    > 8192)
                                                throw new ApiFailure(502, "context_summary_limit");
                                        })
                                .doOnComplete(() -> completed.set(true))
                                .doOnError(failure::set);
                    }
                };
        var config =
                CompactionConfig.builder()
                        .summaryPrompt("{messages}")
                        .triggerMessages(1)
                        .triggerTokens(1)
                        .keepTokens(0)
                        .keepMessages(keep)
                        .flushBeforeCompact(false)
                        .offloadBeforeCompact(false)
                        .truncateArgs(null)
                        .prune(null)
                        .build();
        var context =
                RuntimeContext.builder()
                        .userId(input.caller().id())
                        .sessionId(input.conversationId())
                        .build();
        java.util.Optional<List<Msg>> compacted;
        try {
            compacted =
                    new ConversationCompactor(guarded, null)
                            .compactIfNeeded(
                                    context,
                                    history,
                                    config,
                                    input.taskId(),
                                    input.conversationId())
                            .block(java.time.Duration.ofSeconds(125));
        } catch (RuntimeException failureDuringSummary) {
            summaryState(input, Thread.currentThread().isInterrupted() ? "CANCELLED" : "FAILED");
            throw failureDuringSummary;
        }
        if (completed.get()
                && failure.get() == null
                && !summary.toString().isBlank()
                && compacted != null
                && compacted.isPresent()) {
            return AgentState.builder()
                    .userId(input.caller().id())
                    .sessionId(input.conversationId())
                    .context(compacted.get())
                    .summary(summary.toString())
                    .build();
        }
        return null;
    }

    private void summaryState(TaskRunner.Input input, String state) {
        db.update(
                "UPDATE tasks SET summary_state=?,summary_at=CURRENT_TIMESTAMP(6) WHERE id=?",
                state,
                input.taskId());
    }

    public void save(TaskRunner.Input input, AgentState state, Set<String> grants) {
        var digest = digest();
        TaskAttempts.CompletedMessage[] last = {null};
        attempts.forEachCompletedMessage(
                input.caller().id(),
                input.conversationId(),
                message -> {
                    last[0] = message;
                    add(digest, message);
                });
        var messages = snapshotMessages(state.getContext(), grants);
        if (last[0] == null
                || !"assistant".equals(last[0].role())
                || messages.isEmpty()
                || messages.getLast().getRole() != MsgRole.ASSISTANT
                || !completeHistory(messages, grants)) return;
        if (!last[0].content().equals(messages.getLast().getTextContent()))
            messages.set(
                    messages.size() - 1,
                    Msg.builder()
                            .name("assistant")
                            .role(MsgRole.ASSISTANT)
                            .textContent(last[0].content())
                            .build());
        var portable =
                AgentState.builder()
                        .userId(input.caller().id())
                        .sessionId(input.conversationId())
                        .context(messages)
                        .summary(state.getSummary())
                        .build();
        String encoded =
                JSON.writeValueAsString(
                        Map.of(
                                "version",
                                2,
                                "grants",
                                grants,
                                "state",
                                JSON.readTree(portable.toJson())));
        if (encoded.getBytes(StandardCharsets.UTF_8).length > 2 * 1024 * 1024) return;
        db.update(
                "INSERT INTO conversation_contexts(task_id,owner_id,conversation_id,through_message_id,history_hash,context_json,context_hash,summary) VALUES(?,?,?,?,?,?,?,?)",
                input.taskId(),
                input.caller().id(),
                input.conversationId(),
                last[0].id(),
                hex(digest.digest()),
                encoded,
                hash(encoded),
                state.getSummary());
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static void add(MessageDigest digest, TaskAttempts.CompletedMessage message) {
        digest.update(
                (message.id()
                                + ":"
                                + message.role()
                                + ":"
                                + message.content().length()
                                + ":"
                                + message.content()
                                + "\n")
                        .getBytes(StandardCharsets.UTF_8));
    }

    private static String hash(String value) {
        return hex(digest().digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    private static String hex(byte[] value) {
        return HexFormat.of().formatHex(value);
    }
}
