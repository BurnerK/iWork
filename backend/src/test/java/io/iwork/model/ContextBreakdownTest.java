package io.iwork.model;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class ContextBreakdownTest {
    @Test
    void toolOutputOnlyChangesToolUsage() {
        var json = new ObjectMapper();
        String request =
                """
                {"tools":[{"type":"function","function":{"name":"read"}}],"messages":[
                {"role":"system","content":"系统指令"},
                {"role":"user","name":"__compaction_summary__","content":"历史摘要"},
                {"role":"user","content":"你好"},
                {"role":"assistant","content":"正在读取","tool_calls":[{"id":"one"}]},
                {"role":"tool","tool_call_id":"one","content":"结果"}]}
                """;
        for (String model : new String[] {"gpt-4", "custom"}) {
            var original = ContextBreakdown.estimate(json.readTree(request), model);
            var more =
                    ContextBreakdown.estimate(
                            json.readTree(request.replace("结果", "很长的文件读取结果".repeat(20))), model);
            assertThat(original.system()).isPositive();
            assertThat(original.definitions()).isPositive();
            assertThat(original.conversation()).isPositive();
            assertThat(original.summary()).isPositive();
            assertThat(original.tools()).isPositive();
            assertThat(more.tools()).isGreaterThan(original.tools());
            assertThat(more).usingRecursiveComparison().ignoringFields("tools").isEqualTo(original);
        }
    }
}
