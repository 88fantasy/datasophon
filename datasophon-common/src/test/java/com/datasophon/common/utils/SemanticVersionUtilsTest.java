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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class SemanticVersionUtilsTest {

    @Test
    void shouldParseAndCompareThreePartVersions() {
        assertArrayEquals(new int[]{3, 4, 3}, SemanticVersionUtils.parse("3.4.3"));
        assertArrayEquals(new int[]{0, 0, 1}, SemanticVersionUtils.parse("0.0.1"));
        assertTrue(SemanticVersionUtils.compare("3.4.1", "3.4.3") < 0);
        assertTrue(SemanticVersionUtils.compare("3.10.0", "3.4.3") > 0);
        assertEquals(0, SemanticVersionUtils.compare("3.4.3", "3.4.3"));
    }

    @Test
    void shouldRejectLeadingZerosAndMalformedVersions() {
        assertFalse(SemanticVersionUtils.isValid("3.04.3"));
        assertFalse(SemanticVersionUtils.isValid("03.4.3"));
        assertFalse(SemanticVersionUtils.isValid("3.4"));
        assertFalse(SemanticVersionUtils.isValid("3.4.3-SNAPSHOT"));
        assertFalse(SemanticVersionUtils.isValid(""));
        assertThrows(IllegalArgumentException.class, () -> SemanticVersionUtils.parse("3.04.3"));
        assertThrows(IllegalArgumentException.class, () -> SemanticVersionUtils.parse("3.4"));
    }

    @Test
    void shouldCheckHalfOpenRange() {
        assertTrue(SemanticVersionUtils.isInRange("3.4.1", "3.0.0", "3.4.3"));
        assertTrue(SemanticVersionUtils.isInRange("3.0.0", "3.0.0", "3.4.3"));
        assertFalse(SemanticVersionUtils.isInRange("3.4.3", "3.0.0", "3.4.3"));
        assertFalse(SemanticVersionUtils.isInRange("2.9.9", "3.0.0", "3.4.3"));
    }

    @Test
    void fallbackTreatsNullAsSmallestAndReleaseAsNewerThanPrerelease() {
        assertEquals(0, SemanticVersionUtils.compareWithFallback(null, "  "));
        assertTrue(SemanticVersionUtils.compareWithFallback(null, "1.2.0") < 0);
        assertTrue(SemanticVersionUtils.compareWithFallback("1.2.0", null) > 0);
        assertEquals(0, SemanticVersionUtils.compareWithFallback("3.10.0", "3.10.0"));
        assertTrue(SemanticVersionUtils.compareWithFallback("1.2.0", "1.2.0-rc1") > 0);
        assertTrue(SemanticVersionUtils.compareWithFallback("1.2.0-alpha", "1.2.0-rc1") < 0);
        assertEquals(0, SemanticVersionUtils.compareWithFallback("1.2.0-RC1", "1.2.0-rc1"));
        assertTrue(SemanticVersionUtils.compareWithFallback("1.2.3.4", "1.2.3") > 0);
        assertEquals(0, SemanticVersionUtils.compareWithFallback("1.02.0", "1.2.0"));
        assertTrue(SemanticVersionUtils.compareWithFallback(
                "1.0.99999999999999999999", "1.0.100000000000000000000") < 0);
    }
}
