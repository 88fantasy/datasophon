package com.datasophon.api.service.tmpfile.comp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.datasophon.api.dto.download.DownloadTaskDTO;
import com.datasophon.api.vo.extrepo.DownloadProgressVO;
import com.datasophon.common.http.HttpStatusException;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import com.sun.net.httpserver.HttpServer;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

class HttpFileDownloaderTest {

    @TempDir
    Path directory;

    private final HttpFileDownloader downloader = new HttpFileDownloader();
    private final String secret = UUID.randomUUID().toString();
    private HttpServer server;
    private String url;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        url = "http://user:" + secret + "%3Aend@127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void preservesRawQueryProgressAndContentTypeWithoutLoggingCredentials() throws Exception {
        var log = (Logger) LoggerFactory.getLogger(HttpFileDownloader.class);
        var capture = new ListAppender<ILoggingEvent>();
        capture.start();
        log.addAppender(capture);
        var basic = "Basic " + Base64.getEncoder().encodeToString(("user:" + secret + ":end").getBytes(StandardCharsets.UTF_8));
        var query = new AtomicReference<String>();
        byte[] content = "下载内容".getBytes(StandardCharsets.UTF_8);
        server.createContext("/start", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set("Location", "/file?name=a%2Bb%26c&token=" + secret);
                exchange.sendResponseHeaders(307, -1);
            }
        });
        server.createContext("/", exchange -> {
            try (exchange) {
                if (!basic.equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    exchange.sendResponseHeaders(401, -1);
                    return;
                }
                query.set(exchange.getRequestURI().getRawQuery());
                exchange.getResponseHeaders().set("Content-Type", "application/x-tar");
                exchange.sendResponseHeaders(200, content.length);
                exchange.getResponseBody().write(content);
            }
        });
        try {
            var progress = new DownloadProgressVO("sample");
            Path file = directory.resolve("download.tar");
            downloader.download(url + "/start?token=" + secret, file.toFile(), progress);
            assertThat(Files.readAllBytes(file)).isEqualTo(content);
            assertThat(progress.getTotal()).isEqualTo(content.length);
            assertThat(progress.getDownloaded()).isEqualTo(content.length);
            assertThat(progress.getContentType()).isEqualTo("application/x-tar");
            assertThat(query.get().equals("name=a%2Bb%26c&token=" + secret)).isTrue();
            assertThat(capture.list).isNotEmpty().allMatch(event -> !event.getFormattedMessage().contains(secret) && !event.getFormattedMessage().contains(basic));

            var cancelled = new DownloadProgressVO("cancelled");
            cancelled.setCancel(true);
            downloader.download(url + "/file", directory.resolve("cancelled").toFile(), cancelled);
            assertThat(cancelled.getState()).isEqualTo(-2);
            assertThat(cancelled.getDownloaded()).isZero();
        } finally {
            log.detachAppender(capture);
            capture.stop();
        }
    }

    @Test
    void redirectToAnotherPortDropsBasicAndDoesNotOverwriteOnFailure() throws Exception {
        var other = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        other.createContext("/", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(exchange.getRequestHeaders().containsKey("Authorization") ? 403 : 409, -1);
            }
        });
        other.start();
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set("Location", "http://127.0.0.1:" + other.getAddress().getPort() + "/other");
                exchange.sendResponseHeaders(302, -1);
            }
        });
        try {
            Path dest = Files.writeString(directory.resolve("original"), "safe");
            assertThatThrownBy(() -> downloader.download(url, dest.toFile(), new DownloadProgressVO()))
                    .isInstanceOf(HttpStatusException.class).hasMessage("Unexpected HTTP status 409");
            assertThat(Files.readString(dest)).isEqualTo("safe");
        } finally {
            other.stop(0);
        }
    }

    @Test
    void malformedUrlsAreNotIncludedInExceptions() {
        DownloadTaskDTO dto = new DownloadTaskDTO();
        dto.setUrl(url + "/bad path");
        assertThatThrownBy(() -> downloader.determineFileName(dto)).hasMessage("从 URL 解析文件名错误").hasNoCause();
        assertThatThrownBy(() -> downloader.download(dto.getUrl(), directory.resolve("bad").toFile(), new DownloadProgressVO()))
                .isInstanceOf(IOException.class).hasMessage("无效的 HTTP 下载地址").hasNoCause();
        assertThatThrownBy(() -> DownloaderFactory.getDownloader("bad" + url)).hasMessageNotContaining(secret).hasNoCause();
    }
}
