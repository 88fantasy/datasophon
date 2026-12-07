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

package com.datasophon.api.master.service;

import com.datasophon.api.master.handler.k8s.K8sAgentUninstallHandler;
import com.datasophon.api.observability.OtelDorisReaderFactory;
import com.datasophon.api.service.ClusterInfoService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.ClusterServiceRoleGroupConfigService;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.service.ClusterVariableService;
import com.datasophon.api.service.cluster.K8sClusterConfigService;
import com.datasophon.api.service.cluster.K8sClusterNamespaceService;
import com.datasophon.api.service.host.ClusterHostService;
import com.datasophon.api.service.instance.K8sServiceInstanceService;
import com.datasophon.api.service.instance.K8sServiceInstanceValuesService;
import com.datasophon.api.service.k8s.K8sService;
import com.datasophon.api.utils.ServiceConfigUtils;
import com.datasophon.api.vo.k8s.K8sConnectionResult;
import com.datasophon.common.Constants;
import com.datasophon.common.model.Generators;
import com.datasophon.common.model.ServiceConfig;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.common.utils.Result;
import com.datasophon.dao.entity.ClusterInfoEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceRoleGroupConfig;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.entity.DsUpgradeAttemptEntity;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.dao.entity.cluster.K8sClusterConfig;
import com.datasophon.dao.enums.ClusterArchType;
import com.datasophon.dao.enums.ManageMode;
import com.datasophon.dao.mapper.DsUpgradeAttemptMapper;
import com.datasophon.dao.mapper.ServiceUpgradeAttemptMapper;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import com.alibaba.fastjson2.JSONArray;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;

import cn.hutool.core.date.DateUtil;

/**
 * 集群删除 Spring Service，业务逻辑完全来自 {@link ClusterDeleteActor}。
 */
@Service
public class ClusterDeleteService {

    private static final Logger logger = LoggerFactory.getLogger(ClusterDeleteService.class);
    private static final String DEPRECATED = "Deprecated";

    private final ClusterInfoService clusterInfoService;
    private final ClusterServiceRoleInstanceService roleInstanceService;
    private final ClusterServiceRoleGroupConfigService roleGroupConfigService;
    private final ClusterServiceInstanceService serviceInstanceService;
    private final ClusterHostService hostService;
    private final K8sClusterConfigService k8sClusterConfigService;
    private final K8sServiceInstanceService k8sServiceInstanceService;
    private final K8sServiceInstanceValuesService k8sServiceInstanceValuesService;
    private final K8sClusterNamespaceService k8sClusterNamespaceService;
    private final K8sService k8sService;
    private final ClusterVariableService clusterVariableService;
    private final OtelDorisReaderFactory otelDorisReaderFactory;
    private final ServiceRoleConfigDispatcher serviceRoleConfigDispatcher;
    private final ServiceUpgradeAttemptMapper serviceUpgradeAttemptMapper;
    private final DsUpgradeAttemptMapper legacyDsUpgradeAttemptMapper;

    public ClusterDeleteService(ClusterInfoService clusterInfoService,
                                ClusterServiceRoleInstanceService roleInstanceService,
                                ClusterServiceRoleGroupConfigService roleGroupConfigService,
                                ClusterServiceInstanceService serviceInstanceService,
                                ClusterHostService hostService,
                                K8sClusterConfigService k8sClusterConfigService,
                                K8sServiceInstanceService k8sServiceInstanceService,
                                K8sServiceInstanceValuesService k8sServiceInstanceValuesService,
                                K8sClusterNamespaceService k8sClusterNamespaceService,
                                K8sService k8sService,
                                ClusterVariableService clusterVariableService,
                                OtelDorisReaderFactory otelDorisReaderFactory) {
        this(clusterInfoService, roleInstanceService, roleGroupConfigService, serviceInstanceService,
                hostService, k8sClusterConfigService, k8sServiceInstanceService,
                k8sServiceInstanceValuesService, k8sClusterNamespaceService, k8sService,
                clusterVariableService, otelDorisReaderFactory, null, null, null);
    }

    public ClusterDeleteService(ClusterInfoService clusterInfoService,
                                ClusterServiceRoleInstanceService roleInstanceService,
                                ClusterServiceRoleGroupConfigService roleGroupConfigService,
                                ClusterServiceInstanceService serviceInstanceService,
                                ClusterHostService hostService,
                                K8sClusterConfigService k8sClusterConfigService,
                                K8sServiceInstanceService k8sServiceInstanceService,
                                K8sServiceInstanceValuesService k8sServiceInstanceValuesService,
                                K8sClusterNamespaceService k8sClusterNamespaceService,
                                K8sService k8sService,
                                ClusterVariableService clusterVariableService,
                                OtelDorisReaderFactory otelDorisReaderFactory,
                                ServiceRoleConfigDispatcher serviceRoleConfigDispatcher) {
        this(clusterInfoService, roleInstanceService, roleGroupConfigService, serviceInstanceService,
                hostService, k8sClusterConfigService, k8sServiceInstanceService,
                k8sServiceInstanceValuesService, k8sClusterNamespaceService, k8sService,
                clusterVariableService, otelDorisReaderFactory, serviceRoleConfigDispatcher, null, null);
    }

