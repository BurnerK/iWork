package io.iwork.conversation;

import java.util.List;

public record ReplyParts(String taskId, long revision, List<Part> parts) {
    public record Part(String id, String kind, String status, String text, boolean truncated) {
        Part withStatus(String next) {
            return new Part(id, kind, next, text, truncated);
        }
    }
}
