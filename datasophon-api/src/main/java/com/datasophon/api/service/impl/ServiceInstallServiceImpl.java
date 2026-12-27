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

package com.datasophon.api.service.impl;

import com.datasophon.api.enums.Status;
import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.exceptions.ServiceException;
import com.datasophon.api.load.GlobalVariables;
import com.datasophon.api.load.ServiceConfigFileMap;
import com.datasophon.api.load.ServiceConfigMap;
import com.datasophon.api.service.ClusterInfoService;
import com.datasophon.api.service.ClusterServiceInstanceRoleGroupService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.ClusterServiceRoleGroupConfigService;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.service.ClusterVariableService;
import com.datasophon.api.service.FrameInfoService;
import com.datasophon.api.service.FrameServiceRoleService;
import com.datasophon.api.service.FrameServiceService;
import com.datasophon.api.service.ServiceInstallService;
import com.datasophon.api.service.cmd.ClusterServiceCommandService;
import com.datasophon.api.service.frame.ServiceDefinitionResolver;
import com.datasophon.api.service.frame.impl.ServiceDefinitionResolverImpl;
import com.datasophon.api.service.upgrade.ServiceUpgradeMutationGuard;
import com.datasophon.api.strategy.ServiceRoleStrategy;
import com.datasophon.api.strategy.ServiceRoleStrategyContext;
import com.datasophon.api.utils.ServiceConfigUtils;
import com.datasophon.common.Constants;
import com.datasophon.common.cache.CacheUtils;
import com.datasophon.common.model.Generators;
import com.datasophon.common.model.ServiceConfig;
import com.datasophon.common.model.ServiceRoleHostMapping;
import com.datasophon.common.storage.MetaStorage;
import com.datasophon.common.storage.StorageUtils;
import com.datasophon.common.storage.vo.ServiceMetaItem;
import com.datasophon.common.utils.HostUtils;
import com.datasophon.common.utils.JacksonUtils;
import com.datasophon.common.utils.Md5Utils;
import com.datasophon.common.utils.PlaceholderUtils;
import com.datasophon.common.utils.Result;
import com.datasophon.common.utils.nexus.NexusFacade;
import com.datasophon.dao.entity.ClusterInfoEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceRoleGroup;
import com.datasophon.dao.entity.ClusterServiceRoleGroupConfig;
import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.dao.enums.NeedRestart;
import com.datasophon.dao.enums.ServiceState;

import org.apache.commons.lang3.StringUtils;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;

import jakarta.servlet.http.HttpServletResponse;

@Service("serviceInstallService")
@Transactional
public class ServiceInstallServiceImpl implements ServiceInstallService {

    private static final Logger logger = LoggerFactory.getLogger(ServiceInstallServiceImpl.class);

    private final ClusterInfoService clusterInfoService;

    private final FrameInfoService frameInfoService;

    private final FrameServiceService frameService;

    private final FrameServiceRoleService frameServiceRoleService;

    private final ClusterServiceCommandService commandService;

    private final ClusterServiceInstanceService serviceInstanceService;

    private final ClusterVariableService variableService;

    private final ClusterServiceInstanceRoleGroupService roleGroupService;

    private final ClusterServiceRoleGroupConfigService groupConfigService;

    private final ClusterServiceRoleInstanceService roleInstanceService;

    private final ServiceUpgradeMutationGuard upgradeMutationGuard;

    private final ServiceDefinitionResolver serviceDefinitionResolver;

    public ServiceInstallServiceImpl(
                                     ClusterInfoService clusterInfoService,
                                     FrameInfoService frameInfoService,
                                     FrameServiceService frameService,
                                     FrameServiceRoleService frameServiceRoleService,
                                     ClusterServiceCommandService commandService,
                                     ClusterServiceInstanceService serviceInstanceService,
                                     ClusterVariableService variableService,
                                     ClusterServiceInstanceRoleGroupService roleGroupService,
                                     ClusterServiceRoleGroupConfigService groupConfigService,
                                     ClusterServiceRoleInstanceService roleInstanceService,
                                     ServiceUpgradeMutationGuard upgradeMutationGuard) {
        this(clusterInfoService, frameInfoService, frameService, frameServiceRoleService,
                commandService, serviceInstanceService, variableService, roleGroupService,
                groupConfigService, roleInstanceService, upgradeMutationGuard,
                new ServiceDefinitionResolverImpl(
                        clusterInfoService, serviceInstanceService, frameService, frameServiceRoleService));
    }

