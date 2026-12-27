package com.datasophon.common.utils;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;

import javax.crypto.BadPaddingException;

import org.junit.jupiter.api.Test;

class Sm4Test {

    // Ciphertexts captured on 857cb9bb with a synthetic input. No production key in the fixture.
    private static final String TEXT = "元数据-🪷-" + "x".repeat(16);

    @Test
    void matchesLegacyCiphertextInBothDirections() {
        var cipher = SmUtil.sm4(new byte[16]);
        byte[] legacy = Base64.getDecoder().decode("0HeoQedaY9um/flmVKgOszhBi6MgDOjV/pQ8iOv98KU=");
        byte[] plaintext = TEXT.getBytes(StandardCharsets.UTF_8);
        assertArrayEquals(plaintext, cipher.decrypt(legacy));
        assertArrayEquals(legacy, cipher.encrypt(plaintext));
        assertEquals(32, cipher.encrypt(new byte[16]).length);
    }

    @Test
    void databasePreservesLowercaseHexAndReadsBothEncodings() {
        String legacy = "8c5168d8074bbeab88274da45d2a8016118274ded1b382e1cae8314254e515d7";
        assertEquals(legacy, PasswordSupport.encryptDbPassword(TEXT));
        assertEquals(TEXT, PasswordSupport.decryptDbPassword(legacy.toUpperCase()));
        String base64 = Base64.getEncoder().encodeToString(HexFormat.of().parseHex(legacy));
        assertEquals(TEXT, PasswordSupport.decryptDbPassword(base64));
    }

    @Test
    void databaseLeavesBlanksUnchanged() {
        for (String text : List.of("", " \t", "\n")) {
            assertEquals(text, PasswordSupport.encryptDbPassword(text));
            assertEquals(text, PasswordSupport.decryptDbPassword(text));
        }
        assertNull(PasswordSupport.encryptDbPassword(null));
        assertNull(PasswordSupport.decryptDbPassword(null));
    }

    @Test
    void preservesPaddingFailureForMetadataErrorMapping() {
        var cipher = SmUtil.sm4(new byte[16]);
        byte[] firstBlock = cipher.encrypt(new byte[16]);
        var error = assertThrows(SmUtil.Sm4Exception.class, () -> cipher.decrypt(Arrays.copyOf(firstBlock, 16)));
        assertInstanceOf(BadPaddingException.class, error.getCause());
    }
}
