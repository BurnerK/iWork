package io.iwork.prompts;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class IWorkPromptsTest {
    @Test
    void userSuppliedTextIsInsertedLiterally() {
        String text = "\n${name} %1$s {messages} $1\n";
        assertThat(IWorkPrompts.context(null, null)).isEmpty();
        assertThat(IWorkPrompts.context("", null)).endsWith("\n\n");
        assertThat(IWorkPrompts.context(text, text)).contains(text + "\n").endsWith(text);
        assertThat(IWorkPrompts.userMessage(text, "")).isEqualTo(text);
        assertThat(IWorkPrompts.userMessage(text, text))
                .startsWith(text + "\n\n")
                .endsWith("\n" + text);
        var attachments = List.of(Map.<String, Object>of("name", text));
        for (boolean prepared : List.of(true, false))
            assertThat(IWorkPrompts.main(attachments, "DOCUMENT", prepared, text))
                    .contains(attachments.toString())
                    .contains("DOCUMENT")
                    .endsWith(text);
    }
}