    @Autowired
    public ServiceInstallServiceImpl(
                                     ClusterInfoService clusterInfoService,
                                     FrameInfoService frameInfoService,
                                     FrameServiceService frameService,
                                     FrameServiceRoleService frameServiceRoleService,
                                     ClusterServiceCommandService commandService,
                                     ClusterServiceInstanceService serviceInstanceService,
                                     ClusterVariableService variableService,
                                     ClusterServiceInstanceRoleGroupService roleGroupService,
                                     ClusterServiceRoleGroupConfigService groupConfigService,
                                     ClusterServiceRoleInstanceService roleInstanceService,
                                     ServiceUpgradeMutationGuard upgradeMutationGuard,
                                     @Lazy ServiceDefinitionResolver serviceDefinitionResolver) {
        this.clusterInfoService = clusterInfoService;
        this.frameInfoService = frameInfoService;
        this.frameService = frameService;
        this.frameServiceRoleService = frameServiceRoleService;
        this.commandService = commandService;
        this.serviceInstanceService = serviceInstanceService;
        this.variableService = variableService;
        this.roleGroupService = roleGroupService;
        this.groupConfigService = groupConfigService;
        this.roleInstanceService = roleInstanceService;
        this.upgradeMutationGuard = upgradeMutationGuard;
        this.serviceDefinitionResolver = serviceDefinitionResolver;
    }

    @Override
    public List<ServiceConfig> getServiceConfigOption(Integer clusterId, String serviceName) {
        List<ServiceConfig> list = null;
        ClusterInfoEntity clusterInfo = clusterInfoService.getById(clusterId);

        Map<String, String> globalVariables = GlobalVariables.getVariables(clusterId);

        ClusterServiceInstanceEntity serviceInstance =
                serviceInstanceService.getServiceInstanceByClusterIdAndServiceName(
                        clusterId, serviceName);
        if (Objects.nonNull(serviceInstance)) {
            list = listServiceConfigByServiceInstance(serviceInstance);
        } else {
            FrameServiceEntity frameService =
                    this.frameService.getServiceByFrameCodeAndServiceName(
                            clusterInfo.getClusterFrame(), serviceName);
            list = resolveFrameServiceConfigs(frameService, globalVariables);
        }

        ServiceRoleStrategy serviceRoleHandler = ServiceRoleStrategyContext.getServiceRoleHandler(serviceName);
        if (Objects.nonNull(serviceRoleHandler)) {
            serviceRoleHandler.getConfig(clusterId, list);
        }

        return list;
    }

    @Override
    public List<ServiceConfig> getServiceConfigFromDdl(Integer clusterId, String serviceName) {
        return getServiceConfigFromDdl(clusterId, serviceName, null);
    }

    @Override
    public List<ServiceConfig> getServiceConfigFromDdl(Integer clusterId, String serviceName, Integer frameServiceId) {
        ClusterInfoEntity clusterInfo = clusterInfoService.getById(clusterId);
        ClusterServiceInstanceEntity instance = serviceInstanceService
                .getServiceInstanceByClusterIdAndServiceName(clusterId, serviceName);
        FrameServiceEntity selected = requireSelectedDefinition(clusterInfo, serviceName, frameServiceId);
        FrameServiceEntity frameService = configDefinition(clusterInfo, serviceName, instance, selected);
        return configsFromDefinition(clusterId, serviceName, frameService);
    }

    private List<ServiceConfig> configsFromDefinition(Integer clusterId, String serviceName, FrameServiceEntity frameService) {
        Map<String, String> globalVariables = GlobalVariables.getVariables(clusterId);
        List<ServiceConfig> list = resolveFrameServiceConfigs(frameService, globalVariables);

        ServiceRoleStrategy serviceRoleHandler = ServiceRoleStrategyContext.getServiceRoleHandler(serviceName);
        if (Objects.nonNull(serviceRoleHandler)) {
            serviceRoleHandler.getConfig(clusterId, list);
        }

        return list;
    }

    static List<ServiceConfig> resolveFrameServiceConfigs(
                                                          FrameServiceEntity frameService, Map<String, String> globalVariables) {
        String serviceConfig = frameService.getServiceConfig();
        if (StringUtils.isNotBlank(serviceConfig) && serviceConfig.stripLeading().startsWith("[")) {
            String resolved = PlaceholderUtils.replacePlaceholders(
                    serviceConfig, globalVariables, Constants.REGEX_VARIABLE);
            return applyDefaultValues(JacksonUtils.readList(resolved, ServiceConfig.class));
        }

        var serviceDdl = JacksonUtils.readMap(frameService.getServiceJson());
        if (!(serviceDdl.get("parameters") instanceof List<?> parameters)) {
            throw new ServiceException(500, "服务 DDL 缺少 parameters 配置");
        }
        String resolved = PlaceholderUtils.replacePlaceholders(
                JacksonUtils.write(parameters), globalVariables, Constants.REGEX_VARIABLE);
        return applyDefaultValues(JacksonUtils.readList(resolved, ServiceConfig.class));
    }

    static List<ServiceConfig> applyDefaultValues(List<ServiceConfig> configs) {
        for (ServiceConfig config : configs) {
            if (config.getValue() == null && config.getDefaultValue() != null) {
                config.setValue(config.getDefaultValue());
            }
        }
        return configs;
    }

    @Override
    public void saveServiceConfig(Integer clusterId, String serviceName, List<ServiceConfig> list, Integer roleGroupId) {
        saveServiceConfig(clusterId, serviceName, list, roleGroupId, null);
    }

