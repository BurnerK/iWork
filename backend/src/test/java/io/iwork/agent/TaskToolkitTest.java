package io.iwork.agent;

import static org.assertj.core.api.Assertions.assertThat;

import io.agentscope.core.message.*;
import io.agentscope.core.tool.*;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class TaskToolkitTest {
    public static class Reads {
        final List<String> completed = new CopyOnWriteArrayList<>();
        final CountDownLatch firstStarted = new CountDownLatch(1);
        final CountDownLatch second = new CountDownLatch(1);
        boolean requireOverlap;
        boolean mixed;

        @Tool(name = "read_document_version", description = "Read fixture")
        public String read(@ToolParam(name = "label", description = "label") String label)
                throws Exception {
            if (label.equals("a")) firstStarted.countDown();
            if (requireOverlap && label.equals("b") && !firstStarted.await(2, TimeUnit.SECONDS))
                throw new IllegalStateException("first read never started");
            if (requireOverlap && label.equals("a") && !second.await(2, TimeUnit.SECONDS))
                throw new IllegalStateException("second read never started");
            if (mixed && label.equals("a")) second.await(250, TimeUnit.MILLISECONDS);
            completed.add(label);
            if (label.equals("b")) second.countDown();
            return label;
        }

        @Tool(name = "read_task_material", description = "Parse fixture")
        public String parse() {
            completed.add("parse");
            return "ok";
        }
    }

    @Test
    void safeReadsOverlapAndReturnInRequestOrder() {
        var reads = new Reads();
        reads.requireOverlap = true;
        var results = run(reads, List.of(read("a"), read("b")));
        assertThat(reads.completed).containsExactly("b", "a");
        assertThat(results).extracting(ToolResultBlock::getId).containsExactly("a", "b");
    }

    @Test
    void attachmentInBatchSerializesEvenThePrecedingReads() {
        var reads = new Reads();
        reads.mixed = true;
        run(
                reads,
                List.of(
                        read("a"),
                        read("b"),
                        new ToolUseBlock("c", "read_task_material", Map.of(), "{}", Map.of())));
        assertThat(reads.completed).containsExactly("a", "b", "parse");
    }

    private List<ToolResultBlock> run(Reads reads, List<ToolUseBlock> calls) {
        var toolkit = new TaskToolkit(event -> {});
        toolkit.registerTool(reads);
        return toolkit.copy().callTools(calls, null, null, null).block();
    }

    private ToolUseBlock read(String label) {
        return new ToolUseBlock(
                label,
                "read_document_version",
                Map.of("label", label),
                "{\"label\":\"" + label + "\"}",
                Map.of());
    }
}
