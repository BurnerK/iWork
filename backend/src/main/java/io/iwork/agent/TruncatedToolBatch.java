package io.iwork.agent;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.tool.ToolResultMessageBuilder;
import io.iwork.model.GovernedModel.TaskModel;
import java.util.function.Function;
import reactor.core.publisher.Flux;

record TruncatedToolBatch(TaskModel model) implements MiddlewareBase {
    @Override
    public Flux<AgentEvent> onActing(
            Agent agent,
            RuntimeContext context,
            ActingInput input,
            Function<ActingInput, Flux<AgentEvent>> next) {
        if (!model.outputTruncated()) return next.apply(input);
        var history = context.getAgentState().contextMutable();
        for (var call : input.toolCalls()) {
            var result =
                    ToolResultBlock.error(
                            call.getId(),
                            "Tool call \""
                                    + call.getName()
                                    + "\" was not executed: the response hit the output token limit, so its arguments may be truncated. Re-issue the tool call with complete arguments.");
            history.add(
                    ToolResultMessageBuilder.buildToolResultMsg(
                            TaskToolkit.unexecuted(result), call, agent.getName()));
        }
        return Flux.empty();
    }
}