    @Override
    public void saveServiceConfig(Integer clusterId, String serviceName, List<ServiceConfig> list, Integer roleGroupId,
                                  Integer frameServiceId) {
        ClusterInfoEntity cluster = clusterInfoService.getById(clusterId);
        applyServiceConfig(cluster, serviceName, list, roleGroupId,
                requireSelectedDefinition(cluster, serviceName, frameServiceId), false);
    }

    @Override
    public void saveDeploymentServiceConfig(Integer clusterId, String serviceName, Integer frameServiceId) {
        ClusterInfoEntity cluster = clusterInfoService.getById(clusterId);
        applyServiceConfig(cluster, serviceName, null, -1,
                requireSelectedDefinition(cluster, serviceName, Objects.requireNonNull(frameServiceId)), true);
    }

    private void applyServiceConfig(ClusterInfoEntity clusterInfo, String serviceName, List<ServiceConfig> list,
                                    Integer roleGroupId, FrameServiceEntity selected, boolean deployment) {
        Integer clusterId = clusterInfo.getId();
        ClusterServiceInstanceEntity serviceInstanceEntity = serviceInstanceService
                .getServiceInstanceByClusterIdAndServiceName(clusterId, serviceName);
        boolean existingDs = serviceInstanceEntity != null && "DS".equalsIgnoreCase(serviceInstanceEntity.getServiceName());
        if (serviceInstanceEntity != null) {
            serviceInstanceEntity = !deployment
                    ? upgradeMutationGuard.lockMutableInstance(serviceInstanceEntity.getId(), "修改配置")
                    : upgradeMutationGuard.lockDeploymentWrite(clusterId, serviceInstanceEntity.getId(), selected, "修改部署配置");
            if (serviceInstanceEntity == null) {
                throw new BusinessException("服务实例已被删除，请刷新后重试");
            }
        }

        ClusterServiceInstanceRoleGroup selectedRoleGroup = null;
        if (roleGroupId != null && (existingDs || roleGroupId >= 0)) {
            if (existingDs) {
                QueryWrapper<ClusterServiceInstanceRoleGroup> query = new QueryWrapper<ClusterServiceInstanceRoleGroup>()
                        .eq(Constants.SERVICE_INSTANCE_ID, serviceInstanceEntity.getId());
                if (roleGroupId < 0) {
                    query.eq(Constants.ROLE_GROUP_TYPE, "default");
                } else {
                    query.eq("id", roleGroupId);
                }
                selectedRoleGroup = roleGroupService.getOne(query.last("FOR UPDATE"));
            } else {
                selectedRoleGroup = roleGroupService.getById(roleGroupId);
            }
            if (serviceInstanceEntity == null || selectedRoleGroup == null
                    || !Objects.equals(selectedRoleGroup.getServiceInstanceId(), serviceInstanceEntity.getId())) {
                throw new BusinessException("角色组不属于当前服务实例");
            }
        }

        if (deployment && serviceInstanceEntity != null) {
            ClusterServiceInstanceRoleGroup group = selectedRoleGroup != null ? selectedRoleGroup
                    : roleGroupService.getDefaultRoleGroupByServiceInstanceId(serviceInstanceEntity.getId());
            if (group != null) {
                if (!Objects.equals(group.getServiceInstanceId(), serviceInstanceEntity.getId())) {
                    throw new BusinessException("角色组不属于当前服务实例");
                }
                ClusterServiceRoleGroupConfig saved = existingDs
                        ? groupConfigService.getOne(new QueryWrapper<ClusterServiceRoleGroupConfig>()
                                .eq(Constants.ROLE_GROUP_ID, group.getId())
                                .orderByDesc(Constants.CONFIG_VERSION).last("LIMIT 1 FOR UPDATE"))
                        : groupConfigService.getConfigByRoleGroupId(group.getId());
                if (saved != null && saved.getConfigVersion() != null && saved.getConfigVersion() > 0
                        && StringUtils.isNotBlank(saved.getConfigJson())) {
                    CacheUtils.put("UseRoleGroup_" + serviceInstanceEntity.getId(), group.getId());
                    return;
                }
            }
            if (serviceInstanceEntity.getServiceState() != ServiceState.WAIT_INSTALL) {
                throw new BusinessException("已安装服务缺少有效的已保存配置，拒绝用部署默认值覆盖");
            }
        }

        FrameServiceEntity frameServiceEntity = configDefinition(clusterInfo, serviceName, serviceInstanceEntity,
                deployment && serviceInstanceEntity != null ? null : selected);
        if (deployment) {
            list = configsFromDefinition(clusterId, serviceName, frameServiceEntity);
        }
        ServiceConfigMap.put(clusterInfo.getClusterCode() + Constants.UNDERLINE + serviceName + Constants.CONFIG, list);

        // handler config
        ServiceRoleStrategy serviceRoleHandler = ServiceRoleStrategyContext.getServiceRoleHandler(serviceName);
        if (Objects.nonNull(serviceRoleHandler)) {
            serviceRoleHandler.handlerConfig(clusterId, list, getServiceName(clusterInfo.getClusterFrame(), serviceName));
        }

        // 添加配置数据到全局变量
        for (ServiceConfig serviceConfig : list) {
            if (Boolean.TRUE.equals(serviceConfig.getRegister())) {
                ServiceConfigUtils.generateClusterVariable(clusterId, serviceName,
                        serviceConfig.getName(), registeredVariableValue(serviceConfig));
            }
        }

        // 构建configFileMap
        Map<String, ServiceConfig> map = new HashMap<>();
        for (ServiceConfig serviceConfig : list) {
            map.put(serviceConfig.getName(), serviceConfig);
        }
        Map<Generators, List<ServiceConfig>> configFileMap = buildConfigFileMap(serviceName, clusterInfo, frameServiceEntity, map,
                selected != null || (serviceInstanceEntity != null && serviceInstanceEntity.getFrameServiceId() != null));

        ClusterServiceInstanceRoleGroup serviceInstanceRoleGroup = null;
        if (serviceInstanceEntity == null) {
            serviceInstanceEntity = saveServiceInstance(clusterId, serviceName, frameServiceEntity);
            serviceInstanceRoleGroup = saveDefaultServiceInstanceRoleGroup(clusterId, serviceName, serviceInstanceEntity);
        } else if (roleGroupId == null) {
            serviceInstanceRoleGroup = saveNewRoleGroup(serviceInstanceEntity);
        } else if (!existingDs && roleGroupId < 0) {
            serviceInstanceRoleGroup = roleGroupService.getDefaultRoleGroupByServiceInstanceId(serviceInstanceEntity.getId());
        } else {
            serviceInstanceRoleGroup = selectedRoleGroup;
        }
        Integer usedRoleGroupId = serviceInstanceRoleGroup.getId();
        CacheUtils.put("UseRoleGroup_" + serviceInstanceEntity.getId(), usedRoleGroupId);

        ClusterServiceRoleGroupConfig config = existingDs
                ? groupConfigService.getOne(new QueryWrapper<ClusterServiceRoleGroupConfig>()
                        .eq(Constants.ROLE_GROUP_ID, usedRoleGroupId)
                        .orderByDesc(Constants.CONFIG_VERSION).last("LIMIT 1 FOR UPDATE"))
                : groupConfigService.getConfigByRoleGroupId(usedRoleGroupId);
        ClusterServiceRoleGroupConfig newConfig = new ClusterServiceRoleGroupConfig();
        newConfig.setRoleGroupId(serviceInstanceRoleGroup.getId());
        newConfig.setClusterId(clusterId);
        newConfig.setCreateTime(new Date());
        newConfig.setUpdateTime(new Date());
        newConfig.setServiceName(serviceName);
        buildConfig(list, configFileMap, newConfig);
        if (config == null) {
            newConfig.setConfigVersion(1);
        } else {
            newConfig.setConfigVersion(config.getConfigVersion() + 1);
            if (requiresRestart(serviceName, config, newConfig)) {
                roleInstanceService.updateToNeedRestart(usedRoleGroupId);
                roleGroupService.updateToNeedRestart(usedRoleGroupId);
                serviceInstanceEntity.setNeedRestart(NeedRestart.YES);
            }
        }
        groupConfigService.save(newConfig);
        // update service instance
        if (serviceInstanceEntity.getFrameServiceId() == null && ServiceState.WAIT_INSTALL.equals(serviceInstanceEntity.getServiceState())) {
            serviceInstanceEntity.setFrameServiceId(frameServiceEntity.getId());
        }
        serviceInstanceEntity.setUpdateTime(new Date());
        serviceInstanceEntity.setLabel(frameServiceEntity.getLabel());
        serviceInstanceService.updateById(serviceInstanceEntity);
    }

