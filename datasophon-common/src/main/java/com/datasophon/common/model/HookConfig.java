package com.datasophon.common.model;

import com.datasophon.common.enums.HookType;

import java.io.Serializable;
import java.util.HashMap;
import java.util.Map;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

import lombok.Data;

/**
 * @author zhanghuangbin
 */
@Data
public class HookConfig implements Serializable {

    private static final long serialVersionUID = 2013439883474996138L;
    /**
     * hook类型
     */
    private HookType type;

    /**
     * 执行条件
     */
    private String condition;

    /**
     * 动作
     */
    private String action;

    /**
     * 动作的参数
     */
    // Preserve the map iteration order used in stored service definitions and their digests.
    @JsonDeserialize(as = HashMap.class)
    private Map<String, Object> params;
}
