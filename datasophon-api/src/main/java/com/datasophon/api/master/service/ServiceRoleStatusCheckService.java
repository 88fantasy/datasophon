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

import com.datasophon.api.grpc.WorkerCommandClient;
import com.datasophon.api.service.ClusterAlertHistoryService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.service.frame.ServiceDefinitionResolver;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore;
import com.datasophon.common.Constants;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.common.utils.PkgInstallPathUtils;
import com.datasophon.dao.entity.ClusterAlertHistory;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.dao.enums.AlertLevel;
import com.datasophon.dao.enums.ServiceRoleState;
import com.datasophon.dao.enums.ServiceState;

import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.Date;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;

/**
 * Constructor-injected service role statusRunner check that resolves the instance's bound
 * version definition without {@code Application.getBean} or DS-only branches.
 */
@Component
public class ServiceRoleStatusCheckService {

    private static final Logger logger = LoggerFactory.getLogger(ServiceRoleStatusCheckService.class);
    private static final long STATUS_CHECK_DEADLINE_SECONDS = 30;

    private final ServiceDefinitionResolver definitionResolver;
    private final ClusterServiceInstanceService serviceInstanceService;
    private final ServiceUpgradeAttemptStore upgradeAttemptStore;
    private final WorkerCommandClient workerCommandClient;
    private final ClusterServiceRoleInstanceService roleInstanceService;
    private final ClusterAlertHistoryService alertHistoryService;

    public ServiceRoleStatusCheckService(
                                         @Lazy ServiceDefinitionResolver definitionResolver,
                                         @Lazy ClusterServiceInstanceService serviceInstanceService,
                                         @Lazy ServiceUpgradeAttemptStore upgradeAttemptStore,
                                         @Lazy WorkerCommandClient workerCommandClient,
                                         @Lazy ClusterServiceRoleInstanceService roleInstanceService,
                                         @Lazy ClusterAlertHistoryService alertHistoryService) {
        this.definitionResolver = definitionResolver;
        this.serviceInstanceService = serviceInstanceService;
        this.upgradeAttemptStore = upgradeAttemptStore;
        this.workerCommandClient = workerCommandClient;
        this.roleInstanceService = roleInstanceService;
        this.alertHistoryService = alertHistoryService;
    }

    public void checkStatusRunner(ClusterServiceRoleInstanceEntity roleInstanceEntity) {
        if (roleInstanceEntity == null || roleInstanceEntity.getServiceId() == null) {
            return;
        }
        if (inspectionOwnedByUpgrade(roleInstanceEntity)) {
            return;
        }
        ClusterServiceInstanceEntity instance = serviceInstanceService.getById(roleInstanceEntity.getServiceId());
        if (instance == null) {
            return;
        }
        ServiceRoleInfo serviceRoleInfo = definitionResolver.resolveRoleInfoForInstance(
                instance, roleInstanceEntity.getServiceRoleName());
        if (serviceRoleInfo == null
                || serviceRoleInfo.getStatusRunner() == null
                || StringUtils.isBlank(serviceRoleInfo.getStatusRunner().getProgram())) {
            return;
        }

        String linkDirName = PkgInstallPathUtils.getLinkDirName(serviceRoleInfo);
        ArrayList<String> commandList = new ArrayList<>();
        commandList.add(linkDirName + Constants.SLASH + serviceRoleInfo.getStatusRunner().getProgram());
        if (serviceRoleInfo.getStatusRunner().getArgs() != null) {
            commandList.addAll(serviceRoleInfo.getStatusRunner().getArgs());
        }
        try {
            ExecResult execResult = workerCommandClient.executeCmd(
                    roleInstanceEntity.getHostname(), commandList, STATUS_CHECK_DEADLINE_SECONDS);
            if (inspectionOwnedByUpgrade(roleInstanceEntity)) {
                return;
            }
            if (execResult != null && execResult.getExecResult()) {
                recoverAlert(roleInstanceEntity);
            } else {
                saveAlert(roleInstanceEntity, roleInstanceEntity.getServiceRoleName() + " Survive");
            }
        } catch (Exception e) {
            if (!inspectionOwnedByUpgrade(roleInstanceEntity)) {
                saveAlert(roleInstanceEntity, roleInstanceEntity.getServiceRoleName() + " Survive");
            }
        }
    }

