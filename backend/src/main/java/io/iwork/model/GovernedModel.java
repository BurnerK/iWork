package io.iwork.model;

import io.agentscope.core.message.Msg;
import io.agentscope.core.model.*;
import io.agentscope.core.model.transport.*;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.extensions.model.openai.compat.deepseek.DeepSeekFormatter;
import io.iwork.conversation.TaskRunner;
import io.iwork.identity.ApiFailure;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
public class GovernedModel {
    private static final int MAX_STREAM_FRAME_CHARS = 1024 * 1024;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(120);
    public static final ExecutionConfig EXECUTION =
            ExecutionConfig.builder().maxAttempts(1).timeout(REQUEST_TIMEOUT).build();
    private final ModelCallLedger ledger;
    private final HttpTransport transport;
    private final ModelCredentials credentials;
    private final ObjectMapper json;

    public GovernedModel(
            ModelCallLedger ledger,
            HttpTransport transport,
            ModelCredentials credentials,
            ObjectMapper json) {
        this.ledger = ledger;
        this.transport = transport;
        this.credentials = credentials;
        this.json = json;
    }

    @Configuration(proxyBeanMethods = false)
    static class TransportConfiguration {
        @Bean
        HttpTransport providerTransport() {
            var config = HttpTransportConfig.defaults();
            var client =
                    HttpClient.newBuilder()
                            .followRedirects(HttpClient.Redirect.NEVER)
                            .connectTimeout(config.getConnectTimeout())
                            .build();
            return JdkHttpTransport.builder().config(config).client(client).build();
        }
    }

    public static int inputBytes(List<Msg> messages, List<ToolSchema> tools) {
        return JsonUtils.getJsonCodec()
                .toJson(Map.of("messages", messages, "tools", tools == null ? List.of() : tools))
                .getBytes(StandardCharsets.UTF_8)
                .length;
    }

    public abstract static class TaskModel implements Model {
        private volatile boolean displayReasoning;
        private volatile String finishReason;
        volatile Supplier<List<Msg>> compact;

        public void recoverOverflowWith(Supplier<List<Msg>> compact) {
            this.compact = compact;
        }

        public boolean outputTruncated() {
            return "length".equals(finishReason);
        }

        void setFinishReason(String reason) {
            finishReason = reason;
        }

        public boolean displaysReasoning() {
            return displayReasoning;
        }

        void selectReasoning(boolean enabled) {
            displayReasoning = enabled;
        }
    }

