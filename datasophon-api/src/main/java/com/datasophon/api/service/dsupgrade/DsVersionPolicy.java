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

import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.common.model.DsSchemaUpgradePolicy;

import org.apache.commons.lang3.StringUtils;

import java.util.Arrays;

public final class DsVersionPolicy {

    private DsVersionPolicy() {
    }

    public static void validate(String sourceVersion, String targetVersion, DsSchemaUpgradePolicy policy) {
        if (policy == null || StringUtils.isBlank(policy.getMinimumSourceVersion())
                || StringUtils.isBlank(policy.getPackageSha256())
                || !policy.getPackageSha256().matches("(?i)[0-9a-f]{64}")) {
            throw new BusinessException("DS schemaUpgrade 策略缺少有效下限或 SHA-256");
        }

        int sourceToMinimum = compare(sourceVersion, policy.getMinimumSourceVersion());
        if (sourceToMinimum < 0) {
            throw new BusinessException("DS 源版本低于目标 DDL 的迁移下限");
        }
        if (compare(sourceVersion, targetVersion) >= 0) {
            throw new BusinessException("DS 升级目标版本必须高于当前版本");
        }

        if (policy.getBlockedSourceRanges() == null) {
            return;
        }
        for (DsSchemaUpgradePolicy.BlockedSourceRange range : policy.getBlockedSourceRanges()) {
            if (range == null || StringUtils.isBlank(range.getMinimumInclusive())
                    || StringUtils.isBlank(range.getMaximumExclusive())
                    || StringUtils.isBlank(range.getReason())
                    || compare(range.getMinimumInclusive(), range.getMaximumExclusive()) >= 0) {
                throw new BusinessException("DS schemaUpgrade 包含无效的 blockedSourceRanges");
            }
            if (compare(sourceVersion, range.getMinimumInclusive()) >= 0
                    && compare(sourceVersion, range.getMaximumExclusive()) < 0) {
                throw new BusinessException("DS 源版本被迁移策略阻止：" + range.getReason());
            }
        }
    }

    public static int compare(String left, String right) {
        int[] leftParts = parse(left);
        int[] rightParts = parse(right);
        for (int i = 0; i < leftParts.length; i++) {
            int result = Integer.compare(leftParts[i], rightParts[i]);
            if (result != 0) {
                return result;
            }
        }
        return 0;
    }

    private static int[] parse(String version) {
        if (StringUtils.isBlank(version)) {
            throw new BusinessException("DS 程序或 Schema 版本为空");
        }
        String[] parts = version.split("\\.", -1);
        if (parts.length != 3 || Arrays.stream(parts).anyMatch(part -> !part.matches("\\d+"))) {
            throw new BusinessException("DS 版本必须是三段数字版本：" + version);
        }
        try {
            return Arrays.stream(parts).mapToInt(Integer::parseInt).toArray();
        } catch (NumberFormatException e) {
            throw new BusinessException("DS 版本数字超出范围：" + version);
        }
    }
}
