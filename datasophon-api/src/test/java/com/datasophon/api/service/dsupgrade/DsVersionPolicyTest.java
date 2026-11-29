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

package com.datasophon.api.service.dsupgrade;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.common.model.DsSchemaUpgradePolicy;

import java.util.List;

import org.junit.jupiter.api.Test;

class DsVersionPolicyTest {

    private static final String PACKAGE_SHA256 = "a".repeat(64);

    @Test
    void acceptsNumericUpgradeOutsideBlockedRange() {
        DsSchemaUpgradePolicy policy = policy();

        assertDoesNotThrow(() -> DsVersionPolicy.validate("3.4.1", "3.4.3", policy));
    }

    @Test
    void rejectsSourceInsideBlockedRange() {
        DsSchemaUpgradePolicy policy = policy();

        assertThrows(BusinessException.class, () -> DsVersionPolicy.validate("3.1.9", "3.4.3", policy));
    }

    @Test
    void rejectsMalformedVersionAndDigest() {
        DsSchemaUpgradePolicy policy = policy();
        assertThrows(BusinessException.class, () -> DsVersionPolicy.validate("3.4", "3.4.3", policy));

        policy.setPackageSha256("not-a-sha");
        assertThrows(BusinessException.class, () -> DsVersionPolicy.validate("3.4.1", "3.4.3", policy));
    }

    private static DsSchemaUpgradePolicy policy() {
        DsSchemaUpgradePolicy policy = new DsSchemaUpgradePolicy();
        policy.setMinimumSourceVersion("3.0.0");
        policy.setPackageSha256(PACKAGE_SHA256);
        DsSchemaUpgradePolicy.BlockedSourceRange range = new DsSchemaUpgradePolicy.BlockedSourceRange();
        range.setMinimumInclusive("3.0.0");
        range.setMaximumExclusive("3.2.0");
        range.setReason("resource center migration");
        policy.setBlockedSourceRanges(List.of(range));
        return policy;
    }
}
