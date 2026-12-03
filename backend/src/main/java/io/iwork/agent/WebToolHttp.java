package io.iwork.agent;

import java.net.http.*;
import java.time.Duration;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

final class WebToolHttp {
    private static final HttpClient client =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    static JsonNode send(ObjectMapper json, HttpRequest request) {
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
                                                                            "联网服务响应过大");
                                                                bytes.writeBytes(data);
                                                            })));
            if (response.statusCode() / 100 != 2)
                throw WebReadFailure.http("联网服务", response.statusCode());
            return json.readTree(bytes.toByteArray());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("联网服务已中止");
        } catch (java.io.IOException e) {
            throw WebReadFailure.from(e);
        } catch (tools.jackson.core.JacksonException e) {
            throw new WebReadFailure("联网服务响应格式错误", false);
        }
    }
}
