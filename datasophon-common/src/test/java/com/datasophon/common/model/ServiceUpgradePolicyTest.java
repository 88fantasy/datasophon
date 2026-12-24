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

package com.datasophon.common.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.datasophon.common.utils.JacksonUtils;

import org.junit.jupiter.api.Test;

import com.alibaba.fastjson2.JSON;

class ServiceUpgradePolicyTest {

    @Test
    void shouldDeserializeUpgradePolicyWithAliasAndDefaults() throws Exception {
        String json = """
                {
                  "name": "APISIX",
                  "version": "3.11.0",
                  "roles": [],
                  "dependencies": [],
                  "upgradePolicy": {
                    "mode": "STATELESS_DIRECT",
                    "minimumSourceVersion": "3.8.0",
                    "maxSourceVersionExclusive": "3.11.0",
                    "packageSha256": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                    "stableLink": "apisix",
                    "requiresBackup": false,
                    "requiresAcceptance": false
                  }
                }
                """;
        ServiceInfo info = JSON.parseObject(json, ServiceInfo.class);
        ServiceUpgradePolicy policy = info.resolveUpgradePolicy();
        assertNotNull(policy);
        assertEquals(ServiceUpgradePolicy.UpgradeMode.STATELESS_DIRECT, policy.getMode());
        assertEquals("3.8.0", policy.getMinSourceVersion());
        assertEquals("3.11.0", policy.getMaxSourceVersionExclusive());
        assertEquals("apisix", policy.getStableLink());
        assertFalse(policy.isRequiresBackup());
        assertFalse(policy.isRequiresAcceptance());

        String policyJson = """
                {
                  "mode": "STATELESS_DIRECT",
                  "minimumSourceVersion": "3.8.0",
                  "maxSourceVersionExclusive": "3.11.0",
                  "packageSha256": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                  "stableLink": "apisix"
                }
                """;
        ServiceUpgradePolicy jacksonPolicy = JacksonUtils.getInstance().readValue(policyJson, ServiceUpgradePolicy.class);
        assertEquals(ServiceUpgradePolicy.UpgradeMode.STATELESS_DIRECT, jacksonPolicy.getMode());
        assertEquals("3.8.0", jacksonPolicy.getMinSourceVersion());
    }

    @Test
    void shouldFallbackToLegacySchemaUpgradePolicy() {
        String json = """
                {
                  "name": "DS",
                  "version": "3.4.3",
                  "roles": [],
                  "dependencies": [],
                  "schemaUpgrade": {
                    "minimumSourceVersion": "3.0.0",
                    "packageSha256": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                    "blockedSourceRanges": [
                      {
                        "minimumInclusive": "3.2.0",
                        "maximumExclusive": "3.2.2",
                        "reason": "known bug"
                      }
                    ]
                  }
                }
                """;
        ServiceInfo info = JSON.parseObject(json, ServiceInfo.class);
        assertNull(info.getUpgradePolicy());
        ServiceUpgradePolicy policy = info.resolveUpgradePolicy();
        assertNotNull(policy);
        assertEquals(ServiceUpgradePolicy.UpgradeMode.STATEFUL_FULL_STOP, policy.getMode());
        assertEquals("3.0.0", policy.getMinSourceVersion());
        assertEquals("DS", policy.getMigrationAdapter());
        assertTrue(policy.isRequiresBackup());
        assertTrue(policy.isRequiresAcceptance());
        assertEquals(1, policy.getBlockedSourceRanges().size());
        assertEquals("known bug", policy.getBlockedSourceRanges().get(0).getReason());
    }
}
