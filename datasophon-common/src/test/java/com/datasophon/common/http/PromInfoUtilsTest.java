package com.datasophon.common.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.datasophon.common.utils.PromInfoUtils;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

class PromInfoUtilsTest {

    @Test
    void preservesPlusAndExistingQueryAndMapsNonSuccessToNull() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var query = new AtomicReference<String>();
        server.createContext("/query", exchange -> {
            try (exchange) {
                query.set(exchange.getRequestURI().getRawQuery());
                byte[] body = "{\"status\":\"success\",\"data\":{\"result\":[{\"value\":[\"1\",\"42\"]}]}}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort();
            assertEquals("42", PromInfoUtils.getSinglePrometheusMetric(url + "/query?time=7", "a+b"));
            assertEquals("time=7&query=a%2Bb", query.get());
            assertNull(PromInfoUtils.getPrometheusMetrics(url + "/missing", "up"));
        } finally {
            server.stop(0);
        }
    }
}
