package io.iwork.conversation;

import java.util.List;

public record ReplyParts(String taskId, long revision, List<Part> parts) {
    public record Part(
            String id,
            String kind,
            String status,
            String text,
            boolean truncated,
            TaskRunner.ToolProgress tool) {
        Part(String id, String kind, String status, String text, boolean truncated) {
            this(id, kind, status, text, truncated, null);
        }

        Part withTruncation() {
            return new Part(id, kind, status, text, true, tool);
        }

        Part withStatus(String next) {
            return new Part(id, kind, next, text, truncated, tool);
        }
    }
}
