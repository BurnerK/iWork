package io.iwork.model;

import io.iwork.identity.ApiFailure;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;

final class ProviderFailure {
    private static final Pattern PERMANENT =
            Pattern.compile(
                    String.join(
                            "|",
                            "GoUsageLimitError",
                            "FreeUsageLimitError",
                            "Monthly usage limit reached",
                            "available balance",
                            "insufficient_quota",
                            "out of budget",
                            "quota exceeded",
                            "billing",
                            "subscription_sharing_usage_limit_exceeded",
                            "subscription_sharing_workplace_individual_usage_limit_exceeded",
                            "\"code\"\\s*:\\s*\"?1308(?![0-9])"),
                    Pattern.CASE_INSENSITIVE);
    private static final Pattern TRANSIENT =
            Pattern.compile(
                    String.join(
                            "|",
                            "overloaded",
                            "server_busy",
                            "servers are currently busy",
                            "currently experiencing high demand",
                            "model is at capacity",
                            "admission ceiling",
                            "rate.?limit",
                            "too many requests",
                            "rate increased too quickly",
                            "(?<![a-z0-9])(?:429|500|502|503|504|520|524|525)(?![a-z0-9])",
                            "service.?(?:is.?)?(?:temporarily.?)?unavailable",
                            "provider.?(?:is.?)?temporarily.?unavailable",
                            "server.?error",
                            "internal.?error",
                            "provider.?returned.?(?:an.?)?error",
                            "\"type\"\\s*:\\s*\"api_error\"",
                            "exceeded request buffer limit while retrying upstream",
                            "unable to forward upstream",
                            "upstream.?request.?failed",
                            "upstream_stream_read_error",
                            "stream was interrupted",
                            "http/?2 stream failed",
                            "network.?error",
                            "connection.?error",
                            "connection.?refused",
                            "connection.?lost",
                            "connection.?closed",
                            "other side closed",
                            "fetch failed",
                            "request to \\S+ failed, reason:",
                            "getaddrinfo",
                            "(?<![a-z0-9_])(?:ECONNRESET|ECONNABORTED|ECONNREFUSED|ETIMEDOUT|EPIPE)(?![a-z0-9_])",
                            "connection reset by peer",
                            "ENOTFOUND",
                            "EAI_AGAIN",
                            "upstream.?connect",
                            "reset before headers",
                            "socket hang up",
                            "socket connection was closed",
                            "timed? out",
                            "timeout",
                            "terminated",
                            "websocket.?closed",
                            "websocket.?error",
                            "websocket.?connection.?limit.?reached",
                            "ended without",
                            "stream ended before message_stop",
                            "stream ended before a terminal response event",
                            "http2 request did not get a response",
                            "provider finish_reason: error",
                            "provider stopped with: error",
                            "returned an empty response",
                            "stopped before completing the response",
                            "stream disconnected before completion",
                            "cut short after the reply had begun",
                            "ended the response before it was complete",
                            "connection to the provider was reset",
                            "reported a failure while generating the response",
                            "pending stream has been canceled",
                            "retry delay",
                            "you can retry your request",
                            "try your request again",
                            "please retry your request",
                            "repeat the request later",
                            "ResourceExhausted",
                            "subscription_sharing_usage_unavailable",
                            "subscription_sharing_user_unavailable"),
                    Pattern.CASE_INSENSITIVE);
    private static final Pattern OVERFLOW =
            Pattern.compile(
                    String.join(
                            "|",
                            "prompt (?:is )?too long",
                            "prompt exceeds max length",
                            "(?<![a-z0-9_])request_too_large(?![a-z0-9_])",
                            "input is too long for requested model",
                            "exceeds the context window",
                            "exceeds (?:the )?(?:model'?s )?maximum context length(?: of [\\d,]+ tokens?|\\s*\\([\\d,]+\\))",
                            "context window exceeded",
                            "input token count.*exceeds the maximum",
                            "maximum prompt length is \\d+",
                            "reduce the length of the messages",
                            "maximum context length is \\d+ tokens",
                            "exceeds (?:the )?maximum allowed input length of [\\d,]+ tokens?",
                            "input \\(\\d+ tokens\\) is longer than the model'?s context length \\(\\d+ tokens\\)",
                            "exceeds the limit of \\d+",
                            "exceeds the available context size",
                            "greater than the context length",
                            "context window exceeds limit",
                            "exceeded model token limit",
                            "too large for model with \\d+ maximum context length",
                            "prompt has [\\d,]+ tokens?, but the configured context size is [\\d,]+ tokens?",
                            "model_context_window_exceeded",
                            "prompt too long; exceeded (?:max )?context length",
                            "range of input length should be",
                            "context[_ ]length[_ ]exceeded",
                            "too many tokens",
                            "token limit exceeded",
                            "^(?:[\\w -]+ API error \\(413\\):|413(?:\\s|:|$))"),
                    Pattern.CASE_INSENSITIVE);
    private static final Pattern NON_OVERFLOW =
            Pattern.compile(
                    String.join(
                            "|",
                            "^(Throttling error|Service unavailable):",
                            "rate limit",
                            "too many requests"),
                    Pattern.CASE_INSENSITIVE);

    static final class Transient extends ApiFailure {
        Transient() {
            super(HttpStatus.BAD_GATEWAY.value(), "model_failed");
        }
    }

    static ApiFailure classify(Integer status, String detail) {
        if (PERMANENT.matcher(detail).find())
            return new ApiFailure(HttpStatus.BAD_GATEWAY.value(), "model_failed");
        if (status != null && status == HttpStatus.PAYLOAD_TOO_LARGE.value()
                || (!NON_OVERFLOW.matcher(detail).find()
                        && (OVERFLOW.matcher(detail).find()
                                || detail.contains("prompt_too_long")
                                || detail.contains("context_window_exceeded"))))
            return new GovernedModel.ProviderContextOverflow();
        if (TRANSIENT.matcher(detail).find()
                || status != null && TRANSIENT.matcher(status.toString()).matches())
            return new Transient();
        return new ApiFailure(HttpStatus.BAD_GATEWAY.value(), "model_failed");
    }
}
