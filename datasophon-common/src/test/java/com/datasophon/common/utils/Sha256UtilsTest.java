/*
 * MIT License
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package com.datasophon.common.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class Sha256UtilsTest {

    @TempDir
    Path tempDir;

    @Test
    void shouldComputeAndCompareSha256ConstantTime() throws Exception {
        byte[] data = "datasophon-upgrade-check".getBytes(StandardCharsets.UTF_8);
        String expected = Sha256Utils.sha256Hex(data);
        assertTrue(Sha256Utils.isValidHex(expected));
        assertTrue(Sha256Utils.constantTimeEquals(expected.toUpperCase(), expected));
        assertFalse(Sha256Utils.constantTimeEquals("not-hex", expected));
        assertFalse(Sha256Utils.constantTimeEquals(expected, "0".repeat(64)));

        Path file = tempDir.resolve("sample.bin");
        Files.write(file, data);
        assertEquals(expected, Sha256Utils.sha256Hex(file));
    }

    @Test
    void shouldRejectInvalidHexNormalization() {
        assertThrows(IllegalArgumentException.class, () -> Sha256Utils.normalizeHex("1234"));
    }
}
