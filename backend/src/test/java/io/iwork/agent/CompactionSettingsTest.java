package io.iwork.agent;

import static org.assertj.core.api.Assertions.assertThat;

import io.agentscope.core.message.*;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

class CompactionSettingsTest {
    @Test
    void defaultsAndIndependentModelOverridesPreserveStrictThreshold() {
        var settings =
                new Binder(
                                new MapConfigurationPropertySource(
                                        Map.of(
                                                "iwork.compaction.models.small.reserve-tokens",
                                                        "512",
                                                "iwork.compaction.models.other.keep-recent-tokens",
                                                        "25")))
                        .bind("iwork.compaction", CompactionSettings.class)
                        .get();
        int window = 32_000;
        int defaultThreshold = window - 16_384;
        assertThat(settings.forModel("default").shouldCompact(defaultThreshold, window)).isFalse();
        assertThat(settings.forModel("default").shouldCompact(defaultThreshold + 1, window))
                .isTrue();
        var small = settings.forModel("small");
        int smallWindow = 8_192;
        int smallThreshold = smallWindow - 512;
        assertThat(small.shouldCompact(smallThreshold, smallWindow)).isFalse();
        assertThat(small.shouldCompact(smallThreshold + 1, smallWindow)).isTrue();
        assertThat(small.keepRecentTokens()).isEqualTo(20000);
        assertThat(settings.forModel("other").reserveTokens()).isEqualTo(16384);
        assertThat(settings.forModel("other").keepRecentTokens()).isEqualTo(25);
    }

    @Test
    void estimateUsesUtf16PerMessageAndTrustsOnlyCurrentNonzeroUsage() {
        var used =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .textContent("abcdefgh")
                        .usage(
                                io.agentscope.core.model.ChatUsage.builder()
                                        .outputTokens(50)
                                        .reasoningTokens(8)
                                        .build())
                        .build();
        var empty =
                Msg.builder()
                        .role(MsgRole.ASSISTANT)
                        .textContent("😺😺猫")
                        .usage(io.agentscope.core.model.ChatUsage.builder().build())
                        .build();
        var request =
                new io.agentscope.core.middleware.ReasoningInput(List.of(used, empty), null, null);
        assertThat(TurnCompaction.estimate(request, 0)).isEqualTo(52);
        assertThat(TurnCompaction.estimate(request, 1)).isEqualTo(4);
    }

    @Test
    void eachModelFieldCanInheritGlobalSettingsOrExplicitlyUseZero() {
        var settings =
                new Binder(
                                new MapConfigurationPropertySource(
                                        Map.of(
                                                "iwork.compaction.reserve-tokens", "500",
                                                "iwork.compaction.keep-recent-tokens", "300",
                                                "iwork.compaction.models.small.reserve-tokens", "0",
                                                "iwork.compaction.models.other.keep-recent-tokens",
                                                        "0")))
                        .bind("iwork.compaction", CompactionSettings.class)
                        .get();
        assertThat(settings.forModel("small")).isEqualTo(new CompactionSettings.Tokens(0, 300));
        assertThat(settings.forModel("other")).isEqualTo(new CompactionSettings.Tokens(500, 0));
        assertThat(settings.forModel("absent")).isEqualTo(new CompactionSettings.Tokens(500, 300));
    }

    @Test
    void recentBoundarySelectsTheNextValidMessageOrTheLastCall() {
        var user = Msg.builder().role(MsgRole.USER).textContent("问题").build();
        var assistant = Msg.builder().role(MsgRole.ASSISTANT).textContent("调用").build();
        var receipt = Msg.builder().role(MsgRole.TOOL).textContent("receipt ".repeat(300)).build();
        var messages = List.of(user, assistant, receipt, user);
        var last = 1;
        assertThat(ConversationContext.recentCut(messages, last)).isEqualTo(3);
        assertThat(ConversationContext.recentCut(messages, last + 1)).isEqualTo(3);
        assertThat(
                        ConversationContext.recentCut(
                                List.of(user, assistant, receipt, assistant), last + 1))
                .isEqualTo(3);
        assertThat(ConversationContext.recentCut(List.of(user, assistant, receipt), last + 1))
                .isEqualTo(1);
        assertThat(ConversationContext.recentCut(messages, 20000)).isZero();
    }
}
