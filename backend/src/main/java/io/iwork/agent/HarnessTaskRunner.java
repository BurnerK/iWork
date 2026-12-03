package io.iwork.agent;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ThinkingBlockDeltaEvent;
import io.agentscope.core.hook.*;
import io.agentscope.core.message.*;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.harness.agent.HarnessAgent;
import io.iwork.conversation.TaskRunner;
import io.iwork.model.*;
import io.iwork.prompts.IWorkPrompts;
import io.opentelemetry.api.trace.Tracer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@Service
public class HarnessTaskRunner implements TaskRunner {
    private final GovernedModel models;
    private final ModelCallLedger ledger;
    private final SearchSettingsService searchSettings;
    private final Path workspace;
    private final io.iwork.sandbox.MaterialParsing parsing;
    private final io.iwork.artifacts.DocumentService documents;
    private final ConversationContext conversations;
    private final ObjectProvider<Tracer> tracing;

    public HarnessTaskRunner(
            GovernedModel models,
            ModelCallLedger ledger,
            io.iwork.sandbox.MaterialParsing parsing,
            io.iwork.artifacts.DocumentService documents,
            SearchSettingsService searchSettings,
            ConversationContext conversations,
            @Qualifier("studioTracer") ObjectProvider<Tracer> tracing,
            @Value("${iwork.files-directory}") Path root) {
        this.conversations = conversations;
        this.searchSettings = searchSettings;
        this.documents = documents;
        this.parsing = parsing;
        this.models = models;
        this.ledger = ledger;
        this.tracing = tracing;
        this.workspace = root.resolve("harness").toAbsolutePath();
    }

    public String execute(Input input) {
        try {
            return run(input);
        } finally {
            ledger.retain(() -> ledger.finishTask(input.taskId()));
        }
    }

