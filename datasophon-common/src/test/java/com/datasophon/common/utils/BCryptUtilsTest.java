package com.datasophon.common.utils;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.UUID;

import org.bouncycastle.crypto.generators.OpenBSDBCrypt;
import org.junit.jupiter.api.Test;

class BCryptUtilsTest {

    @Test
    void generatesSaltedNacosHashes() {
        String password = "安装-" + UUID.randomUUID();
        String hash = BCryptUtils.hashpw(password);
        assertTrue(hash.matches("\\$2a\\$10\\$[./A-Za-z0-9]{53}"));
        assertNotEquals(hash, BCryptUtils.hashpw(password));
        assertTrue(OpenBSDBCrypt.checkPassword(hash, password.toCharArray()));
        assertFalse(OpenBSDBCrypt.checkPassword(hash, (password + "!").toCharArray()));
    }
}
