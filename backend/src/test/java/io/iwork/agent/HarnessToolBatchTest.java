package io.iwork.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.Mockito.*;

import io.agentscope.core.message.*;
import io.agentscope.core.model.*;
import io.agentscope.core.state.AgentState;
import io.iwork.artifacts.DocumentService;
import io.iwork.conversation.TaskRunner;
import io.iwork.identity.Caller;
import io.iwork.model.*;
import io.iwork.sandbox.MaterialParsing;
import java.nio.file.Path;
import java.util.*;
import java.util.function.BiFunction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import reactor.core.publisher.Flux;

class HarnessToolBatchTest {
    @TempDir Path root;
    final MaterialParsing parsing = mock();
    final List<TaskRunner.ToolProgress> progress = new ArrayList<>();
    final TaskRunner.Input input =
            new TaskRunner.Input(
                    "task",
                    "session",
                    new Caller("owner", "user", "User", "USER", false, 0),
                    "model",
                    "用户提问",
                    "REPLY",
                    "当前指令",
                    "",
                    (r, b, k, d) -> {},
                    progress::add);

    final Deque<ChatUsage> reportedUsage = new ArrayDeque<>();
    final GovernedModel.TaskModel summary = mock();

    boolean summaryFails;
    int keepRecent = 20000;
    int window = 32000;
    Map<String, CompactionSettings.Tokens> overrides = Map.of();
    List<Msg> initialHistory = List.of();

    String run(BiFunction<List<Msg>, List<ToolSchema>, List<ContentBlock>> script) {
        GovernedModel models = mock();
        when(models.forTask(input, "MAIN"))
                .thenReturn(
                        new GovernedModel.TaskModel() {
                            public String getModelName() {
                                return "fixture";
                            }

                            public Flux<ChatResponse> stream(
                                    List<Msg> messages,
                                    List<ToolSchema> schemas,
                                    GenerateOptions options) {
                                var blocks = script.apply(messages, schemas);
                                return Flux.just(
                                        ChatResponse.builder()
                                                .id(UUID.randomUUID().toString())
                                                .content(blocks)
                                                .usage(reportedUsage.poll())
                                                .finishReason(
                                                        blocks.getFirst() instanceof ToolUseBlock
                                                                ? "tool_calls"
                                                                : "stop")
                                                .build());
                            }
                        });
        SearchSettingsService search = mock();
        when(search.forTask()).thenReturn(new WebSearch(null, "", "", ""));
        when(search.fetchForTask()).thenReturn(new WebFetch(null, "", ""));
        var db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        when(db.queryForObject(startsWith("SELECT context_window"), eq(Integer.class), eq("model")))
                .thenReturn(window);
        when(models.forTask(input, "SUMMARY")).thenReturn(summary);
        when(summary.stream(anyList(), isNull(), isNull()))
                .thenReturn(
                        summaryFails
                                ? Flux.error(
                                        new IllegalArgumentException("summary fixture unavailable"))
                                : Flux.just(
                                        ChatResponse.builder()
                                                .content(
                                                        List.of(
                                                                TextBlock.builder()
                                                                        .text("已读文件摘要")
                                                                        .build()))
                                                .build()));
        ConversationContext context =
                spy(
                        new ConversationContext(
                                db,
                                mock(),
                                models,
                                new CompactionSettings(16384, keepRecent, overrides)));
        doReturn(
                        new ConversationContext.Prepared(
                                AgentState.builder()
                                        .userId("owner")
                                        .sessionId("session")
                                        .context(initialHistory)
                                        .build(),
                                Set.of()))
                .when(context)
                .load(eq(input), anySet());
        doNothing().when(context).save(any(), any(), anySet());
        when(parsing.attachments(input)).thenReturn(List.of(Map.of("id", "file", "name", "已授权文件")));
        return new HarnessTaskRunner(
                        models,
                        mock(),
                        parsing,
                        mock(DocumentService.class),
                        search,
                        context,
                        new StaticListableBeanFactory()
                                .getBeanProvider(io.opentelemetry.api.trace.Tracer.class),
                        root)
                .execute(input);
    }

