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

package com.datasophon.worker.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.Mockito.mockStatic;

import com.datasophon.common.Constants;
import com.datasophon.common.model.Generators;
import com.datasophon.common.utils.PropertyUtils;
import com.datasophon.worker.utils.FreemakerUtils;
import com.datasophon.worker.utils.RemoteTemplateLoader;

import java.io.IOException;
import java.io.Reader;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpServer;

import cn.hutool.http.HttpException;
import cn.hutool.http.HttpRequest;

class RemoteTemplateLoaderTest {

    private HttpServer server;
    private RemoteTemplateLoader loader;
    private AtomicReference<String> lastQuery;

    @BeforeEach
    void setUp() throws Exception {
        lastQuery = new AtomicReference<>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ddh/api/service/install/downloadTemplate", exchange -> {
            String query = exchange.getRequestURI().getQuery();
            lastQuery.set(query);
            byte[] body = query != null && query.contains("valid.ftl")
                    ? "template-content".getBytes()
                    : new byte[0];
            // 404 场景：Master 端 downloadTemplate 找不到资源时按约定返回非 2xx 且不写 body（见
            // ServiceInstallServiceImpl.downloadTemplate），这里用空 body + 200 模拟"资源不存在"分支，
            // 用专门的 notfound.ftl 名称模拟真实的非 2xx 状态码分支
            if (query != null && query.contains("notfound.ftl")) {
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
                return;
            }
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        loader = new RemoteTemplateLoader("http://127.0.0.1:" + server.getAddress().getPort());
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void versionedCustomTemplateCannotUsePackageOrClasspathFallback(@TempDir Path dir) throws Exception {
        System.setProperty("commonPropertiesLocation", getClass().getResource("/common-test.properties").getPath());
        var generator = new Generators();
        generator.setFilename("generated.conf");
        generator.setOutputDirectory(dir.toString());
        generator.setConfigFormat(Constants.CUSTOM);
        Files.writeString(dir.resolve("notfound.ftl"), "stale package template");
        assertThat(Constants.INSTALL_PATH).isNotBlank();
        try (var properties = mockStatic(PropertyUtils.class)) {
            properties.when(() -> PropertyUtils.getString(Constants.MASTER_HOST)).thenReturn("127.0.0.1");
            properties.when(() -> PropertyUtils.getString(Constants.MASTER_WEB_PORT)).thenReturn(String.valueOf(server.getAddress().getPort()));
            for (String name : List.of("notfound.ftl", "properties.ftl")) {
                generator.setTemplateName(name);
                assertThatThrownBy(() -> FreemakerUtils.generateConfigFile(generator, List.of(), "service", dir.toString(),
                        "datacluster-physical", "APISIX", "1.2"))
                        .isInstanceOf(IOException.class).hasMessageContaining("APISIX").hasMessageContaining("1.2").hasMessageContaining(name);
                assertThat(dir.resolve("generated.conf")).doesNotExist();
            }
            generator.setTemplateName("valid.ftl");
            FreemakerUtils.generateConfigFile(generator, List.of(), "service", dir.toString(), "datacluster-physical", "APISIX", "1.2");
            assertThat(Files.readString(dir.resolve("generated.conf"))).isEqualTo("template-content");
            generator.setConfigFormat(Constants.PROPERTIES);
            FreemakerUtils.generateConfigFile(generator, List.of(), "service", null, "datacluster-physical", "APISIX", "1.2");
            assertThat(Files.readString(dir.resolve("generated.conf"))).doesNotContain("template-content");
        }
    }

    @Test
    void emptyRemoteTemplateFallsBackToNextLoader() throws Exception {
        assertThat(loader.findTemplateSource("missing.ftl")).isNull();
    }

    @Test
    void masterNotFoundResponseFallsBackToNextLoader() throws Exception {
        assertThat(loader.findTemplateSource("notfound.ftl")).isNull();
    }

    @Test
    void nonEmptyRemoteTemplateCanBeRead() throws Exception {
        Object source = loader.findTemplateSource("valid.ftl");
        try (Reader reader = loader.getReader(source, "UTF-8")) {
            StringWriter content = new StringWriter();
            reader.transferTo(content);
            assertThat(content).hasToString("template-content");
        }
    }

    @Test
    void frameCodeServiceNameAndMetaPathAreAppendedAsQueryParams() throws Exception {
        RemoteTemplateLoader scopedLoader = new RemoteTemplateLoader(
                "http://127.0.0.1:" + server.getAddress().getPort(), "datacluster-physical", "APISIX", "versions/1.1");
        scopedLoader.findTemplateSource("valid.ftl");

        assertThat(lastQuery.get())
                .contains("templateName=valid.ftl")
                .contains("frameCode=datacluster-physical")
                .contains("serviceName=APISIX")
                .contains("metaPath=versions/1.1");
    }

    @Test
    void blankFrameCodeAndServiceNameAreOmittedFromQuery() throws Exception {
        RemoteTemplateLoader scopedLoader = new RemoteTemplateLoader(
                "http://127.0.0.1:" + server.getAddress().getPort(), "", "");
        scopedLoader.findTemplateSource("valid.ftl");

        assertThat(lastQuery.get()).doesNotContain("frameCode=").doesNotContain("serviceName=");
    }

    @Test
    void defaultTimeoutsAreConfiguredOnHttpRequest() throws Exception {
        AtomicReference<HttpRequest> captured = new AtomicReference<>();
        RemoteTemplateLoader inspecting = new RemoteTemplateLoader(
                "http://127.0.0.1:" + server.getAddress().getPort()) {

            @Override
            protected HttpRequest createRequest(String url) {
                HttpRequest request = super.createRequest(url);
                captured.set(request);
                return request;
            }
        };

        assertThat(inspecting.getConnectTimeoutMs()).isEqualTo(RemoteTemplateLoader.DEFAULT_CONNECT_TIMEOUT_MS);
        assertThat(inspecting.getReadTimeoutMs()).isEqualTo(RemoteTemplateLoader.DEFAULT_READ_TIMEOUT_MS);
        assertThat(inspecting.findTemplateSource("valid.ftl")).isNotNull();

        HttpRequest request = captured.get();
        assertThat(request).isNotNull();
        var configField = HttpRequest.class.getDeclaredField("config");
        configField.setAccessible(true);
        Object config = configField.get(request);
        var connectionTimeout = config.getClass().getDeclaredField("connectionTimeout");
        connectionTimeout.setAccessible(true);
        var readTimeout = config.getClass().getDeclaredField("readTimeout");
        readTimeout.setAccessible(true);
        assertThat(connectionTimeout.getInt(config)).isEqualTo(5_000);
        assertThat(readTimeout.getInt(config)).isEqualTo(30_000);
    }

    @Test
    void readTimeoutFailsPromptlyWhenTheLocalServerAcceptsButNeverResponds() throws Exception {
        HttpServer slow = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        slow.createContext("/ddh/api/service/install/downloadTemplate", exchange -> withholdResponse());
        slow.setExecutor(command -> {
            Thread thread = new Thread(command, "remote-template-slow-response");
            thread.setDaemon(true);
            thread.start();
        });
        slow.start();
        try {
            RemoteTemplateLoader shortTimeout = new RemoteTemplateLoader(
                    "http://127.0.0.1:" + slow.getAddress().getPort(), null, null, null, 200, 200);

            assertThatThrownBy(() -> assertTimeoutPreemptively(Duration.ofSeconds(3),
                    () -> shortTimeout.findTemplateSource("valid.ftl")))
                    .isInstanceOf(HttpException.class)
                    .cause()
                    .isInstanceOf(SocketTimeoutException.class)
                    .hasMessageContaining("Read timed out");
        } finally {
            slow.stop(0);
        }
    }

    private static void withholdResponse() throws IOException {
        try {
            Thread.sleep(Duration.ofSeconds(5).toMillis());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("slow response interrupted", interrupted);
        }
    }
}
