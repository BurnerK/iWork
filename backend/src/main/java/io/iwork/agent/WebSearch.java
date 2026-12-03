package io.iwork.agent;

import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.iwork.conversation.TaskRunner;
import io.iwork.prompts.ToolDescriptions;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

public class WebSearch {
    private final ObjectMapper json;
    private final String provider;
    private final URI endpoint;
    private final String key;
    private static final HttpClient client =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    public WebSearch(ObjectMapper json, String provider, String searxngUrl, String key) {
        this.json = json;
        this.provider = provider;
        this.key = key;
        if ((this.provider.equals("tavily") || this.provider.equals("serper")) && key.isBlank())
            throw new IllegalArgumentException("缺少搜索服务 API Key: " + this.provider);
        this.endpoint =
                switch (this.provider) {
                    case "" -> null;
                    case "serper" -> URI.create("https://google.serper.dev/search");
                    case "tavily" -> URI.create("https://api.tavily.com/search");
                    case "keenable" ->
                            URI.create(
                                    "https://api.keenable.ai/v1/search"
                                            + (key.isBlank() ? "/public" : ""));
                    case "searxng" -> {
                        URI base = URI.create(searxngUrl);
                        if (base.getHost() == null
                                || !Set.of("https", "http").contains(base.getScheme())
                                || base.getRawUserInfo() != null
                                || base.getRawQuery() != null
                                || base.getRawFragment() != null)
                            throw new IllegalArgumentException("请配置 SearXNG 实例地址");
                        yield URI.create(searxngUrl.replaceAll("/+$", "") + "/search");
                    }
                    default -> throw new IllegalArgumentException("未知的搜索服务");
                };
    }

    boolean enabled() {
        return endpoint != null;
    }

    public class Tools {
        private final TaskRunner.Input input;

        Tools(TaskRunner.Input input) {
            this.input = input;
        }

        @Tool(name = "web_search", description = ToolDescriptions.WebSearch.DESCRIPTION)
        public List<Map<String, String>> search(
                @ToolParam(name = "query", description = ToolDescriptions.WebSearch.QUERY)
                        String query) {
            return input.observeTool("web_search", null, () -> execute(query));
        }
    }

    HttpRequest request(String query) {
        if (query == null || query.isBlank() || query.length() > 1000)
            throw new IllegalArgumentException("搜索词长度须为 1 至 1000 字符");
        var req = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(20));
        if (!key.isBlank()) {
            if (provider.equals("tavily")) req.header("Authorization", "Bearer " + key);
            else req.header("X-API-Key", key);
        }
        if (provider.equals("searxng"))
            return req.uri(
                            URI.create(
                                    endpoint
                                            + "?format=json&q="
                                            + URLEncoder.encode(query, StandardCharsets.UTF_8)))
                    .GET()
                    .build();
        if (provider.equals("keenable")) req.header("X-Keenable-Title", "iWork");
        Map<String, Object> body =
                switch (provider) {
                    case "tavily" ->
                            Map.of("query", query, "search_depth", "basic", "max_results", 5);
                    case "serper" -> Map.of("q", query, "num", 5);
                    default -> Map.of("query", query);
                };
        return req.header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                .build();
    }

    List<Map<String, String>> execute(String query) {
        var request = request(query);
        try {
            var bytes = new java.io.ByteArrayOutputStream();
            var response =
                    client.send(
                            request,
                            info ->
                                    HttpResponse.BodySubscribers.ofByteArrayConsumer(
                                            chunk ->
                                                    chunk.ifPresent(
                                                            data -> {
                                                                if (bytes.size() + data.length
                                                                        > 4 * 1024 * 1024)
                                                                    throw new IllegalStateException(
                                                                            "搜索响应过大");
                                                                bytes.writeBytes(data);
                                                            })));
            if (response.statusCode() / 100 != 2)
                throw new IllegalStateException("搜索服务返回 HTTP " + response.statusCode());
            return results(json.readTree(bytes.toByteArray()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("搜索已中止");
        } catch (java.io.IOException | tools.jackson.core.JacksonException e) {
            throw new IllegalStateException("搜索服务未返回有效响应");
        }
    }

    List<Map<String, String>> results(JsonNode root) {
        boolean serper = provider.equals("serper");
        var rows = root.path(serper ? "organic" : "results");
        if (!rows.isArray()) throw new IllegalStateException("搜索服务结果格式异常");
        List<Map<String, String>> results = new ArrayList<>();
        for (var row : rows) {
            String url = row.path(serper ? "link" : "url").asString("");
            if (!(url.startsWith("https://") || url.startsWith("http://")) || url.length() > 2048)
                continue;
            String snippet =
                    row.path(serper || provider.equals("keenable") ? "snippet" : "content")
                            .asString("");
            if (snippet.isBlank()) snippet = row.path("description").asString("");
            String title = row.path("title").asString("");
            results.add(
                    Map.of(
                            "title",
                            title.substring(0, Math.min(256, title.length())),
                            "url",
                            url,
                            "snippet",
                            snippet.substring(0, Math.min(750, snippet.length()))));
            if (results.size() == 5) break;
        }
        return results;
    }
}
