package com.datasophon.common.utils;

import java.security.GeneralSecurityException;
import java.security.Provider;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

import org.bouncycastle.jce.provider.BouncyCastleProvider;

/** Compatibility with the existing database and repository metadata formats only. */
public final class SmUtil {

    private static final Provider PROVIDER = new BouncyCastleProvider();

    private SmUtil() {
    }

    public static SM4 sm4(byte[] key) {
        return new SM4(key);
    }

    public static final class SM4 {
        private final SecretKeySpec key;

        private SM4(byte[] key) {
            this.key = new SecretKeySpec(key, "SM4");
        }

        public byte[] encrypt(byte[] plaintext) {
            return transform(Cipher.ENCRYPT_MODE, plaintext);
        }

        public byte[] decrypt(byte[] ciphertext) {
            return transform(Cipher.DECRYPT_MODE, ciphertext);
        }

        private byte[] transform(int mode, byte[] input) {
            try {
                // A fresh cipher per operation keeps the shared database key thread-safe.
                Cipher cipher = Cipher.getInstance("SM4/ECB/PKCS7Padding", PROVIDER);
                cipher.init(mode, key);
                return cipher.doFinal(input);
            } catch (GeneralSecurityException e) {
                throw new Sm4Exception(e);
            }
        }
    }

    public static final class Sm4Exception extends RuntimeException {
        private Sm4Exception(GeneralSecurityException cause) {
            super("SM4 operation failed", cause);
        }
    }
}
