package io.iwork.artifacts;

import static org.assertj.core.api.Assertions.assertThat;

import io.iwork.ApiTestResponse;
import java.net.*;
import java.net.http.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import tools.jackson.databind.ObjectMapper;

@Testcontainers
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "iwork.compaction.reserve-tokens=4096",
            "iwork.compaction.keep-recent-tokens=1",
            "iwork.files-directory=target/document-revision-files",
            "iwork.cookie-secure=false",
            ApiTestResponse.MODEL_MASTER_KEY_PROPERTY,
            "iwork.bootstrap.username=admin",
            "iwork.bootstrap.password=Initial-password-11"
        })
class DocumentRevisionTest {
    @Container
    static final MySQLContainer MYSQL =
            new MySQLContainer("mysql:8.4.7")
                    .withUrlParam("connectTimeout", "3000")
                    .withUrlParam("socketTimeout", "3000");

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>("redis:8.2.3-alpine").withExposedPorts(6379);

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", MYSQL::getJdbcUrl);
        r.add("spring.datasource.username", MYSQL::getUsername);
        r.add("spring.datasource.password", MYSQL::getPassword);
        r.add("spring.data.redis.host", REDIS::getHost);
        r.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }

    @LocalServerPort int port;
    final ObjectMapper json = new ObjectMapper();

    class Browser {
        final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        final HttpClient client = HttpClient.newBuilder().cookieHandler(cookies).build();
        String csrf;

        ApiTestResponse.RunResponse submitRun(String conversation, String input) throws Exception {
            return ApiTestResponse.submitRun(client, port, conversation, input, csrf);
        }

        HttpResponse<String> request(String method, String path, String body, boolean token)
                throws Exception {
            var builder =
                    HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                            .timeout(java.time.Duration.ofSeconds(15));
            if (token && csrf != null) builder.header("X-CSRF-TOKEN", csrf);
            if (body != null)
                builder.header(
                        "Content-Type",
                        path.endsWith("/login")
                                ? "application/x-www-form-urlencoded"
                                : "application/json");
            return client.send(
                    builder.method(
                                    method,
                                    body == null
                                            ? HttpRequest.BodyPublishers.noBody()
                                            : HttpRequest.BodyPublishers.ofString(body))
                            .build(),
                    ApiTestResponse.body());
        }

        void csrf() throws Exception {
            csrf =
                    json.readTree(request("GET", "/api/auth/csrf", null, false).body())
                            .get("token")
                            .asString();
        }

        HttpResponse<String> login(String username, String password) throws Exception {
            csrf();
            return request(
                    "POST",
                    "/api/auth/login",
                    "username=" + username + "&password=" + password,
                    true);
        }
    }

    static volatile java.util.concurrent.CountDownLatch preparedGate =
            new java.util.concurrent.CountDownLatch(0);
    static volatile reactor.core.publisher.Sinks.Empty<Void> finishGate =
            reactor.core.publisher.Sinks.empty();

    @org.springframework.beans.factory.annotation.Autowired
    org.springframework.jdbc.core.JdbcTemplate db;

    @org.springframework.boot.test.context.TestConfiguration(proxyBeanMethods = false)
    static class ProviderConfiguration {
        @org.springframework.context.annotation.Bean
        @org.springframework.context.annotation.Primary
        io.agentscope.core.model.transport.HttpTransport providerFixture(
                org.springframework.jdbc.core.JdbcTemplate database) {
            return new io.agentscope.core.model.transport.HttpTransport() {
                final ObjectMapper json = new ObjectMapper();

                public io.agentscope.core.model.transport.HttpResponse execute(
                        io.agentscope.core.model.transport.HttpRequest request) {
                    throw new AssertionError("stream only");
                }

                public reactor.core.publisher.Flux<String> stream(
                        io.agentscope.core.model.transport.HttpRequest request) {
                    var body = json.readTree(request.getBody());
                    var names = new HashSet<String>();
                    for (var tool : body.path("tools"))
                        names.add(tool.path("function").path("name").asString());
                    String user = "";
                    for (var message : body.path("messages"))
                        if (message.path("role").asString().equals("user"))
                            user = message.path("content").asString();
                    if (!names.contains("prepare_document")) {
                        String reply =
                                user.contains("overflow fixture")
                                        ? (user.contains("persistent overflow fixture")
                                                ? "persistent overflow fixture 摘要"
                                                : "overflow fixture 摘要")
                                        : user.contains("Context Extraction Assistant")
                                                ? "蓝鲸项目，周五交付；已保存项目计划，按选定来源版本继续。"
                                                : "已记录";
                        var response =
                                reactor.core.publisher.Flux.just(
                                        json.writeValueAsString(
                                                Map.of(
                                                        "choices",
                                                        List.of(
                                                                Map.of(
                                                                        "index",
                                                                        0,
                                                                        "delta",
                                                                        Map.of(
                                                                                "role",
                                                                                "assistant",
                                                                                "content",
                                                                                reply),
                                                                        "finish_reason",
                                                                        "stop")))),
                                        "[DONE]");
                        if (user.contains("hold overflow fixture")) {
                            preparedGate.countDown();
                            return finishGate.asMono().thenMany(response);
                        }
                        return response;
                    }
                    if (user.equals("核对上次写入并生成新文档")) {
                        assertThat(body.path("messages").toString())
                                .doesNotContain("gated crash before publish");
                        assertThat(
                                        body.path("messages")
                                                .valueStream()
                                                .filter(
                                                        m ->
                                                                m.path("tool_call_id")
                                                                        .asString("")
                                                                        .equals("draft-retry"))
                                                .map(m -> m.path("content").asString())
                                                .toList())
                                .singleElement()
                                .asString()
                                .contains("PREPARED");
                        assertThat(
                                        body.path("messages")
                                                .valueStream()
                                                .flatMap(m -> m.path("tool_calls").valueStream())
                                                .filter(
                                                        call ->
                                                                call.path("id")
                                                                        .asString()
                                                                        .equals("draft-retry"))
                                                .count())
                                .isEqualTo(1);
                    }
                    boolean source = names.contains("read_document_version"),
                            read = false,
                            prepared = false;
                    for (var message : body.path("messages")) {
                        if (message.path("role").asString().equals("user")) {
                            read = false;
                            prepared = false;
                        }
                        if (message.path("role").asString().equals("tool")) {
                            if (message.path("content").asString().contains("PREPARED"))
                                prepared = true;
                            else read = true;
                        }
                    }
                    Map<String, Object> delta;
                    String finish;
                    if (read
                            && (user.contains("fixture skip read")
                                    || user.contains("fixture bad offset"))) {
                        delta = Map.of("role", "assistant", "content", "无法完成文档修订");
                        finish = "stop";
                    } else if (prepared) {
                        delta = Map.of("role", "assistant", "content", "文档已准备");
                        finish = "stop";
                    } else {
                        String tool =
                                source && !read && !user.contains("fixture skip read")
                                        ? "read_document_version"
                                        : "prepare_document";
                        var args =
                                tool.equals("read_document_version")
                                        ? Map.of(
                                                "offset",
                                                user.contains("fixture bad offset") ? -1 : 0)
                                        : Map.of(
                                                "title",
                                                "项目计划",
                                                "markdown",
                                                source
                                                        ? "# 项目计划\n蓝鲸项目，周五交付。\n补充执行步骤。\n"
                                                        : "# 项目计划\n蓝鲸项目，周五交付。\n");
                        if (source && read) assertThat(request.getBody()).contains("蓝鲸项目");
                        delta =
                                Map.of(
                                        "role",
                                        "assistant",
                                        "tool_calls",
                                        List.of(
                                                Map.of(
                                                        "index",
                                                        0,
                                                        "id",
                                                        user.equals("截断后重试")
                                                                ? "draft-retry"
                                                                : UUID.randomUUID().toString(),
                                                        "type",
                                                        "function",
                                                        "function",
                                                        Map.of(
                                                                "name",
                                                                tool,
                                                                "arguments",
                                                                json.writeValueAsString(args)))));
                        finish = "tool_calls";
                    }
                    if (user.contains("overflow fixture") && prepared) {
                        boolean compacted = user.contains("摘要");
                        String overflow = "{\"error\":{\"code\":\"context_length_exceeded\"}}";
                        if (user.contains("persistent overflow fixture"))
                            return reactor.core.publisher.Flux.error(
                                    new io.agentscope.core.model.transport.HttpTransportException(
                                            "fixture response", 400, overflow));
                        if (!compacted && user.contains("SSE finish"))
                            return reactor.core.publisher.Flux.just(
                                    "{\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"model_context_window_exceeded\"}]}",
                                    "[DONE]");
                        if (!compacted)
                            return reactor.core.publisher.Flux.just(
                                    "{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"文档\"}}]}",
                                    overflow);
                    }
                    if (user.equals("截断后重试") && !prepared) {
                        var receipts =
                                body.path("messages")
                                        .valueStream()
                                        .filter(m -> "tool".equals(m.path("role").asString()))
                                        .toList();
                        if (receipts.isEmpty()) {
                            var calls = new ArrayList<Map<String, Object>>();
                            for (int index = 0; index < 2; index++)
                                calls.add(
                                        Map.of(
                                                "index",
                                                index,
                                                "id",
                                                "skip-" + index,
                                                "type",
                                                "function",
                                                "function",
                                                Map.of(
                                                        "name",
                                                        "prepare_document",
                                                        "arguments",
                                                        json.writeValueAsString(
                                                                Map.of(
                                                                        "title",
                                                                        "截断",
                                                                        "markdown",
                                                                        "禁止写入")))));
                            delta = Map.of("role", "assistant", "tool_calls", calls);
                            finish = "length";
                        } else {
                            assertThat(receipts)
                                    .extracting(m -> m.path("tool_call_id").asString())
                                    .containsExactly("skip-0", "skip-1");
                            assertThat(receipts)
                                    .allSatisfy(
                                            m ->
                                                    assertThat(m.path("content").asString())
                                                            .contains("output token limit"));
                            assertThat(
                                            database.queryForObject(
                                                    "SELECT COUNT(*) FROM document_drafts WHERE title='截断'",
                                                    Integer.class))
                                    .isZero();
                        }
                    }
                    if (user.equals("两轮思考夹具")) {
                        if (prepared)
                            assertThat(request.getBody())
                                    .contains("\"reasoning_content\":\"核对要求\"");
                        delta = new HashMap<>(delta);
                        delta.put("reasoning_content", prepared ? "核对结果" : "核对要求");
                        if (!prepared) delta.put("content", "准备写入。");
                    }
                    var output =
                            reactor.core.publisher.Flux.just(
                                    json.writeValueAsString(
                                            Map.of(
                                                    "choices",
                                                    List.of(
                                                            Map.of(
                                                                    "index",
                                                                    0,
                                                                    "delta",
                                                                    delta,
                                                                    "finish_reason",
                                                                    finish)))));
                    String current = "";
                    for (var message : body.path("messages"))
                        if (message.path("role").asString().equals("user"))
                            current = message.path("content").asString();
                    if (prepared && current.contains("gated")) {
                        preparedGate.countDown();
                        return output.concatWith(
                                finishGate
                                        .asMono()
                                        .thenMany(reactor.core.publisher.Flux.just("[DONE]")));
                    }
                    return output.concatWithValues("[DONE]");
                }

                public void close() {}
            };
        }
    }

    @Test
    @org.junit.jupiter.api.DisplayName(
            "Saved versions remain immutable and can be reused across conversations")
    void savedVersionsRemainImmutableAndCanBeReusedAcrossConversations() throws Exception {
        var admin = new Browser();
        admin.login("admin", "Initial-password-11");
        admin.csrf();
        admin.request(
                "POST",
                "/api/auth/password",
                "{\"currentPassword\":\"Initial-password-11\",\"newPassword\":\"Revision-password-18\"}",
                true);
        admin.login("admin", "Revision-password-18");
        admin.csrf();
        String model =
                json.readTree(
                                admin.request(
                                                "POST",
                                                "/api/admin/models",
                                                json.writeValueAsString(
                                                        Map.of(
                                                                "name",
                                                                "Fixture",
                                                                "baseUrl",
                                                                "https://api.deepseek.com/v1",
                                                                "modelName",
                                                                "deepseek-flash",
                                                                "apiKey",
                                                                "synthetic-model-secret-12",
                                                                "inputPrice",
                                                                "1",
                                                                "outputPrice",
                                                                "2",
                                                                "enabled",
                                                                true,
                                                                "contextWindow",
                                                                131072)),
                                                true)
                                        .body())
                        .path("id")
                        .asString();
        String uid =
                json.readTree(admin.request("GET", "/api/auth/me", null, false).body())
                        .path("id")
                        .asString();
        admin.request(
                "PUT",
                "/api/admin/users/" + uid + "/model-access",
                json.writeValueAsString(Map.of("modelIds", List.of(model))),
                true);
        admin.request("PUT", "/api/admin/users/" + uid + "/budget", "{\"limit\":\"5\"}", true);
        String first = conversation(admin);
        var firstRun = start(admin, first, model, null, "两轮思考夹具");
        await(admin, firstRun);
        var parts =
                json.readTree(admin.request("GET", "/api/tasks/" + firstRun, null, false).body())
                        .path("partsSnapshot")
                        .path("parts");
        assertThat(
                        parts.valueStream()
                                .filter(part -> !part.path("kind").asString().equals("tool"))
                                .map(part -> part.path("text").asString())
                                .toList())
                .containsExactly("核对要求", "准备写入。", "核对结果", "文档已准备");
        var version =
                json.readTree(
                                admin.request(
                                                "GET",
                                                "/api/conversations/" + first + "/documents",
                                                null,
                                                false)
                                        .body())
                        .path("items")
                        .get(0);
        String id = version.path("versionId").asString(), artifact = version.path("id").asString();
        var original =
                admin.request("GET", "/api/document-versions/" + id + "/content", null, false)
                        .body();
        String other = conversation(admin);
        String revised = start(admin, other, model, id);
        await(admin, revised);
        var versions =
                json.readTree(
                                admin.request(
                                                "GET",
                                                "/api/conversations/" + other + "/documents",
                                                null,
                                                false)
                                        .body())
                        .path("items");
        assertThat(versions.size()).isEqualTo(2);
        var latest = versions.get(0);
        assertThat(latest.path("id").asString()).isEqualTo(artifact);
        assertThat(latest.path("versionNumber").asInt()).isEqualTo(2);
        assertThat(latest.path("baseVersionId").asString()).isEqualTo(id);
        assertThat(
                        admin.request(
                                        "GET",
                                        "/api/document-versions/"
                                                + latest.path("versionId").asString()
                                                + "/content",
                                        null,
                                        false)
                                .body())
                .contains("补充执行步骤");
        assertThat(
                        admin.request(
                                        "GET",
                                        "/api/document-versions/" + id + "/content",
                                        null,
                                        false)
                                .body())
                .isEqualTo(original);
        var personal =
                json.readTree(
                        admin.request("GET", "/api/document-versions?page=0", null, false).body());
        assertThat(personal.path("items").size()).isEqualTo(2);
        preparedGate = new java.util.concurrent.CountDownLatch(2);
        finishGate = reactor.core.publisher.Sinks.empty();
        String left = start(admin, conversation(admin), model, id, "gated left"),
                right = start(admin, conversation(admin), model, id, "gated right");
        assertThat(preparedGate.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        finishGate.tryEmitEmpty();
        await(admin, left);
        await(admin, right);
        assertThat(
                        db.queryForList(
                                "SELECT version_number FROM document_versions WHERE document_id=? ORDER BY version_number",
                                Integer.class,
                                artifact))
                .containsExactly(1, 2, 3, 4);
        assertThat(
                        db.queryForObject(
                                "SELECT COUNT(*) FROM document_versions WHERE document_id=? AND base_version_id=?",
                                Integer.class,
                                artifact,
                                id))
                .isEqualTo(3);
        var retryInput =
                Map.of(
                        "requestId",
                        "repeat-version",
                        "modelId",
                        model,
                        "message",
                        "再次基于旧版修改",
                        "outputMode",
                        "DOCUMENT",
                        "baseVersionId",
                        id);
        String retried =
                json.readTree(admin.submitRun(other, json.writeValueAsString(retryInput)).body())
                        .path("id")
                        .asString();
        await(admin, retried);
        assertThat(
                        json.readTree(
                                        admin.submitRun(other, json.writeValueAsString(retryInput))
                                                .body())
                                .path("id")
                                .asString())
                .isEqualTo(retried);
        var conflict = new HashMap<String, Object>(retryInput);
        conflict.put("baseVersionId", latest.path("versionId").asString());
        assertThat(admin.submitRun(other, json.writeValueAsString(conflict)).statusCode())
                .isEqualTo(409);
        assertThat(
                        db.queryForObject(
                                "SELECT COUNT(*) FROM document_versions WHERE task_id=?",
                                Integer.class,
                                retried))
                .isEqualTo(1);
        preparedGate = new java.util.concurrent.CountDownLatch(1);
        finishGate = reactor.core.publisher.Sinks.empty();
        String broken = start(admin, conversation(admin), model, id, "gated save failure");
        assertThat(preparedGate.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        db.execute("ALTER TABLE document_versions RENAME TO document_versions_unavailable");
        try {
            finishGate.tryEmitEmpty();
            await(admin, broken, "FAILED");
        } finally {
            db.execute("ALTER TABLE document_versions_unavailable RENAME TO document_versions");
        }
        assertThat(
                        db.queryForObject(
                                "SELECT COUNT(*) FROM document_versions WHERE task_id=?",
                                Integer.class,
                                broken))
                .isZero();
        assertThat(
                        admin.request(
                                        "GET",
                                        "/api/document-versions/" + id + "/content",
                                        null,
                                        false)
                                .body())
                .isEqualTo(original);
        assertThat(
                        java.nio.file.Files.exists(
                                java.nio.file.Path.of(
                                        "target/document-revision-files/document-workspaces",
                                        revised)))
                .isFalse();
        verifyRemovedRevisionDoesNotLinkSource(admin, model, id);
        String background =
                json.readTree(
                                admin.submitRun(
                                                first,
                                                json.writeValueAsString(
                                                        Map.of(
                                                                "requestId",
                                                                "long-background",
                                                                "modelId",
                                                                model,
                                                                "message",
                                                                "常规背景".repeat(850))))
                                        .body())
                        .path("id")
                        .asString();
        await(admin, background);
        admin.request(
                "PUT",
                "/api/admin/models/" + model,
                json.writeValueAsString(
                        Map.of(
                                "name",
                                "Fixture",
                                "baseUrl",
                                "https://models.example.test/v1",
                                "modelName",
                                "writer",
                                "apiKey",
                                "synthetic-model-secret-12",
                                "inputPrice",
                                "1",
                                "outputPrice",
                                "2",
                                "enabled",
                                true,
                                "contextWindow",
                                16384)),
                true);
        String compacted = start(admin, first, model, id);
        await(admin, compacted);
        var calls =
                json.readTree(
                        admin.request("GET", "/api/tasks/" + compacted + "/calls", null, false)
                                .body());
        assertThat(calls.valueStream().map(call -> call.path("purpose").asString()).toList())
                .containsExactlyInAnyOrder("SUMMARY", "MAIN", "MAIN", "MAIN");
        assertThat(
                        db.queryForObject(
                                "SELECT base_version_id FROM document_versions WHERE task_id=?",
                                String.class,
                                compacted))
                .isEqualTo(id);
        assertThat(
                        admin.request(
                                        "GET",
                                        "/api/document-versions/" + id + "/content",
                                        null,
                                        false)
                                .body())
                .isEqualTo(original);
        var created =
                json.readTree(
                        admin.request(
                                        "POST",
                                        "/api/admin/users",
                                        "{\"username\":\"revision-user\",\"displayName\":\"Revision user\"}",
                                        true)
                                .body());
        String password = created.path("temporaryPassword").asString();
        var ordinary = new Browser();
        ordinary.login("revision-user", password);
        ordinary.csrf();
        ordinary.request(
                "POST",
                "/api/auth/password",
                json.writeValueAsString(
                        Map.of(
                                "currentPassword",
                                password,
                                "newPassword",
                                "Revision-user-password-18")),
                true);
        ordinary.login("revision-user", "Revision-user-password-18");
        ordinary.csrf();
        String own = conversation(ordinary);
        var foreign = new HashMap<String, Object>(retryInput);
        foreign.put("requestId", "foreign-version");
        assertThat(ordinary.submitRun(own, json.writeValueAsString(foreign)).statusCode())
                .isEqualTo(404);
        assertThat(
                        ordinary.request("GET", "/api/document-versions/" + id, null, false)
                                .statusCode())
                .isEqualTo(404);
        assertThat(
                        json.readTree(
                                        ordinary.request(
                                                        "GET",
                                                        "/api/document-versions",
                                                        null,
                                                        false)
                                                .body())
                                .path("items")
                                .isEmpty())
                .isTrue();

        for (String prompt : List.of("fixture skip read", "fixture bad offset")) {
            String blocked = start(admin, conversation(admin), model, id, prompt);
            await(admin, blocked, "FAILED");
            assertThat(
                            db.queryForObject(
                                    "SELECT COUNT(*) FROM document_versions WHERE task_id=?",
                                    Integer.class,
                                    blocked))
                    .isZero();
        }

        String documentsPath = "/api/conversations/" + first + "/documents";
        db.update(
                "UPDATE document_versions SET created_at='2000-01-01 00:00:00' WHERE document_id=?",
                artifact);
        for (int i = 0; i < 40; i++) {
            String taskId = UUID.randomUUID().toString();
            String versionId = new UUID(0, i + 1).toString();
            db.update(
                    "INSERT INTO tasks(id,owner_id,conversation_id,model_id,request_id,request_hash,status,execution_state) VALUES(?,?,?,?,?,?,'COMPLETED','STOPPED')",
                    taskId,
                    uid,
                    first,
                    model,
                    taskId,
                    "0".repeat(64));
            db.update(
                    "INSERT INTO document_versions(id,document_id,task_id,version_number,byte_size,sha256,title,created_at) VALUES(?,?,?,?,?,?,?,'2020-01-01 00:00:00')",
                    versionId,
                    artifact,
                    taskId,
                    100 + i,
                    0,
                    "0".repeat(64),
                    "分页测试版本");
        }
        var observed = new ArrayList<String>();
        int page = 0;
        while (true) {
            var result =
                    json.readTree(
                            admin.request("GET", documentsPath + "?page=" + page, null, false)
                                    .body());
            var rows = result.path("items");
            assertThat(rows.size()).isLessThanOrEqualTo(20);
            rows.forEach(row -> observed.add(row.path("versionId").asString()));
            if (!result.path("hasMore").asBoolean()) break;
            assertThat(++page).isLessThan(3);
        }
        assertThat(page).isEqualTo(2);
        assertThat(observed).doesNotHaveDuplicates().contains(id);
        assertThat(observed.subList(0, 40))
                .containsExactlyElementsOf(
                        java.util.stream.IntStream.iterate(40, n -> n > 0, n -> n - 1)
                                .mapToObj(n -> new UUID(0, n).toString())
                                .toList());
        assertThat(admin.request("GET", documentsPath + "?page=-1", null, false).statusCode())
                .isEqualTo(400);
        assertThat(ordinary.request("GET", documentsPath + "?page=1", null, false).statusCode())
                .isEqualTo(404);
        assertThat(admin.request("GET", documentsPath + "?page=invalid", null, false).statusCode())
                .isEqualTo(400);
        assertThat(admin.request("POST", documentsPath, "{}", true).statusCode()).isEqualTo(405);
        assertThat(admin.request("GET", "/api/nonexistent", null, false).statusCode())
                .isEqualTo(404);
        var oldTasks =
                json.readTree(
                                admin.request(
                                                "GET",
                                                "/api/conversations/" + first + "/tasks?page=2",
                                                null,
                                                false)
                                        .body())
                        .path("items");
        assertThat(oldTasks.toString()).contains(id, "publishedVersion");
        var originalMessages =
                json.readTree(
                                admin.request(
                                                "GET",
                                                "/api/conversations/" + first + "/messages",
                                                null,
                                                false)
                                        .body())
                        .path("items");
        assertThat(originalMessages.get(0).path("publishedVersion").isNull()).isTrue();
        var replyVersion = originalMessages.get(1).path("publishedVersion");
        assertThat(replyVersion.path("versionId").asString()).isEqualTo(id);
        assertThat(replyVersion.path("title").asString())
                .isEqualTo(version.path("title").asString());
        assertThat(replyVersion.path("versionNumber").asInt()).isEqualTo(1);

        String workerId = created.path("user").path("id").asString();
        admin.request(
                "PUT",
                "/api/admin/users/" + workerId + "/model-access",
                json.writeValueAsString(Map.of("modelIds", List.of(model))),
                true);
        admin.request("PUT", "/api/admin/users/" + workerId + "/budget", "{\"limit\":\"5\"}", true);
        preparedGate = new java.util.concurrent.CountDownLatch(1);
        finishGate = reactor.core.publisher.Sinks.empty();
        String inFlight = start(ordinary, own, model, null, "gated administrator recovery");
        try {
            assertThat(preparedGate.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            String budget = ordinary.request("GET", "/api/budget", null, false).body();
            assertThat(json.readTree(budget).path("reserved").asString()).isNotEqualTo("0.000000");
            var workspace =
                    java.nio.file.Path.of(
                            "target/document-revision-files/document-workspaces", inFlight);
            assertThat(workspace).exists();
            recoverAdministrator();
            assertThat(admin.request("GET", "/api/auth/me", null, false).statusCode())
                    .isEqualTo(401);
            assertThat(workspace).exists();
            assertThat(ordinary.request("GET", "/api/budget", null, false).body())
                    .isEqualTo(budget);
            assertThat(ordinary.request("GET", "/api/tasks/" + inFlight, null, false).body())
                    .contains("RUNNING");
            assertThat(
                            db.queryForObject(
                                    "SELECT COUNT(*) FROM model_calls WHERE task_id=? AND status='OPEN'",
                                    Integer.class,
                                    inFlight))
                    .isPositive();
        } finally {
            finishGate.tryEmitEmpty();
        }
        await(ordinary, inFlight);
        assertThat(
                        json.readTree(ordinary.request("GET", "/api/budget", null, false).body())
                                .path("reserved")
                                .asString())
                .isEqualTo("0.000000");
        String truncated = conversation(ordinary);
        String retryTask = start(ordinary, truncated, model, null, "截断后重试");
        await(ordinary, retryTask);
        var retryParts =
                json.readTree(
                                ordinary.request("GET", "/api/tasks/" + retryTask, null, false)
                                        .body())
                        .path("partsSnapshot")
                        .path("parts");
        assertThat(
                        retryParts
                                .valueStream()
                                .filter(part -> "tool".equals(part.path("kind").asString()))
                                .count())
                .isEqualTo(1);
        assertThat(
                        retryParts
                                .valueStream()
                                .filter(part -> part.hasNonNull("tool"))
                                .map(part -> part.path("tool").path("callId").asString())
                                .toList())
                .containsExactly("draft-retry");
        for (int subscriber = 0; subscriber < 2; subscriber++) {
            var stream =
                    ordinary.request("GET", "/api/tasks/" + retryTask + "/ag-ui", null, false)
                            .body();
            var events =
                    stream.lines()
                            .filter(line -> line.startsWith("data:"))
                            .map(line -> json.readTree(line.substring(5)))
                            .toList();
            assertThat(
                            events.stream()
                                    .filter(
                                            e ->
                                                    "iwork.parts_snapshot"
                                                            .equals(e.path("name").asString()))
                                    .map(e -> e.path("value").path("parts"))
                                    .toList())
                    .containsExactly(retryParts);
            assertThat(
                            events.stream()
                                    .filter(e -> "RUN_FINISHED".equals(e.path("type").asString()))
                                    .count())
                    .isOne();
        }
        int originalPort = port;
        try (var socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        var child = startFixture();
        String interrupted;
        try {
            interrupted = start(ordinary, truncated, model, null, "gated crash before publish");
            org.awaitility.Awaitility.await()
                    .atMost(java.time.Duration.ofSeconds(10))
                    .until(
                            () ->
                                    db.queryForObject(
                                                    "SELECT COUNT(*) FROM document_drafts WHERE task_id=?",
                                                    Integer.class,
                                                    interrupted)
                                            == 1);
        } finally {
            child.destroyForcibly().waitFor();
        }
        child = startFixture();
        try {
            assertThat(ordinary.request("GET", "/api/tasks/" + interrupted, null, false).body())
                    .contains("INTERRUPTED");
            var subsequent = start(ordinary, truncated, model, null, "核对上次写入并生成新文档");
            await(ordinary, subsequent);
            var retriedDocuments =
                    json.readTree(
                                    ordinary.request(
                                                    "GET",
                                                    "/api/conversations/"
                                                            + truncated
                                                            + "/documents",
                                                    null,
                                                    false)
                                            .body())
                            .path("items");
            assertThat(
                            retriedDocuments
                                    .valueStream()
                                    .map(d -> d.path("taskId").asString())
                                    .toList())
                    .containsExactlyInAnyOrder(retryTask, subsequent);
            assertThat(retriedDocuments.get(0).path("title").asString()).isEqualTo("项目计划");
        } finally {
            child.destroyForcibly().waitFor();
            port = originalPort;
        }
        verifyOverflowRecovery(ordinary, workerId, model);
    }

    public static void main(String[] args) {
        new org.springframework.boot.SpringApplication(
                        io.iwork.IWorkApplication.class, ProviderConfiguration.class)
                .run(args);
    }

    private Process startFixture() throws Exception {
        var launcher =
                new ProcessBuilder(
                        java.nio.file.Path.of(System.getProperty("java.home"), "bin", "java")
                                .toString(),
                        "-cp",
                        System.getProperty("java.class.path"),
                        DocumentRevisionTest.class.getName());
        var env = launcher.environment();
        env.put("SERVER_PORT", Integer.toString(port));
        env.put("SPRING_DATASOURCE_URL", MYSQL.getJdbcUrl());
        env.put("SPRING_DATASOURCE_USERNAME", MYSQL.getUsername());
        env.put("SPRING_DATASOURCE_PASSWORD", MYSQL.getPassword());
        env.put("IWORK_REDIS_HOST", REDIS.getHost());
        env.put("IWORK_REDIS_PORT", REDIS.getMappedPort(6379).toString());
        env.put("IWORK_COOKIE_SECURE", "false");
        env.put("IWORK_FILES_DIRECTORY", "target/document-revision-files");
        env.put(
                "IWORK_MODEL_MASTER_KEY",
                ApiTestResponse.MODEL_MASTER_KEY_PROPERTY.split("=", 2)[1]);
        var child =
                launcher.redirectErrorStream(true)
                        .redirectOutput(
                                ProcessBuilder.Redirect.appendTo(
                                        java.nio.file.Path.of(
                                                        "target",
                                                        "context-restart-" + port + ".log")
                                                .toFile()))
                        .start();
        try {
            var browser = new Browser();
            org.awaitility.Awaitility.await()
                    .atMost(java.time.Duration.ofSeconds(30))
                    .ignoreExceptions()
                    .until(
                            () ->
                                    browser.request(
                                                            "GET",
                                                            "/actuator/health/readiness",
                                                            null,
                                                            false)
                                                    .statusCode()
                                            == 200);
            return child;
        } catch (Throwable failure) {
            child.destroyForcibly().waitFor();
            throw failure;
        }
    }

    private void verifyOverflowRecovery(Browser ordinary, String workerId, String model)
            throws Exception {
        for (String fault : List.of("SSE error", "SSE finish", "persistent")) {
            boolean persistent = fault.equals("persistent");
            String cid = conversation(ordinary);
            String task = start(ordinary, cid, model, null, fault + " overflow fixture");
            await(ordinary, task, persistent ? "FAILED" : "COMPLETED");
            assertThat(
                            db.queryForList(
                                    "SELECT purpose FROM model_calls WHERE task_id=?",
                                    String.class,
                                    task))
                    .containsExactlyInAnyOrder("MAIN", "MAIN", "SUMMARY", "OVERFLOW");
            var snapshot =
                    json.readTree(ordinary.request("GET", "/api/tasks/" + task, null, false).body())
                            .path("partsSnapshot")
                            .path("parts");
            assertThat(snapshot.valueStream().filter(part -> part.hasNonNull("tool")).count())
                    .isOne();
            if (!persistent) {
                assertThat(
                                snapshot.valueStream()
                                        .filter(part -> "text".equals(part.path("kind").asString()))
                                        .map(part -> part.path("text").asString())
                                        .collect(java.util.stream.Collectors.joining()))
                        .isEqualTo("文档已准备");
            }
            var documents =
                    json.readTree(
                                    ordinary.request(
                                                    "GET",
                                                    "/api/conversations/" + cid + "/documents",
                                                    null,
                                                    false)
                                            .body())
                            .path("items");
            assertThat(documents.size()).isEqualTo(persistent ? 0 : 1);
        }
        for (boolean revoke : List.of(false, true)) {
            preparedGate = new java.util.concurrent.CountDownLatch(1);
            finishGate = reactor.core.publisher.Sinks.empty();
            String task =
                    start(ordinary, conversation(ordinary), model, null, "hold overflow fixture");
            try {
                assertThat(preparedGate.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                if (revoke)
                    db.update(
                            "DELETE FROM model_access WHERE user_id=? AND model_id=?",
                            workerId,
                            model);
                else
                    assertThat(
                                    ordinary.request(
                                                    "POST",
                                                    "/api/tasks/" + task + "/cancel",
                                                    "{}",
                                                    true)
                                            .statusCode())
                            .isBetween(200, 299);
            } finally {
                finishGate.tryEmitEmpty();
            }
            await(ordinary, task, revoke ? "FAILED" : "CANCELLED");
            assertThat(
                            db.queryForList(
                                    "SELECT purpose FROM model_calls WHERE task_id=?",
                                    String.class,
                                    task))
                    .containsExactlyInAnyOrder("MAIN", "MAIN", "SUMMARY");
        }
    }

    private void recoverAdministrator() throws Exception {
        var file =
                java.nio.file.Files.createTempFile(
                        java.nio.file.Path.of("target"),
                        "recover-",
                        ".secret",
                        java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                                java.nio.file.attribute.PosixFilePermissions.fromString(
                                        "rw-------")));
        try {
            java.nio.file.Files.writeString(file, "Recovered-test-password-18");
            var command = new ArrayList<String>();
            command.add(
                    java.nio.file.Path.of(System.getProperty("java.home"), "bin", "java")
                            .toString());
            // The recovery JVM exits before this test JVM writes its coverage data.
            java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments().stream()
                    .filter(
                            argument ->
                                    argument.startsWith("-javaagent:")
                                            && argument.contains("org.jacoco.agent"))
                    .forEach(command::add);
            command.addAll(
                    List.of(
                            "-cp",
                            System.getProperty("java.class.path"),
                            "io.iwork.IWorkApplication",
                            "--recover-admin"));
            var process = new ProcessBuilder(command).redirectErrorStream(true).inheritIO();
            process.environment()
                    .put("IWORK_RECOVERY_PASSWORD_FILE", file.toAbsolutePath().toString());
            process.environment().put("SPRING_DATASOURCE_URL", MYSQL.getJdbcUrl());
            process.environment().put("SPRING_DATASOURCE_USERNAME", MYSQL.getUsername());
            process.environment().put("SPRING_DATASOURCE_PASSWORD", MYSQL.getPassword());
            process.environment().put("IWORK_BOOTSTRAP_USERNAME", "admin");
            var child = process.start();
            try {
                assertThat(child.waitFor(20, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                assertThat(child.exitValue()).isZero();
            } finally {
                if (child.isAlive()) child.destroyForcibly();
            }
        } finally {
            java.nio.file.Files.deleteIfExists(file);
        }
    }

    private void verifyRemovedRevisionDoesNotLinkSource(
            Browser browser, String model, String source) throws Exception {
        String conversation = conversation(browser);
        String path = "/api/conversations/" + conversation;
        preparedGate = new java.util.concurrent.CountDownLatch(1);
        finishGate = reactor.core.publisher.Sinks.empty();
        String active = start(browser, conversation, model, null, "gated new document");
        try {
            assertThat(preparedGate.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            var response =
                    browser.submitRun(
                            conversation,
                            json.writeValueAsString(
                                    Map.of(
                                            "requestId",
                                            "remove-queued-revision",
                                            "modelId",
                                            model,
                                            "message",
                                            "补充项目计划",
                                            "outputMode",
                                            "DOCUMENT",
                                            "baseVersionId",
                                            source)));
            assertThat(response.statusCode()).isEqualTo(200);
            var queued = json.readTree(response.body());
            assertThat(queued.path("status").asString()).isEqualTo("QUEUED");
            assertThat(browser.request("GET", path + "/documents", null, false).body())
                    .contains(source);
            assertThat(
                            browser.request(
                                            "DELETE",
                                            path + "/tasks/queue/" + queued.path("id").asString(),
                                            null,
                                            true)
                                    .statusCode())
                    .isEqualTo(204);
            var documents = browser.request("GET", path + "/documents", null, false);
            assertThat(documents.statusCode()).isEqualTo(200);
            var items = json.readTree(documents.body()).path("items");
            assertThat(items.isArray()).isTrue();
            assertThat(items.size()).isZero();
        } finally {
            finishGate.tryEmitEmpty();
        }
        await(browser, active);
    }

    String conversation(Browser browser) throws Exception {
        return json.readTree(browser.request("POST", "/api/conversations", "{}", true).body())
                .path("id")
                .asString();
    }

    String start(Browser browser, String cid, String model, String base) throws Exception {
        return start(browser, cid, model, base, "请生成或补充项目计划");
    }

    String start(Browser browser, String cid, String model, String base, String message)
            throws Exception {
        var input =
                new HashMap<String, Object>(
                        Map.of(
                                "requestId",
                                UUID.randomUUID().toString(),
                                "modelId",
                                model,
                                "message",
                                message,
                                "outputMode",
                                "DOCUMENT"));
        if (base != null) input.put("baseVersionId", base);
        var response = browser.submitRun(cid, json.writeValueAsString(input));
        assertThat(response.statusCode()).describedAs(response.body()).isEqualTo(200);
        return json.readTree(response.body()).path("id").asString();
    }

    void await(Browser browser, String id) throws Exception {
        await(browser, id, "COMPLETED");
    }

    void await(Browser browser, String id, String expected) throws Exception {
        for (int i = 0; i < 200; i++) {
            var state =
                    json.readTree(browser.request("GET", "/api/tasks/" + id, null, false).body());
            if (state.path("executionState").asString().equals("STOPPED")) {
                assertThat(state.path("status").asString())
                        .describedAs(state.toString())
                        .isEqualTo(expected);
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Task did not finish");
    }
}
