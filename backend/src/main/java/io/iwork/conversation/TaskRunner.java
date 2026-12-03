package io.iwork.conversation;

import io.iwork.identity.Caller;
import io.iwork.prompts.IWorkPrompts;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Runs outside database transactions; only TaskService may publish business results. */
public interface TaskRunner {
    record ToolProgress(
            String id,
            String callId,
            String name,
            String materialLabel,
            String status,
            String summary) {}

    class ToolFailure extends IllegalStateException {
        public ToolFailure(String safeMessage) {
            super(safeMessage);
        }
    }

    final class ToolCall {
        private final String id = UUID.randomUUID().toString();
        private final String callId;
        private final String name;
        private final Consumer<ToolProgress> events;
        private volatile String materialLabel;
        private volatile String summary;
        private volatile String failureSummary;
        private boolean finished;

        public ToolCall(String callId, String name, Consumer<ToolProgress> events) {
            this.callId = callId;
            this.name = name;
            this.events = events;
        }

        public <T> T observe(String label, Supplier<T> execute) {
            synchronized (this) {
                if (finished) throw new IllegalStateException("Tool call already finished");
                materialLabel = label;
                emit("RUNNING", null);
            }
            T result;
            try {
                result = execute.get();
            } catch (ToolFailure failure) {
                failureSummary = failure.getMessage();
                throw failure;
            }
            if (name.equals("prepare_document")) summary = "等待任务保存";
            else if (result instanceof Map<?, ?> page) {
                if (page.get("hasMore") instanceof Boolean more)
                    summary = more ? "还有后续内容" : "已读至末尾";
                if (name.equals("read_document_version")
                        && page.get("title") instanceof String title
                        && page.get("versionNumber") instanceof Number version)
                    materialLabel = title + " · 版本 " + version;
            }
            return result;
        }

        public synchronized void finish(boolean success) {
            if (finished) return;
            finished = true;
            emit(success ? "COMPLETED" : "FAILED", success ? summary : failureSummary);
        }

        private void emit(String status, String info) {
            events.accept(new ToolProgress(id, callId, name, materialLabel, status, info));
        }
    }

    interface ReplyDelta {
        void accept(String replyId, String blockId, String kind, String delta);
    }

    record Input(
            String taskId,
            String conversationId,
            Caller caller,
            String modelId,
            String message,
            String outputMode,
            String instructions,
            String partialReply,
            ReplyDelta replyDelta,
            Consumer<ToolProgress> toolProgress,
            java.util.concurrent.atomic.AtomicReference<Runnable> saveContext) {
        public Input(
                String taskId,
                String conversationId,
                Caller caller,
                String modelId,
                String message,
                String outputMode,
                String instructions,
                String partialReply,
                ReplyDelta replyDelta,
                Consumer<ToolProgress> toolProgress) {
            this(
                    taskId,
                    conversationId,
                    caller,
                    modelId,
                    message,
                    outputMode,
                    instructions,
                    partialReply,
                    replyDelta,
                    toolProgress,
                    new java.util.concurrent.atomic.AtomicReference<>());
        }

        public String prompt() {
            return IWorkPrompts.userMessage(message, partialReply);
        }
    }

    String execute(Input input) throws Exception;
}
