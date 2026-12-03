package io.iwork.agent;

import io.iwork.conversation.TaskRunner;
import java.net.*;
import java.util.Set;

final class WebReadFailure extends TaskRunner.ToolFailure {
    final boolean temporary;

    WebReadFailure(String reason, boolean temporary) {
        super(reason);
        this.temporary = temporary;
    }

    static WebReadFailure http(String source, int status) {
        return new WebReadFailure(
                source + "返回 HTTP " + status,
                Set.of(408, 429, 500, 502, 503, 504).contains(status));
    }

    static WebReadFailure from(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof WebReadFailure failure) return failure;
            String reason = cause.getMessage();
            if (reason != null
                    && Set.of(
                                    "联网服务响应过大",
                                    "仅允许读取公网地址",
                                    "无法核验网页地址",
                                    "网页响应过大",
                                    "网页解码失败",
                                    "请输入有效网页地址",
                                    "仅支持无账号信息的 HTTP(S) 网页",
                                    "读取服务未返回网页正文",
                                    "联网服务已中止")
                            .contains(reason)) return new WebReadFailure(reason, false);
            if (cause instanceof javax.net.ssl.SSLException)
                return new WebReadFailure("TLS 安全连接失败", false);
            if (cause instanceof UnknownHostException
                    || cause instanceof java.nio.channels.UnresolvedAddressException)
                return new WebReadFailure("域名解析失败", false);
            if (cause instanceof java.io.InterruptedIOException
                    || cause instanceof java.net.http.HttpTimeoutException)
                return new WebReadFailure("连接或读取超时", true);
            if (cause instanceof SocketException && cause.getCause() == null)
                return new WebReadFailure("网络连接失败", true);
        }
        return new WebReadFailure("网页读取服务通信异常", false);
    }
}
