/*
 * MIT License
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package com.datasophon.api.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mockStatic;

import com.datasophon.api.exceptions.ServiceException;
import com.datasophon.common.utils.PropertyUtils;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;

class RustfsEndpointProviderTest {

    private record Reply(int status, String body) {
    }

    private record Request(String method, String path, Headers headers, int bytes) {
    }

    private final RustfsEndpointProvider provider = new RustfsEndpointProvider();
    private final String access = UUID.randomUUID().toString();
    private final String secret = UUID.randomUUID().toString();
    private final Queue<Reply> replies = new ConcurrentLinkedQueue<>();
    private final List<Request> requests = new CopyOnWriteArrayList<>();
    private MockedStatic<PropertyUtils> properties;
    private HttpServer server;
    private String endpoint;

    @BeforeEach
    void start() throws IOException {
        String previous = System.setProperty("commonPropertiesLocation", Path.of("..", "conf", "api.properties").toAbsolutePath().toString());
        try {
            properties = mockStatic(PropertyUtils.class);
        } finally {
            if (previous == null) {
                System.clearProperty("commonPropertiesLocation");
            } else {
                System.setProperty("commonPropertiesLocation", previous);
            }
        }
        properties.when(() -> PropertyUtils.getString("rustfs.access_key")).thenReturn(access);
        properties.when(() -> PropertyUtils.getString("rustfs.secret_key")).thenReturn(secret);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                requests.add(new Request(exchange.getRequestMethod(), exchange.getRequestURI().toASCIIString(),
                        exchange.getRequestHeaders(), exchange.getRequestBody().readAllBytes().length));
                Reply reply = replies.poll();
                if (reply == null) {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
                if (reply.status() == 0) {
                    return; // Simulate a dropped connection before the response headers.
                }
                byte[] body = reply.body().getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(reply.status(), body.length == 0 ? -1 : body.length);
                if (body.length > 0) {
                    exchange.getResponseBody().write(body);
                }
            }
        });
        server.start();
        endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void close() {
        if (server != null) {
            server.stop(0);
        }
        if (properties != null) {
            properties.close();
        }
    }

    @Test
    void signsEmptyPutWithDefaultRegion() throws Exception {
        replies.add(new Reply(200, ""));
        provider.ensureBucket(endpoint + "/prefix/", "otel-bootstrap", null);
        assertThat(requests).hasSize(1);
        assertSigned(requests.getFirst(), "PUT", "/prefix/otel-bootstrap", "us-east-1");
    }

    @Test
    void ownedBucketIsAlreadyReady() {
        replies.add(new Reply(409, "<Error><Code>BucketAlreadyOwnedByYou</Code></Error>"));
        provider.ensureBucket(endpoint, "otel-bootstrap", "");
        assertThat(requests).extracting(Request::method).containsExactly("PUT");
    }

    @Test
    void verifiesExistingBucketWithSignedHead() throws Exception {
        replies.add(new Reply(409, "<Code>BucketAlreadyExists</Code>"));
        replies.add(new Reply(200, ""));
        provider.ensureBucket(endpoint, "cluster.7", "eu-west-1");
        assertThat(requests).hasSize(2);
        assertSigned(requests.getFirst(), "PUT", "/cluster.7", "eu-west-1");
        assertSigned(requests.getLast(), "HEAD", "/cluster.7", "eu-west-1");
    }

    @Test
    void rejectsInaccessibleBucketWithoutRetry() {
        replies.add(new Reply(409, "BucketAlreadyExists"));
        replies.add(new Reply(403, ""));
        assertThat(failure(endpoint, "otel-bootstrap", 502)).contains("HEAD", "403");
        assertThat(requests).extracting(Request::method).containsExactly("PUT", "HEAD");
    }

    @Test
    void retryBudgetIsBoundedAndResponseBodyIsNotExposed() {
        for (int i = 0; i < 3; i++) {
            replies.add(new Reply(500, secret));
        }
        assertThat(failure(endpoint, "otel-bootstrap", 502)).contains("500");
        assertThat(requests).extracting(Request::method).containsExactly("PUT", "PUT", "PUT");
    }

    @Test
    void retriesThrottlingAndTimeouts() {
        replies.add(new Reply(429, ""));
        replies.add(new Reply(408, ""));
        replies.add(new Reply(204, ""));
        provider.ensureBucket(endpoint, "otel-bootstrap", "");
        assertThat(requests).hasSize(3);
    }

    @Test
    void networkFailureDuringHeadRetriesTheCheckOnly() {
        replies.add(new Reply(409, "BucketAlreadyExists"));
        replies.add(new Reply(0, ""));
        replies.add(new Reply(204, ""));
        provider.ensureBucket(endpoint, "otel-bootstrap", "us-east-1");
        assertThat(requests).extracting(Request::method).containsExactly("PUT", "HEAD", "HEAD");
    }

    @Test
    void unrecognizedConflictCannotDiscloseTheResponseOrGrantAccess() {
        replies.add(new Reply(409, secret));
        assertThat(failure(endpoint, "otel-bootstrap", 502)).contains("409");
        assertThat(requests).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"rustfs.access_key", "rustfs.secret_key"})
    void missingCredentialsNeverReachServer(String key) {
        properties.when(() -> PropertyUtils.getString(key)).thenReturn(key.equals("rustfs.access_key") ? null : "  ");
        assertThat(failure(endpoint, "otel-bootstrap", 400)).contains(key);
        assertThat(requests).isEmpty();
    }

    @Test
    void invalidBucketAndUnsafeEndpointsNeverReachServer() {
        for (String bucket : List.of("ab", "Invalid", "-bucket", "bucket.", "a".repeat(64), "one/two")) {
            failure(endpoint, bucket, 400);
        }
        for (String url : List.of("file:///tmp", "http://", "http://host:65536", endpoint + "?q=" + secret,
                endpoint + "#" + secret, endpoint.replace("://", "://user:" + secret + "@"))) {
            failure(url, "otel-bootstrap", 400);
        }
        assertThat(requests).isEmpty();
    }

    private String failure(String url, String bucket, int code) {
        var exception = assertThrows(ServiceException.class, () -> provider.ensureBucket(url, bucket, null));
        assertThat(exception.getCode()).isEqualTo(code);
        assertThat(exception.getMessage()).doesNotContain(secret);
        return exception.getMessage();
    }

    // Recompute the signature from the request the server actually received, including Host and port.
    private void assertSigned(Request request, String method, String path, String region) throws GeneralSecurityException {
        assertThat(request.method()).isEqualTo(method);
        assertThat(request.path()).isEqualTo(path);
        assertThat(request.bytes()).isZero();
        Headers headers = request.headers();
        String timestamp = headers.getFirst("x-amz-date");
        assertThat(timestamp).matches("[0-9]{8}T[0-9]{6}Z");
        String hash = headers.getFirst("x-amz-content-sha256");
        assertThat(hash).isEqualTo("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
        String signed = "host;x-amz-content-sha256;x-amz-date";
        String canonical = String.join("\n", method, path, "", "host:" + headers.getFirst("Host"),
                "x-amz-content-sha256:" + hash, "x-amz-date:" + timestamp, "", signed, hash);
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
        String scope = timestamp.substring(0, 8) + "/" + region + "/s3/aws4_request";
        byte[] key = ("AWS4" + secret).getBytes(StandardCharsets.UTF_8);
        Mac mac = Mac.getInstance("HmacSHA256");
        for (String part : scope.split("/")) {
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            key = mac.doFinal(part.getBytes(StandardCharsets.UTF_8));
        }
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        String payload = String.join("\n", "AWS4-HMAC-SHA256", timestamp, scope, digest);
        String signature = HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        assertThat(headers.getFirst("Authorization")).isEqualTo("AWS4-HMAC-SHA256 Credential=" + access + "/" + scope
                + ", SignedHeaders=" + signed + ", Signature=" + signature);
    }
}
