package io.iwork.agent;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.*;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.util.JsonUtils;
import io.iwork.conversation.TaskRunner;
import io.iwork.model.GovernedModel;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

record TurnCompaction(
        ConversationContext conversations, TaskRunner.Input task, GovernedModel.TaskModel model)
        implements MiddlewareBase {
    private static final int UTF16_UNITS_PER_TOKEN = 4;
    private static final int ESTIMATED_IMAGE_UTF16_UNITS = 4_800;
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
                            if (usageStart < 0) boundary.set(actual.messages().size());
                            model.recoverOverflowWith(
                                    () ->
                                            conversations
                                                    .compactRequest(task, context, actual, 0, true)
                                                    .messages());
                            return next.apply(actual);
                        });
    }

    static long estimate(ReasoningInput request, int usageStart) {
        var messages = request.messages();
        long trailing = 0;
        for (int i = messages.size() - 1; i >= 0; i--) {
            var message = messages.get(i);
            var usage = message.getChatUsage();
            if (usageStart >= 0
                    && i >= usageStart
                    && message.getRole() == MsgRole.ASSISTANT
                    && message.getGenerateReason() != GenerateReason.INTERRUPTED
                    && usage != null) {
                long total = (long) usage.getInputTokens() + usage.getOutputTokens();
                if (total > 0) return total + trailing;
            }
            long toolChars =
                    message.getRole() == MsgRole.SYSTEM
                                    && request.tools() != null
                                    && !request.tools().isEmpty()
                            ? JsonUtils.getJsonCodec().toJson(request.tools()).length()
                            : 0;
            trailing += estimateTextTokens(contentChars(message.getContent()) + toolChars);
        }
        return trailing;
    }

    static long estimateTextTokens(long utf16Units) {
        return Math.ceilDiv(utf16Units, UTF16_UNITS_PER_TOKEN);
    }

    static long contentChars(List<ContentBlock> content) {
        long chars = 0;
        for (var block : content) {
            if (block instanceof TextBlock text && text.getText() != null)
                chars += text.getText().length();
            else if (block instanceof ThinkingBlock thought && thought.getThinking() != null)
                chars += thought.getThinking().length();
            else if (block instanceof ImageBlock) chars += ESTIMATED_IMAGE_UTF16_UNITS;
            else if (block instanceof ToolResultBlock result)
                chars += contentChars(result.getOutput());
            else if (block instanceof ToolUseBlock call) {
                String args =
                        call.getInput().isEmpty() && call.getContent() != null
                                ? call.getContent()
                                : JsonUtils.getJsonCodec().toJson(call.getInput());
                chars += (long) call.getName().length() + args.length();
            }
        }
        return chars;
    }
}
