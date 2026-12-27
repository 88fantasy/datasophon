package com.datasophon.worker.utils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.datasophon.common.http.HttpStatusException;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpServer;

class KerberosUtilsTest {

    @Test
    void publishesOnlyCompleteKeytabsUnderTheRequestedName(@TempDir Path directory) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var query = new AtomicReference<String>();
        byte[] bytes = UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8);
        server.createContext("/ddh/api/cluster/kerberos/downloadKeytab", exchange -> {
            try (exchange) {
                query.set(exchange.getRequestURI().getRawQuery());
                if (query.get().contains("missing")) {
                    exchange.sendResponseHeaders(404, -1);
                    return;
                }
                exchange.getResponseHeaders().set("Content-Disposition", "attachment;filename=service.keytab");
                exchange.sendResponseHeaders(200, query.get().contains("empty") ? -1 : bytes.length);
                if (!query.get().contains("empty")) {
                    exchange.getResponseBody().write(bytes);
                }
            }
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            String name = "service.keytab";
            KerberosUtils.downloadKeytab(base, 9, "dn/a+b", name, "node", directory);
            assertThat(query.get()).isEqualTo("clusterId=9&principal=dn%2Fa%2Bb&keytabName=service.keytab&hostname=node");
            assertThatThrownBy(() -> KerberosUtils.downloadKeytab(base, 9, "missing", name, "node", directory))
                    .isInstanceOf(HttpStatusException.class).hasMessageContaining("404");
            assertThatThrownBy(() -> KerberosUtils.downloadKeytab(base, 9, "empty", name, "node", directory)).isInstanceOf(IOException.class);
            assertThatThrownBy(() -> KerberosUtils.downloadKeytab(base, 9, "dn/node", "../outside", "node", directory)).isInstanceOf(IllegalArgumentException.class);
            assertThat(Files.readAllBytes(directory.resolve(name))).isEqualTo(bytes);
            try (var files = Files.list(directory)) {
                assertThat(files.toList()).containsExactly(directory.resolve(name));
            }
        } finally {
            server.stop(0);
        }
    }
}
