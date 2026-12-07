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

import com.datasophon.api.dto.v2.ServiceInstanceResponse;
import com.datasophon.api.enums.Status;
import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.load.Application;
import com.datasophon.api.load.GlobalVariables;
import com.datasophon.api.service.ClusterInfoService;
import com.datasophon.api.service.ClusterServiceDashboardService;
import com.datasophon.api.service.ClusterServiceInstanceRoleGroupService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.ClusterServiceRoleGroupConfigService;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.service.ClusterServiceRoleInstanceWebuisService;
import com.datasophon.api.service.ClusterVariableService;
import com.datasophon.api.service.FrameServiceRoleService;
import com.datasophon.api.service.FrameServiceService;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore;
import com.datasophon.api.service.upgrade.ServiceUpgradeMutationGuard;
import com.datasophon.common.Constants;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.model.SimpleServiceConfig;
import com.datasophon.common.utils.CollectionUtils;
import com.datasophon.common.utils.Result;
import com.datasophon.common.utils.SemanticVersionUtils;
import com.datasophon.dao.entity.ClusterAlertHistory;
import com.datasophon.dao.entity.ClusterInfoEntity;
import com.datasophon.dao.entity.ClusterServiceDashboard;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceRoleGroup;
import com.datasophon.dao.entity.ClusterServiceRoleGroupConfig;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.entity.ClusterVariable;
import com.datasophon.dao.entity.DsUpgradeAttemptEntity;
import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.dao.entity.FrameServiceRoleEntity;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.dao.enums.ClusterArchType;
import com.datasophon.dao.enums.CommandState;
import com.datasophon.dao.enums.NeedRestart;
import com.datasophon.dao.enums.ServiceRoleState;
import com.datasophon.dao.enums.ServiceState;
import com.datasophon.dao.mapper.ClusterAlertHistoryMapper;
import com.datasophon.dao.mapper.ClusterServiceInstanceMapper;
import com.datasophon.dao.mapper.ClusterServiceRoleInstanceMapper;
import com.datasophon.dao.mapper.DsUpgradeAttemptMapper;
import com.datasophon.dao.mapper.ServiceUpgradeAttemptMapper;
import com.datasophon.dao.mapper.cmd.ClusterServiceCommandMapper;

import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import com.alibaba.fastjson2.JSONArray;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;

