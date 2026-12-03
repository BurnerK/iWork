package io.iwork.agent;

import static org.assertj.core.api.Assertions.*;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class WebFetchTest {
    private final ObjectMapper json = new ObjectMapper();
    private final String url = "https://example.org/a?q=one&lang=zh";

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(
            named = "iwork.test.githubFetch",
            matches = "true")
    void keenableReadsRequestedGithubPage() {
        String target = "https://github.com/stackblitz-labs/bolt.diy?utm_source=chatgpt.com";
        var page = new WebFetch(json, "keenable", "").execute(target);
        assertThat(page.get("url")).isEqualTo(target);
        assertThat(page.get("content").toString()).containsIgnoringCase("bolt.diy");
    }

    @Test
    void transientFailuresRetryOnceAndPermanentFailuresStopImmediately() {
        var target = "https://github.com/stackblitz-labs/bolt.diy?utm_source=chatgpt.com";
        for (int status : List.of(403, 404, 429, 503)) {
            var events = new java.util.ArrayList<io.iwork.conversation.TaskRunner.ToolProgress>();
            var input =
                    new io.iwork.conversation.TaskRunner.Input(
                            "task",
                            "chat",
                            null,
                            "model",
                            target,
                            "TEXT",
                            "",
                            "",
                            null,
                            events::add);
            var requests = new java.util.concurrent.atomic.AtomicInteger();
            var fetch =
                    new WebFetch(json, "keenable", "") {
                        @Override
                        Map<String, Object> execute(String url) {
                            requests.incrementAndGet();
                            throw WebReadFailure.http("网页", status);
                        }
                    }
                    .new Tools(input);
            int expected = status == 429 || status == 503 ? 2 : 1;
            for (int i = 0; i < 2; i++)
                assertThatThrownBy(() -> fetch.fetch(target))
                        .hasMessageContaining("HTTP " + status);
            assertThat(requests.get()).isEqualTo(expected);
            assertThat(events.getLast().summary()).contains("HTTP " + status);
            assertThat(events.getLast().summary().contains("已重试")).isEqualTo(expected == 2);
        }
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(
            named = "IWORK_FETCH_INTERNAL_ORIGINS",
            matches = "https://example[.]com")
    void approvedExampleCanUseFakeIp() {
        assertThat(
                        new WebFetch(json, "builtin", "")
                                .execute("https://example.com/")
                                .get("content")
                                .toString())
                .contains("Example Domain");
    }

    @Test
    void internalReadsRequireApprovedOriginAndAllowedAddress() throws Exception {
        var client = new PublicPageClient("https://wiki.example:8443", "");
        assertThat(client.approves(okhttp3.HttpUrl.get("https://wiki.example:8443/docs"))).isTrue();
        for (String other :
                java.util.List.of(
                        "http://wiki.example:8443",
                        "https://wiki.example",
                        "https://other.example:8443"))
            assertThat(client.approves(okhttp3.HttpUrl.get(other))).isFalse();
        for (String ip : java.util.List.of("10.0.0.8", "fd00::8", "198.18.2.159")) {
            var address = java.net.InetAddress.getByName(ip);
            client.requireAllowed(address, true);
            assertThatThrownBy(() -> client.requireAllowed(address, false))
                    .isInstanceOf(java.net.UnknownHostException.class);
        }
        for (String ip : java.util.List.of("127.0.0.1", "169.254.169.254", "::1")) {
            assertThatThrownBy(
                            () -> client.requireAllowed(java.net.InetAddress.getByName(ip), true))
                    .isInstanceOf(java.net.UnknownHostException.class);
        }
        assertThatThrownBy(() -> new PublicPageClient("https://wiki.example/path", ""))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PublicPageClient("https://*.example", ""))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void internalNetworkCoversMultipleSitesWithoutOrigins() throws Exception {
        var client = new PublicPageClient("", "192.168.15.0/24, fd12:3456::/64");
        for (String ip : List.of("192.168.15.1", "192.168.15.254", "fd12:3456::2"))
            client.requireAllowed(java.net.InetAddress.getByName(ip), false);
        for (String ip : List.of("192.168.16.1", "fd12:3457::2", "169.254.169.254", "127.0.0.1"))
            assertThatThrownBy(
                            () -> client.requireAllowed(java.net.InetAddress.getByName(ip), false))
                    .isInstanceOf(java.net.UnknownHostException.class);
    }

    @Test
    void builtinRejectsLocalTargetsWithoutCredentials() {
        var fetch = new WebFetch(json, "builtin", "");
        assertThat(fetch.enabled()).isTrue();
        for (String target :
                java.util.List.of(
                        "http://127.0.0.1",
                        "http://localhost",
                        "http://[::1]",
                        "http://169.254.169.254"))
            assertThatThrownBy(() -> fetch.execute(target))
                    .hasRootCauseInstanceOf(java.net.UnknownHostException.class);
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(
            named = "iwork.test.publicFetch",
            matches = "true")
    void builtinReadsPublicPage() {
        var result = new WebFetch(json, "builtin", "").execute("https://1.1.1.1/cdn-cgi/trace");
        assertThat(result.get("content").toString()).contains("h=1.1.1.1");
        assertThat(result.get("truncated")).isEqualTo(false);
    }

    @Test
    void buildsVendorRequestsAndExtractsContent() {
        var samples =
                Map.of(
                        "firecrawl",
                        "{\"success\":true,\"data\":{\"markdown\":\"hello\"}}",
                        "serper",
                        "{\"text\":\"hello\"}",
                        "tavily",
                        "{\"results\":[{\"raw_content\":\"hello\"}]}",
                        "keenable",
                        "{\"content\":\"hello\"}");
        samples.forEach(
                (name, body) -> {
                    var fetch = new WebFetch(json, name, "test");
                    var req = fetch.request(url);
                    assertThat(req.method()).isEqualTo(name.equals("keenable") ? "GET" : "POST");
                    boolean bearer = name.equals("tavily") || name.equals("firecrawl");
                    assertThat(req.headers().firstValue(bearer ? "Authorization" : "X-API-Key"))
                            .contains(bearer ? "Bearer test" : "test");
                    assertThat(fetch.result(url, json.readTree(body)))
                            .containsEntry("content", "hello")
                            .containsEntry("truncated", false);
                    assertThatThrownBy(() -> fetch.result(url, json.readTree("{}")))
                            .isInstanceOf(IllegalStateException.class);
                });
        var publicFetch = new WebFetch(json, "keenable", "");
        assertThat(publicFetch.request(url).uri().toString())
                .contains("/fetch/public?url=https%3A%2F%2F");
        assertThatThrownBy(() -> publicFetch.request("file:///etc/hosts"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> publicFetch.request("https://user:pass@example.org"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(publicFetch.result(url, json.valueToTree(Map.of("content", "a".repeat(16001)))))
                .containsEntry("truncated", true)
                .containsEntry("content", "a".repeat(16000));
    }
}
