package com.datasophon.api.utils.task;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mockStatic;

import com.datasophon.common.model.uni.NexusUri;
import com.datasophon.common.utils.NexusFileUtils;
import com.datasophon.common.utils.PathUtils;
import com.datasophon.common.utils.nexus.NexusFacade;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;

import com.sun.net.httpserver.HttpServer;

@SuppressWarnings("deprecation")
class NexusUtilsTaskTest {

    @TempDir
    Path directory;

    private HttpServer server;
    private MockedStatic<NexusFacade> facade;
    private final List<String> uploads = new CopyOnWriteArrayList<>();

    @BeforeEach
    void startNexus() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/service/rest/v1/search/assets", exchange -> {
            try (exchange) {
                byte[] response = "{\"items\":[]}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.createContext("/service/rest/internal/ui/upload/raw", exchange -> {
            try (exchange) {
                uploads.add(exchange.getRequestMethod() + " " + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                exchange.sendResponseHeaders(200, -1);
            }
        });
        server.start();
        var uri = new NexusUri();
        uri.setUri("http://127.0.0.1:" + server.getAddress().getPort());
        uri.setUser("uploader");
        uri.setPassword(UUID.randomUUID().toString());
        facade = mockStatic(NexusFacade.class);
        facade.when(NexusFacade::getNexusUri).thenReturn(uri);
        facade.when(NexusFacade::getRawRepoClient).thenCallRealMethod();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
        facade.close();
    }

    @Test
    void uploadPackage() throws Exception {
        Path file = Files.writeString(directory.resolve("app.tar.gz"), "package-data");
        assertThat(NexusFileUtils.uploadFileToRawRepo("/packages/", file.toFile()).isSuccess()).isTrue();
        assertThat(uploads).singleElement().asString().startsWith("POST ").contains("filename=\"app.tar.gz\"", "package-data", "\r\n/packages\r\n");
    }

    @Test
    void uploadMetadataTree() throws Exception {
        Path root = Files.createDirectory(directory.resolve("meta"));
        Path service = Files.createDirectories(root.resolve("DDP/DS"));
        Files.writeString(service.resolve("service_ddl.json"), "{\"name\":\"DS\"}");
        Files.writeString(root.resolve("index.txt"), "root-data");
        try (var paths = Files.walk(root)) {
            for (Path file : paths.filter(Files::isRegularFile).toList()) {
                String relative = PathUtils.relative(file.getParent().toFile(), root.toString());
                String path = PathUtils.unixStyle(root.getFileName() + "/" + relative);
                assertThat(NexusFileUtils.uploadFileToRawRepo(path, file.toFile()).isSuccess()).isTrue();
            }
        }
        assertThat(uploads).hasSize(2)
                .anySatisfy(body -> assertThat(body).contains("index.txt", "root-data", "\r\n/meta\r\n"))
                .anySatisfy(body -> assertThat(body).contains("service_ddl.json", "{\"name\":\"DS\"}", "\r\n/meta/DDP/DS\r\n"));
    }
}