    /**
     * DS apiToken is platform-only and absent from configFileJson, so saving only it needs no role restart.
     * TODO: 硬编码服务名分支是临时方案；下一个需要"仅改配置、无需重启"的服务应把该能力提升为
     * DDL 层参数级属性（如 requiresRestart: false），而不是在此堆叠更多 if 分支。
     */
    static boolean requiresRestart(String serviceName,
                                   ClusterServiceRoleGroupConfig current,
                                   ClusterServiceRoleGroupConfig next) {
        return !"DS".equals(serviceName)
                || !Objects.equals(current.getConfigFileJson(), next.getConfigFileJson());
    }

    static String registeredVariableValue(ServiceConfig config) {
        if (config.getValue() == null) {
            throw new ServiceException(500, "注册配置项缺少有效值: " + config.getName());
        }
        Object value = config.getValue();
        return value instanceof List<?> || value instanceof Map<?, ?> ? JacksonUtils.write(value) : String.valueOf(value);
    }

    private String getServiceName(String frameCode, String serviceRoleName) {
        return frameServiceRoleService.getServiceName(frameCode, serviceRoleName);
    }

    @Override
    public void saveServiceRoleHostMapping(Integer clusterId, List<ServiceRoleHostMapping> list) {
        applyServiceRoleHostMapping(clusterInfoService.getById(clusterId), list, Map.of());
    }

