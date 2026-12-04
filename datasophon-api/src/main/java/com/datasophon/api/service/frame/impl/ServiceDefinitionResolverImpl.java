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

package com.datasophon.api.service.frame.impl;

import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.load.ServiceInfoMap;
import com.datasophon.api.load.ServiceRoleMap;
import com.datasophon.api.service.ClusterInfoService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.FrameServiceRoleService;
import com.datasophon.api.service.FrameServiceService;
import com.datasophon.api.service.frame.ServiceDefinitionResolver;
import com.datasophon.common.Constants;
import com.datasophon.common.model.ServiceInfo;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.model.ServiceUpgradePolicy;
import com.datasophon.common.utils.SemanticVersionUtils;
import com.datasophon.dao.entity.ClusterInfoEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.dao.entity.FrameServiceRoleEntity;
import com.datasophon.dao.mapper.FrameServiceMapper;

import org.apache.commons.lang3.StringUtils;

import java.util.Collections;
import java.util.List;
import java.util.Objects;

import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import com.alibaba.fastjson2.JSON;

@Service("serviceDefinitionResolver")
public class ServiceDefinitionResolverImpl implements ServiceDefinitionResolver {

    private final ClusterInfoService clusterInfoService;
    private final ClusterServiceInstanceService serviceInstanceService;
    private final FrameServiceService frameServiceService;
    private final FrameServiceRoleService frameServiceRoleService;

    public ServiceDefinitionResolverImpl(
                                         @Lazy ClusterInfoService clusterInfoService,
                                         @Lazy ClusterServiceInstanceService serviceInstanceService,
                                         @Lazy FrameServiceService frameServiceService,
                                         @Lazy FrameServiceRoleService frameServiceRoleService) {
        this.clusterInfoService = clusterInfoService;
        this.serviceInstanceService = serviceInstanceService;
        this.frameServiceService = frameServiceService;
        this.frameServiceRoleService = frameServiceRoleService;
    }

    @Override
    public FrameServiceEntity resolveForInstance(ClusterServiceInstanceEntity instance) {
        if (instance == null) {
            throw new BusinessException("服务实例不存在，无法解析绑定版本定义");
        }
        ClusterInfoEntity cluster = instance.getClusterId() == null ? null : clusterInfoService.getById(instance.getClusterId());
        if (instance.getFrameServiceId() != null) {
            FrameServiceEntity definition = frameServiceService.getById(instance.getFrameServiceId());
            if (definition == null || !StringUtils.equalsIgnoreCase(instance.getServiceName(), definition.getServiceName())) {
                throw new BusinessException(String.format(
                        "服务 %s 实例绑定的版本定义(%s)不存在或名称不匹配",
                        instance.getServiceName(), instance.getFrameServiceId()));
            }
            if (cluster != null && StringUtils.isNotBlank(cluster.getClusterFrame())
                    && !Objects.equals(cluster.getClusterFrame(), definition.getFrameCode())) {
                throw new BusinessException(String.format(
                        "服务 %s 绑定定义框架(%s)与集群框架(%s)不匹配",
                        instance.getServiceName(), definition.getFrameCode(), cluster.getClusterFrame()));
            }
            return definition;
        }
        if (cluster == null || StringUtils.isBlank(cluster.getClusterFrame())) {
            throw new BusinessException(String.format("服务 %s 缺少集群框架与绑定版本定义", instance.getServiceName()));
        }
        FrameServiceEntity latest = frameServiceService.getServiceByFrameCodeAndServiceName(
                cluster.getClusterFrame(), instance.getServiceName());
        if (latest == null) {
            throw new BusinessException(String.format(
                    "未找到框架 %s 下服务 %s 的定义", cluster.getClusterFrame(), instance.getServiceName()));
        }
        return latest;
    }

    @Override
    public FrameServiceEntity resolveForServiceId(Integer serviceInstanceId) {
        if (serviceInstanceId == null) {
            throw new BusinessException("服务实例 ID 不能为空");
        }
        ClusterServiceInstanceEntity instance = serviceInstanceService.getById(serviceInstanceId);
        return resolveForInstance(instance);
    }

    @Override
    public FrameServiceEntity resolveForClusterAndService(Integer clusterId, String serviceName) {
        if (clusterId == null || StringUtils.isBlank(serviceName)) {
            throw new BusinessException("集群 ID 或服务名称不能为空");
        }
        ClusterServiceInstanceEntity instance = serviceInstanceService
                .getServiceInstanceByClusterIdAndServiceName(clusterId, serviceName);
        if (instance != null) {
            return resolveForInstance(instance);
        }
        ClusterInfoEntity cluster = clusterInfoService.getById(clusterId);
        if (cluster == null || StringUtils.isBlank(cluster.getClusterFrame())) {
            throw new BusinessException("集群不存在或缺少框架标识：" + clusterId);
        }
        FrameServiceEntity latest = frameServiceService.getServiceByFrameCodeAndServiceName(
                cluster.getClusterFrame(), serviceName);
        if (latest == null) {
            throw new BusinessException(String.format(
                    "未找到框架 %s 下服务 %s 的定义", cluster.getClusterFrame(), serviceName));
        }
        return latest;
    }

