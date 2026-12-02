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

package com.datasophon.api.service.upgrade;

import com.datasophon.api.dto.upgrade.ServiceUpgradeConfigPreviewResponse;
import com.datasophon.api.dto.upgrade.ServiceUpgradeConfigPreviewResponse.ConfigDiffItem;
import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.common.model.Generators;
import com.datasophon.common.model.ServiceConfig;
import com.datasophon.dao.entity.ClusterServiceRoleGroupConfig;
import com.datasophon.dao.entity.FrameServiceEntity;

import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.fasterxml.jackson.core.type.TypeReference;

import cn.hutool.crypto.SecureUtil;

/**
 * Generic Jackson-backed config merger and diff calculator used during preview, deployment, and acceptance (SP-16 / HV-6).
 */
public final class ServiceUpgradeConfigMerger {

    private static final TypeReference<List<ServiceConfig>> CONFIG_LIST_TYPE = new TypeReference<>() {
    };

    private static final TypeReference<Map<String, Object>> OVERRIDE_MAP_TYPE = new TypeReference<>() {
    };

    private ServiceUpgradeConfigMerger() {
    }

    public static Map<Generators, List<ServiceConfig>> mergeFiles(FrameServiceEntity target,
                                                                  ClusterServiceRoleGroupConfig saved) {
        return mergeFiles(target, saved, Map.of());
    }

    public static Map<Generators, List<ServiceConfig>> mergeFiles(FrameServiceEntity target,
                                                                  ClusterServiceRoleGroupConfig saved,
                                                                  Map<String, Object> overrides) {
        Map<String, ServiceConfig> values = savedValues(saved);
        Map<String, Object> safeOverrides = overrides == null ? Collections.emptyMap() : overrides;
        if (target == null || StringUtils.isBlank(target.getConfigFileJson())) {
            throw new BusinessException("目标服务配置文件定义缺失");
        }
        Map<Generators, List<ServiceConfig>> files = UpgradeJson.parseConfigFileMap(target.getConfigFileJson());
        files.values().forEach(configs -> configs.forEach(config -> mergeValue(config, values, safeOverrides)));
        return files;
    }

    public static ClusterServiceRoleGroupConfig merge(FrameServiceEntity target,
                                                      ClusterServiceRoleGroupConfig saved) {
        return merge(target, saved, Map.of());
    }

    public static ClusterServiceRoleGroupConfig merge(FrameServiceEntity target,
                                                      ClusterServiceRoleGroupConfig saved,
                                                      String overridesJson) {
        Map<String, Object> overrides = StringUtils.isBlank(overridesJson)
                ? Map.of()
                : UpgradeJson.fromJson(overridesJson, OVERRIDE_MAP_TYPE);
        return merge(target, saved, overrides);
    }

    public static ClusterServiceRoleGroupConfig merge(FrameServiceEntity target,
                                                      ClusterServiceRoleGroupConfig saved,
                                                      Map<String, Object> overrides) {
        Map<String, ServiceConfig> values = savedValues(saved);
        Map<String, Object> safeOverrides = overrides == null ? Collections.emptyMap() : overrides;
        List<ServiceConfig> targetParams = parseTargetParameters(target);
        Map<String, ServiceConfig> merged = new LinkedHashMap<>();
        for (ServiceConfig config : targetParams) {
            mergeValue(config, values, safeOverrides);
            merged.put(config.getName(), config);
        }
        // Keep platform-only or legacy custom values in the editor snapshot; only target generators write config files.
        values.forEach(merged::putIfAbsent);

        ClusterServiceRoleGroupConfig result = new ClusterServiceRoleGroupConfig();
        result.setRoleGroupId(saved.getRoleGroupId());
        result.setClusterId(saved.getClusterId());
        result.setServiceName(saved.getServiceName());
        result.setConfigVersion(saved.getConfigVersion() + 1);
        result.setConfigJson(UpgradeJson.toJson(merged.values()));
        result.setConfigJsonMd5(SecureUtil.md5(result.getConfigJson()));
        result.setConfigFileJson(UpgradeJson.serializeConfigFileMap(mergeFiles(target, saved, safeOverrides)));
        result.setConfigFileJsonMd5(SecureUtil.md5(result.getConfigFileJson()));
        return result;
    }

