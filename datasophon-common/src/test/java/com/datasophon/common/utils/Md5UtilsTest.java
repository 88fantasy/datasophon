package com.datasophon.common.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Random;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class Md5UtilsTest {

    @Test
    void preservesLegacyTextAndEmptyDigests() {
        String text = "元数据-🪷-" + "x".repeat(16);
        assertEquals("538497fa97e3121ae4b77f9f77cceb27", Md5Utils.md5Hex(text));
        assertEquals("538497fa97e3121ae4b77f9f77cceb27", Md5Utils.md5Hex(text.getBytes(StandardCharsets.UTF_8)));
        assertEquals("34f2ac8641f703c3f01228ec45cc4b2f590902e79b750a0978b2f8bae9c9ece6", Sha256Utils.sha256Hex(text));
        assertEquals("d41d8cd98f00b204e9800998ecf8427e", Md5Utils.md5Hex((String) null));
        assertEquals(Md5Utils.md5Hex(""), Md5Utils.md5Hex((byte[]) null));
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", Sha256Utils.sha256Hex((String) null));
        assertThrows(IllegalArgumentException.class, () -> Sha256Utils.sha256Hex((byte[]) null));
    }

    @Test
    void streamsFilesAcrossBufferBoundaries(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("artifact");
        byte[] data = new byte[8192 * 3 + 1];
        new Random(25).nextBytes(data);
        for (byte[] bytes : new byte[][]{new byte[0], data}) {
            Files.write(file, bytes);
            String md5 = HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(bytes));
            String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            assertEquals(md5, Md5Utils.md5Hex(file));
            assertEquals(sha, Sha256Utils.sha256Hex(file));
            assertEquals(md5, Md5Utils.md5Hex(new ByteArrayInputStream(bytes)));
            assertEquals(sha, Sha256Utils.sha256Hex(new ByteArrayInputStream(bytes)));
        }
        Files.delete(file);
        assertThrows(IOException.class, () -> Md5Utils.md5Hex(file));
        assertThrows(IOException.class, () -> Sha256Utils.sha256Hex(file));
    }
}
