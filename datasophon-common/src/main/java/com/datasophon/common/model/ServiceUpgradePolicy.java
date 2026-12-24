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

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.alibaba.fastjson2.annotation.JSONField;
import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import lombok.Data;

/** Generic service upgrade policy declared in versioned service DDL. */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class ServiceUpgradePolicy implements Serializable {

    private static final long serialVersionUID = 1L;

    public enum UpgradeMode {
        STATELESS_DIRECT,
        STATEFUL_FULL_STOP,
        ROLLING_STATEFUL
    }

    private UpgradeMode mode = UpgradeMode.STATELESS_DIRECT;

    @JsonAlias("minimumSourceVersion")
    @JSONField(alternateNames = {"minimumSourceVersion"})
    private String minSourceVersion;

    private String maxSourceVersionExclusive;

    private List<BlockedSourceRange> blockedSourceRanges;

    private String packageSha256;

    private Integer migrationTimeoutSeconds;

    private String stableLink;

    private boolean requiresBackup;

    private boolean requiresAcceptance;

    private String migrationAdapter;

    public static boolean validMigrationTimeout(int seconds) {
        return seconds >= 60 && seconds <= 86400;
    }

    /** Check the raw JSON numbers before binding to Integer can truncate fractions or overflow. */
    public static boolean validDeclaredTimeouts(Map<String, ?> ddl) {
        for (String name : List.of("upgradePolicy", "schemaUpgrade")) {
            if (ddl.get(name) instanceof Map<?, ?> policy) {
                Object value = policy.get("migrationTimeoutSeconds");
                if (value != null && (!(value instanceof Integer seconds) || !validMigrationTimeout(seconds))) {
                    return false;
                }
            }
        }
        return true;
    }

    public boolean requiresSchemaMigration() {
        return migrationAdapter != null && !migrationAdapter.isBlank();
    }

    /**
     * Converts legacy DS {@link DsSchemaUpgradePolicy} into a generic {@link ServiceUpgradePolicy}.
     */
    public static ServiceUpgradePolicy fromLegacy(DsSchemaUpgradePolicy legacy) {
        if (legacy == null) {
            return null;
        }
        ServiceUpgradePolicy policy = new ServiceUpgradePolicy();
        policy.setMode(UpgradeMode.STATEFUL_FULL_STOP);
        policy.setMinSourceVersion(legacy.getMinimumSourceVersion());
        policy.setPackageSha256(legacy.getPackageSha256());
        policy.setMigrationTimeoutSeconds(legacy.getMigrationTimeoutSeconds());
        policy.setRequiresBackup(true);
        policy.setRequiresAcceptance(true);
        policy.setMigrationAdapter("DS");
        if (legacy.getBlockedSourceRanges() != null) {
            List<BlockedSourceRange> ranges = new ArrayList<>(legacy.getBlockedSourceRanges().size());
            for (DsSchemaUpgradePolicy.BlockedSourceRange range : legacy.getBlockedSourceRanges()) {
                if (range == null) {
                    continue;
                }
                BlockedSourceRange copy = new BlockedSourceRange();
                copy.setMinimumInclusive(range.getMinimumInclusive());
                copy.setMaximumExclusive(range.getMaximumExclusive());
                copy.setReason(range.getReason());
                ranges.add(copy);
            }
            policy.setBlockedSourceRanges(ranges);
        }
        return policy;
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class BlockedSourceRange implements Serializable {

        private static final long serialVersionUID = 1L;

        private String minimumInclusive;

        private String maximumExclusive;

        private String reason;
    }
}