    @Test
    void plainReplySeesCurrentInstructionsAndAuthorizedMaterialWithoutExecutingTools() {
        var reply =
                run(
                        (messages, tools) -> {
                            assertThat(messages)
                                    .extracting(Msg::getRole)
                                    .containsExactly(MsgRole.SYSTEM, MsgRole.USER);
                            assertThat(messages.getFirst().getTextContent())
                                    .contains("当前指令", "已授权文件")
                                    .doesNotContain("prepare_document", "read_document_version");
                            assertThat(messages.getLast().getTextContent()).isEqualTo("用户提问");
                            assertThat(tools)
                                    .extracting(ToolSchema::getName)
                                    .containsExactly("read_task_material");
                            return List.of(TextBlock.builder().text("完成").build());
                        });
        assertThat(reply).isEqualTo("完成");
        assertThat(progress).isEmpty();
        verify(parsing, never()).read(any(), any(), anyInt());
        verifyNoInteractions(summary);
    }

    @Test
    void smallModelProviderSeesOriginalAtThresholdAndSummaryOneTokenOver() {
        window = 8192;
        initialHistory = List.of(Msg.builder().role(MsgRole.USER).textContent("旧消息").build());
        overrides = Map.of("model", new CompactionSettings.Tokens(0, 1));
        var observed = new java.util.concurrent.atomic.AtomicInteger();
        run(
                (messages, tools) -> {
                    observed.set(
                            Math.toIntExact(
                                    TurnCompaction.estimate(
                                            new io.agentscope.core.middleware.ReasoningInput(
                                                    messages, tools, null),
                                            -1)));
                    return List.of(TextBlock.builder().text("完成").build());
                });
        for (int extra = 0; extra <= 1; extra++) {
            boolean compact = extra == 1;
            overrides =
                    Map.of(
                            "model",
                            new CompactionSettings.Tokens(window - observed.get() + extra, 1));
            run(
                    (messages, tools) -> {
                        assertThat(messages.get(1).getTextContent())
                                .contains(compact ? "已读文件摘要" : "旧消息");
                        assertThat(messages.getLast().getTextContent()).isEqualTo("用户提问");
                        return List.of(TextBlock.builder().text("完成").build());
                    });
        }
        verify(summary).stream(anyList(), isNull(), isNull());
    }

    @Test
    void byteFitAloneDoesNotPreemptTheTokenTrigger() {
        window = 8192;
        overrides = Map.of("model", new CompactionSettings.Tokens(512, 1));
        String nearLimit = "中".repeat(1000);
        initialHistory = List.of(Msg.builder().role(MsgRole.USER).textContent(nearLimit).build());
        run(
                (messages, tools) -> {
                    int limit = ModelCallLedger.inputByteLimit(window);
                    int formerEarlyCompactionThreshold = limit - limit / 4;
                    assertThat(GovernedModel.inputBytes(messages, tools))
                            .isBetween(formerEarlyCompactionThreshold, limit);
                    assertThat(messages.get(1).getTextContent()).isEqualTo(nearLimit);
                    return List.of(TextBlock.builder().text("完成").build());
                });
        verifyNoInteractions(summary);
    }

    @Test
    void largeToolResultIsSummarizedBeforeNextReasoningWithoutRepeatingTheRead() {
        when(parsing.read(input, "file", 0)).thenReturn(Map.of("text", "material".repeat(5500)));
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        run(
                (messages, tools) -> {
                    if (calls.incrementAndGet() == 1) return List.of(read("large", "0"));
                    assertThat(messages)
                            .extracting(Msg::getTextContent)
                            .anySatisfy(text -> assertThat(text).contains("已读文件摘要"));
                    assertThat(GovernedModel.inputBytes(messages, tools)).isLessThan(32000);
                    return List.of(TextBlock.builder().text("完成").build());
                });
        verify(parsing).read(input, "file", 0);
    }