    /**
     * An upgrade can start during the 30s worker probe. Re-check both attempt tables before writing.
     */
    private boolean inspectionOwnedByUpgrade(ClusterServiceRoleInstanceEntity roleInstanceEntity) {
        ServiceUpgradeAttemptEntity active = upgradeAttemptStore.findActive(roleInstanceEntity.getServiceId());
        if (active != null) {
            logger.debug(
                    "服务 {} 实例 {} 存在活动升级尝试 {}，阶段 {}，周期巡检交由升级生命周期负责",
                    roleInstanceEntity.getServiceName(),
                    roleInstanceEntity.getServiceId(),
                    active.getUpgradeId(),
                    active.getPhase());
            return true;
        }
        if (upgradeAttemptStore.hasLegacyActiveAttempt(roleInstanceEntity.getServiceId())) {
            logger.debug(
                    "服务 {} 实例 {} 存在旧表活动升级尝试，周期巡检交由升级生命周期负责",
                    roleInstanceEntity.getServiceName(),
                    roleInstanceEntity.getServiceId());
            return true;
        }
        return false;
    }

    private void recoverAlert(ClusterServiceRoleInstanceEntity roleInstanceEntity) {
        ClusterAlertHistory clusterAlertHistory = alertHistoryService.getOne(new QueryWrapper<ClusterAlertHistory>()
                .eq(Constants.ALERT_TARGET_NAME, roleInstanceEntity.getServiceRoleName() + " Survive")
                .eq(Constants.CLUSTER_ID, roleInstanceEntity.getClusterId())
                .eq(Constants.HOSTNAME, roleInstanceEntity.getHostname())
                .eq(Constants.IS_ENABLED, 1));
        if (Objects.nonNull(clusterAlertHistory)) {
            clusterAlertHistory.setIsEnabled(2);
            alertHistoryService.updateById(clusterAlertHistory);
        }
        if (roleInstanceEntity.getServiceRoleState() != ServiceRoleState.RUNNING) {
            roleInstanceEntity.setServiceRoleState(ServiceRoleState.RUNNING);
            roleInstanceEntity.setServiceRoleStateCode(ServiceRoleState.RUNNING.getValue());
            roleInstanceService.updateById(roleInstanceEntity);
        }
    }

    private void saveAlert(ClusterServiceRoleInstanceEntity roleInstanceEntity, String alertTargetName) {
        ClusterAlertHistory clusterAlertHistory = alertHistoryService.getOne(new QueryWrapper<ClusterAlertHistory>()
                .eq(Objects.nonNull(alertTargetName), Constants.ALERT_TARGET_NAME, alertTargetName)
                .eq(Objects.nonNull(roleInstanceEntity.getClusterId()), Constants.CLUSTER_ID, roleInstanceEntity.getClusterId())
                .eq(Objects.nonNull(roleInstanceEntity.getHostname()), Constants.HOSTNAME, roleInstanceEntity.getHostname())
                .eq(Objects.nonNull(alertTargetName), Constants.IS_ENABLED, 1));
        ClusterServiceInstanceEntity serviceInstanceEntity = serviceInstanceService.getById(roleInstanceEntity.getServiceId());
        if (Objects.isNull(clusterAlertHistory)) {
            clusterAlertHistory = ClusterAlertHistory.builder()
                    .clusterId(roleInstanceEntity.getClusterId())
                    .alertGroupName(roleInstanceEntity.getServiceName().toLowerCase())
                    .alertTargetName(alertTargetName)
                    .createTime(new Date())
                    .updateTime(new Date())
                    .alertLevel(AlertLevel.EXCEPTION)
                    .alertInfo("")
                    .alertAdvice("restart")
                    .hostname(roleInstanceEntity.getHostname())
                    .serviceRoleInstanceId(roleInstanceEntity.getId())
                    .serviceInstanceId(roleInstanceEntity.getServiceId())
                    .isEnabled(1)
                    .build();
            alertHistoryService.save(clusterAlertHistory);
        } else {
            clusterAlertHistory.setAlertLevel(AlertLevel.EXCEPTION);
            clusterAlertHistory.setUpdateTime(new Date());
            alertHistoryService.updateById(clusterAlertHistory);
        }
        if (roleInstanceEntity.getServiceRoleState() != ServiceRoleState.STOP) {
            roleInstanceEntity.setServiceRoleState(ServiceRoleState.STOP);
            roleInstanceEntity.setServiceRoleStateCode(ServiceRoleState.STOP.getValue());
            roleInstanceService.updateById(roleInstanceEntity);
        }
        if (serviceInstanceEntity != null && serviceInstanceEntity.getServiceState() != ServiceState.EXISTS_EXCEPTION) {
            serviceInstanceEntity.setServiceState(ServiceState.EXISTS_EXCEPTION);
            serviceInstanceService.updateById(serviceInstanceEntity);
        }
    }
}