    @Override
    public void saveDeploymentRoleHostMapping(Integer clusterId, List<ServiceRoleHostMapping> list,
                                              Map<String, FrameServiceEntity> targets) {
        applyServiceRoleHostMapping(clusterInfoService.getById(clusterId), list, targets);
    }

    @SuppressWarnings("unchecked")
    private void applyServiceRoleHostMapping(ClusterInfoEntity clusterInfo, List<ServiceRoleHostMapping> list,
                                             Map<String, FrameServiceEntity> targets) {
        Integer clusterId = clusterInfo.getId();
        Map<String, String> servicesByRole = new HashMap<>();
        for (ServiceRoleHostMapping mapping : list) {
            serviceValidation(mapping);
            servicesByRole.computeIfAbsent(mapping.getServiceRole(), role -> getServiceName(clusterInfo.getClusterFrame(), role));
        }
        Set<String> affected = new HashSet<>(targets.keySet());
        affected.addAll(servicesByRole.values());
        List<ClusterServiceInstanceEntity> instances = new ArrayList<>();
        Map<Integer, FrameServiceEntity> targetByInstanceId = new HashMap<>();
        for (String service : affected) {
            ClusterServiceInstanceEntity instance =
                    serviceInstanceService.getServiceInstanceByClusterIdAndServiceName(clusterId, service);
            if (instance == null) {
                continue;
            }
            instances.add(instance);
            FrameServiceEntity target = targets.get(service);
            if (target != null && instance.getId() != null) {
                targetByInstanceId.put(instance.getId(), target);
            }
        }
        instances.sort(Comparator.comparing(ClusterServiceInstanceEntity::getId, Comparator.nullsLast(Integer::compareTo)));
        for (ClusterServiceInstanceEntity instance : instances) {
            FrameServiceEntity target = targetByInstanceId.get(instance.getId());
            if (target != null) {
                upgradeMutationGuard.lockDeploymentWrite(clusterId, instance.getId(), target, "更改部署主机映射");
            } else {
                upgradeMutationGuard.lockMutableInstance(instance.getId(), "更改主机映射");
            }
        }
        String hostMapKey = clusterInfo.getClusterCode() + Constants.UNDERLINE + Constants.SERVICE_ROLE_HOST_MAPPING;
        Map<String, List<String>> map = new HashMap<>();
        if (CacheUtils.containsKey(hostMapKey)) {
            map = (Map<String, List<String>>) CacheUtils.get(hostMapKey);
        }

        for (ServiceRoleHostMapping serviceRoleHostMapping : list) {
            List<String> hosts = serviceRoleHostMapping.getHosts();

            map.put(serviceRoleHostMapping.getServiceRole(), hosts);

            ServiceRoleStrategy serviceRoleHandler = ServiceRoleStrategyContext.getServiceRoleHandler(serviceRoleHostMapping.getServiceRole());
            String serviceName = servicesByRole.get(serviceRoleHostMapping.getServiceRole());

            if (!hosts.isEmpty()) {
                String serviceRole = serviceRoleHostMapping.getServiceRole();
                ServiceConfigUtils.generateClusterVariable(clusterId, serviceName,
                        String.format("%s.%s", serviceRole, GlobalVariables.HOST), String.join(",", hosts));
                ServiceConfigUtils.generateClusterVariable(clusterId, serviceName,
                        String.format("%s.%s", serviceRole, GlobalVariables.HOST_IP),
                        hosts.stream().map(HostUtils::getIp).collect(Collectors.joining(",")));
            }

            if (Objects.nonNull(serviceRoleHandler)) {
                serviceRoleHandler.handler(clusterId, hosts, serviceName);
            }
        }

        CacheUtils.put(
                clusterInfo.getClusterCode()
                        + Constants.UNDERLINE
                        + Constants.SERVICE_ROLE_HOST_MAPPING,
                map);
    }

    @Override
    public Result getServiceRoleDeployOverview(Integer clusterId) {
        ClusterInfoEntity clusterInfo = clusterInfoService.getById(clusterId);
        @SuppressWarnings("unchecked")
        HashMap<String, List<String>> map =
                (HashMap<String, List<String>>) CacheUtils.get(
                        clusterInfo.getClusterCode()
                                + Constants.UNDERLINE
                                + Constants.SERVICE_ROLE_HOST_MAPPING);
        return Result.success(map);
    }