    private String run(Input input) {
        var attachments = parsing.attachments(input);
        var usedTools = java.util.concurrent.ConcurrentHashMap.<String>newKeySet();
        var toolkit =
                new TaskToolkit(
                        event -> {
                            usedTools.add("tool/" + event.name());
                            input.toolProgress().accept(event);
                        });
        if (!attachments.isEmpty()) toolkit.registerTool(parsing.new Tools(input, attachments));
        var documentTools = documents.new Tools(input);
        boolean preparedDocument =
                input.outputMode().equals("DOCUMENT") && documents.hasPreparedDraft(input);
        if (input.outputMode().equals("DOCUMENT") && !preparedDocument)
            toolkit.registerTool(documentTools);
        var base = documents.baseVersion(input);
        if (!preparedDocument && base != null)
            toolkit.registerTool(documentTools.new SourceTools());
        var webSearch = searchSettings.forTask();
        var searchTools = webSearch.new Tools();
        if (webSearch.enabled()) toolkit.registerTool(searchTools);
        var webFetch = searchSettings.fetchForTask();
        var fetchTools = webFetch.new Tools();
        if (webFetch.enabled()) toolkit.registerTool(fetchTools);
        var allowedTools = java.util.Set.copyOf(toolkit.getToolNames());
        var resources = new java.util.HashSet<String>();
        for (var material : attachments) resources.add("material/" + material.get("id"));
        if (base != null) resources.add("version/" + base);
        var grants = new java.util.HashSet<>(resources);
        for (var name : allowedTools) grants.add("tool/" + name);
        var prepared = conversations.load(input, grants);
        var store = new InMemoryAgentStateStore();
        store.save(input.caller().id(), input.conversationId(), "agent_state", prepared.state());
        var mainModel = models.forTask(input, "MAIN");
        var builder =
                HarnessAgent.builder()
                        .name("iWork")
                        .agentId(input.taskId())
                        .workspace(workspace)
                        .sysPrompt(
                                IWorkPrompts.main(
                                        attachments,
                                        input.outputMode(),
                                        preparedDocument,
                                        input.instructions()))
                        .model(mainModel)
                        .middleware(
                                new MiddlewareBase() {
                                    @Override
                                    public Flux<AgentEvent> onReasoning(
                                            Agent agent,
                                            RuntimeContext context,
                                            ReasoningInput request,
                                            Function<ReasoningInput, Flux<AgentEvent>> next) {
                                        if (request.messages()
                                                .getLast()
                                                .getContentBlocks(ToolResultBlock.class)
                                                .isEmpty()) return next.apply(request);
                                        String text = input.pending().next(true);
                                        if (text == null) return next.apply(request);
                                        var steering = userMessage(text);
                                        context.getAgentState().contextMutable().add(steering);
                                        var messages = new ArrayList<>(request.messages());
                                        messages.add(steering);
                                        return next.apply(
                                                new ReasoningInput(
                                                        messages,
                                                        request.tools(),
                                                        request.options()));
                                    }
                                })
                        .middleware(new TurnCompaction(conversations, input, mainModel))
                        .middleware(new TruncatedToolBatch(mainModel))
                        .toolkit(toolkit)
                        .hook(
                                new Hook() {
                                    @Override
                                    public <T extends HookEvent> Mono<T> onEvent(T event) {
                                        if (event instanceof PostReasoningEvent reasoning
                                                && !reasoning
                                                        .getReasoningMessage()
                                                        .getContentBlocks(ToolUseBlock.class)
                                                        .isEmpty()) reasoning.stopAgent();
                                        return Mono.just(event);
                                    }
                                })
                        .maxRetries(1)
                        .modelExecutionConfig(GovernedModel.EXECUTION)
                        .stateStore(store)
                        .disableFilesystemTools()
                        .disableShellTool()
                        .disableWebTools()
                        .disableToolsConfig()
                        .disableDynamicSkills()
                        .disableDefaultWorkspaceSkills()
                        .skillsEnabled(false)
                        .disableSubagents()
                        .disableDynamicSubagents()
                        .enablePlanMode(false)
                        .enableMetaTool(false)
                        .enableTaskList(false)
                        .disableMemoryTools()
                        .disableMemoryHooks()
                        .disableTranscript()
                        .disableSessionPersistence()
                        .disableWorkspaceContext()
                        .disableAtPathExpansion()
                        .enableAgentTracingLog(false)
                        .disableCompaction()
                        .disableToolResultEviction()
                        .enablePendingToolRecovery(false);
        tracing.ifAvailable(
                tracer -> builder.middleware(new StudioTracing.Middleware(tracer, input.taskId())));
        try (var agent = builder.build()) {
            // Harness 2.0.4 registers this bus tool even when subagents are disabled.
            agent.getToolkit().removeTool("wait_async_results");
            if (!agent.getSkillRepositories().isEmpty())
                throw new IllegalStateException("Unexpected Harness skills");
            if (!new java.util.HashSet<>(agent.getToolkit().getToolNames()).equals(allowedTools))
                throw new IllegalStateException("Unexpected Harness tool");
            var context =
                    RuntimeContext.builder()
                            .userId(input.caller().id())
                            .sessionId(input.conversationId())
                            .put(TurnCompaction.USAGE_START, new AtomicInteger(-1))
                            .build();
            var message = userMessage(input.prompt());
            // Harness 的文本增量也包含带生成原因的中间输出，回复流只接收未带该标记的正文。
            Msg reply;
            String initialSteering = input.pending().next(true);
            List<Msg> messages =
                    initialSteering == null
                            ? List.of(message)
                            : List.of(message, userMessage(initialSteering));
            boolean toolRound;
            do {
                reply =
                        agent.streamEvents(messages, context)
                                .doOnNext(
                                        event -> {
                                            if (event.getSource() != null
                                                    || event.getMetadata() != null
                                                            && event.getMetadata()
                                                                    .containsKey(
                                                                            AgentEvent
                                                                                    .METADATA_GENERATE_REASON))
                                                return;
                                            if (event instanceof TextBlockDeltaEvent text)
                                                input.replyDelta()
                                                        .accept(
                                                                text.getReplyId(),
                                                                text.getBlockId(),
                                                                "text",
                                                                text.getDelta());
                                            else if (event
                                                            instanceof
                                                            ThinkingBlockDeltaEvent thought
                                                    && mainModel.displaysReasoning())
                                                input.replyDelta()
                                                        .accept(
                                                                thought.getReplyId(),
                                                                thought.getBlockId(),
                                                                "reasoning",
                                                                thought.getDelta());
                                        })
                                .ofType(AgentResultEvent.class)
                                .map(AgentResultEvent::getResult)
                                .singleOrEmpty()
                                .block();
                if (reply == null) throw new IllegalStateException("Missing model result");
                toolRound = reply.getGenerateReason() == GenerateReason.REASONING_STOP_REQUESTED;
                String next = toolRound ? null : input.pending().next(false);
                messages = next == null ? List.of() : List.of(userMessage(next));
            } while (toolRound || !messages.isEmpty());
            // The task completion transaction controls when this snapshot becomes usable.
            var finalState =
                    agent.getDelegate().getAgentState(input.caller().id(), input.conversationId());
            var required = new java.util.HashSet<>(prepared.grants());
            required.addAll(resources);
            required.addAll(usedTools);
            input.saveContext().set(() -> conversations.save(input, finalState, required));
            String note = fetchTools.readPage ? "" : searchTools.sourceNote();
            if (!note.isEmpty())
                input.replyDelta().accept(reply.getId(), "search-sources", "text", note);
            return reply.getTextContent() + note;
        }
    }

    private static Msg userMessage(String text) {
        return Msg.builder().name("user").role(MsgRole.USER).textContent(text).build();
    }
}
