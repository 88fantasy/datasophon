package com.datasophon.common.utils;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JsonDependencyTest {

    private static final List<String> FORBIDDEN = List.of(
            "com.alibaba." + "fastjson2.", "com.alibaba." + "fastjson.", "cn.hutool." + "json.");

    @Test
    void repositoryUsesOnlyJackson() throws IOException {
        Path root = Path.of("").toAbsolutePath();
        if (!Files.isDirectory(root.resolve("datasophon-common"))) {
            root = root.getParent();
        }
        assertTrue(Files.isDirectory(root.resolve("datasophon-api/src/main/java")), "Cannot locate repository root");
        checkSources(root);
    }

    @Test
    void reportsOffendingSourceAndLine(@TempDir Path root) throws IOException {
        Path source = Files.createDirectories(root.resolve("sample/src/test/java")).resolve("Regression.java");
        for (String prefix : FORBIDDEN) {
            Files.writeString(source, "package sample;\nimport " + prefix + "JSONObject;\n");
            var failure = assertThrows(AssertionError.class, () -> checkSources(root));
            assertEquals(root.relativize(source) + ":2: forbidden JSON dependency " + prefix, failure.getMessage());
        }
    }

    private static void checkSources(Path root) throws IOException {
        try (var paths = Files.walk(root)) {
            for (Path file : paths.filter(path -> path.toString().endsWith(".java"))
                    .filter(path -> !path.toString().contains("/target/")).toList()) {
                int line = 0;
                for (String source : Files.readAllLines(file)) {
                    line++;
                    for (String prefix : FORBIDDEN) {
                        if (source.contains(prefix)) {
                            fail(root.relativize(file) + ":" + line + ": forbidden JSON dependency " + prefix);
                        }
                    }
                }
            }
        }
    }
}
