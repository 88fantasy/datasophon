package com.datasophon.common.storage.vo;

import java.util.Set;
import java.util.regex.Pattern;

import lombok.Data;

/**
 * @author zhanghuangbin
 */
@Data
public class ServiceMetaItem {

    private static final Set<String> RESERVED = Set.of("templates", "script", "sql", "versions");
    private static final Pattern VERSION_SEGMENT = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._+-]*");

    public static boolean isVersionSegment(String value) {
        return value != null && value.length() <= 246 && VERSION_SEGMENT.matcher(value).matches()
                && !RESERVED.contains(value.toLowerCase(java.util.Locale.ROOT));
    }

    /** Null from legacy callers and the empty string both denote the flat service directory. */
    public static String normalizeVersionPath(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        String version = value.startsWith("versions/") ? value.substring("versions/".length()) : value;
        if (!isVersionSegment(version)) {
            throw new IllegalArgumentException("Invalid metaPath");
        }
        return value;
    }

    private String framework;

    private String serviceName;

    private String type;

    /** Optional relative version path under service meta directory (e.g. {@code versions/3.4.3}). */
    private String versionPath;

}