    @Override
    public void downloadTemplate(String frameCode, String serviceName, String templateName, String metaPath, HttpServletResponse response) throws IOException {
        String path;
        try {
            path = ServiceMetaItem.normalizeVersionPath(metaPath);
        } catch (IllegalArgumentException e) {
            response.sendError(HttpServletResponse.SC_BAD_REQUEST, e.getMessage());
            return;
        }
        if (!isSafeTemplatePath(templateName)
                || (StringUtils.isNotBlank(frameCode) && !isSafePathSegment(frameCode))
                || (StringUtils.isNotBlank(serviceName) && !isSafePathSegment(serviceName))) {
            response.sendError(HttpServletResponse.SC_BAD_REQUEST, "invalid template path");
            return;
        }

        if (StringUtils.isBlank(frameCode) && StringUtils.isNotBlank(serviceName)) {
            List<String> frameCodes = frameService
                    .list(new QueryWrapper<FrameServiceEntity>()
                            .select("frame_code")
                            .eq("service_name", serviceName))
                    .stream()
                    .map(FrameServiceEntity::getFrameCode)
                    .filter(StringUtils::isNotBlank)
                    .distinct()
                    .toList();
            if (frameCodes.size() > 1) {
                response.sendError(HttpServletResponse.SC_BAD_REQUEST,
                        "frameCode is required when serviceName exists in multiple frameworks");
                return;
            }
            if (frameCodes.size() == 1) {
                frameCode = frameCodes.get(0);
            }
        }

        boolean scoped = StringUtils.isNotBlank(frameCode) && StringUtils.isNotBlank(serviceName);
        if (!path.isEmpty() && !scoped) {
            response.sendError(HttpServletResponse.SC_BAD_REQUEST, "versioned template requires frameCode and serviceName");
            return;
        }

        response.reset();
        response.setContentType("application/octet-stream");
        response.setHeader("Content-Disposition", "attachment;filename=" + templateName.replace("/", "_"));
        try (OutputStream out = response.getOutputStream()) {
            boolean found;
            try {
                found = scoped && downloadTemplateFromMeta(frameCode, serviceName, templateName, path, out);
            } catch (IllegalStateException e) {
                if (path.isEmpty()) {
                    throw e;
                }
                response.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE, "版本模板存储不可用：" + serviceName + "/" + path + "/" + templateName);
                return;
            }
            if (!found && !path.isEmpty()) {
                response.sendError(HttpServletResponse.SC_NOT_FOUND, "版本模板不存在：" + serviceName + "/" + path + "/" + templateName);
                return;
            }
            if (!found && !downloadTemplateFromFlatPath(templateName, out)) {
                response.reset();
                response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            }
        }
    }

    private boolean downloadTemplateFromMeta(String frameCode, String serviceName, String templateName,
                                             String metaPath, OutputStream out) throws IOException {
        MetaStorage metaStorage;
        try {
            metaStorage = StorageUtils.getMetaStorage();
        } catch (IllegalStateException e) {
            if (!metaPath.isEmpty()) {
                throw e;
            }
            logger.warn("meta storage unavailable, fallback to flat template path, templateName: {}, {}", templateName, e.getMessage());
            return false;
        }
        ServiceMetaItem item = new ServiceMetaItem();
        item.setFramework(frameCode);
        item.setServiceName(serviceName);
        item.setType(MetaStorage.PHYSICAL);
        if (!metaPath.isEmpty()) {
            item.setVersionPath(metaPath);
        }
        try {
            metaStorage.downResource(item, "templates/" + templateName, () -> out);
            return true;
        } catch (FileNotFoundException missingTemplate) {
            return false;
        }
    }

    /**
     * 兼容三方安装包（config/template/ 上传约定）的历史扁平路径 /template/{templateName}。
     */
    private boolean downloadTemplateFromFlatPath(String templateName, OutputStream out) throws IOException {
        try {
            String url = NexusFacade.getRawRepoClient().getNexusRawObjectUrl(String.format("/template/%s", templateName));
            NexusFacade.getCommonClient().download(url, out);
            return true;
        } catch (FileNotFoundException e) {
            return false;
        }
    }

    private boolean isSafePathSegment(String value) {
        if (StringUtils.isBlank(value) || ".".equals(value) || "..".equals(value)) {
            return false;
        }
        return value.chars().noneMatch(c -> c == '/' || c == '\\' || c == '?' || c == '#' || Character.isISOControl(c));
    }

    private boolean isSafeTemplatePath(String value) {
        if (StringUtils.isBlank(value) || value.startsWith("/") || value.contains("\\")
                || value.indexOf('?') >= 0 || value.indexOf('#') >= 0
                || value.chars().anyMatch(Character::isISOControl)) {
            return false;
        }
        for (String segment : value.split("/", -1)) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                return false;
            }
        }
        return true;
    }

    @Override
    public Result getServiceRoleHostMapping(Integer clusterId) {
        return null;
    }

    @Override
    public Result checkServiceDependency(Integer clusterId, List<Integer> serviceIds) {
        List<ClusterServiceInstanceEntity> serviceInstanceList = serviceInstanceService.listRunningServiceInstance(clusterId);
        Map<String, ClusterServiceInstanceEntity> instanceMap = serviceInstanceList.stream()
                .collect(
                        Collectors.toMap(
                                ClusterServiceInstanceEntity::getServiceName,
                                e -> e,
                                (v1, v2) -> v1));

        List<FrameServiceEntity> list = frameService.listServices(serviceIds);
        Map<String, FrameServiceEntity> serviceMap =
                list.stream()
                        .collect(
                                Collectors.toMap(
                                        FrameServiceEntity::getServiceName,
                                        e -> e,
                                        (v1, v2) -> v1));
        for (FrameServiceEntity frameServiceEntity : list) {
            for (String dependService : frameServiceEntity.getDependencies().split(",")) {
                if (StringUtils.isNotBlank(dependService)
                        && !instanceMap.containsKey(dependService)
                        && !serviceMap.containsKey(dependService)) {
                    return Result.error(
                            frameServiceEntity.getServiceName()
                                    + " install depends on "
                                    + dependService
                                    + ",please make sure that you have selected it or that "
                                    + dependService
                                    + " is normal and running");
                }
            }
        }
        return Result.success();
    }

    private ClusterServiceInstanceRoleGroup saveNewRoleGroup(
                                                             ClusterServiceInstanceEntity serviceInstanceEntity) {
        long count =
                roleGroupService.count(
                        new QueryWrapper<ClusterServiceInstanceRoleGroup>()
                                .eq(Constants.ROLE_GROUP_TYPE, "auto")
                                .eq(Constants.SERVICE_INSTANCE_ID, serviceInstanceEntity.getId()));
        ClusterServiceInstanceRoleGroup roleGroup = new ClusterServiceInstanceRoleGroup();
        long num = count + 1;
        roleGroup.setRoleGroupName("RoleGroup" + num);
        roleGroup.setServiceInstanceId(serviceInstanceEntity.getId());
        roleGroup.setServiceName(serviceInstanceEntity.getServiceName());
        roleGroup.setClusterId(serviceInstanceEntity.getClusterId());
        roleGroup.setRoleGroupType("auto");
        roleGroupService.save(roleGroup);
        return roleGroup;
    }

    private ClusterServiceInstanceRoleGroup saveDefaultServiceInstanceRoleGroup(
                                                                                Integer clusterId,
                                                                                String serviceName,
                                                                                ClusterServiceInstanceEntity serviceInstanceEntity) {
        ClusterServiceInstanceRoleGroup clusterServiceInstanceRoleGroup =
                new ClusterServiceInstanceRoleGroup();
        clusterServiceInstanceRoleGroup.setServiceInstanceId(serviceInstanceEntity.getId());
        clusterServiceInstanceRoleGroup.setClusterId(clusterId);
        clusterServiceInstanceRoleGroup.setRoleGroupName("默认角色组");
        clusterServiceInstanceRoleGroup.setServiceName(serviceName);
        clusterServiceInstanceRoleGroup.setRoleGroupType("default");
        roleGroupService.save(clusterServiceInstanceRoleGroup);
        return clusterServiceInstanceRoleGroup;
    }

    private ClusterServiceInstanceEntity saveServiceInstance(
                                                             Integer clusterId, String serviceName,
                                                             FrameServiceEntity frameServiceEntity) {
        ClusterServiceInstanceEntity serviceInstanceEntity;
        serviceInstanceEntity = new ClusterServiceInstanceEntity();
        serviceInstanceEntity.setClusterId(clusterId);
        serviceInstanceEntity.setServiceState(ServiceState.WAIT_INSTALL);
        serviceInstanceEntity.setServiceName(serviceName);
        serviceInstanceEntity.setLabel(frameServiceEntity.getLabel());
        serviceInstanceEntity.setCreateTime(new Date());
        serviceInstanceEntity.setUpdateTime(new Date());
        serviceInstanceEntity.setNeedRestart(NeedRestart.NO);
        serviceInstanceEntity.setFrameServiceId(frameServiceEntity.getId());
        serviceInstanceEntity.setSortNum(frameServiceEntity.getSortNum());
        serviceInstanceService.save(serviceInstanceEntity);
        return serviceInstanceEntity;
    }

    private FrameServiceEntity requireSelectedDefinition(ClusterInfoEntity cluster, String serviceName, Integer id) {
        if (id == null) {
            return null;
        }
        FrameServiceEntity selected = frameService.getById(id);
        if (selected == null || !Objects.equals(selected.getServiceName(), serviceName)
                || !Objects.equals(selected.getFrameCode(), cluster.getClusterFrame())) {
            throw new ServiceException(400, "指定服务版本不属于当前集群框架或服务");
        }
        return selected;
    }

    private FrameServiceEntity configDefinition(ClusterInfoEntity clusterInfo, String serviceName,
                                                ClusterServiceInstanceEntity instance, FrameServiceEntity selected) {
        if (instance != null && instance.getFrameServiceId() != null) {
            if (selected != null && !Objects.equals(instance.getFrameServiceId(), selected.getId())) {
                throw new ServiceException(400, "所选版本与服务实例绑定版本不一致");
            }
            return serviceDefinitionResolver.resolveForInstance(instance);
        }
        if (selected != null && (instance == null || ServiceState.WAIT_INSTALL.equals(instance.getServiceState()))) {
            return selected;
        }
        if (instance != null && "DS".equalsIgnoreCase(serviceName)) {
            throw new ServiceException(500, "DS 服务实例当前定义不存在或与集群框架不匹配");
        }
        return frameService.getServiceByFrameCodeAndServiceName(clusterInfo.getClusterFrame(), serviceName);
    }

    private Map<Generators, List<ServiceConfig>> buildConfigFileMap(
                                                                    String serviceName,
                                                                    ClusterInfoEntity clusterInfo,
                                                                    FrameServiceEntity frameService,
                                                                    Map<String, ServiceConfig> map, boolean bound) {
        if (frameService != null && StringUtils.isNotBlank(frameService.getConfigFileJson())) {
            Map<Generators, List<ServiceConfig>> configFileMap = new HashMap<>();
            Map<Generators, List<ServiceConfig>> configMap = ServiceConfigUtils.parseConfigFileMap(frameService.getConfigFileJson());
            configMap.forEach((generators, serviceConfigs) -> {
                for (ServiceConfig config : serviceConfigs) {
                    if (map.containsKey(config.getName())) {
                        ServiceConfig newConfig = map.get(config.getName());
                        config.setValue(map.get(config.getName()).getValue());
                        config.setHidden(newConfig.isHidden());
                        config.setRequired(newConfig.isRequired());
                        config.setEnabled(newConfig.isEnabled());
                    }
                }
                configFileMap.put(generators, serviceConfigs);
            });
            return configFileMap;
        }
        if (bound) {
            return new HashMap<>();
        }
        String cacheKey = clusterInfo.getClusterFrame()
                + Constants.UNDERLINE
                + serviceName
                + Constants.CONFIG_FILE;
        if (ServiceConfigFileMap.exists(cacheKey)) {
            return mergeConfigFileMap(ServiceConfigFileMap.get(cacheKey), map);
        }
        return new HashMap<>();
    }

    static Map<Generators, List<ServiceConfig>> mergeConfigFileMap(
                                                                   Map<Generators, List<ServiceConfig>> template,
                                                                   Map<String, ServiceConfig> currentConfigs) {
        Map<Generators, List<ServiceConfig>> result = new HashMap<>();
        template.forEach((generator, templateConfigs) -> {
            List<ServiceConfig> configs = templateConfigs.stream()
                    .map(templateConfig -> currentConfigs.getOrDefault(templateConfig.getName(), templateConfig))
                    .toList();
            result.put(generator, configs);
        });
        return result;
    }

    private void buildConfig(
                             List<ServiceConfig> list,
                             Map<Generators, List<ServiceConfig>> configFileMap,
                             ClusterServiceRoleGroupConfig roleGroupConfig) {
        String configJson = JacksonUtils.write(list);
        String configFileJson = ServiceConfigUtils.serializeConfigFileMap(configFileMap);
        roleGroupConfig.setConfigJson(configJson);
        roleGroupConfig.setConfigJsonMd5(Md5Utils.md5Hex(configJson));
        roleGroupConfig.setConfigFileJson(configFileJson);
        roleGroupConfig.setConfigFileJsonMd5(Md5Utils.md5Hex(configFileJson));
    }

    private void serviceValidation(ServiceRoleHostMapping serviceRoleHostMapping) {
        String serviceRole = serviceRoleHostMapping.getServiceRole();
        List<String> hosts = serviceRoleHostMapping.getHosts();

        if ("JournalNode".equals(serviceRole) && hosts.size() != 3) {
            throw new ServiceException(Status.THREE_JOURNALNODE_DEPLOYMENTS_REQUIRED.getMsg());
        }
        if ("NameNode".equals(serviceRole) && hosts.size() != 2) {
            throw new ServiceException(Status.TWO_NAMENODES_NEED_TO_BE_DEPLOYED.getMsg());
        }
        if ("ZKFC".equals(serviceRole) && hosts.size() != 2) {
            throw new ServiceException(Status.TWO_ZKFC_DEVICES_ARE_REQUIRED.getMsg());
        }
        if ("ResourceManager".equals(serviceRole) && hosts.size() != 2) {
            throw new ServiceException(Status.TWO_RESOURCEMANAGER_ARE_DEPLOYED.getMsg());
        }
        if ("ZkServer".equals(serviceRole) && (hosts.size() & 1) == 0) {
            throw new ServiceException(Status.ODD_NUMBER_ARE_REQUIRED_FOR_ZKSERVER.getMsg());
        }
        if ("DorisFE".equals(serviceRole) && (hosts.size() & 1) == 0) {
            throw new ServiceException(Status.ODD_NUMBER_ARE_REQUIRED_FOR_DORISFE.getMsg());
        }
        if ("KyuubiServer".equals(serviceRole) && hosts.size() != 2) {
            throw new ServiceException(Status.TWO_KYUUBISERVERS_NEED_TO_BE_DEPLOYED.getMsg());
        }
        if ("Etcd".equals(serviceRole) && hosts.size() != 3) {
            throw new ServiceException(Status.THREE_ETCD_NEED_TO_BE_DEPLOYED.getMsg());
        }
    }

    private List<ServiceConfig> listServiceConfigByServiceInstance(
                                                                   ClusterServiceInstanceEntity serviceInstance) {
        ClusterServiceInstanceRoleGroup roleGroup =
                roleGroupService.getDefaultRoleGroupByServiceInstanceId(serviceInstance.getId());
        ClusterServiceRoleGroupConfig config =
                groupConfigService.getConfigByRoleGroupId(roleGroup.getId());
        return JacksonUtils.readList(config.getConfigJson(), ServiceConfig.class);
    }
}
