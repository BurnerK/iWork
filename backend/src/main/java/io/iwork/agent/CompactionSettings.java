package io.iwork.agent;

import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("iwork.compaction")
record CompactionSettings(
        @DefaultValue("16384") int reserveTokens,
        @DefaultValue("20000") int keepRecentTokens,
        Map<String, Tokens> models) {
    CompactionSettings {
        new Tokens(reserveTokens, keepRecentTokens);
        models = models == null ? Map.of() : Map.copyOf(models);
    }

    record Tokens(Integer reserveTokens, Integer keepRecentTokens) {
        Tokens {
            if (reserveTokens != null && reserveTokens < 0
                    || keepRecentTokens != null && keepRecentTokens < 0)
                throw new IllegalArgumentException(
                        "Compaction token settings must be non-negative");
        }

        boolean shouldCompact(long estimate, int window) {
            return estimate > (long) window - reserveTokens;
        }
    }

    Tokens forModel(String model) {
        var override = models.get(model);
        if (override == null) return new Tokens(reserveTokens, keepRecentTokens);
        return new Tokens(
                override.reserveTokens == null ? reserveTokens : override.reserveTokens,
                override.keepRecentTokens == null ? keepRecentTokens : override.keepRecentTokens);
    }
}
