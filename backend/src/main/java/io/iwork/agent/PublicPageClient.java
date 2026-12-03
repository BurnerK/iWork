package io.iwork.agent;

import java.io.IOException;
import java.net.*;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import javax.net.ssl.*;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import org.springframework.security.web.util.matcher.IpAddressMatcher;

final class PublicPageClient extends HttpClient {
    private final Set<okhttp3.HttpUrl> internalOrigins;
    private final OkHttpClient internalTransport;
    private final List<IpAddressMatcher> internalNetworks;

    PublicPageClient() {
        this(
                System.getenv().getOrDefault("IWORK_FETCH_INTERNAL_ORIGINS", ""),
                System.getenv().getOrDefault("IWORK_FETCH_INTERNAL_NETWORKS", ""));
    }

    PublicPageClient(String origins, String networks) {
        internalNetworks =
                Arrays.stream(networks.split(","))
                        .map(String::strip)
                        .filter(s -> !s.isEmpty())
                        .map(
                                s -> {
                                    if (!s.matches("[0-9a-fA-F:.]+/[0-9]+"))
                                        throw new IllegalArgumentException("内网范围须为 CIDR 网段");
                                    return new IpAddressMatcher(s);
                                })
                        .toList();
        var approved = new HashSet<okhttp3.HttpUrl>();
        for (String entry : origins.split(",")) {
            if (entry.isBlank()) continue;
            var origin = okhttp3.HttpUrl.parse(entry.strip());
            if (origin == null
                    || !origin.equals(origin.resolve("/"))
                    || !origin.username().isEmpty()
                    || !origin.password().isEmpty()
                    || origin.host().contains("*"))
                throw new IllegalArgumentException(
                        "IWORK_FETCH_INTERNAL_ORIGINS 须填写完整 HTTP(S) 来源，不含路径或账号");
            approved.add(origin);
        }
        internalOrigins = Set.copyOf(approved);
        internalTransport = transport.newBuilder().dns(host -> resolve(host, true)).build();
    }

    private List<InetAddress> resolve(String host, boolean approved) throws UnknownHostException {
        var addresses = List.of(InetAddress.getAllByName(host));
        for (var address : addresses) requireAllowed(address, approved);
        return addresses;
    }

    void requireAllowed(InetAddress address, boolean approved) throws UnknownHostException {
        byte[] b = address.getAddress();
        boolean networkAllowed =
                internalNetworks.stream().anyMatch(n -> n.matches(address.getHostAddress()));
        if ((approved || networkAllowed)
                && (address.isSiteLocalAddress() && address instanceof Inet4Address
                        || b.length == 16 && (b[0] & 0xfe) == 0xfc
                        || b.length == 4 && (b[0] & 255) == 198 && (b[1] & 0xfe) == 18)) return;
        requirePublic(address);
    }

    boolean approves(okhttp3.HttpUrl url) {
        return internalOrigins.contains(url.resolve("/"));
    }

    private final OkHttpClient transport =
            new OkHttpClient.Builder()
                    .proxy(Proxy.NO_PROXY)
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .retryOnConnectionFailure(false)
                    .callTimeout(Duration.ofSeconds(30))
                    .dns(host -> resolve(host, false))
                    .build();

    private static final List<IpAddressMatcher> RESERVED =
            java.util.stream.Stream.of(
                            "0.0.0.0/8",
                            "10.0.0.0/8",
                            "100.64.0.0/10",
                            "127.0.0.0/8",
                            "169.254.0.0/16",
                            "172.16.0.0/12",
                            "192.0.0.0/24",
                            "192.0.2.0/24",
                            "192.88.99.0/24",
                            "192.168.0.0/16",
                            "198.18.0.0/15",
                            "198.51.100.0/24",
                            "203.0.113.0/24",
                            "224.0.0.0/4",
                            "240.0.0.0/4",
                            "2001::/23",
                            "2001:db8::/32",
                            "2002::/16",
                            "3fff::/20")
                    .map(IpAddressMatcher::new)
                    .toList();
    private static final IpAddressMatcher GLOBAL_V6 = new IpAddressMatcher("2000::/3");

