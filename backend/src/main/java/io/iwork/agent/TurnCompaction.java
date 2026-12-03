package io.iwork.agent;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.harness.agent.memory.compaction.TokenCounterUtil;
import io.iwork.conversation.TaskRunner;
import io.iwork.model.GovernedModel;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

record TurnCompaction(
        ConversationContext conversations,
        TaskRunner.Input task,
        ConversationContext.Prepared prepared,
        GovernedModel.TaskModel model)
        implements MiddlewareBase {
    static final String USAGE_START = "iwork.contextUsageStart";

    @Override
    public Flux<AgentEvent> onReasoning(
            Agent agent,
            RuntimeContext context,
            ReasoningInput request,
            Function<ReasoningInput, Flux<AgentEvent>> next) {
        AtomicInteger boundary = context.get(USAGE_START);
        int usageStart = boundary.get();
        return Mono.fromCallable(
                        () ->
                                conversations.compactRequest(
                                        task,
                                        context,
                                        request,
                                        estimate(request, usageStart),
                                        false))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMapMany(
                        actual -> {
                            if (usageStart < 0
                                    && actual != request
                                    && actual.messages().getLast()
                                            == request.messages().getLast()) {
                                var previous = prepared.state();
                                previous.contextMutable().clear();
                                previous.contextMutable()
                                        .addAll(
                                                actual.messages()
                                                        .subList(1, actual.messages().size() - 1));
                                previous.setSummary(context.getAgentState().getSummary());
                            }
                            if (usageStart < 0) boundary.set(actual.messages().size());
                            model.recoverOverflowWith(
                                    () ->
                                            conversations
                                                    .compactRequest(task, context, actual, 0, true)
                                                    .messages());
                            return next.apply(actual);
                        });
    }

    private long estimate(ReasoningInput request, int usageStart) {
        var messages = request.messages();
        for (int i = messages.size() - 1; usageStart >= 0 && i >= usageStart; i--) {
            var message = messages.get(i);
            var usage = message.getChatUsage();
            if (message.getRole() == MsgRole.ASSISTANT
                    && usage != null
                    && usage.getInputTokens() > 0)
                return (long) usage.getInputTokens()
                        + usage.getOutputTokens()
                        + TokenCounterUtil.calculateToken(messages.subList(i + 1, messages.size()));
        }
        return TokenCounterUtil.calculateToken(messages)
                + (GovernedModel.inputBytes(java.util.List.of(), request.tools()) + 3L) / 4;
    }
}
