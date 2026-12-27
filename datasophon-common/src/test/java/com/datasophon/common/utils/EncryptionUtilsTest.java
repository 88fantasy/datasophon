package com.datasophon.common.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import org.junit.jupiter.api.Test;

class EncryptionUtilsTest {

    @Test
    void preservesUtf8AndLowercaseDigestValues() {
        assertEquals("d41d8cd98f00b204e9800998ecf8427e", EncryptionUtils.getMd5(null));
        assertEquals("d41d8cd98f00b204e9800998ecf8427e", EncryptionUtils.getMd5(""));
        assertEquals("2b6f405f7c3c96e0fb3c80a38f50b13c", EncryptionUtils.getMd5("中文☃"));
        assertEquals("71e6f87d99d75b05f884dce60937e09c77848999e9e344664923ec6c2af38f47",
                Sha256Utils.sha256Hex("中文☃".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void roundTripsSm4ThroughPasswordSupport() {
        String input = "往返-" + UUID.randomUUID();
        String encrypted = PasswordSupport.encryptDbPassword(input);
        assertNotEquals(input, encrypted);
        assertTrue(encrypted.matches("[0-9a-f]+"));
        assertEquals(input, PasswordSupport.decryptDbPassword(encrypted));
    }
}
