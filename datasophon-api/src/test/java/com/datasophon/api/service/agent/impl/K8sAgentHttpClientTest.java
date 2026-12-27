package com.datasophon.api.service.agent.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import com.datasophon.api.service.cluster.K8sClusterConfigService;
import com.datasophon.common.K8sAgentAuthConstants;
import com.datasophon.common.utils.PropertyUtils;
import com.datasophon.dao.entity.cluster.K8sClusterConfig;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;

class K8sAgentHttpClientTest {

    @Test
    void sendsVerifiableSignatureAndReadsTypedDataWithoutEchoingFailures() throws Exception {
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        var pair = generator.generateKeyPair();
        String key = Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded());
        String token = UUID.randomUUID().toString();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var headers = new AtomicReference<Headers>();
        var observed = new AtomicReference<String>();
        server.createContext("/api/", exchange -> {
            try (exchange) {
                headers.set(exchange.getRequestHeaders());
                observed.set(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath() + " "
                        + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                boolean fail = exchange.getRequestURI().getPath().endsWith("/failed");
                byte[] response = (fail ? "Bearer " + token : "{\"code\":200,\"data\":\"已收到\"}").getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(fail ? 500 : 200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        String previous = System.getProperty("commonPropertiesLocation");
        System.setProperty("commonPropertiesLocation", Path.of("..", "conf", "api.properties").toAbsolutePath().toString());
        try (var props = mockStatic(PropertyUtils.class)) {
            props.when(() -> PropertyUtils.getBoolean(K8sAgentAuthConstants.AUTH_ENABLED)).thenReturn(true);
            props.when(() -> PropertyUtils.getInt(K8sAgentAuthConstants.AGENT_NODE_PORT, 32552)).thenReturn(server.getAddress().getPort());
            props.when(() -> PropertyUtils.getString(K8sAgentAuthConstants.AUTH_PRIVATE_KEY)).thenReturn(key);
            var configs = mock(K8sClusterConfigService.class);
            var config = new K8sClusterConfig();
            config.setServerHost("127.0.0.1");
            when(configs.getInitConfig(1)).thenReturn(config);
            var client = new K8sAgentClientServiceImpl();
            ReflectionTestUtils.setField(client, "k8sClusterConfigService", configs);

            long before = System.currentTimeMillis();
            assertThat(client.call(1, "/check", Map.of("task", "检查"), String.class)).isEqualTo("已收到");
            assertThat(observed.get()).isEqualTo("POST /api/check {\"task\":\"检查\"}");
            assertThat(headers.get().getFirst("Content-Type")).isEqualTo("application/json");
            String timestamp = headers.get().getFirst("x-vos-timestamp");
            String nonce = headers.get().getFirst("x-vos-nonce");
            assertThat(Long.parseLong(timestamp)).isBetween(before, System.currentTimeMillis());
            assertThat(nonce).matches("[0-9a-f]{32}");
            Signature verifier = Signature.getInstance("SHA256withRSA");
            verifier.initVerify(pair.getPublic());
            verifier.update((timestamp + nonce).getBytes(StandardCharsets.UTF_8));
            assertThat(verifier.verify(Base64.getDecoder().decode(headers.get().getFirst("x-vos-signature")))).isTrue();

            assertThatThrownBy(() -> client.call(1, "/failed?token=" + token, null, String.class))
                    .isInstanceOf(IllegalStateException.class).hasMessage("K8s agent call failed, status: 500").hasRootCauseMessage("Unexpected HTTP status 500");
            assertThat(observed.get()).isEqualTo("POST /api/failed {}");
            assertThat(headers.get().getFirst("x-vos-nonce")).isNotEqualTo(nonce);
        } finally {
            server.stop(0);
            if (previous == null) {
                System.clearProperty("commonPropertiesLocation");
            } else {
                System.setProperty("commonPropertiesLocation", previous);
            }
        }
    }
}
