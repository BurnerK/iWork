package io.iwork.conversation;

import io.agentscope.core.agui.encoder.AguiEventEncoder;
import io.agentscope.core.agui.event.AguiEvent;
import io.agentscope.core.agui.model.AguiMessage;
import io.iwork.artifacts.DocumentService.PublishedVersion;
import io.iwork.identity.ApiFailure;
import io.iwork.identity.Caller;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

@RestController
class TaskController {
    private static final AguiEventEncoder AG_UI = new AguiEventEncoder();
    private static final Set<String> TASK_OPTIONS =
            Set.of("modelId", "agentId", "materialIds", "baseVersionId", "outputMode");
    private final TaskService tasks;

    TaskController(TaskService tasks) {
        this.tasks = tasks;
    }

    @PostMapping(
            value = "/api/conversations/{id}/ag-ui",
            produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    Flux<ServerSentEvent<String>> run(
            @AuthenticationPrincipal Caller caller,
            @PathVariable String id,
            @RequestBody Map<String, Object> input,
            HttpServletResponse response) {
        if (!id.equals(input.get("threadId"))
                || !(input.get("runId") instanceof String runId)
                || !(input.get("messages") instanceof List<?> messages)
                || messages.size() != 1
                || !(messages.getFirst() instanceof Map<?, ?> message)
                || !"user".equals(message.get("role"))
                || !(message.get("id") instanceof String messageId)
                || messageId.isBlank()
                || !(message.get("content") instanceof String content)
                || !(input.get("forwardedProps") instanceof Map<?, ?> options)
                || !TASK_OPTIONS.containsAll(options.keySet()))
            throw new ApiFailure(400, "invalid_task");
        Object rawMaterials =
                options.containsKey("materialIds") ? options.get("materialIds") : List.of();
        if (!(rawMaterials instanceof List<?> materials)
                || materials.stream().anyMatch(value -> !(value instanceof String)))
            throw new ApiFailure(400, "invalid_task");
        Object mode = options.containsKey("outputMode") ? options.get("outputMode") : "TEXT";
        Object base = options.get("baseVersionId");
        Object agent = options.get("agentId");
        Object model = options.get("modelId");
        if (!(mode instanceof String outputMode)
                || base != null && !(base instanceof String)
                || agent != null && !(agent instanceof String)
                || model != null && !(model instanceof String))
            throw new ApiFailure(400, "invalid_task");
        var task =
                tasks.submit(
                        caller,
                        id,
                        runId,
                        (String) model,
                        content,
                        materials.stream().map(String.class::cast).toList(),
                        outputMode,
                        (String) base,
                        (String) agent);
        return agUi(caller, task, response, false);
    }

    @GetMapping(value = "/api/tasks/{id}/ag-ui", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    Flux<ServerSentEvent<String>> observe(
            @AuthenticationPrincipal Caller caller,
            @PathVariable String id,
            HttpServletResponse response) {
        return agUi(caller, tasks.get(caller, id), response, true);
    }

    private Flux<ServerSentEvent<String>> agUi(
            Caller caller,
            TaskService.Task task,
            HttpServletResponse response,
            boolean restoreReply) {
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Accel-Buffering", "no");
        String threadId = task.conversationId(), runId = task.requestId();
        return Flux.defer(
                        () -> {
                            var reply = new AgUiReply(task, restoreReply);
                            var updates =
                                    observe(caller, task, reply)
                                            .repeatWhen(
                                                    completions ->
                                                            completions
                                                                    .takeWhile(
                                                                            ignored ->
                                                                                    !reply.finished)
                                                                    .delayElements(
                                                                            Duration.ofMillis(
                                                                                    500)));
                            return Flux.<AguiEvent>just(
                                            new AguiEvent.RunStarted(threadId, runId),
                                            taskEvent(task))
                                    .concatWith(updates)
                                    .onErrorResume(
                                            ApiFailure.class,
                                            error ->
                                                    Flux.just(
                                                            reply.observationError(
                                                                    error.getMessage())))
                                    .onErrorResume(
                                            DataAccessException.class,
                                            error ->
                                                    Flux.just(
                                                            reply.observationError(
                                                                    "service_unavailable")));
                        })
                .map(event -> ServerSentEvent.builder(AG_UI.encodeToJson(event)).build());
    }

    private AguiEvent taskEvent(TaskService.Task task) {
        return new AguiEvent.Custom(
                task.conversationId(),
                task.requestId(),
                "iwork.task",
                Map.of("id", task.id(), "requestId", task.requestId(), "status", task.status()));
    }

    private Flux<AguiEvent> observe(Caller caller, TaskService.Task task, AgUiReply reply) {
        return Flux.defer(
                        () -> {
                            var current = tasks.observedTask(caller, task.id());
                            Flux<AguiEvent> state =
                                    current.status().equals(reply.status)
                                            ? Flux.empty()
                                            : Flux.just(taskEvent(current));
                            reply.status = current.status();
                            if (current.status().equals("RUNNING")) {
                                var parts =
                                        tasks.liveUpdates(caller, current)
                                                .concatMapIterable(reply::update);
                                var meter =
                                        Flux.interval(Duration.ZERO, Duration.ofMillis(500))
                                                .onBackpressureLatest()
                                                .publishOn(Schedulers.boundedElastic(), 1)
                                                .concatMapIterable(
                                                        tick ->
                                                                reply.usage(
                                                                        tasks.observedUsage(
                                                                                caller, current)));
                                return state.concatWith(
                                        parts.publish(
                                                shared ->
                                                        shared.mergeWith(
                                                                meter.takeUntilOther(
                                                                        shared.ignoreElements()))));
                            }
                            if (current.status().equals("QUEUED")) return state;
                            state =
                                    state.concatWith(
                                            Flux.fromIterable(
                                                    reply.usage(
                                                            tasks.observedUsage(caller, current))));
                            reply.finished = true;
                            return state.concatWith(
                                            Flux.fromIterable(
                                                    current.partsSnapshot() == null
                                                            ? reply.update(
                                                                    tasks.savedReply(current))
                                                            : reply.update(
                                                                    current.partsSnapshot())))
                                    .concatWith(
                                            current.partsSnapshot() == null
                                                    ? Flux.fromIterable(
                                                            reply.tools(current.toolProgress()))
                                                    : Flux.empty())
                                    .concatWith(
                                            Flux.fromIterable(
                                                    reply.finish(
                                                            current,
                                                            tasks.savedVersion(caller, current))));
                        })
                .subscribeOn(Schedulers.boundedElastic());
    }

    private static final class AgUiReply {
        private final String threadId;
        private final String runId;
        private final String messageId;
        private String content = "";
        private String status;
        private boolean snapshotPending;
        private boolean finished;
        private boolean open;
        private int sentTools;
        private ReplyParts previous;
        private TaskService.ContextUsage lastUsage;

        List<AguiEvent> usage(TaskService.ContextUsage next) {
            if (next == null || next.equals(lastUsage)) return List.of();
            lastUsage = next;
            return List.of(new AguiEvent.Custom(threadId, runId, "iwork.context_usage", next));
        }

        AgUiReply(TaskService.Task task, boolean restoreReply) {
            this.threadId = task.conversationId();
            this.runId = task.requestId();
            this.messageId = task.id() + "-reply";
            this.status = task.status();
            this.snapshotPending = restoreReply;
        }

        List<AguiEvent> update(ReplyParts next) {
            if (previous != null && previous.revision() == next.revision()) return List.of();
            var before = previous == null ? List.<ReplyParts.Part>of() : previous.parts();
            previous = next;
            var events = new ArrayList<AguiEvent>();
            for (int index = 0; !snapshotPending && index < next.parts().size(); index++) {
                var part = next.parts().get(index);
                var old = index < before.size() ? before.get(index) : null;
                if (part.tool() != null
                        && !part.truncated()
                        && !part.status().equals("interrupted")) {
                    if (!part.equals(old))
                        events.add(
                                new AguiEvent.Custom(threadId, runId, "iwork.tool", part.tool()));
                    continue;
                }
                var prefix = old == null ? "" : old.text();
                if (part.truncated() && (old == null || !old.truncated())
                        || part.status().equals("interrupted")
                        || !part.text().startsWith(prefix)) {
                    snapshotPending = true;
                    break;
                }
                boolean reasoning = part.kind().equals("reasoning");
                if (old == null)
                    events.add(
                            reasoning
                                    ? new AguiEvent.ReasoningMessageStart(
                                            threadId, runId, part.id(), "reasoning")
                                    : new AguiEvent.TextMessageStart(
                                            threadId, runId, part.id(), "assistant"));
                if (part.text().length() > prefix.length())
                    events.add(
                            reasoning
                                    ? new AguiEvent.ReasoningMessageContent(
                                            threadId,
                                            runId,
                                            part.id(),
                                            part.text().substring(prefix.length()))
                                    : new AguiEvent.TextMessageContent(
                                            threadId,
                                            runId,
                                            part.id(),
                                            part.text().substring(prefix.length())));
                if (part.status().equals("completed")
                        && (old == null || !part.status().equals(old.status())))
                    events.add(
                            reasoning
                                    ? new AguiEvent.ReasoningMessageEnd(threadId, runId, part.id())
                                    : new AguiEvent.TextMessageEnd(threadId, runId, part.id()));
            }
            if (snapshotPending) {
                snapshotPending = false;
                return List.of(new AguiEvent.Custom(threadId, runId, "iwork.parts_snapshot", next));
            }
            return events;
        }

        List<AguiEvent> update(String next) {
            if (!snapshotPending && next.equals(content)) return List.of();
            var events = new ArrayList<AguiEvent>();
            // The first replayed value and subsequent changes come from the same ordered stream.
            if (snapshotPending || !next.startsWith(content)) {
                snapshotPending = false;
                events.add(
                        new AguiEvent.MessagesSnapshot(
                                threadId,
                                runId,
                                List.of(AguiMessage.assistantMessage(messageId, next))));
            } else {
                if (!open) {
                    events.add(
                            new AguiEvent.TextMessageStart(
                                    threadId, runId, messageId, "assistant"));
                    open = true;
                }
                events.add(
                        new AguiEvent.TextMessageContent(
                                threadId, runId, messageId, next.substring(content.length())));
            }
            content = next;
            return events;
        }

        AguiEvent observationError(String code) {
            return new AguiEvent.Custom(
                    threadId, runId, "iwork.observation_error", Map.of("code", code));
        }

        List<AguiEvent> tools(List<TaskRunner.ToolProgress> progress) {
            var events = new ArrayList<AguiEvent>();
            while (sentTools < progress.size()) {
                events.add(
                        new AguiEvent.Custom(
                                threadId, runId, "iwork.tool", progress.get(sentTools++)));
            }
            return events;
        }

        List<AguiEvent> finish(TaskService.Task task, PublishedVersion version) {
            String code =
                    task.errorCode() == null
                            ? task.status().toLowerCase(Locale.ROOT)
                            : task.errorCode();
            AguiEvent terminal =
                    task.status().equals("COMPLETED")
                            ? new AguiEvent.RunFinished(threadId, runId, version, null)
                            : new AguiEvent.RunError(threadId, runId, code, code);
            return open
                    ? List.of(new AguiEvent.TextMessageEnd(threadId, runId, messageId), terminal)
                    : List.of(terminal);
        }
    }

    @GetMapping("/api/tasks/{id}/materials")
    List<io.iwork.artifacts.MaterialService.Material> materials(
            @AuthenticationPrincipal Caller caller, @PathVariable String id) {
        return tasks.materials(caller, id);
    }

    @GetMapping("/api/tasks/{id}")
    TaskService.Task get(@AuthenticationPrincipal Caller caller, @PathVariable String id) {
        return tasks.get(caller, id);
    }

    @PostMapping("/api/tasks/{id}/cancel")
    TaskService.Task cancel(
            @AuthenticationPrincipal Caller caller,
            @PathVariable String id,
            @RequestBody Map<String, Object> input) {
        if (!Set.of("pauseQueue").containsAll(input.keySet())
                || !(input.getOrDefault("pauseQueue", false) instanceof Boolean pauseQueue))
            throw new ApiFailure(400, "invalid_input");
        return tasks.cancel(caller, id, pauseQueue);
    }

    @PostMapping("/api/tasks/{id}/pause")
    TaskService.Task pause(@AuthenticationPrincipal Caller caller, @PathVariable String id) {
        return tasks.pause(caller, id);
    }

    @PostMapping("/api/tasks/{id}/continue")
    @ResponseStatus(HttpStatus.ACCEPTED)
    TaskService.Task continueReply(
            @AuthenticationPrincipal Caller caller, @PathVariable String id) {
        return tasks.continueReply(caller, id);
    }

    @GetMapping("/api/conversations/{id}/tasks")
    TaskService.TaskPage list(
            @AuthenticationPrincipal Caller caller,
            @PathVariable String id,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(required = false) String requestId) {
        return tasks.list(caller, id, page, requestId);
    }

    @DeleteMapping("/api/conversations/{id}/tasks/queue/{taskId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void removeQueued(
            @AuthenticationPrincipal Caller caller,
            @PathVariable String id,
            @PathVariable String taskId) {
        tasks.removeQueued(caller, id, taskId);
    }

    @PostMapping("/api/conversations/{id}/tasks/queue/resume")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void resumeQueue(
            @AuthenticationPrincipal Caller caller,
            @PathVariable String id,
            @RequestParam long pauseVersion) {
        tasks.resumeQueue(caller, id, pauseVersion);
    }

    @GetMapping("/api/conversations/{id}/messages")
    TaskService.Page<TaskService.Message> messages(
            @AuthenticationPrincipal Caller caller,
            @PathVariable String id,
            @RequestParam(defaultValue = "0") long after) {
        return tasks.messages(caller, id, after);
    }
}