    static void requirePublic(InetAddress address) throws UnknownHostException {
        String ip = address.getHostAddress();
        if ((address instanceof Inet6Address && !GLOBAL_V6.matches(ip))
                || RESERVED.stream().anyMatch(range -> range.matches(ip)))
            throw new UnknownHostException("仅允许读取公网地址");
        try {
            if (NetworkInterface.getByInetAddress(address) != null)
                throw new UnknownHostException("仅允许读取公网地址");
        } catch (SocketException failure) {
            throw new UnknownHostException("无法核验网页地址");
        }
    }

    private record Reply<T>(HttpRequest request, int statusCode, HttpHeaders headers, T body)
            implements HttpResponse<T>, HttpResponse.ResponseInfo {
        public URI uri() {
            return request.uri();
        }

        public Version version() {
            return Version.HTTP_1_1;
        }

        public Optional<HttpResponse<T>> previousResponse() {
            return Optional.empty();
        }

        public Optional<SSLSession> sslSession() {
            return Optional.empty();
        }
    }

    @Override
    public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
            throws IOException, InterruptedException {
        var outgoing = new Request.Builder().url(request.uri().toURL());
        request.headers()
                .map()
                .forEach(
                        (name, values) -> values.forEach(value -> outgoing.addHeader(name, value)));
        var target = outgoing.build();
        boolean approved = approves(target.url());
        var call = (approved ? internalTransport : transport).newCall(target);
        String host = call.request().url().host();
        if (host.contains(":") || host.matches("[0-9.]+"))
            requireAllowed(InetAddress.getByName(host), approved);
        try (var response = call.execute()) {
            if (!response.isSuccessful()) throw WebReadFailure.http("网页", response.code());
            var bytes = response.body().byteStream().readNBytes(4 * 1024 * 1024 + 1);
            if (bytes.length > 4 * 1024 * 1024) throw new IOException("网页响应过大");
            var headers = HttpHeaders.of(response.headers().toMultimap(), (n, v) -> true);
            var subscriber = handler.apply(new Reply<>(request, response.code(), headers, null));
            try (var publisher = new SubmissionPublisher<List<ByteBuffer>>()) {
                publisher.subscribe(subscriber);
                publisher.submit(List.of(ByteBuffer.wrap(bytes)));
            }
            try {
                return new Reply<>(
                        request,
                        response.code(),
                        headers,
                        subscriber.getBody().toCompletableFuture().get());
            } catch (ExecutionException e) {
                throw new IOException("网页解码失败", e);
            }
        }
    }

    public Optional<CookieHandler> cookieHandler() {
        return Optional.empty();
    }

    public Optional<Duration> connectTimeout() {
        return Optional.of(Duration.ofMillis(transport.connectTimeoutMillis()));
    }

    public Redirect followRedirects() {
        return Redirect.NEVER;
    }

    public Optional<ProxySelector> proxy() {
        return Optional.empty();
    }

    public SSLContext sslContext() {
        try {
            return SSLContext.getDefault();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public SSLParameters sslParameters() {
        return sslContext().getDefaultSSLParameters();
    }

    public Optional<Authenticator> authenticator() {
        return Optional.empty();
    }

    public Version version() {
        return Version.HTTP_1_1;
    }

    public Optional<Executor> executor() {
        return Optional.empty();
    }

    public <T> CompletableFuture<HttpResponse<T>> sendAsync(
            HttpRequest r, HttpResponse.BodyHandler<T> h) {
        throw new UnsupportedOperationException();
    }

    public <T> CompletableFuture<HttpResponse<T>> sendAsync(
            HttpRequest r, HttpResponse.BodyHandler<T> h, HttpResponse.PushPromiseHandler<T> p) {
        throw new UnsupportedOperationException();
    }
}
