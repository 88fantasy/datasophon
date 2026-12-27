package com.datasophon.api.service.extrepo.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.datasophon.common.utils.SmUtil;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MetaUtilsTest {

    @TempDir
    Path dir;

    @Test
    void readsLegacyBase64Ciphertext() throws Exception {
        Path file = Files.writeString(dir.resolve("service_ddl.json"), "0HeoQedaY9um/flmVKgOszhBi6MgDOjV/pQ8iOv98KU=");
        String key = Base64.getEncoder().encodeToString(new byte[16]);
        assertEquals("元数据-🪷-" + "x".repeat(16), MetaUtils.decodeFile(file.toFile(), key));
    }

    @Test
    void onlyRewritesMatchedEncryptedFiles() throws Exception {
        byte[] key = new byte[16];
        new SecureRandom().nextBytes(key);
        String value = "名称: " + UUID.randomUUID();
        String encrypted = Base64.getEncoder().encodeToString(SmUtil.sm4(key).encrypt(value.getBytes(StandardCharsets.UTF_8)));
        Path meta = Files.createDirectories(dir.resolve("config/meta/demo/k8s/service"));
        Path manifest = Files.writeString(meta.resolve("manifest.yaml"), encrypted);
        Path raw = Files.writeString(meta.resolve("values.yaml"), value);
        Path other = Files.writeString(meta.resolve("other.yaml"), encrypted);
        MetaUtils.decodeMatchedFiles(dir.toString(), Base64.getEncoder().encodeToString(key));
        assertEquals(value, Files.readString(manifest));
        assertEquals(value, Files.readString(raw));
        assertEquals(encrypted, Files.readString(other));
    }

    @Test
    void distinguishesEmptyRawAndInvalidFiles() throws Exception {
        Path file = Files.createFile(dir.resolve("service_ddl.json"));
        assertNull(MetaUtils.decodeFile(file.toFile(), null));
        Files.writeString(file, " {}");
        assertEquals(" {}", MetaUtils.decodeFile(file.toFile(), null));
        Files.writeString(file, Base64.getEncoder().encodeToString(new byte[15]));
        String key = Base64.getEncoder().encodeToString(new byte[16]);
        assertThrows(SmUtil.Sm4Exception.class, () -> MetaUtils.decodeFile(file.toFile(), key));
    }
}
