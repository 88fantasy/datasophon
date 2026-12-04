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

import org.apache.commons.lang3.StringUtils;

import java.util.regex.Pattern;

/** Shared three-part semantic version parser and comparator (rejects leading zeros). */
public final class SemanticVersionUtils {

    private static final Pattern SEGMENT_PATTERN = Pattern.compile("0|[1-9]\\d*");

    private SemanticVersionUtils() {
    }

    public static int[] parse(String version) {
        if (StringUtils.isBlank(version)) {
            throw new IllegalArgumentException("版本号不能为空");
        }
        String trimmed = version.trim();
        String[] parts = trimmed.split("\\.", -1);
        if (parts.length != 3) {
            throw new IllegalArgumentException("版本号必须是三段数字版本：" + version);
        }
        int[] parsed = new int[3];
        for (int i = 0; i < 3; i++) {
            String part = parts[i];
            if (!SEGMENT_PATTERN.matcher(part).matches()) {
                throw new IllegalArgumentException("版本号段格式非法（禁止前导零或非数字）：" + version);
            }
            try {
                parsed[i] = Integer.parseInt(part);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("版本号数字超出范围：" + version, e);
            }
        }
        return parsed;
    }

    public static boolean isValid(String version) {
        if (StringUtils.isBlank(version)) {
            return false;
        }
        try {
            parse(version);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public static int compare(String left, String right) {
        int[] leftParts = parse(left);
        int[] rightParts = parse(right);
        for (int i = 0; i < 3; i++) {
            int result = Integer.compare(leftParts[i], rightParts[i]);
            if (result != 0) {
                return result;
            }
        }
        return 0;
    }

    public static boolean isInRange(String version, String minInclusive, String maxExclusive) {
        if (StringUtils.isNotBlank(minInclusive) && compare(version, minInclusive) < 0) {
            return false;
        }
        if (StringUtils.isNotBlank(maxExclusive) && compare(version, maxExclusive) >= 0) {
            return false;
        }
        return true;
    }
}
