package com.datasophon.common.storage.vo;

import lombok.Data;

/**
 * @author zhanghuangbin
 */
@Data
public class ServiceMetaItem {

    private String framework;

    private String serviceName;

    private String type;

    /** Optional relative version path under service meta directory (e.g. {@code versions/3.4.3}). */
    private String versionPath;

}