    @Test
    void sdkKeepsTheSelectedAssistantAndNewUserVerbatimAfterSummarizingAnEarlierToolPair() {
        overrides = Map.of("model", new CompactionSettings.Tokens(window, 3));
        initialHistory =
                List.of(
                        Msg.builder().role(MsgRole.USER).textContent("早先的问题").build(),
                        Msg.builder()
                                .role(MsgRole.ASSISTANT)
                                .content(List.of(read("old", "0")))
                                .build(),
                        Msg.builder()
                                .role(MsgRole.TOOL)
                                .content(
                                        List.of(
                                                new ToolResultBlock(
                                                        "old",
                                                        "read_task_material",
                                                        TextBlock.builder()
                                                                .text("早先的回执".repeat(200))
                                                                .build())))
                                .build(),
                        Msg.builder().role(MsgRole.ASSISTANT).textContent("结论").build());
        run(
                (messages, tools) -> {
                    assertThat(messages).hasSize(4);
                    assertThat(messages.get(1).getTextContent()).contains("已读文件摘要");
                    assertThat(messages.get(2).getRole()).isEqualTo(MsgRole.ASSISTANT);
                    assertThat(messages.get(2).getTextContent()).isEqualTo("结论");
                    assertThat(messages.get(3).getTextContent()).isEqualTo("用户提问");
                    return List.of(TextBlock.builder().text("完成").build());
                });
        verify(summary).stream(
                argThat(messages -> messages.getLast().getTextContent().contains("早先的回执")),
                isNull(),
                isNull());
    }

    @Test
    void usagePlusNewReceiptsTriggersOnceAndKeepsTheRecentCallTogether() {
        keepRecent = 1;
        reportedUsage.add(ChatUsage.builder().inputTokens(27800).outputTokens(10).build());
        when(parsing.read(input, "file", 0)).thenReturn(Map.of("text", "page ".repeat(300)));
        when(parsing.read(input, "file", 1)).thenReturn(Map.of("text", "第二页"));
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        run(
                (messages, tools) -> {
                    int round = calls.incrementAndGet();
                    if (round == 1) return List.of(read("first", "0"));
                    if (round == 2) {
                        assertThat(messages.get(1).getTextContent()).contains("已读文件摘要");
                        assertThat(
                                        messages.get(2)
                                                .getContentBlocks(ToolUseBlock.class)
                                                .getFirst()
                                                .getId())
                                .isEqualTo("first");
                        assertThat(
                                        messages.get(3)
                                                .getContentBlocks(ToolResultBlock.class)
                                                .getFirst()
                                                .getId())
                                .isEqualTo("first");
                        return List.of(read("second", "1"));
                    }
                    return List.of(TextBlock.builder().text("完成").build());
                });
        verify(summary).stream(anyList(), isNull(), isNull());
        assertThat(calls).hasValue(3);
    }

    @Test
    void bothRecentBatchesSurviveWhenTheyFitInTheRetentionBudget() {
        keepRecent = 22;
        reportedUsage.add(ChatUsage.builder().inputTokens(100).outputTokens(5).build());
        reportedUsage.add(ChatUsage.builder().inputTokens(29000).outputTokens(5).build());
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        when(parsing.read(eq(input), eq("file"), anyInt())).thenReturn(Map.of("text", "页"));
        run(
                (messages, tools) -> {
                    int round = calls.incrementAndGet();
                    if (round <= 2) return List.of(read("read-" + round, Integer.toString(round)));
                    assertThat(messages.get(1).getTextContent()).contains("已读文件摘要");
                    assertThat(
                                    messages.stream()
                                            .flatMap(
                                                    m ->
                                                            m
                                                                    .getContentBlocks(
                                                                            ToolResultBlock.class)
                                                                    .stream())
                                            .map(ToolResultBlock::getId))
                            .containsExactly("read-1", "read-2");
                    return List.of(TextBlock.builder().text("完成").build());
                });
    }

