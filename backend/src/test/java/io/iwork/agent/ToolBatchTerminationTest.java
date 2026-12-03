package io.iwork.agent;

import static org.assertj.core.api.Assertions.assertThat;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.message.*;
import io.agentscope.core.model.*;
import io.agentscope.core.tool.Tool;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import reactor.core.publisher.Flux;

class ToolBatchTerminationTest {
    public static class Tools {
        @Tool(name = "direct", description = "Finish", returnDirect = true)
        public String direct() {
            return "fixture answer";
        }

        @Tool(name = "continue_run", description = "Continue")
        public String continueRun() {
            return "more";
        }

        @Tool(name = "failed", description = "Failed finish", returnDirect = true)
        public String failed() {
            throw new IllegalStateException("fixture failure");
        }
    }

    @ParameterizedTest
    @CsvSource({"direct,1", "continue_run,2", "failed,2"})
    void onlyUnanimousSuccessfulResultsFinishTheRun(String second, int expectedTurns) {
        var turns = new AtomicInteger();
        var toolkit = new TaskToolkit(event -> {});
        toolkit.registerTool(new Tools());
        var model =
                new Model() {
                    public String getModelName() {
                        return "fixture";
                    }

                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> schemas, GenerateOptions options) {
                        int turn = turns.incrementAndGet();
                        if (turn == 2) {
                            var receipts =
                                    messages.stream()
                                            .flatMap(
                                                    message ->
                                                            message
                                                                    .getContentBlocks(
                                                                            ToolResultBlock.class)
                                                                    .stream())
                                            .toList();
                            assertThat(receipts)
                                    .extracting(ToolResultBlock::getId)
                                    .containsExactly("a", "b");
                            assertThat(receipts.get(1).getState().name())
                                    .isEqualTo(second.equals("failed") ? "ERROR" : "SUCCESS");
                        }
                        List<ContentBlock> blocks =
                                turn == 1
                                        ? List.of(
                                                new ToolUseBlock(
                                                        "a", "direct", Map.of(), "{}", Map.of()),
                                                new ToolUseBlock(
                                                        "b", second, Map.of(), "{}", Map.of()))
                                        : List.of(TextBlock.builder().text("continued").build());
                        return Flux.just(
                                ChatResponse.builder().id("turn-" + turn).content(blocks).build());
                    }
                };
        try (var agent =
                ReActAgent.builder().name("fixture").model(model).toolkit(toolkit).build()) {
            var reply =
                    agent.streamEvents("run")
                            .ofType(AgentResultEvent.class)
                            .single()
                            .block(Duration.ofSeconds(8));
            assertThat(turns.get()).isEqualTo(expectedTurns);
            assertThat(reply.getResult().getTextContent())
                    .contains(expectedTurns == 1 ? "fixture answer" : "continued");
        }
    }
}
