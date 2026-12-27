package com.datasophon.common.http;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mockStatic;

import com.datasophon.common.model.uni.NexusUri;
import com.datasophon.common.storage.MetaStorage;
import com.datasophon.common.storage.impl.NexusMetaStorage;
import com.datasophon.common.storage.vo.ServiceMetaItem;
import com.datasophon.common.utils.nexus.NexusFacade;
import com.datasophon.common.utils.nexus.client.HelmRepoClient;
import com.datasophon.common.utils.nexus.client.RawRepoClient;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

class NexusHttpClientTest {

    private HttpServer server;
    private MockedStatic<NexusFacade> facade;
    private final NexusUri uri = new NexusUri();

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        uri.setUri("http://127.0.0.1:" + server.getAddress().getPort());
        uri.setUser("client");
        uri.setPassword(UUID.randomUUID().toString());
        facade = mockStatic(NexusFacade.class);
        facade.when(NexusFacade::getNexusUri).thenReturn(uri);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
        facade.close();
    }

    private static void reply(HttpExchange exchange, int status, String body) throws IOException {
        try (exchange) {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    @Test
    void uploadStreamsMultipartAndDownloadMatchesSha256(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("release.bin");
        byte[] chunk = new byte[8192];
        new java.util.Random(24).nextBytes(chunk);
        var expected = MessageDigest.getInstance("SHA-256");
        try (var output = new DigestOutputStream(Files.newOutputStream(file), expected)) {
            for (int i = 0; i < 2048; i++) {
                output.write(chunk);
            }
        }
        byte[] digest = expected.digest();
        var captured = new AtomicReference<String>();
        Path upload = dir.resolve("multipart");
        String basic = "Basic " + Base64.getEncoder().encodeToString((uri.getUser() + ":" + uri.getPassword()).getBytes(StandardCharsets.UTF_8));
        server.createContext("/", exchange -> {
            if (!basic.equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                reply(exchange, 401, "missing");
            } else if (exchange.getRequestURI().getPath().equals("/service/rest/v1/search/assets")) {
                reply(exchange, 200, "{\"items\":[]}");
            } else if (exchange.getRequestMethod().equals("POST")) {
                captured.set(exchange.getRequestHeaders().getFirst("Content-Type"));
                long length = Files.copy(exchange.getRequestBody(), upload);
                reply(exchange, String.valueOf(length).equals(exchange.getRequestHeaders().getFirst("Content-Length")) ? 200 : 400, "uploaded");
            } else {
                try (exchange) {
                    exchange.sendResponseHeaders(200, Files.size(file));
                    Files.copy(file, exchange.getResponseBody());
                }
            }
        });
        var client = new RawRepoClient("raw");
        assertTrue(client.uploadFileToRawRepo("packages/", file.toFile()).isSuccess());
        assertTrue(captured.get().startsWith("multipart/form-data; boundary="));
        String boundary = captured.get().split("boundary=")[1];
        String prefix = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"asset0\"; filename=\"release.bin\"\r\nContent-Type: application/octet-stream\r\n\r\n";
        try (var input = Files.newInputStream(upload)) {
            assertEquals(prefix, new String(input.readNBytes(prefix.length()), StandardCharsets.UTF_8));
            for (int i = 0; i < 2048; i++) {
                assertEquals(chunk.length, input.readNBytes(chunk, 0, chunk.length));
                expected.update(chunk);
            }
            assertArrayEquals(digest, expected.digest());
            String suffix = new String(input.readNBytes(1024), StandardCharsets.UTF_8);
            assertTrue(suffix.contains("name=\"asset0.filename\""));
            assertTrue(suffix.contains("\r\n/packages\r\n"));
            assertTrue(suffix.endsWith("--" + boundary + "--\r\n"));
        }
        try (var output = new DigestOutputStream(Files.newOutputStream(dir.resolve("received")), expected)) {
            client.download("/release.bin", output);
            assertArrayEquals(digest, expected.digest());
            output.write(1); // Caller retains the stream.
        }
    }

    @Test
    void skipsRawUploadWhenRemoteChecksumMatches(@TempDir Path dir) throws Exception {
        Path file = Files.writeString(dir.resolve("artifact"), "abc");
        var calls = new CopyOnWriteArrayList<String>();
        server.createContext("/", exchange -> {
            calls.add(exchange.getRequestMethod());
            reply(exchange, 200, """
                    {"items":[{"id":"existing","checksum":{"md5":"900150983cd24fb0d6963f7d28e17f72"}}]}""");
        });

        var result = new RawRepoClient("raw").uploadFileToRawRepo("packages/", file.toFile());
        assertTrue(result.isSuccess());
        assertEquals(List.of("GET"), calls);
    }

    @Test
    void downloadKeepsStatusContractAndDiscardsErrorBodies() {
        server.createContext("/", exchange -> reply(exchange, Integer.parseInt(exchange.getRequestURI().getPath().substring(1)), uri.getPassword()));
        var client = new RawRepoClient("raw");
        assertThrows(FileNotFoundException.class, () -> client.downloadAsString("/404"));
        assertThrows(IllegalArgumentException.class, () -> client.downloadAsString("/401"));
        var error = assertThrows(IllegalStateException.class, () -> client.downloadAsString("/500"));
        assertEquals(500, ((HttpStatusException) error.getCause()).getStatusCode());
        assertFalse(error.getMessage().contains(uri.getPassword()));
    }

    @Test
    void ddlKeepsExactFailureStatusAndNeverReplaysAmbiguousPut() {
        var calls = new AtomicInteger();
        server.createContext("/", exchange -> {
            int call = calls.incrementAndGet();
            exchange.getRequestBody().transferTo(OutputStream.nullOutputStream());
            if (call == 4) {
                exchange.close();
            } else {
                reply(exchange, List.of(404, 409, 500).get(call - 1), uri.getPassword());
            }
        });
        var item = new ServiceMetaItem();
        item.setType(MetaStorage.PHYSICAL);
        item.setFramework("DDP");
        item.setServiceName("DS");
        var storage = new NexusMetaStorage();
        for (int code : List.of(404, 409, 500)) {
            var error = assertThrows(HttpStatusException.class, () -> storage.saveServiceDdl(item, "{}"));
            assertEquals(code, error.getStatusCode());
            assertFalse(error.getMessage().contains(uri.getPassword()));
        }
        assertThrows(IOException.class, () -> storage.saveServiceDdl(item, "{}"));
        assertEquals(4, calls.get());
    }

    @Test
    void replacesExistingTextAssetAndPreservesHelmPut(@TempDir Path dir) throws Exception {
        List<String> calls = new CopyOnWriteArrayList<>();
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            calls.add(exchange.getRequestMethod() + " " + path + " " + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            if ("GET".equals(exchange.getRequestMethod())) {
                reply(exchange, 200, "{\"items\":[{\"id\":\"old\"}]}");
            } else if ("DELETE".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
            } else {
                reply(exchange, 200, "saved");
            }
        });
        var result = new RawRepoClient("raw").uploadFileToRawRepo("meta", "a.txt", "调度");
        assertTrue(result.isSuccess());
        assertEquals("saved", result.getMessage());
        var chart = Files.writeString(dir.resolve("chart.tgz"), "chart");
        assertTrue(new HelmRepoClient("helm").uploadChartToHelmRepo(chart.toFile()).isSuccess());
        assertEquals(4, calls.size());
        assertEquals("DELETE /service/rest/v1/assets/old ", calls.get(1));
        assertTrue(calls.get(2).startsWith("POST /service/rest/internal/ui/upload/raw "));
        assertTrue(calls.get(2).contains("\r\n调度\r\n"));
        assertEquals("PUT /repository/helm/chart.tgz chart", calls.get(3));
    }

    @Test
    void paginationEncodesOpaqueTokensAndStopsAtTheLastPage() throws Exception {
        var requests = new CopyOnWriteArrayList<String>();
        server.createContext("/service/rest/v1/search", exchange -> {
            requests.add(exchange.getRequestURI().getRawQuery());
            reply(exchange, 200, requests.size() == 1
                    ? "{\"items\":[{\"name\":\"one\"}],\"continuationToken\":\"a+b/=x&y\"}"
                    : "{\"items\":[{\"name\":\"two\"}]}");
        });
        var items = new RawRepoClient("raw").listMatchedItem("raw", "/meta/*");
        String first = "repository=raw&name=/meta/*";
        assertEquals(List.of(first, first + "&continuationToken=a%2Bb%2F%3Dx%26y"), requests);
        assertEquals(List.of("one", "two"), items.stream().map(item -> item.getName()).toList());
    }
}
