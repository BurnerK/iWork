package io.iwork.model;

import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.EncodingRegistry;
import io.agentscope.harness.agent.memory.compaction.ConversationCompactor;
import java.util.function.ToIntFunction;
import tools.jackson.databind.JsonNode;

public record ContextBreakdown(
        int system, int definitions, int conversation, int tools, int summary) {
    private static final EncodingRegistry ENCODINGS = Encodings.newLazyEncodingRegistry();

    static ContextBreakdown estimate(JsonNode body, String model) {
        ToIntFunction<String> count =
                ENCODINGS
                        .getEncodingForModel(model)
                        .<ToIntFunction<String>>map(encoding -> encoding::countTokensOrdinary)
                        .orElse(ContextBreakdown::approximate);
        int system = 0, definitions = 0, conversation = 0, tools = 0, summary = 0;
        for (var definition : body.path("tools"))
            definitions += count.applyAsInt(definition.toString());
        for (var message : body.path("messages")) {
            String role = message.path("role").asString("");
            int tokens = 3;
            for (var field : message.properties()) {
                var value = field.getValue();
                if (value.isNull()) continue;
                int size = count.applyAsInt(value.isString() ? value.asString() : value.toString());
                if (field.getKey().equals("tool_calls") || field.getKey().equals("function_call"))
                    tools += size;
                else tokens += size;
            }
            if (role.equals("tool") || role.equals("function")) tools += tokens;
            else if (role.equals("system") || role.equals("developer")) system += tokens;
            else if (role.equals("user")
                    && ConversationCompactor.SUMMARY_MSG_NAME.equals(
                            message.path("name").asString(""))) summary += tokens;
            else conversation += tokens;
        }
        return new ContextBreakdown(system, definitions, conversation, tools, summary);
    }

    private static int approximate(String text) {
        int units = text.codePoints().map(cp -> cp < 128 ? 1 : 4).sum();
        return (units + 3) / 4;
    }
}
