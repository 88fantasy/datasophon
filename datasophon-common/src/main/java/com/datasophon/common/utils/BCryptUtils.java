package com.datasophon.common.utils;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;

import org.bouncycastle.crypto.generators.OpenBSDBCrypt;

/** Nacos administrator hashes use the original 2a version and cost 10. */
public final class BCryptUtils {

    private static final SecureRandom RANDOM = new SecureRandom();

    private BCryptUtils() {
    }

    public static String hashpw(String password) {
        byte[] salt = new byte[16];
        RANDOM.nextBytes(salt);
        byte[] bytes = password.getBytes(StandardCharsets.UTF_8);
        try {
            return OpenBSDBCrypt.generate("2a", bytes, salt, 10);
        } finally {
            Arrays.fill(bytes, (byte) 0);
        }
    }
}