@Service("clusterServiceInstanceService")
@Transactional
public class ClusterServiceInstanceServiceImpl extends ServiceImpl<ClusterServiceInstanceMapper, ClusterServiceInstanceEntity>
        implements
            ClusterServiceInstanceService {

    @Autowired
    private ClusterServiceRoleInstanceMapper roleInstanceMapper;

    @Autowired
    private ClusterServiceDashboardService dashboardService;

    @Autowired
    private ClusterAlertHistoryMapper alertHistoryMapper;

    @Autowired
    private FrameServiceRoleService frameServiceRoleService;

    @Autowired
    private ClusterServiceRoleGroupConfigService roleGroupConfigService;

    @Autowired
    private ClusterServiceInstanceRoleGroupService roleGroupService;

    @Autowired
    private ClusterServiceRoleInstanceWebuisService webuisService;

    @Autowired
    private ClusterVariableService variableService;

    @Autowired
    private FrameServiceService frameServiceService;

    @Autowired
    private ServiceUpgradeMutationGuard serviceUpgradeMutationGuard;

    @Autowired
    @Lazy
    private ServiceUpgradeAttemptStore serviceUpgradeAttempts;

    @Autowired
    private ClusterServiceCommandMapper commandMapper;

    @Autowired
    private ClusterInfoService clusterInfoService;

    @Autowired(required = false)
    private ServiceUpgradeAttemptMapper serviceUpgradeAttemptMapper;

    @Autowired(required = false)
    private DsUpgradeAttemptMapper legacyDsUpgradeAttemptMapper;

    @Override
    public ClusterServiceInstanceEntity getServiceInstanceByClusterIdAndServiceName(Integer clusterId,
                                                                                    String serviceName) {
        return this.getOne(new QueryWrapper<ClusterServiceInstanceEntity>()
                .eq(Constants.CLUSTER_ID, clusterId)
                .eq(Constants.SERVICE_NAME, serviceName));
    }

    @Override
    public List<ClusterServiceInstanceEntity> getServiceInstanceByClusterId(Integer clusterId) {
        return this.list(new QueryWrapper<ClusterServiceInstanceEntity>()
                .eq(Constants.CLUSTER_ID, clusterId));
    }

    @Override
    public List<ClusterServiceInstanceEntity> listAll(Integer clusterId) {
        List<ClusterServiceInstanceEntity> list = lambdaQuery()
                .eq(ClusterServiceInstanceEntity::getClusterId, clusterId)
                .orderByAsc(ClusterServiceInstanceEntity::getServiceName)
                .list();
        for (ClusterServiceInstanceEntity serviceInstance : list) {
            FrameServiceEntity frameService = frameServiceService.lambdaQuery()
                    .eq(FrameServiceEntity::getId, serviceInstance.getFrameServiceId())
                    .select(FrameServiceEntity::getType)
                    .one();
            // is it reasonale?
            if (frameService != null) {
                serviceInstance.setCatalog(frameService.getType());
            }

            serviceInstance.setServiceStateCode(serviceInstance.getServiceState().getValue());
            boolean needUpdate = false;
            // 查询dashboard
            ClusterServiceDashboard dashboard = dashboardService.getOne(new QueryWrapper<ClusterServiceDashboard>()
                    .eq(Constants.SERVICE_NAME, serviceInstance.getServiceName()));
            if (Objects.nonNull(dashboard) && StringUtils.hasText(dashboard.getDashboardUrl())) {
                serviceInstance.setDashboardUrl(dashboardService.getDashboardUrl(clusterId, dashboard));
            }
            // 查询告警数量
            long alertNum = alertHistoryMapper.selectCount(new QueryWrapper<ClusterAlertHistory>()
                    .eq(Constants.SERVICE_INSTANCE_ID, serviceInstance.getId()).eq(Constants.IS_ENABLED, 1));
            serviceInstance.setAlertNum((int) alertNum);
            List<ClusterServiceRoleInstanceEntity> totalRoleList = roleInstanceMapper.selectList(Wrappers.<ClusterServiceRoleInstanceEntity>lambdaQuery()
                    .eq(ClusterServiceRoleInstanceEntity::getServiceId, serviceInstance.getId()));
            if (Objects.nonNull(totalRoleList) && totalRoleList.isEmpty()) {
                serviceInstance.setServiceState(ServiceState.WAIT_INSTALL);
                needUpdate = true;
            }

            // 查询停止状态角色
            List<ClusterServiceRoleInstanceEntity> roleList = roleInstanceMapper.selectList(Wrappers.<ClusterServiceRoleInstanceEntity>lambdaQuery()
                    .eq(ClusterServiceRoleInstanceEntity::getServiceId, serviceInstance.getId())
                    .eq(ClusterServiceRoleInstanceEntity::getServiceRoleState, ServiceRoleState.STOP));
            if (Objects.nonNull(roleList) && !roleList.isEmpty()) {
                if (!ServiceState.EXISTS_EXCEPTION.equals(serviceInstance.getServiceState())) {
                    serviceInstance.setServiceState(ServiceState.EXISTS_EXCEPTION);
                    needUpdate = true;
                }
            } else {
                if (!ServiceState.RUNNING.equals(serviceInstance.getServiceState())
                        && serviceInstance.getServiceState() != ServiceState.WAIT_INSTALL
                        && serviceInstance.getServiceState() != ServiceState.EXISTS_ALARM) {
                    serviceInstance.setServiceState(ServiceState.RUNNING);
                    needUpdate = true;
                }
            }
            // 查询告警状态角色
            List<ClusterServiceRoleInstanceEntity> alarmRoleList = roleInstanceMapper.selectList(Wrappers.<ClusterServiceRoleInstanceEntity>lambdaQuery()
                    .eq(ClusterServiceRoleInstanceEntity::getServiceId, serviceInstance.getId())
                    .eq(ClusterServiceRoleInstanceEntity::getServiceRoleState, ServiceRoleState.EXISTS_ALARM));
            if (Objects.nonNull(alarmRoleList) && !alarmRoleList.isEmpty()) {
                if (!ServiceState.EXISTS_ALARM.equals(serviceInstance.getServiceState())
                        && !ServiceState.EXISTS_EXCEPTION.equals(serviceInstance.getServiceState())) {
                    serviceInstance.setServiceState(ServiceState.EXISTS_ALARM);
                    needUpdate = true;
                }
            } else {
                if (serviceInstance.getServiceState() == ServiceState.EXISTS_ALARM) {
                    serviceInstance.setServiceState(ServiceState.RUNNING);
                    needUpdate = true;
                }
            }

            // 查询是否进行了配置更新
            List<ClusterServiceRoleInstanceEntity> obsoleteRoleList = roleInstanceMapper.getObsoleteService(serviceInstance.getId());
            if (Objects.nonNull(obsoleteRoleList) && obsoleteRoleList.isEmpty() && serviceInstance.getNeedRestart() == NeedRestart.YES) {
                serviceInstance.setNeedRestart(NeedRestart.NO);
                needUpdate = true;
            }
            if (needUpdate) {
                this.updateById(serviceInstance);
            }
        }

        return list;
    }

    @Override
    public List<ServiceInstanceResponse> listResponses(Integer clusterId) {
        List<ClusterServiceInstanceEntity> list = listAll(clusterId);
        List<ServiceInstanceResponse> responses = ServiceInstanceResponse.fromList(list);
        enrichVersionDetails(clusterId, responses);
        return responses;
    }

    @Override
    public ServiceInstanceResponse infoResponse(Integer clusterId, Integer instanceId) {
        ClusterServiceInstanceEntity entity = getById(instanceId);
        if (entity == null || !Objects.equals(clusterId, entity.getClusterId())) {
            return null;
        }
        ServiceInstanceResponse response = ServiceInstanceResponse.from(entity);
        enrichVersionDetails(clusterId, List.of(response));
        return response;
    }

    private void enrichVersionDetails(Integer clusterId, List<ServiceInstanceResponse> responses) {
        if (responses == null || responses.isEmpty()) {
            return;
        }
        var ids = responses.stream().map(ServiceInstanceResponse::getId).toList();
        var byInstance = responses.stream()
                .collect(Collectors.toMap(ServiceInstanceResponse::getId, Function.identity()));
        var frameIds = responses.stream()
                .map(ServiceInstanceResponse::getFrameServiceId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        var frames = frameIds.isEmpty() ? List.<FrameServiceEntity>of() : frameServiceService.listByIds(frameIds);
        var byFrame = frames.stream().collect(Collectors.toMap(FrameServiceEntity::getId, Function.identity()));
        for (var instance : responses) {
            var frame = byFrame.get(instance.getFrameServiceId());
            instance.setRegisteredProgramVersion(frame == null ? null : frame.getServiceVersion());
        }
        enrichLatestAvailableVersions(clusterId, responses);
        Map<Integer, ServiceUpgradeAttemptEntity> summaries = Map.of();
        Map<Integer, ServiceUpgradeAttemptEntity> accepted = Map.of();
        if (serviceUpgradeAttempts != null && !ids.isEmpty()) {
            var foundSummaries = serviceUpgradeAttempts.findCurrentSummaries(clusterId, ids);
            var foundAccepted = serviceUpgradeAttempts.findAcceptedVersionTimes(clusterId, ids);
            if (foundSummaries != null) {
                summaries = foundSummaries;
            }
            if (foundAccepted != null) {
                accepted = foundAccepted;
            }
        }
        if (commandMapper != null) {
            var completions = commandMapper.selectVersionCompletions(clusterId, ids,
                    CommandType.INSTALL_SERVICE.getValue(), CommandType.UPGRADE_SERVICE.getValue(),
                    CommandState.SUCCESS.getValue());
            if (completions != null) {
                for (var command : completions) {
                    var instance = byInstance.get(command.getServiceInstanceId());
                    if (instance == null) {
                        continue;
                    }
                    boolean upgrade = command.getCommandType() == CommandType.UPGRADE_SERVICE.getValue();
                    if (upgrade && summaries.containsKey(instance.getId())) {
                        continue;
                    }
                    setLatestVersionTime(instance, command.getEndTime(), upgrade ? "UPGRADE" : "INSTALL");
                }
            }
        }
        if (serviceUpgradeAttempts != null && !ids.isEmpty()) {
            for (Integer id : ids) {
                var instance = byInstance.get(id);
                ServiceUpgradeAttemptEntity summary = summaries.get(id);
                instance.setServiceUpgrade(ServiceInstanceResponse.ServiceUpgradeSummary.from(summary));
                if ("DS".equalsIgnoreCase(instance.getServiceName())) {
                    instance.setDsUpgrade(ServiceInstanceResponse.DsUpgradeSummary.from(summary));
                }
                if (accepted.containsKey(id)) {
                    setLatestVersionTime(instance, accepted.get(id).getAcceptedTime(), "UPGRADE");
                }
            }
        }
    }

    private void enrichLatestAvailableVersions(Integer clusterId, List<ServiceInstanceResponse> responses) {
        ClusterInfoEntity cluster = clusterInfoService == null ? null : clusterInfoService.getById(clusterId);
        if (cluster == null || cluster.getArchType() != ClusterArchType.physical
                || !StringUtils.hasText(cluster.getClusterFrame())) {
            return;
        }
        List<FrameServiceEntity> allFrameServices = frameServiceService.getAllFrameServiceByFrameCode(cluster.getClusterFrame());
        if (allFrameServices == null || allFrameServices.isEmpty()) {
            return;
        }
        Map<String, String> latestByService = new HashMap<>();
        for (FrameServiceEntity candidate : allFrameServices) {
            if (!StringUtils.hasText(candidate.getServiceName()) || !StringUtils.hasText(candidate.getServiceVersion())) {
                continue;
            }
            latestByService.merge(candidate.getServiceName().toUpperCase(), candidate.getServiceVersion(),
                    (a, b) -> compareVersionsSafe(a, b) >= 0 ? a : b);
        }
        for (ServiceInstanceResponse response : responses) {
            String serviceName = response.getServiceName();
            String currentVersion = response.getRegisteredProgramVersion();
            if (!StringUtils.hasText(serviceName) || !StringUtils.hasText(currentVersion)) {
                response.setUpgradeAvailable(false);
                continue;
            }
            String latest = latestByService.get(serviceName.toUpperCase());
            if (StringUtils.hasText(latest) && compareVersionsSafe(latest, currentVersion) > 0) {
                response.setLatestAvailableVersion(latest);
                response.setUpgradeAvailable(true);
            } else {
                response.setUpgradeAvailable(false);
            }
        }
    }

    private static int compareVersionsSafe(String left, String right) {
        if (SemanticVersionUtils.isValid(left) && SemanticVersionUtils.isValid(right)) {
            return SemanticVersionUtils.compare(left, right);
        }
        String[] leftParts = left.split("[.-]");
        String[] rightParts = right.split("[.-]");
        int max = Math.max(leftParts.length, rightParts.length);
        for (int i = 0; i < max; i++) {
            String l = i < leftParts.length ? leftParts[i] : "0";
            String r = i < rightParts.length ? rightParts[i] : "0";
            int cmp = (l.matches("\\d+") && r.matches("\\d+"))
                    ? Integer.compare(Integer.parseInt(l), Integer.parseInt(r))
                    : l.compareToIgnoreCase(r);
            if (cmp != 0) {
                return cmp;
            }
        }
        return 0;
    }

    private static void setLatestVersionTime(ServiceInstanceResponse instance, Date time, String type) {
        if (time != null && (instance.getVersionTime() == null || time.after(instance.getVersionTime())
                || (time.equals(instance.getVersionTime()) && "UPGRADE".equals(type)))) {
            instance.setVersionTime(time);
            instance.setVersionTimeType(type);
        }
    }

    @Override
    public Result getServiceRoleType(Integer serviceInstanceId) {
        ClusterServiceInstanceEntity serviceInstanceEntity = this.getById(serviceInstanceId);
        Integer frameServiceId = serviceInstanceEntity.getFrameServiceId();
        List<FrameServiceRoleEntity> list = frameServiceRoleService.getAllServiceRoleList(frameServiceId);
        return Result.success(list);
    }

    @Override
    public Result configVersionCompare(Integer serviceInstanceId, Integer roleGroupId) {
        List<ClusterServiceRoleGroupConfig> list =
                roleGroupConfigService.list(new QueryWrapper<ClusterServiceRoleGroupConfig>()
                        .eq(Constants.ROLE_GROUP_ID, roleGroupId)
                        .orderByDesc(Constants.CONFIG_VERSION).last("limit 2"));
        HashMap<String, List<SimpleServiceConfig>> map = new HashMap<>();
        if (Objects.nonNull(list) && list.size() == 2) {
            ClusterServiceRoleGroupConfig newConfig = list.get(0);
            ClusterServiceRoleGroupConfig oldConfig = list.get(1);
            String newConfigJson = newConfig.getConfigJson();
            List<SimpleServiceConfig> newSimpleServiceConfigs =
                    JSONArray.parseArray(newConfigJson, SimpleServiceConfig.class);

            String oldConfigJson = oldConfig.getConfigJson();
            List<SimpleServiceConfig> oldSimpleServiceConfigs =
                    JSONArray.parseArray(oldConfigJson, SimpleServiceConfig.class);
            map.put("newConfig", newSimpleServiceConfigs);
            map.put("oldConfig", oldSimpleServiceConfigs);

        } else if (list.size() == 1) {
            ClusterServiceRoleGroupConfig newConfig = list.get(0);
            String newConfigJson = newConfig.getConfigJson();
            List<SimpleServiceConfig> newSimpleServiceConfigs =
                    JSONArray.parseArray(newConfigJson, SimpleServiceConfig.class);
            map.put("newConfig", newSimpleServiceConfigs);
            map.put("oldConfig", newSimpleServiceConfigs);
        }
        return Result.success(map);
    }

    @Override
    public Result delServiceInstance(Integer serviceInstanceId) {
        serviceUpgradeMutationGuard.lockMutableInstance(serviceInstanceId, "删除服务实例");
        if (hasRunningRoleInstance(serviceInstanceId)) {
            return Result.error(Status.EXIT_RUNNING_ROLE_INSTANCE.getMsg());
        }
        List<ClusterServiceInstanceRoleGroup> roleGroups =
                roleGroupService.listRoleGroupByServiceInstanceId(serviceInstanceId);
        List<Integer> roleGroupIds = roleGroups.stream().map(ClusterServiceInstanceRoleGroup::getId).toList();
        if (!roleGroupIds.isEmpty()) {
            List<ClusterServiceRoleGroupConfig> roleGroupConfigList =
                    roleGroupConfigService.listRoleGroupConfigsByRoleGroupIds(roleGroupIds);
            // del role group
            roleGroupService.removeByIds(roleGroupIds);
            // del role group config
            roleGroupConfigService
                    .removeByIds(roleGroupConfigList.stream().map(ClusterServiceRoleGroupConfig::getId).toList());
        }
        List<ClusterServiceRoleInstanceEntity> roleInstanceList =
                roleInstanceMapper.getServiceRoleInstanceListByServiceId(serviceInstanceId);
        // del service role instance
        if (!roleInstanceList.isEmpty()) {
            List<String> roleInsIds =
                    roleInstanceList.stream().map(e -> e.getId().toString()).toList();
            Result roleDelete = Application.getBean(ClusterServiceRoleInstanceService.class).deleteServiceRole(roleInsIds);
            if (roleDelete == null || !roleDelete.isSuccess()) {
                throw new BusinessException(roleDelete == null
                        ? "删除服务角色失败"
                        : String.valueOf(roleDelete.get(Constants.MSG)));
            }
        }
        // del web uis
        webuisService.removeByServiceInsId(serviceInstanceId);

        // Terminal rows only. An active pointer is rejected earlier by the mutation guard.
        deleteTerminalUpgradeAttempts(serviceInstanceId);

        // del service instance
        this.removeById(serviceInstanceId);
        // del variable
        roleGroups.forEach(roleGroup -> {
            List<ClusterVariable> variables = variableService.getVariables(roleGroup.getClusterId(), roleGroup.getServiceName());
            if (CollectionUtils.isNotEmpty(variables)) {
                Map<String, String> variablesMap = GlobalVariables.getVariables(roleGroup.getClusterId());
                variables.forEach(var -> variablesMap.remove(var.getVariableName()));
                variableService.removeByIds(variables.stream().map(ClusterVariable::getId).toList());
            }
        });
        return Result.success();
    }

    @Override
    public List<ClusterServiceInstanceEntity> listRunningServiceInstance(Integer clusterId) {
        return this.list(new QueryWrapper<ClusterServiceInstanceEntity>()
                .eq(Constants.CLUSTER_ID, clusterId)
                .eq(Constants.SERVICE_STATE, ServiceState.RUNNING));
    }

    public boolean hasRunningRoleInstance(Integer serviceInstanceId) {
        List<ClusterServiceRoleInstanceEntity> list =
                roleInstanceMapper.getRunningServiceRoleInstanceListByServiceId(serviceInstanceId);
        return !list.isEmpty();
    }

    private void deleteTerminalUpgradeAttempts(Integer serviceInstanceId) {
        if (serviceUpgradeAttemptMapper != null) {
            serviceUpgradeAttemptMapper.delete(Wrappers.<ServiceUpgradeAttemptEntity>lambdaQuery()
                    .eq(ServiceUpgradeAttemptEntity::getServiceInstanceId, serviceInstanceId)
                    .isNull(ServiceUpgradeAttemptEntity::getActiveServiceInstanceId));
        }
        if (legacyDsUpgradeAttemptMapper != null) {
            legacyDsUpgradeAttemptMapper.delete(Wrappers.<DsUpgradeAttemptEntity>lambdaQuery()
                    .eq(DsUpgradeAttemptEntity::getServiceInstanceId, serviceInstanceId)
                    .isNull(DsUpgradeAttemptEntity::getActiveServiceInstanceId));
        }
    }

}