    public TaskModel forTask(TaskRunner.Input input, String purpose) {
        return new TaskModel() {
            public String getModelName() {
                return input.modelId();
            }

            public Flux<ChatResponse> stream(
                    List<Msg> messages, List<ToolSchema> tools, GenerateOptions ignored) {
                var compaction = compact;
                Mono<Flux<ChatResponse>> recovery =
                        compaction == null
                                ? null
                                : Mono.fromCallable(compaction::get)
                                        .subscribeOn(Schedulers.boundedElastic())
                                        .map(reduced -> attempt(reduced, tools, "OVERFLOW"));
                return Flux.defer(
                        () ->
                                ModelRequestRetry.apply(
                                        attempt(messages, tools, purpose),
                                        recovery,
                                        this::displaysReasoning));
            }

            private Flux<ChatResponse> attempt(
                    List<Msg> messages, List<ToolSchema> tools, String callPurpose) {
                return Flux.defer(
                        () -> {
                            if (tools != null
                                    && tools.stream()
                                            .anyMatch(
                                                    tool ->
                                                            !purpose.equals("MAIN")
                                                                    || !Set.of(
                                                                                    "web_fetch",
                                                                                    "web_search",
                                                                                    "read_task_material",
                                                                                    "prepare_document",
                                                                                    "read_document_version")
                                                                            .contains(
                                                                                    tool.getName())
                                                                    || Set.of(
                                                                                            "prepare_document",
                                                                                            "read_document_version")
                                                                                    .contains(
                                                                                            tool
                                                                                                    .getName())
                                                                            && !input.outputMode()
                                                                                    .equals(
                                                                                            "DOCUMENT")))
                                return Flux.error(
                                        new ApiFailure(403, "model_tools_not_authorized"));
                            setFinishReason(null);
                            int bytes = inputBytes(messages, tools);
                            var call = ledger.begin(input, callPurpose, bytes);
                            try {
                                var key =
                                        credentials.decrypt(
                                                call.modelId(),
                                                call.baseUrl(),
                                                call.apiKeyCiphertext());
                                var approved = URI.create(call.baseUrl());
                                boolean deepSeek = officialDeepSeek(approved, call.modelName());
                                String mode =
                                        call.publicReasoning().equals("AUTO")
                                                ? (deepSeek ? "CONTENT" : "NONE")
                                                : call.publicReasoning();
                                var finished = new java.util.concurrent.atomic.AtomicBoolean();
                                var outputBytes = new java.util.concurrent.atomic.AtomicLong();
                                HttpTransport observed =
                                        new HttpTransport() {
                                            public HttpResponse execute(HttpRequest request) {
                                                throw new IllegalStateException(
                                                        "Streaming required");
                                            }

                                            public Flux<String> stream(HttpRequest request) {
                                                return Flux.defer(
                                                        () -> {
                                                            ModelCredentials.requireOrigin(
                                                                    approved, request.getUrl());
                                                            boolean display =
                                                                    recordRequest(
                                                                            call, purpose, request,
                                                                            mode);
                                                            selectReasoning(display);
                                                            return transport.stream(request)
                                                                    .onErrorMap(
                                                                            HttpTransportException
                                                                                    .class,
                                                                            failure ->
                                                                                    classifyHttpFailure(
                                                                                            approved,
                                                                                            failure))
                                                                    .map(
                                                                            raw ->
                                                                                    observe(
                                                                                            call
                                                                                                    .id(),
                                                                                            raw,
                                                                                            finished,
                                                                                            outputBytes,
                                                                                            display
                                                                                                    ? mode
                                                                                                    : "NONE"))
                                                                    .doOnComplete(
                                                                            () -> {
                                                                                if (finished.get())
                                                                                    ledger.retain(
                                                                                            () ->
                                                                                                    ledger
                                                                                                            .complete(
                                                                                                                    call
                                                                                                                            .id()));
                                                                            });
                                                        });
                                            }

                                            public void close() {}
                                        };
                                var options =
                                        GenerateOptions.builder()
                                                .maxTokens(ModelCallLedger.MAX_OUTPUT_TOKENS)
                                                .executionConfig(EXECUTION)
                                                .build();
                                var upstream =
                                        OpenAIChatModel.builder()
                                                .baseUrl(call.baseUrl())
                                                .modelName(call.modelName())
                                                .formatter(
                                                        deepSeek || mode.equals("CONTENT")
                                                                ? new DeepSeekFormatter()
                                                                : null)
                                                .apiKey(key)
                                                .stream(true)
                                                .httpTransport(observed)
                                                .generateOptions(options)
                                                .build();
                                return upstream.stream(messages, tools, options)
                                        .doOnNext(
                                                response -> {
                                                    if (response.getFinishReason() != null)
                                                        setFinishReason(response.getFinishReason());
                                                })
                                        .takeUntilOther(
                                                Mono.delay(REQUEST_TIMEOUT)
                                                        .flatMap(
                                                                value ->
                                                                        Mono.error(
                                                                                new ApiFailure(
                                                                                        504,
                                                                                        "model_timeout"))))
                                        .doOnError(
                                                failure ->
                                                        ledger.retain(
                                                                () ->
                                                                        ledger.failure(
                                                                                call.id(),
                                                                                failure)))
                                        .doFinally(
                                                signal ->
                                                        ledger.retain(
                                                                () -> {
                                                                    if (signal
                                                                            == reactor.core
                                                                                    .publisher
                                                                                    .SignalType
                                                                                    .CANCEL)
                                                                        ledger.cancelled(call.id());
                                                                    ledger.finish(call.id());
                                                                }));
                            } catch (RuntimeException failure) {
                                ledger.retain(
                                        () -> {
                                            ledger.failure(call.id(), failure);
                                            ledger.finish(call.id());
                                        });
                                return Flux.error(failure);
                            }
                        });
            }
        };
    }

    static final class ProviderContextOverflow extends ApiFailure {
        ProviderContextOverflow() {
            super(413, "model_context_limit");
        }
    }

    private Throwable classifyHttpFailure(URI endpoint, HttpTransportException failure) {
        String body = Objects.toString(failure.getResponseBody(), "");
        Integer status = failure.getStatusCode();
        if ("api.cerebras.ai".equalsIgnoreCase(endpoint.getHost())
                && Objects.equals(status, org.springframework.http.HttpStatus.BAD_REQUEST.value())
                && (body.isBlank()
                        || body.matches("(?i)(?:400\\s*(?:status code)?\\s*)?\\(no body\\)")))
            return new ProviderContextOverflow();
        String detail = body.isBlank() ? Objects.toString(failure.getMessage(), "") : body;
        if (body.stripLeading().startsWith("{")) {
            try {
                var parsed = json.readTree(body);
                detail =
                        providerErrorDetail(
                                parsed.hasNonNull("error") ? parsed.path("error") : parsed);
            } catch (tools.jackson.core.JacksonException ignored) {
                detail = body;
            }
        }
        var classified = ProviderFailure.classify(status, detail);
        if (status == null
                && body.isBlank()
                && failure.getCause() != null
                && !(classified instanceof ProviderFailure.Transient)) return failure;
        return classified;
    }

