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
            String id, String name, String materialLabel, String status, String summary) {}

    class ToolFailure extends IllegalStateException {
        public ToolFailure(String safeMessage) {
            super(safeMessage);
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
            Consumer<ToolProgress> toolProgress) {
        public <T> T observeTool(String name, String materialLabel, Supplier<T> execute) {
            String id = UUID.randomUUID().toString();
            toolProgress.accept(new ToolProgress(id, name, materialLabel, "RUNNING", null));
            T result;
            try {
                result = execute.get();
            } catch (RuntimeException failure) {
                toolProgress.accept(
                        new ToolProgress(
                                id,
                                name,
                                materialLabel,
                                "FAILED",
                                failure instanceof ToolFailure ? failure.getMessage() : null));
                throw failure;
            }
            String summary = null;
            if (name.equals("prepare_document")) summary = "等待任务保存";
            else if (result instanceof Map<?, ?> page) {
                if (page.get("hasMore") instanceof Boolean more)
                    summary = more ? "还有后续内容" : "已读至末尾";
                if (name.equals("read_document_version")
                        && page.get("title") instanceof String title
                        && page.get("versionNumber") instanceof Number version)
                    materialLabel = title + " · 版本 " + version;
            }
            toolProgress.accept(new ToolProgress(id, name, materialLabel, "COMPLETED", summary));
            return result;
        }

        public String prompt() {
            return IWorkPrompts.userMessage(message, partialReply);
        }
    }

    String execute(Input input) throws Exception;
}
