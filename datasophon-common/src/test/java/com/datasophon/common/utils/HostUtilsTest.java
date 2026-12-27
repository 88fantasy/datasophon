package com.datasophon.common.utils;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class HostUtilsTest {

    @ParameterizedTest
    @ValueSource(strings = {"0.0.0.0", "192.168.1.1", "255.255.255.255", "１９２.１６８.０.１",
            "::", "::1", "fe80::a%eth0", "2001:DB8:1:2:3:4:5:6", "1:2:3:4:5:6:7::", "::ffff:192.0.2.128", "1:2:3:4:5:6:192.0.2.1"})
    void acceptsLiterals(String literal) {
        assertTrue(HostUtils.checkIP(literal));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "localhost", "example.com", "123", "127.1", "127.0.0.01", "256.0.0.1", "1..2.3",
            "1.2.3.4.", " 1.2.3.4", "+1.2.3.4", "1.2.3.4%1", "1.2.3.4:80", "1.2.3.4::", "[::1]", ":::",
            "1::2::3", "::00001", ":1:2:3:4:5:6:7", "1:2:3:4:5:6:7", "1:2:3:4:5:6:7::8", "gg::a",
            "::ffff:192.0.2.01", "::ffff:192.0.2.256", "::ffff:192.0.2.1%eth0"})
    void rejectsHostnamesAndMalformedLiterals(String input) {
        assertFalse(HostUtils.checkIP(input));
    }

    @Test
    void nullIsNotAHostnameToResolve() {
        assertThrows(NullPointerException.class, () -> HostUtils.checkIP(null));
    }
}