    @Autowired
    public ClusterDeleteService(ClusterInfoService clusterInfoService,
                                ClusterServiceRoleInstanceService roleInstanceService,
                                ClusterServiceRoleGroupConfigService roleGroupConfigService,
                                ClusterServiceInstanceService serviceInstanceService,
                                ClusterHostService hostService,
                                K8sClusterConfigService k8sClusterConfigService,
                                K8sServiceInstanceService k8sServiceInstanceService,
                                K8sServiceInstanceValuesService k8sServiceInstanceValuesService,
                                K8sClusterNamespaceService k8sClusterNamespaceService,
                                K8sService k8sService,
                                ClusterVariableService clusterVariableService,
                                OtelDorisReaderFactory otelDorisReaderFactory,
                                ServiceRoleConfigDispatcher serviceRoleConfigDispatcher,
                                ServiceUpgradeAttemptMapper serviceUpgradeAttemptMapper,
                                DsUpgradeAttemptMapper legacyDsUpgradeAttemptMapper) {
        this.clusterInfoService = clusterInfoService;
        this.roleInstanceService = roleInstanceService;
        this.roleGroupConfigService = roleGroupConfigService;
        this.serviceInstanceService = serviceInstanceService;
        this.hostService = hostService;
        this.k8sClusterConfigService = k8sClusterConfigService;
        this.k8sServiceInstanceService = k8sServiceInstanceService;
        this.k8sServiceInstanceValuesService = k8sServiceInstanceValuesService;
        this.k8sClusterNamespaceService = k8sClusterNamespaceService;
        this.k8sService = k8sService;
        this.clusterVariableService = clusterVariableService;
        this.otelDorisReaderFactory = otelDorisReaderFactory;
        this.serviceRoleConfigDispatcher = serviceRoleConfigDispatcher;
        this.serviceUpgradeAttemptMapper = serviceUpgradeAttemptMapper;
        this.legacyDsUpgradeAttemptMapper = legacyDsUpgradeAttemptMapper;
    }

    /**
     * 异步删除集群（替代 ClusterDeleteActor.tell(new ClusterCommand(DELETE, clusterId))）。
     */
    @Async("masterExecutor")
    public void deleteCluster(Integer clusterId) {
        if (clusterId == null) {
            return;
        }
        ClusterInfoEntity clusterInfo = clusterInfoService.getById(clusterId);
        if (clusterInfo == null) {
            return;
        }
        if (ClusterArchType.physical.equals(clusterInfo.getArchType())) {
            boolean success = backupServiceConfigFiles(clusterInfo);
            if (!success) {
                return;
            }
            if (!deletePhysicalClusterComponents(clusterId)) {
                logger.error("集群 {} 仍有服务实例删除失败，保留集群记录与主机", clusterId);
                return;
            }
        } else {
            // 接管集群的 agent 不是平台装的，卸载它等于动了别人的集群，与只读接管的承诺相悖
            if (!ManageMode.IMPORTED.equals(clusterInfo.getManageMode())) {
                boolean success = deleteK8sAgent(clusterId);
                if (!success) {
                    return;
                }
            }
            deleteK8sClusterComponents(clusterId);
        }
        clusterVariableService.removeByClusterId(clusterId);
        otelDorisReaderFactory.invalidate(clusterId);
        clusterInfoService.removeById(clusterId);
    }

    // ─── private helpers ─────────────────────────────────────────────────────

    private boolean deleteK8sAgent(Integer clusterId) {
        K8sClusterConfig config = k8sClusterConfigService.getByClusterId(clusterId);
        if (config == null) {
            return true;
        }
        K8sConnectionResult result = k8sService.testConnection(config);
        if (!result.isSuccess()) {
            return true;
        }
        new K8sAgentUninstallHandler().execute(config);
        return true;
    }

    private void deleteK8sClusterComponents(Integer clusterId) {
        k8sServiceInstanceService.removeByClusterId(clusterId);
        k8sServiceInstanceValuesService.removeByClusterId(clusterId);
        k8sClusterNamespaceService.removeByClusterId(clusterId);
        k8sClusterConfigService.removeByClusterId(clusterId);
    }

    private boolean backupServiceConfigFiles(ClusterInfoEntity clusterInfo) {
        List<ClusterServiceRoleInstanceEntity> roleInstanceList =
                roleInstanceService.getServiceRoleInstanceListByClusterId(clusterInfo.getId());
        if (roleInstanceList.isEmpty()) {
            return true;
        }
        for (ClusterServiceRoleInstanceEntity roleInstance : roleInstanceList) {
            if (!doMoveRoleConfigPath(clusterInfo, roleInstance)) {
                return false;
            }
        }
        return true;
    }

