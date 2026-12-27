package com.datasophon.common.utils;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Legacy MD5 checksums for package metadata, configuration and cache identities. */
public final class Md5Utils {

    private Md5Utils() {
    }

    public static String md5Hex(String text) {
        return md5Hex(text == null ? null : text.getBytes(StandardCharsets.UTF_8));
    }

    public static String md5Hex(byte[] bytes) {
        return HexFormat.of().formatHex(newDigest().digest(bytes == null ? new byte[0] : bytes));
    }

    public static String md5Hex(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return md5Hex(in);
        }
    }

    /** The caller owns the stream. */
    public static String md5Hex(InputStream in) throws IOException {
        MessageDigest digest = newDigest();
        new DigestInputStream(in, digest).transferTo(OutputStream.nullOutputStream());
        return HexFormat.of().formatHex(digest.digest());
    }

    private static MessageDigest newDigest() {
        try {
            return MessageDigest.getInstance("MD5");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 algorithm unavailable", e);
        }
    }
}
