package com.datasophon.common.http;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class JdkHttpClients {

    // Timeouts come from service configuration. Authentication is always scoped to a request.
    private static final Map<Integer, HttpClient> CLIENTS = new ConcurrentHashMap<>();

    private JdkHttpClients() {
    }

    public static HttpClient client(int connectTimeoutMs) {
        return CLIENTS.computeIfAbsent(connectTimeoutMs, timeout -> HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(timeout))
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build());
    }

    public static HttpRequest.Builder request(String url, int timeoutMs) {
        try {
            return HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofMillis(timeoutMs));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid HTTP endpoint or timeout");
        }
    }

    public static HttpRequest.Builder basicAuth(HttpRequest.Builder request, String user, String password) {
        byte[] credentials = (user + ":" + password).getBytes(StandardCharsets.UTF_8);
        return request.setHeader("Authorization", "Basic " + Base64.getEncoder().encodeToString(credentials));
    }

    public static Response send(HttpRequest request, int connectTimeoutMs) throws IOException {
        Duration timeout = request.timeout().orElseThrow();
        try {
            var response = client(connectTimeoutMs).send(request, HttpResponse.BodyHandlers.ofInputStream());
            return new Response(response.statusCode(), response.headers(), new ReadTimeoutInputStream(response.body(), timeout));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("HTTP request interrupted");
        } catch (HttpTimeoutException e) {
            throw new HttpTimeoutException("HTTP request timed out");
        } catch (IOException e) {
            throw new IOException("HTTP transport failed (" + e.getClass().getSimpleName() + ")");
        }
    }

    /** Follow GET redirects only. Drop all caller headers on the first change of origin. */
    public static Response download(HttpRequest request, int connectTimeoutMs) throws IOException {
        if (!"GET".equals(request.method())) {
            throw new IllegalArgumentException("Expected GET");
        }
        int redirects = 0;
        while (true) {
            Response response = send(request, connectTimeoutMs);
            int status = response.statusCode();
            if (status != 301 && status != 302 && status != 303 && status != 307 && status != 308) {
                return response;
            }
            try (response) {
                if (redirects++ >= 20) {
                    throw new IOException("Too many HTTP redirects");
                }
                URI source = request.uri();
                URI target = source.resolve(response.headers().firstValue("Location").orElseThrow(() -> new HttpStatusException(status)));
                if (target.getRawUserInfo() != null || ("https".equalsIgnoreCase(source.getScheme()) && !"https".equalsIgnoreCase(target.getScheme()))) {
                    throw new IOException("Unsafe HTTP redirect");
                }
                boolean sameOrigin = source.getScheme().equalsIgnoreCase(target.getScheme()) && source.getRawAuthority().equalsIgnoreCase(target.getRawAuthority());
                request = HttpRequest.newBuilder(request, (key, value) -> sameOrigin).uri(target).build();
            } catch (IllegalArgumentException e) {
                throw new IOException("Invalid HTTP redirect");
            }
        }
    }

    public static final class Response implements Closeable {

        private final int statusCode;
        private final HttpHeaders headers;
        private final InputStream body;

        private Response(int statusCode, HttpHeaders headers, InputStream body) {
            this.statusCode = statusCode;
            this.headers = headers;
            this.body = body;
        }

        public int statusCode() {
            return statusCode;
        }

        public HttpHeaders headers() {
            return headers;
        }

        public InputStream body() {
            return body;
        }

        public void requireSuccess() throws HttpStatusException {
            if (statusCode < 200 || statusCode >= 300) {
                throw new HttpStatusException(statusCode);
            }
        }

        public void requireStatus(int expected) throws HttpStatusException {
            if (statusCode != expected) {
                throw new HttpStatusException(statusCode);
            }
        }

        public String text() throws IOException {
            return new String(body.readAllBytes(), StandardCharsets.UTF_8);
        }

        @Override
        public void close() throws IOException {
            body.close();
        }
    }
}
