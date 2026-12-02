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
import com.datasophon.api.utils.ServiceConfigUtils;
import com.datasophon.common.model.Generators;
import com.datasophon.common.model.ServiceConfig;
import com.datasophon.dao.entity.ClusterServiceRoleGroupConfig;
import com.datasophon.dao.entity.FrameServiceEntity;

import org.apache.commons.lang3.StringUtils;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.alibaba.fastjson2.JSON;

import cn.hutool.crypto.SecureUtil;

/** The same unresolved target configuration is used for deployment and acceptance. */
final class DsUpgradeConfigMerger {
    private DsUpgradeConfigMerger() {
    }

    static Map<Generators, List<ServiceConfig>> mergeFiles(FrameServiceEntity target, ClusterServiceRoleGroupConfig saved) {
        Map<String, ServiceConfig> values = savedValues(saved);
        if (StringUtils.isBlank(target.getConfigFileJson())) {
            throw new BusinessException("DS 目标配置文件定义缺失");
        }
        Map<Generators, List<ServiceConfig>> files = ServiceConfigUtils.parseConfigFileMap(target.getConfigFileJson());
        files.values().forEach(configs -> configs.forEach(config -> mergeValue(config, values)));
        return files;
    }

    static ClusterServiceRoleGroupConfig merge(FrameServiceEntity target, ClusterServiceRoleGroupConfig saved) {
        Map<String, ServiceConfig> values = savedValues(saved);
        if (StringUtils.isBlank(target.getServiceConfig())) {
            throw new BusinessException("DS 目标参数定义缺失");
        }
        Map<String, ServiceConfig> merged = new LinkedHashMap<>();
        JSON.parseArray(target.getServiceConfig(), ServiceConfig.class).forEach(config -> {
            mergeValue(config, values);
            merged.put(config.getName(), config);
        });
        // Keep platform-only and custom values in the editor snapshot; only target generators write files.
        values.forEach(merged::putIfAbsent);
        ClusterServiceRoleGroupConfig result = new ClusterServiceRoleGroupConfig();
        result.setRoleGroupId(saved.getRoleGroupId());
        result.setClusterId(saved.getClusterId());
        result.setServiceName(saved.getServiceName());
        result.setConfigVersion(saved.getConfigVersion() + 1);
        result.setConfigJson(JSON.toJSONString(merged.values()));
        result.setConfigJsonMd5(SecureUtil.md5(result.getConfigJson()));
        result.setConfigFileJson(ServiceConfigUtils.serializeConfigFileMap(mergeFiles(target, saved)));
        result.setConfigFileJsonMd5(SecureUtil.md5(result.getConfigFileJson()));
        return result;
    }

    private static Map<String, ServiceConfig> savedValues(ClusterServiceRoleGroupConfig saved) {
        if (saved == null || StringUtils.isBlank(saved.getConfigJson())) {
            throw new BusinessException("DS 已保存配置缺失");
        }
        Map<String, ServiceConfig> values = new LinkedHashMap<>();
        JSON.parseArray(saved.getConfigJson(), ServiceConfig.class).forEach(config -> values.put(config.getName(), config));
        return values;
    }

    private static void mergeValue(ServiceConfig config, Map<String, ServiceConfig> values) {
        ServiceConfig saved = values.get(config.getName());
        if (saved != null) {
            config.setValue(saved.getValue());
        }
        if (config.getValue() == null && config.getDefaultValue() != null) {
            config.setValue(config.getDefaultValue());
        }
    }
}