    private static String providerErrorDetail(JsonNode error) {
        return error.path("message").asString("") + "\n" + error;
    }

    private static boolean officialDeepSeek(URI base, String model) {
        return "https".equals(base.getScheme())
                && "api.deepseek.com".equalsIgnoreCase(base.getHost())
                && (base.getPort() == -1 || base.getPort() == 443)
                && Set.of("", "/", "/v1", "/v1/").contains(base.getRawPath())
                && Set.of("deepseek-flash", "deepseek-v4-pro").contains(model);
    }

    private boolean recordRequest(
            ModelCallLedger.Attempt call, String purpose, HttpRequest request, String mode) {
        if (!purpose.equals("MAIN")) {
            ledger.sent(call.id(), null);
            return false;
        }
        var body = json.readTree(request.getBody());
        ledger.sent(call.id(), ContextBreakdown.estimate(body, call.modelName()));
        return !mode.equals("NONE")
                && URI.create(request.getUrl()).getRawPath().endsWith("/chat/completions")
                && call.modelName().equals(body.path("model").asString(""))
                && (!body.has("thinking")
                        || "enabled".equals(body.path("thinking").path("type").asString("")));
    }

    private Long token(JsonNode usage, String field) {
        var value = usage.path(field);
        return value.isIntegralNumber() && value.canConvertToLong() ? value.longValue() : null;
    }

    private String observe(
            String id,
            String raw,
            java.util.concurrent.atomic.AtomicBoolean finished,
            java.util.concurrent.atomic.AtomicLong outputBytes,
            String mode) {
        if (raw.equals("[DONE]")) {
            ledger.retain(() -> ledger.complete(id));
            return raw;
        }
        if (raw.length() > MAX_STREAM_FRAME_CHARS) throw new ApiFailure(502, "model_output_limit");
        var chunk = json.readTree(raw);
        if (chunk.hasNonNull("error"))
            throw ProviderFailure.classify(null, providerErrorDetail(chunk.path("error")));
        long output = 0;
        boolean sanitized = false;
        for (var choice : chunk.path("choices")) {
            String reason = choice.path("finish_reason").asString("");
            if (Set.of(
                            "context_length_exceeded",
                            "model_context_window_exceeded",
                            "context_window_exceeded",
                            "prompt_too_long")
                    .contains(reason)) throw new ProviderContextOverflow();
            if ("error".equals(reason)) throw new ProviderFailure.Transient();
            if (choice.hasNonNull("finish_reason")) finished.set(true);
            var delta = choice.path("delta");
            output += delta.path("content").asString("").getBytes(StandardCharsets.UTF_8).length;
            output +=
                    delta.path("reasoning_content")
                            .asString("")
                            .getBytes(StandardCharsets.UTF_8)
                            .length;
            if (!mode.equals("NONE")
                    && delta instanceof tools.jackson.databind.node.ObjectNode fields) {
                StringBuilder summary = new StringBuilder();
                if (mode.equals("SUMMARY")) {
                    for (var detail : fields.path("reasoning_details")) {
                        if ("reasoning.summary".equals(detail.path("type").asString(""))
                                && detail.path("summary").isString()) {
                            summary.append(detail.path("summary").asString());
                        }
                    }
                }
                if (fields.has("reasoning")
                        || fields.has("reasoning_details")
                        || fields.has("reasoning_content")) {
                    fields.remove("reasoning");
                    fields.remove("reasoning_details");
                    if (!mode.equals("CONTENT") || !fields.path("reasoning_content").isString())
                        fields.remove("reasoning_content");
                    if (!summary.isEmpty()) {
                        fields.put("reasoning_content", summary.toString());
                        output += summary.toString().getBytes(StandardCharsets.UTF_8).length;
                    }
                    sanitized = true;
                }
            }
            if (delta.has("tool_calls"))
                output +=
                        delta.get("tool_calls").toString().getBytes(StandardCharsets.UTF_8).length;
        }
        var usage = chunk.path("usage");
        long observed = outputBytes.addAndGet(output);
        if (!ledger.retain(
                () ->
                        ledger.observe(
                                id,
                                observed,
                                token(usage, "prompt_tokens"),
                                token(usage, "completion_tokens"),
                                chunk.path("id").asString(null))))
            throw new ApiFailure(503, "service_unavailable");
        return sanitized ? json.writeValueAsString(chunk) : raw;
    }
}
