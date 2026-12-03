package io.iwork.agent;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.tool.ToolRequestConfig;
import io.agentscope.core.tool.Toolkit;
import io.iwork.conversation.TaskRunner;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

final class TaskToolkit extends Toolkit {
    static final String UNEXECUTED = "iwork.unexecuted";

    static ToolResultBlock unexecuted(ToolResultBlock result) {
        var metadata = new java.util.HashMap<>(result.getMetadata());
        metadata.put(UNEXECUTED, true);
        return new ToolResultBlock(
                result.getId(), result.getName(), result.getOutput(), metadata, result.getState());
    }

    private final Consumer<TaskRunner.ToolProgress> events;

    TaskToolkit(Consumer<TaskRunner.ToolProgress> events) {
        this.events = events;
    }

    @Override
    public Mono<List<ToolResultBlock>> callTools(
            List<ToolUseBlock> calls,
            ExecutionConfig config,
            Agent agent,
            RuntimeContext context,
            ToolRequestConfig request,
            BiConsumer<ToolUseBlock, ToolResultBlock> chunks) {
        if (calls == null || calls.isEmpty()) return Mono.just(List.of());
        Function<ToolUseBlock, Mono<ToolResultBlock>> run =
                call -> {
                    var progress = new TaskRunner.ToolCall(call.getId(), call.getName(), events);
                    var scoped =
                            RuntimeContext.builder(context)
                                    .put(TaskRunner.ToolCall.class, progress)
                                    .build();
                    return super.callTools(List.of(call), config, agent, scoped, request, chunks)
                            .map(List::getFirst)
                            .map(
                                    result -> {
                                        if (getTool(call.getName()) != null)
                                            progress.finish(succeeded(result));
                                        return progress.started() ? result : unexecuted(result);
                                    });
                };
        var batch = Flux.fromIterable(calls);
        return (calls.stream().allMatch(call -> "read_document_version".equals(call.getName()))
                        ? batch.flatMapSequential(run)
                        : batch.concatMap(run))
                .collectList();
    }

    private static boolean succeeded(ToolResultBlock result) {
        return switch (result.getState()) {
            case SUCCESS, RUNNING -> !result.isSuspended();
            case ERROR, DENIED, INTERRUPTED -> false;
        };
    }

    @Override
    public TaskToolkit copy() {
        var copy = new TaskToolkit(events);
        for (var name : getToolNames()) copy.registerAgentTool(getTool(name));
        return copy;
    }
}
