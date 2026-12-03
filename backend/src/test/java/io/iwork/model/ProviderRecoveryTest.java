package io.iwork.model;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.agentscope.core.message.*;
import io.agentscope.core.model.transport.*;
import io.iwork.conversation.TaskRunner;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import tools.jackson.databind.ObjectMapper;

class ProviderRecoveryTest {
    final HttpTransport transport = mock();
    final ModelCallLedger ledger = mock();
    final AtomicInteger compacted = new AtomicInteger();
    final List<Msg> prompt = List.of(Msg.builder().role(MsgRole.USER).textContent("hello").build());
    final String stop =
            "{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}";

    GovernedModel.TaskModel model(Flux<String> first, Flux<String> next) {
        ModelCredentials credentials = mock();
        when(credentials.decrypt(any(), any(), any())).thenReturn("fixture");
        var model =
                new GovernedModel(ledger, transport, credentials, new ObjectMapper())
                        .forTask(mock(TaskRunner.Input.class), "MAIN");
        when(ledger.begin(any(), anyString(), anyInt()))
                .thenReturn(
                        new ModelCallLedger.Attempt(
                                "call",
                                "m",
                                "https://example.net/v1",
                                "fixture",
                                "cipher",
                                "NONE"));
        when(ledger.retain(any())).thenReturn(true);
        when(transport.stream(any())).thenReturn(first, next);
        model.recoverOverflowWith(
                () -> {
                    compacted.incrementAndGet();
                    return prompt;
                });
        return model;
    }

    @Test
    void exhaustedQuotaTakesPrecedenceOver429() {
        var first =
                Flux.<String>error(
                        new HttpTransportException(
                                "rate limited",
                                429,
                                "{\"error\":{\"code\":\"insufficient_quota\"}}"));
        var model = model(first, Flux.just(stop, "[DONE]"));
        assertThatThrownBy(() -> model.stream(prompt, List.of(), null).blockLast())
                .isInstanceOf(RuntimeException.class);
        verify(transport).stream(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"overloaded_error", "upstream_stream_read_error"})
    void retriesProviderErrorInsideStream(String error) {
        var model =
                model(
                        Flux.just("{\"error\":{\"type\":\"" + error + "\"}}"),
                        Flux.just(stop, "[DONE]"));
        assertThat(model.stream(prompt, List.of(), null).collectList().block()).isNotEmpty();
        verify(transport, times(2)).stream(any());
        assertThat(compacted).hasValue(0);
    }

    @Test
    void hiddenThoughtIsDiscardedOnRetryAndPublicTextAppearsOnce() {
        String thought =
                stop.replace("\"content\":\"ok\"", "\"reasoning_content\":\"discarded thought\"")
                        .replace("\"stop\"", "null");
        var first = stop.replace("\"ok\"", "\"o\"").replace("\"stop\"", "null");
        var model =
                model(
                        Flux.just(thought, first, "{\"error\":{\"message\":\"network error\"}}"),
                        Flux.just(stop, "[DONE]"));
        var replies = model.stream(prompt, List.of(), null).collectList().block();
        var blocks = replies.stream().flatMap(r -> r.getContent().stream()).toList();
        assertThat(blocks).noneMatch(ThinkingBlock.class::isInstance);
        assertThat(
                        blocks.stream()
                                .filter(TextBlock.class::isInstance)
                                .map(b -> ((TextBlock) b).getText())
                                .toList())
                .containsExactly("o", "k");
    }

    @Test
    void recoveryRejectsDivergentPublishedText() {
        var first = stop.replace("\"ok\"", "\"already shown\"").replace("\"stop\"", "null");
        var model =
                model(
                        Flux.just(first, "{\"error\":{\"message\":\"Prompt too long\"}}"),
                        Flux.just(stop, "[DONE]"));
        var shown = new ArrayList<String>();
        assertThatThrownBy(
                        () ->
                                model.stream(prompt, List.of(), null)
                                        .doOnNext(
                                                r ->
                                                        r.getContent()
                                                                .forEach(
                                                                        b -> {
                                                                            if (b
                                                                                    instanceof
                                                                                    TextBlock text)
                                                                                shown.add(
                                                                                        text
                                                                                                .getText());
                                                                        }))
                                        .blockLast())
                .hasMessageContaining("model_retry_diverged");
        assertThat(shown).containsExactly("already shown");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "the request exceeds the available context size",
                "Prompt exceeds max length",
                "Prompt too long"
            })
    void recoversOverflowAfterUnexecutedToolGeneration(String overflow) {
        String tool =
                "{\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"discarded\",\"type\":\"function\",\"function\":{\"name\":\"read_task_material\",\"arguments\":\"{\"}}]}}]}";
        var model =
                model(
                        Flux.just(tool, "{\"error\":{\"message\":\"" + overflow + "\"}}"),
                        Flux.just(stop, "[DONE]"));
        var replies = model.stream(prompt, List.of(), null).collectList().block();
        assertThat(replies)
                .flatExtracting(r -> r.getContent())
                .noneMatch(ToolUseBlock.class::isInstance);
        assertThat(compacted).hasValue(1);
    }
}