    public static ServiceUpgradeConfigPreviewResponse preview(Integer instanceId,
                                                              FrameServiceEntity source,
                                                              FrameServiceEntity target,
                                                              ClusterServiceRoleGroupConfig saved) {
        Map<String, ServiceConfig> savedMap = savedValues(saved);
        Map<String, ServiceConfig> sourceMap = source != null && StringUtils.isNotBlank(source.getServiceConfig())
                ? indexByName(UpgradeJson.fromJson(source.getServiceConfig(), CONFIG_LIST_TYPE))
                : Map.of();
        List<ServiceConfig> targetParams = parseTargetParameters(target);

        List<ConfigDiffItem> preserved = new ArrayList<>();
        List<ConfigDiffItem> added = new ArrayList<>();
        List<ConfigDiffItem> removed = new ArrayList<>();
        List<ConfigDiffItem> changedDefaults = new ArrayList<>();
        List<ServiceConfig> mergedList = new ArrayList<>();
        Map<String, ServiceConfig> targetByName = new LinkedHashMap<>();

        for (ServiceConfig targetParam : targetParams) {
            ServiceConfig previous = savedMap.get(targetParam.getName());
            Object targetDefault = targetParam.getDefaultValue() != null ? targetParam.getDefaultValue() : targetParam.getValue();
            mergeValue(targetParam, savedMap, Map.of());
            mergedList.add(targetParam);
            targetByName.put(targetParam.getName(), targetParam);

            if (previous == null) {
                added.add(new ConfigDiffItem(targetParam.getName(), targetParam.getLabel(),
                        null, targetDefault, targetParam.getValue(), false));
                continue;
            }
            ServiceConfig sourceParam = sourceMap.get(targetParam.getName());
            Object sourceDefault = sourceParam != null
                    ? (sourceParam.getDefaultValue() != null ? sourceParam.getDefaultValue() : sourceParam.getValue())
                    : previous.getDefaultValue();
            boolean customized = previous.getValue() != null && !Objects.equals(previous.getValue(), sourceDefault);
            preserved.add(new ConfigDiffItem(targetParam.getName(), targetParam.getLabel(),
                    previous.getValue(), targetDefault, targetParam.getValue(), customized));
            if (sourceParam != null && !Objects.equals(sourceDefault, targetDefault)) {
                changedDefaults.add(new ConfigDiffItem(targetParam.getName(), targetParam.getLabel(),
                        previous.getValue(), targetDefault, targetParam.getValue(), customized));
            }
        }

        for (ServiceConfig savedParam : savedMap.values()) {
            if (!targetByName.containsKey(savedParam.getName())) {
                removed.add(new ConfigDiffItem(savedParam.getName(), savedParam.getLabel(),
                        savedParam.getValue(), null, savedParam.getValue(), true));
                mergedList.add(savedParam);
            }
        }

        String sourceVersion = source != null ? source.getServiceVersion() : null;
        return new ServiceUpgradeConfigPreviewResponse(
                instanceId,
                saved.getServiceName(),
                sourceVersion,
                target.getServiceVersion(),
                preserved,
                added,
                removed,
                changedDefaults,
                mergedList);
    }

    private static List<ServiceConfig> parseTargetParameters(FrameServiceEntity target) {
        if (target == null || StringUtils.isBlank(target.getServiceConfig())) {
            throw new BusinessException("目标服务参数定义缺失");
        }
        List<ServiceConfig> params = UpgradeJson.fromJson(target.getServiceConfig(), CONFIG_LIST_TYPE);
        return params == null ? List.of() : params;
    }

    private static Map<String, ServiceConfig> savedValues(ClusterServiceRoleGroupConfig saved) {
        if (saved == null || StringUtils.isBlank(saved.getConfigJson())) {
            throw new BusinessException("当前角色组已保存配置缺失");
        }
        List<ServiceConfig> list = UpgradeJson.fromJson(saved.getConfigJson(), CONFIG_LIST_TYPE);
        return indexByName(list);
    }

    private static Map<String, ServiceConfig> indexByName(List<ServiceConfig> configs) {
        Map<String, ServiceConfig> values = new LinkedHashMap<>();
        if (configs != null) {
            for (ServiceConfig config : configs) {
                if (config != null && StringUtils.isNotBlank(config.getName())) {
                    values.put(config.getName(), config);
                }
            }
        }
        return values;
    }

    private static void mergeValue(ServiceConfig config,
                                   Map<String, ServiceConfig> values,
                                   Map<String, Object> overrides) {
        if (overrides.containsKey(config.getName())) {
            config.setValue(overrides.get(config.getName()));
            return;
        }
        ServiceConfig saved = values.get(config.getName());
        if (saved != null) {
            config.setValue(saved.getValue());
        }
        if (config.getValue() == null && config.getDefaultValue() != null) {
            config.setValue(config.getDefaultValue());
        }
    }
}