    private boolean doMoveRoleConfigPath(ClusterInfoEntity clusterInfo,
                                         ClusterServiceRoleInstanceEntity roleInstance) {
        Map<Generators, List<ServiceConfig>> tempConfigMap = new ConcurrentHashMap<>();
        ClusterServiceRoleGroupConfig config =
                roleGroupConfigService.getConfigByRoleGroupId(roleInstance.getRoleGroupId());
        ServiceConfigUtils.generateConfigFileMap(tempConfigMap, config, clusterInfo.getId());

        Map<Generators, List<ServiceConfig>> configFileMap = new ConcurrentHashMap<>();
        tempConfigMap.forEach((generators, configs) -> {
            List<ServiceConfig> serviceConfigs = configs.stream()
                    .filter(c -> Constants.PATH.equals(c.getConfigType()))
                    .peek(c -> {
                        if (Constants.INPUT.equals(c.getType())) {
                            String newPath = getPathNewName((String) c.getValue(), clusterInfo.getId());
                            if (newPath != null) {
                                c.setValue(newPath);
                                c.setConfigType(Constants.MV_PATH);
                            }
                        } else if (Constants.MULTIPLE.equals(c.getType())) {
                            JSONArray value = (JSONArray) c.getValue();
                            List<String> newPaths = value.toJavaList(String.class).stream()
                                    .map(p -> getPathNewName(p, clusterInfo.getId()))
                                    .filter(Objects::nonNull)
                                    .toList();
                            if (!newPaths.isEmpty()) {
                                c.setValue(newPaths);
                                c.setConfigType(Constants.MV_PATH);
                            }
                        }
                    })
                    .filter(c -> Constants.MV_PATH.equals(c.getConfigType()))
                    .toList();
            if (!serviceConfigs.isEmpty()) {
                configFileMap.put(generators, serviceConfigs);
            }
        });

        if (configFileMap.isEmpty()) {
            return true;
        }
        String roleName = roleInstance.getServiceRoleName();
        String hostname = roleInstance.getHostname();
        try {
            logger.info("start to uninstall {} in host {}", roleName, hostname);
            ExecResult execResult = serviceRoleConfigDispatcher.configServiceRoleInstance(clusterInfo, configFileMap, roleInstance);
            boolean success = Objects.nonNull(execResult) && execResult.getExecResult();
            if (success) {
                logger.info("{} uninstall success in {}", roleName, hostname);
            } else {
                logger.info("{} uninstall failed in {}", roleName, hostname);
            }
            return success;
        } catch (Exception e) {
            logger.error("{} uninstall failed in {}", roleName, hostname, e);
            return false;
        }
    }

    private String getPathNewName(String path, Integer clusterId) {
        if (!path.contains(DEPRECATED)) {
            return String.format("%s_%s_%s_%s", path, DEPRECATED, clusterId, DateUtil.today());
        }
        return null;
    }

    private boolean deletePhysicalClusterComponents(Integer clusterId) {
        List<ClusterServiceInstanceEntity> ordered = new ArrayList<>(serviceInstanceService.listAll(clusterId));
        ordered.sort(Comparator.comparing(ClusterServiceInstanceEntity::getId, Comparator.nullsLast(Comparator.naturalOrder())));
        boolean success = true;
        for (ClusterServiceInstanceEntity instance : ordered) {
            Result result = serviceInstanceService.delServiceInstance(instance.getId());
            if (result == null || !result.isSuccess()) {
                success = false;
                logger.error("删除集群 {} 的服务实例 {} 失败: {}", clusterId, instance.getId(),
                        result == null ? "null" : result.get(Constants.MSG));
            }
        }
        if (!success) {
            return false;
        }
        deleteTerminalUpgradeAttempts(clusterId);
        hostService.removeHostByClusterId(clusterId);
        return true;
    }

    private void deleteTerminalUpgradeAttempts(Integer clusterId) {
        if (serviceUpgradeAttemptMapper != null) {
            serviceUpgradeAttemptMapper.delete(Wrappers.<ServiceUpgradeAttemptEntity>lambdaQuery()
                    .eq(ServiceUpgradeAttemptEntity::getClusterId, clusterId)
                    .isNull(ServiceUpgradeAttemptEntity::getActiveServiceInstanceId));
        }
        if (legacyDsUpgradeAttemptMapper != null) {
            legacyDsUpgradeAttemptMapper.delete(Wrappers.<DsUpgradeAttemptEntity>lambdaQuery()
                    .eq(DsUpgradeAttemptEntity::getClusterId, clusterId)
                    .isNull(DsUpgradeAttemptEntity::getActiveServiceInstanceId));
        }
    }
}
