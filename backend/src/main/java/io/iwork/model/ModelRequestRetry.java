package io.iwork.model;

import io.agentscope.core.message.*;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.transport.HttpTransportException;
import io.iwork.identity.ApiFailure;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SynchronousSink;
import reactor.util.retry.Retry;

final class ModelRequestRetry {
    private static final int MAX_TRANSIENT_RETRIES = 3;
    private static final Duration INITIAL_BACKOFF = Duration.ofSeconds(2);

    private final StringBuilder published = new StringBuilder();
    private boolean replayable = true;
    private int prefix;
    private int cursor;

    private final BooleanSupplier displaysReasoning;

    private ModelRequestRetry(BooleanSupplier displaysReasoning) {
        this.displaysReasoning = displaysReasoning;
    }

    static Flux<ChatResponse> apply(
            Flux<ChatResponse> attempt,
            Mono<Flux<ChatResponse>> recovery,
            BooleanSupplier displaysReasoning) {
        var retry = new ModelRequestRetry(displaysReasoning);
        var normal = retry.withTransientRetries(attempt);
        if (recovery == null) return normal;
        return normal.onErrorResume(
                error -> {
                    for (Throwable cause = error;
                            retry.replayable && cause != null;
                            cause = cause.getCause())
                        if (cause instanceof GovernedModel.ProviderContextOverflow)
                            return recovery.flatMapMany(retry::withTransientRetries);
                    return Flux.error(error);
                });
    }

    private Flux<ChatResponse> withTransientRetries(Flux<ChatResponse> attempt) {
        return Flux.defer(() -> consume(attempt))
                .retryWhen(
                        Retry.backoff(MAX_TRANSIENT_RETRIES, INITIAL_BACKOFF)
                                .jitter(0)
                                .filter(error -> replayable && transientFailure(error))
                                .onRetryExhaustedThrow((policy, signal) -> signal.failure()));
    }

    private Flux<ChatResponse> consume(Flux<ChatResponse> attempt) {
        prefix = published.length();
        cursor = 0;
        var pending = new ArrayList<ChatResponse>();
        return attempt.<ChatResponse>handle(
                        (response, sink) -> {
                            var blocks = response.getContent();
                            if (blocks == null) blocks = List.of();
                            var live = new ArrayList<ContentBlock>();
                            for (var block : blocks) {
                                if (block instanceof ToolUseBlock
                                        || block instanceof ThinkingBlock
                                                && !displaysReasoning.getAsBoolean())
                                    pending.add(
                                            new ChatResponse(
                                                    response.getId(),
                                                    List.of(block),
                                                    null,
                                                    null,
                                                    null));
                                else live.add(block);
                            }
                            if (pending.isEmpty()) {
                                emit(response, sink);
                            } else {
                                if (!live.isEmpty())
                                    emit(
                                            new ChatResponse(
                                                    response.getId(), live, null, null, null),
                                            sink);
                                if (response.getFinishReason() != null
                                        || response.getUsage() != null
                                        || response.getMetadata() != null
                                                && !response.getMetadata().isEmpty())
                                    pending.add(
                                            new ChatResponse(
                                                    response.getId(),
                                                    List.of(),
                                                    response.getUsage(),
                                                    response.getMetadata(),
                                                    response.getFinishReason()));
                            }
                        })
                .concatWith(
                        Flux.defer(
                                () ->
                                        cursor < prefix
                                                ? Flux.error(diverged())
                                                : Flux.fromIterable(pending)));
    }

    private void emit(ChatResponse response, SynchronousSink<ChatResponse> sink) {
        var blocks = response.getContent();
        if (blocks != null && blocks.size() == 1 && blocks.getFirst() instanceof TextBlock text) {
            String delta = text.getText();
            int skip = Math.min(prefix - cursor, delta.length());
            if (skip > 0
                    && !published.substring(cursor, cursor + skip).equals(delta.substring(0, skip)))
                throw diverged();
            cursor += skip;
            if (skip > 0 && skip == delta.length() && response.getFinishReason() == null) return;
            String suffix = delta.substring(skip);
            published.append(suffix);
            if (skip > 0)
                response =
                        new ChatResponse(
                                response.getId(),
                                List.of(TextBlock.builder().text(suffix).build()),
                                response.getUsage(),
                                response.getMetadata(),
                                response.getFinishReason());
        } else if (blocks != null && !blocks.isEmpty()) {
            replayable = false;
        }
        if (cursor < prefix) {
            if (!replayable || response.getFinishReason() != null) throw diverged();
            return;
        }
        sink.next(response);
    }

    private static ApiFailure diverged() {
        return new ApiFailure(502, "model_retry_diverged");
    }

    private static boolean transientFailure(Throwable error) {
        boolean transport = false;
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof ProviderFailure.Transient) return true;
            if (cause instanceof ApiFailure) return "model_timeout".equals(cause.getMessage());
            if (cause instanceof HttpTransportException) transport = true;
            if (transport
                    && (cause instanceof java.net.SocketException
                            || cause instanceof java.io.EOFException
                            || cause instanceof java.net.http.HttpTimeoutException
                            || cause instanceof java.util.concurrent.TimeoutException)) return true;
        }
        return false;
    }
}