    @Test
    void failedSummaryOfAnOversizedResultStopsBeforeAnotherMainCall() {
        summaryFails = true;
        when(parsing.read(input, "file", 0)).thenReturn(Map.of("text", "material".repeat(5500)));
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () ->
                                run(
                                        (messages, tools) -> {
                                            calls.incrementAndGet();
                                            return List.of(read("large", "0"));
                                        }))
                .hasMessageContaining("context_compaction_failed");
        assertThat(calls).hasValue(1);
        verify(parsing).read(input, "file", 0);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {5, 12})
    void completesAfterEveryRequestedToolRound(int toolRounds) {
        var rounds = new java.util.concurrent.atomic.AtomicInteger();
        var reply =
                run(
                        (messages, schemas) -> {
                            if (toolRounds == 12)
                                java.util.concurrent.locks.LockSupport.parkNanos(
                                        java.time.Duration.ofMillis(
                                                        Long.getLong(
                                                                "iwork.test.round-delay-ms", 0L))
                                                .toNanos());
                            int round = rounds.incrementAndGet();
                            if (round > toolRounds)
                                return List.of(TextBlock.builder().text("完成").build());
                            assertThat(schemas)
                                    .extracting(ToolSchema::getName)
                                    .contains("read_task_material");
                            return List.of(read("round-" + round, Integer.toString(round)));
                        });
        assertThat(reply).isEqualTo("完成");
        verify(parsing, times(toolRounds)).read(eq(input), eq("file"), anyInt());
        assertThat(rounds.get()).isEqualTo(toolRounds + 1);
    }

    @Test
    void steeringAfterToolBatchAndFollowUpsAtEndAreConsumedOnceInOrder() {
        when(parsing.read(input, "file", 0))
                .thenAnswer(
                        call -> {
                            assertThat(
                                            input.pending()
                                                    .offer(
                                                            TaskRunner.InputKind.FOLLOW_UP,
                                                            "follow-1"))
                                    .isTrue();
                            assertThat(
                                            input.pending()
                                                    .offer(
                                                            TaskRunner.InputKind.STEERING,
                                                            "steer-1"))
                                    .isTrue();
                            assertThat(
                                            input.pending()
                                                    .offer(
                                                            TaskRunner.InputKind.FOLLOW_UP,
                                                            "follow-2"))
                                    .isTrue();
                            assertThat(
                                            input.pending()
                                                    .offer(
                                                            TaskRunner.InputKind.STEERING,
                                                            "steer-2"))
                                    .isTrue();
                            return Map.of("text", "第一页");
                        });
        when(parsing.read(input, "file", 1)).thenReturn(Map.of("text", "第二页"));
        var rounds = new ArrayList<String>();
        run(
                (messages, tools) -> {
                    rounds.add(messages.getLast().getTextContent());
                    assertThat(
                                    messages.stream()
                                            .filter(
                                                    m ->
                                                            m.getRole() == MsgRole.USER
                                                                    && !m.getTextContent()
                                                                            .isEmpty())
                                            .map(Msg::getTextContent))
                            .containsExactlyElementsOf(rounds);
                    if (rounds.size() == 1) return List.of(read("a", "0"), read("b", "1"));
                    assertThat(
                                    messages.stream()
                                            .flatMap(
                                                    m ->
                                                            m
                                                                    .getContentBlocks(
                                                                            ToolResultBlock.class)
                                                                    .stream())
                                            .map(ToolResultBlock::getId))
                            .containsExactly("a", "b");
                    return List.of(TextBlock.builder().text("回复").build());
                });
        assertThat(rounds).containsExactly("用户提问", "steer-1", "steer-2", "follow-1", "follow-2");
        verify(parsing, times(2)).read(eq(input), eq("file"), anyInt());
        assertThat(input.pending().offer(TaskRunner.InputKind.STEERING, "late")).isFalse();
    }

    @Test
    void steeringAlreadyWaitingAtStartJoinsTheInitialPrompt() {
        input.pending().offer(TaskRunner.InputKind.STEERING, "提前补充");
        var requests = new ArrayList<List<String>>();
        run(
                (messages, tools) -> {
                    requests.add(
                            messages.stream()
                                    .filter(m -> m.getRole() == MsgRole.USER)
                                    .map(Msg::getTextContent)
                                    .toList());
                    return List.of(TextBlock.builder().text("完成").build());
                });
        assertThat(requests).containsExactly(List.of("用户提问", "提前补充"));
    }

    @Test
    void racingTheFinalBoundaryEitherContinuesOrRejectsTheInput() throws Exception {
        try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            for (int attempt = 0; attempt < 100; attempt++) {
                var pending = new TaskRunner.PendingInputs();
                var gate = new java.util.concurrent.CyclicBarrier(2);
                var accepted =
                        executor.submit(
                                () -> {
                                    gate.await();
                                    return pending.offer(TaskRunner.InputKind.FOLLOW_UP, "last");
                                });
                gate.await();
                String consumed = pending.next(false);
                assertThat(consumed).isEqualTo(accepted.get() ? "last" : null);
                assertThat(pending.next(false)).isNull();
                assertThat(pending.offer(TaskRunner.InputKind.STEERING, "late")).isFalse();
            }
        }
    }

    ToolUseBlock read(String id, String offset) {
        String arguments = "{\"materialId\":\"file\",\"offset\":" + offset + "}";
        return new ToolUseBlock(id, "read_task_material", Map.of(), arguments, Map.of());
    }

    List<ToolResultBlock> runBatch(List<ContentBlock> batch) {
        var captured = new ArrayList<ToolResultBlock>();
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var reply =
                run(
                        (messages, schemas) -> {
                            if (calls.incrementAndGet() == 1) return batch;
                            messages.forEach(
                                    m ->
                                            captured.addAll(
                                                    m.getContentBlocks(ToolResultBlock.class)));
                            return List.of(TextBlock.builder().text("完成").build());
                        });
        assertThat(reply).isEqualTo("完成");
        assertThat(calls.get()).isEqualTo(2);
        return captured;
    }

    @Test
    void nextRequestContainsBothCompletedReadsInRequestOrder() {
        when(parsing.read(input, "file", 10)).thenReturn(Map.of("text", "第十页"));
        when(parsing.read(input, "file", 0)).thenReturn(Map.of("text", "首页"));
        var receipts = runBatch(List.of(read("later-page", "10"), read("first-page", "0")));
        assertThat(receipts)
                .extracting(ToolResultBlock::getId)
                .containsExactly("later-page", "first-page");
        assertThat(receipts).allMatch(r -> r.getState() == ToolResultState.SUCCESS);
        assertThat(receipts)
                .extracting(
                        r ->
                                new tools.jackson.databind.ObjectMapper()
                                        .readTree(((TextBlock) r.getOutput().getFirst()).getText())
                                        .path("text")
                                        .asString())
                .containsExactly("第十页", "首页");
    }

    @Test
    void unknownToolInvalidArgumentsAndToolExceptionLeaveOtherReceiptsIntact() {
        when(parsing.read(input, "file", 5)).thenThrow(new IllegalStateException("读取失败"));
        when(parsing.read(input, "file", 1)).thenReturn(Map.of("text", "可用结果"));
        var receipts =
                runBatch(
                        List.of(
                                new ToolUseBlock(
                                        "unknown", "missing_tool", Map.of(), "{}", Map.of()),
                                read("invalid", "\"invalid offset\""),
                                read("failed", "5"),
                                read("ok", "1")));
        assertThat(receipts)
                .extracting(ToolResultBlock::getId)
                .containsExactly("unknown", "invalid", "failed", "ok");
        assertThat(receipts)
                .extracting(ToolResultBlock::getState)
                .containsExactly(
                        ToolResultState.ERROR,
                        ToolResultState.ERROR,
                        ToolResultState.ERROR,
                        ToolResultState.SUCCESS);
        assertThat(receipts)
                .allSatisfy(
                        r ->
                                assertThat(((TextBlock) r.getOutput().getFirst()).getText())
                                        .isNotBlank());
        assertThat(((TextBlock) receipts.getLast().getOutput().getFirst()).getText())
                .contains("可用结果");
        assertThat(progress)
                .extracting(TaskRunner.ToolProgress::callId, TaskRunner.ToolProgress::status)
                .containsExactly(
                        tuple("invalid", "FAILED"),
                        tuple("failed", "RUNNING"),
                        tuple("failed", "FAILED"),
                        tuple("ok", "RUNNING"),
                        tuple("ok", "COMPLETED"));
        verify(parsing, times(2)).read(eq(input), any(), anyInt());
    }
}
