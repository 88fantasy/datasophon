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

package com.datasophon.api.load;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.datasophon.common.model.ServiceInfo;
import com.datasophon.common.utils.JacksonUtils;

import org.junit.jupiter.api.Test;

class DsSchemaUpgradePolicyTest {

    @Test
    void schemaUpgradePolicyParsesTypedVersionRangesAndPackageDigest() {
        String ddl = """
                {"name":"DS","version":"3.4.3","roles":[{"name":"MasterServer"}],"dependencies":[],
                 "schemaUpgrade":{"minimumSourceVersion":"3.0.0","migrationTimeoutSeconds":1200,"packageSha256":"%s",
                   "blockedSourceRanges":[{"minimumInclusive":"3.0.0","maximumExclusive":"3.2.0","reason":"resource center migration"}]}}
                """.formatted("a".repeat(64));

        ServiceInfo serviceInfo = JacksonUtils.read(ddl, ServiceInfo.class);

        assertEquals(1200, serviceInfo.getSchemaUpgrade().getMigrationTimeoutSeconds());
        assertEquals(1200, serviceInfo.resolveUpgradePolicy().getMigrationTimeoutSeconds());
        assertEquals("3.0.0", serviceInfo.getSchemaUpgrade().getMinimumSourceVersion());
        assertEquals("a".repeat(64), serviceInfo.getSchemaUpgrade().getPackageSha256());
        assertEquals("3.0.0", serviceInfo.getSchemaUpgrade().getBlockedSourceRanges().getFirst().getMinimumInclusive());
        assertEquals("3.2.0", serviceInfo.getSchemaUpgrade().getBlockedSourceRanges().getFirst().getMaximumExclusive());
    }
}