    @Override
    public ServiceInfo resolveServiceInfoForInstance(ClusterServiceInstanceEntity instance) {
        FrameServiceEntity definition = resolveForInstance(instance);
        if (StringUtils.isNotBlank(definition.getServiceJson())) {
            ServiceInfo parsed = JSON.parseObject(definition.getServiceJson(), ServiceInfo.class);
            if (parsed != null) {
                return parsed;
            }
        }
        if (instance.getFrameServiceId() == null && StringUtils.isNotBlank(definition.getFrameCode())) {
            ServiceInfo cached = ServiceInfoMap.get(definition.getFrameCode() + Constants.UNDERLINE + definition.getServiceName());
            if (cached != null) {
                return cached;
            }
        }
        return null;
    }

    @Override
    public FrameServiceRoleEntity resolveRoleForInstance(ClusterServiceInstanceEntity instance, String roleName) {
        if (StringUtils.isBlank(roleName)) {
            throw new BusinessException("角色名称不能为空");
        }
        FrameServiceEntity definition = resolveForInstance(instance);
        FrameServiceRoleEntity role = frameServiceRoleService
                .getServiceRoleByServiceIdAndServiceRoleName(definition.getId(), roleName);
        if (role == null) {
            throw new BusinessException(String.format(
                    "服务 %s 版本 %s 缺少角色 %s 定义",
                    definition.getServiceName(), definition.getServiceVersion(), roleName));
        }
        return role;
    }

    @Override
    public ServiceRoleInfo resolveRoleInfoForInstance(ClusterServiceInstanceEntity instance, String roleName) {
        FrameServiceRoleEntity role = resolveRoleForInstance(instance, roleName);
        ServiceRoleInfo roleInfo = StringUtils.isBlank(role.getServiceRoleJson())
                ? null
                : JSON.parseObject(role.getServiceRoleJson(), ServiceRoleInfo.class);
        if (roleInfo == null && instance.getFrameServiceId() == null && StringUtils.isNotBlank(role.getFrameCode())) {
            roleInfo = ServiceRoleMap.get(
                    role.getFrameCode() + Constants.UNDERLINE + instance.getServiceName() + Constants.UNDERLINE + roleName);
        }
        if (roleInfo != null) {
            if (StringUtils.isBlank(roleInfo.getParentName())) {
                roleInfo.setParentName(instance.getServiceName());
            }
            if (StringUtils.isBlank(roleInfo.getFrameCode())) {
                roleInfo.setFrameCode(role.getFrameCode());
            }
        }
        return roleInfo;
    }

    @Override
    public List<FrameServiceEntity> resolveUpgradeCandidates(Integer clusterId, Integer instanceId) {
        ClusterServiceInstanceEntity instance = serviceInstanceService.getById(instanceId);
        if (instance == null || !Objects.equals(clusterId, instance.getClusterId())) {
            throw new BusinessException("服务实例不属于当前集群或不存在");
        }
        FrameServiceEntity current = resolveForInstance(instance);
        if (current.getFrameId() == null || StringUtils.isBlank(current.getServiceVersion())) {
            return Collections.emptyList();
        }
        List<FrameServiceEntity> definitions = frameServiceService.lambdaQuery()
                .eq(FrameServiceEntity::getFrameId, current.getFrameId())
                .eq(FrameServiceEntity::getServiceName, current.getServiceName())
                .list();
        if (definitions == null || definitions.isEmpty()) {
            return Collections.emptyList();
        }
        return definitions.stream()
                .filter(candidate -> StringUtils.isNotBlank(candidate.getServiceVersion()))
                .filter(candidate -> FrameServiceMapper.compareVersions(
                        candidate.getServiceVersion(), current.getServiceVersion()) > 0)
                .filter(candidate -> isCandidateCompatible(current.getServiceVersion(), candidate))
                .sorted((left, right) -> FrameServiceMapper.compareVersions(
                        left.getServiceVersion(), right.getServiceVersion()))
                .toList();
    }

    private boolean isCandidateCompatible(String sourceVersion, FrameServiceEntity candidate) {
        if (StringUtils.isBlank(candidate.getServiceJson())) {
            return true;
        }
        ServiceInfo info = JSON.parseObject(candidate.getServiceJson(), ServiceInfo.class);
        if (info == null) {
            return false;
        }
        ServiceUpgradePolicy policy = info.resolveUpgradePolicy();
        if (policy == null) {
            return true;
        }
        if (!SemanticVersionUtils.isValid(sourceVersion)
                || !SemanticVersionUtils.isInRange(sourceVersion, policy.getMinSourceVersion(), policy.getMaxSourceVersionExclusive())) {
            return false;
        }
        if (policy.getBlockedSourceRanges() != null) {
            for (ServiceUpgradePolicy.BlockedSourceRange range : policy.getBlockedSourceRanges()) {
                if (range != null
                        && StringUtils.isNotBlank(range.getMinimumInclusive())
                        && StringUtils.isNotBlank(range.getMaximumExclusive())
                        && SemanticVersionUtils.isInRange(sourceVersion, range.getMinimumInclusive(), range.getMaximumExclusive())) {
                    return false;
                }
            }
        }
        return true;
    }
}
