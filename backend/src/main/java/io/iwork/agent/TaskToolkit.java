package io.iwork.agent;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.tool.ToolRequestConfig;
import io.agentscope.core.tool.Toolkit;
import java.util.List;
import java.util.function.BiConsumer;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

final class TaskToolkit extends Toolkit {
    @Override
    public Mono<List<ToolResultBlock>> callTools(
            List<ToolUseBlock> calls,
            ExecutionConfig config,
            Agent agent,
            RuntimeContext context,
            ToolRequestConfig request,
            BiConsumer<ToolUseBlock, ToolResultBlock> chunks) {
        if (calls == null
                || calls.size() < 2
                || calls.stream().allMatch(call -> call.getName().equals("read_document_version")))
            return super.callTools(calls, config, agent, context, request, chunks);
        return Flux.fromIterable(calls)
                .concatMap(
                        call ->
                                super.callTools(
                                        List.of(call), config, agent, context, request, chunks))
                .flatMapIterable(results -> results)
                .collectList();
    }

    @Override
    public TaskToolkit copy() {
        var copy = new TaskToolkit();
        for (var name : getToolNames()) copy.registerAgentTool(getTool(name));
        return copy;
    }
}
