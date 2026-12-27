package com.datasophon.common.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InterruptedIOException;
import java.net.InetSocketAddress;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

class JdkHttpClientsTest {

    private HttpServer server;
    private String base;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void readTimeoutStillAppliesAfterReceivingHeadersAndFirstByte() {
        CountDownLatch release = new CountDownLatch(1);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 2);
                exchange.getResponseBody().write(42);
                exchange.getResponseBody().flush();
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(4), () -> {
                var request = JdkHttpClients.request(base, 500).GET().build();
                try (var response = JdkHttpClients.send(request, 2_000)) {
                    assertEquals(42, response.body().read());
                    assertThrows(HttpTimeoutException.class, () -> response.body().read());
                }
            });
        } finally {
            release.countDown();
        }
    }

    @Test
    void statusAndInvalidEndpointDoNotEchoSecrets() {
        String token = UUID.randomUUID().toString();
        server.createContext("/", exchange -> {
            try (exchange) {
                byte[] echo = ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("X-Token", token);
                exchange.sendResponseHeaders(500, echo.length);
                exchange.getResponseBody().write(echo);
            }
        });
        var request = JdkHttpClients.request(base + "/?token=" + token, 2_000).header("Authorization", "Bearer " + token).build();
        assertSame(JdkHttpClients.client(2_000), JdkHttpClients.client(2_000));
        var error = assertThrows(HttpStatusException.class, () -> {
            try (var response = JdkHttpClients.send(request, 2_000)) {
                assertFalse(response.toString().contains(token));
                response.requireSuccess();
            }
        });
        assertEquals(500, error.getStatusCode());
        assertFalse(error.toString().contains(token));
        var badUrl = assertThrows(IllegalArgumentException.class, () -> JdkHttpClients.request(base + "/bad url?token=" + token, 2_000));
        assertFalse(badUrl.toString().contains(token));
    }

    @Test
    void preservesInterruptFlag() {
        var request = JdkHttpClients.request(base, 2_000).GET().build();
        Thread.currentThread().interrupt();
        try {
            assertThrows(InterruptedIOException.class, () -> JdkHttpClients.send(request, 2_000));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }
}
