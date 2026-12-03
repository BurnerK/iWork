package io.iwork.agent;

import static org.assertj.core.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class WebSearchTest {
    private final ObjectMapper json = new ObjectMapper();

    private WebSearch provider(String name) {
        return new WebSearch(
                json,
                name,
                "https://search.example/sub",
                name.equals("keenable") ? "" : name + "-test");
    }

    @Test
    void selectsProviderAndNormalizesItsResults() {
        for (String name : java.util.List.of("serper", "tavily", "searxng", "keenable")) {
            var search = provider(name);
            var request = search.request("天气 & rain");
            switch (name) {
                case "serper" ->
                        assertThat(request.headers().firstValue("X-API-Key"))
                                .contains("serper-test");
                case "tavily" ->
                        assertThat(request.headers().firstValue("Authorization"))
                                .contains("Bearer tavily-test");
                case "searxng" ->
                        assertThat(request.uri().toString())
                                .endsWith("/sub/search?format=json&q=%E5%A4%A9%E6%B0%94+%26+rain");
                case "keenable" -> {
                    assertThat(request.uri().getPath()).isEqualTo("/v1/search/public");
                    assertThat(request.headers().firstValue("X-Keenable-Title")).contains("iWork");
                }
            }
            var row =
                    switch (name) {
                        case "serper" ->
                                """
                    {"organic":[{"link":"https://example.com","snippet":"summary"}]}
                    """;
                        case "keenable" ->
                                """
                    {"results":[{"url":"https://example.com","description":"summary"}]}
                    """;
                        default ->
                                """
                    {"results":[{"url":"https://example.com","content":"summary"}]}
                    """;
                    };
            assertThat(search.results(json.readTree(row)))
                    .singleElement()
                    .satisfies(
                            result ->
                                    assertThat(result)
                                            .containsEntry("url", "https://example.com")
                                            .containsEntry("snippet", "summary"));
        }
        assertThat(provider("").enabled()).isFalse();
        assertThatThrownBy(() -> provider("unknown")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new WebSearch(json, "serper", "", ""))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void executesConfiguredSearxngRequestAndReportsUpstreamFailure() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/search",
                exchange -> {
                    byte[] bytes = "{\"results\":[]}".getBytes(StandardCharsets.UTF_8);
                    int status = exchange.getRequestHeaders().containsKey("X-API-Key") ? 200 : 403;
                    exchange.sendResponseHeaders(status, bytes.length);
                    try (var stream = exchange.getResponseBody()) {
                        stream.write(bytes);
                    }
                });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            assertThat(new WebSearch(json, "searxng", base, "key").execute("test")).isEmpty();
            assertThatThrownBy(() -> new WebSearch(json, "searxng", base, "").execute("test"))
                    .hasMessageContaining("403");
        } finally {
            server.stop(0);
        }
    }
}
