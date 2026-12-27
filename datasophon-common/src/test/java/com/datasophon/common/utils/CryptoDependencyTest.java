package com.datasophon.common.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CryptoDependencyTest {

    private static final String PACKAGE = "cn.hutool." + "crypto";
    private static final String ARTIFACT = "hutool-" + "crypto";

    @Test
    void repositoryDoesNotUseHutoolCrypto() throws IOException {
        Path root = Path.of("").toAbsolutePath();
        if (!Files.isDirectory(root.resolve("datasophon-common"))) {
            root = root.getParent();
        }
        assertTrue(Files.isDirectory(root.resolve("datasophon-api/src/main/java")), "Cannot locate repository root");
        checkSources(root);
    }

    @Test
    void reportsOffendingFileAndLine(@TempDir Path root) throws IOException {
        Path source = Files.createDirectories(root.resolve("sample/src/test/java")).resolve("Regression.java");
        Files.writeString(source, "package sample;\nimport " + PACKAGE + ".SecureUtil;\n");
        var failure = assertThrows(AssertionError.class, () -> checkSources(root));
        assertEquals(root.relativize(source) + ":2: forbidden dependency " + PACKAGE, failure.getMessage());
    }

    @Test
    void rejectsReintroducedDependency(@TempDir Path root) throws IOException {
        Files.writeString(root.resolve("pom.xml"), "<artifactId>" + ARTIFACT + "</artifactId>");
        var failure = assertThrows(AssertionError.class, () -> checkSources(root));
        assertEquals("pom.xml:1: forbidden dependency " + ARTIFACT, failure.getMessage());
    }

    private static void checkSources(Path root) throws IOException {
        try (var paths = Files.walk(root)) {
            for (Path file : paths.filter(p -> p.toString().endsWith(".java") || p.endsWith("pom.xml"))
                    .filter(p -> !p.toString().contains("/target/")).toList()) {
                String dependency = file.endsWith("pom.xml") ? ARTIFACT : PACKAGE;
                try (var reader = Files.newBufferedReader(file)) {
                    int line = 0;
                    String source;
                    while ((source = reader.readLine()) != null) {
                        line++;
                        if (source.contains(dependency)) {
                            fail(root.relativize(file) + ":" + line + ": forbidden dependency " + dependency);
                        }
                    }
                }
            }
        }
    }
}
