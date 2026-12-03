package io.iwork.agent;

import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.iwork.conversation.TaskRunner;
import io.iwork.prompts.ToolDescriptions;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

public class WebFetch {
    private static String cachedNetworks;
    private static io.agentscope.harness.agent.tool.WebTools.WebFetchTool cachedTool;
    private final io.agentscope.harness.agent.tool.WebTools.WebFetchTool builtin;

    private static synchronized io.agentscope.harness.agent.tool.WebTools.WebFetchTool builtin(
            String networks) {
        if (!networks.equals(cachedNetworks)) {
            cachedTool =
                    new io.agentscope.harness.agent.tool.WebTools.WebFetchTool(
                            new PublicPageClient(
                                    System.getenv()
                                            .getOrDefault("IWORK_FETCH_INTERNAL_ORIGINS", ""),
                                    networks));
            cachedNetworks = networks;
        }
        return cachedTool;
    }

    public static String normalizeNetworks(String value) {
        if (value.length() > 4096) throw new IllegalArgumentException("网段配置过长");
        var networks = new java.util.LinkedHashSet<String>();
        for (String item : value.strip().split("[,，\\s]+")) {
            if (item.isEmpty()) continue;
            var parts = item.split("/", -1);
            if (parts.length != 2 || !parts[1].matches("[0-9]{1,3}"))
                throw new IllegalArgumentException("请输入 CIDR");
            boolean v4 = io.netty.util.NetUtil.isValidIpV4Address(parts[0]);
            if ((!v4
                            && (!io.netty.util.NetUtil.isValidIpV6Address(parts[0])
                                    || parts[0].contains("%")
                                    || parts[0].contains("[")))
                    || Integer.parseInt(parts[1]) > (v4 ? 32 : 128))
                throw new IllegalArgumentException("网段无效");
            networks.add(item);
        }
        return String.join(",", networks);
    }

    private final ObjectMapper json;
    private final String provider;
    private final String key;
    private final String endpoint;

    public WebFetch(ObjectMapper json, String provider, String key) {
        this(
                json,
                provider,
                key,
                System.getenv().getOrDefault("IWORK_FETCH_INTERNAL_NETWORKS", ""));
    }

    public WebFetch(ObjectMapper json, String provider, String key, String networks) {
        this.builtin = provider.equals("builtin") ? builtin(networks) : null;
        this.json = json;
        this.provider = provider;
        this.key = key;
        this.endpoint =
                switch (provider) {
                    case "", "builtin" -> "";
                    case "firecrawl" -> "https://api.firecrawl.dev/v2/scrape";
                    case "serper" -> "https://scrape.serper.dev";
                    case "tavily" -> "https://api.tavily.com/extract";
                    case "keenable" ->
                            "https://api.keenable.ai/v1/fetch" + (key.isBlank() ? "/public" : "");
                    default -> throw new IllegalArgumentException("未知网页读取服务");
                };
        if (!endpoint.isEmpty() && !provider.equals("keenable") && key.isBlank())
            throw new IllegalArgumentException("缺少网页读取服务密钥");
    }

    boolean enabled() {
        return !provider.isEmpty();
    }

    public class Tools {
        private final TaskRunner.Input input;

        boolean readPage;
        private final Map<String, WebReadFailure> failed = new java.util.HashMap<>();

        Tools(TaskRunner.Input input) {
            this.input = input;
        }

        @Tool(name = "web_fetch", description = ToolDescriptions.WebFetch.DESCRIPTION)
        public Map<String, Object> fetch(
                @ToolParam(name = "url", description = ToolDescriptions.WebFetch.URL) String url) {
            return input.observeTool(
                    "web_fetch",
                    null,
                    () -> {
                        if (failed.containsKey(url)) throw failed.get(url);
                        for (int attempt = 0; ; attempt++) {
                            try {
                                var result = execute(url);
                                readPage = true;
                                return result;
                            } catch (RuntimeException error) {
                                var failure = WebReadFailure.from(error);
                                if (attempt == 0
                                        && failure.temporary
                                        && !Thread.currentThread().isInterrupted()) continue;
                                if (attempt > 0)
                                    failure =
                                            new WebReadFailure(
                                                    failure.getMessage() + "（已重试一次）", false);
                                failed.put(url, failure);
                                throw failure;
                            }
                        }
                    });
        }
    }

    Map<String, Object> execute(String url) {
        if (!provider.equals("builtin")) return result(url, WebToolHttp.send(json, request(url)));
        validateUrl(url);
        String preview = builtin.webFetch(url, 16001);
        return page(url, preview.substring(preview.indexOf("\n\n") + 2));
    }

    private static void validateUrl(String url) {
        if (url == null || url.length() > 4096) throw new IllegalArgumentException("请输入有效网页地址");
        URI target;
        try {
            target = URI.create(url);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("请输入有效网页地址");
        }
        if (target.getHost() == null
                || target.getRawUserInfo() != null
                || !("https".equalsIgnoreCase(target.getScheme())
                        || "http".equalsIgnoreCase(target.getScheme())))
            throw new IllegalArgumentException("仅支持无账号信息的 HTTP(S) 网页");
    }

    HttpRequest request(String url) {
        validateUrl(url);
        var req = HttpRequest.newBuilder(URI.create(endpoint)).timeout(Duration.ofSeconds(30));
        if (provider.equals("keenable")) {
            req.header("X-Keenable-Title", "iWork");
            if (!key.isBlank()) req.header("X-API-Key", key);
            return req.uri(
                            URI.create(
                                    endpoint
                                            + "?url="
                                            + URLEncoder.encode(url, StandardCharsets.UTF_8)))
                    .GET()
                    .build();
        }
        if (provider.equals("serper")) req.header("X-API-KEY", key);
        else req.header("Authorization", "Bearer " + key);
        Map<String, Object> payload =
                switch (provider) {
                    case "firecrawl" -> Map.of("url", url, "formats", List.of("markdown"));
                    case "serper" -> Map.of("url", url, "includeMarkdown", true);
                    case "tavily" -> Map.of("urls", List.of(url), "format", "markdown");
                    default -> throw new IllegalStateException("网页读取已关闭");
                };
        return req.header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload)))
                .build();
    }

    Map<String, Object> result(String url, JsonNode root) {
        String content =
                switch (provider) {
                    case "firecrawl" ->
                            root.path("success").asBoolean(false)
                                    ? root.path("data").path("markdown").asString("")
                                    : "";
                    case "serper" -> {
                        String markdown = root.path("markdown").asString("");
                        yield markdown.isBlank() ? root.path("text").asString("") : markdown;
                    }
                    case "tavily" -> root.path("results").path(0).path("raw_content").asString("");
                    case "keenable" -> root.path("content").asString("");
                    default -> "";
                };
        return page(url, content);
    }

    private static Map<String, Object> page(String url, String content) {
        if (content.isBlank()) throw new IllegalStateException("读取服务未返回网页正文");
        int limit = 16000;
        return Map.of(
                "url",
                url,
                "content",
                content.substring(0, Math.min(limit, content.length())),
                "truncated",
                content.length() > limit);
    }
}
