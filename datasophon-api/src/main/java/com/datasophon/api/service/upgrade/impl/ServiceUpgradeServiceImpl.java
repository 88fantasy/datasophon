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

package com.datasophon.api.service.upgrade.impl;

import com.datasophon.api.dto.upgrade.ServiceUpgradeCandidateResponse;
import com.datasophon.api.dto.upgrade.ServiceUpgradeConfigPreviewResponse;
import com.datasophon.api.dto.upgrade.ServiceUpgradeExecuteResponse;
import com.datasophon.api.dto.upgrade.ServiceUpgradePrepareRequest;
import com.datasophon.api.dto.upgrade.ServiceUpgradeReconcileResponse;
import com.datasophon.api.dto.upgrade.ServiceUpgradeStatusResponse;
import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.master.transport.DsCommandDispatchContext;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.service.ClusterServiceRoleInstanceWebuisService;
import com.datasophon.api.service.upgrade.ServiceMigrationAdapter;
import com.datasophon.api.service.upgrade.ServiceUpgradeAdmissionService;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore;
import com.datasophon.api.service.upgrade.ServiceUpgradePhase;
import com.datasophon.api.service.upgrade.ServiceUpgradeRecoveryService;
import com.datasophon.api.service.upgrade.ServiceUpgradeService;
import com.datasophon.api.service.upgrade.UpgradeJson;
import com.datasophon.common.command.GenerateServiceConfigCommand;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.model.DsCommandIdentity;
import com.datasophon.common.model.Generators;
import com.datasophon.common.model.ServiceConfig;
import com.datasophon.common.model.ServiceNode;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.model.ServiceUpgradePolicy;
import com.datasophon.common.model.upgrade.RoleSnapshotPayload;
import com.datasophon.common.model.upgrade.RoleSnapshotPayload.RoleSnapshotItem;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceRoleGroupConfig;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceWebuis;
import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.grpc.api.ServiceUpgradeOperation;
import com.datasophon.grpc.api.ServiceUpgradeReply;
import com.datasophon.grpc.api.ServiceUpgradeRequest;
import com.datasophon.grpc.api.ServiceUpgradeResult;

import org.apache.commons.lang3.StringUtils;

import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Unified service upgrade facade delegating admission/execution and recovery, while
 * exposing runtime checkpoint helpers for {@code ServiceLifecycleStrategy} implementations.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ServiceUpgradeServiceImpl implements ServiceUpgradeService {

    private final ServiceUpgradeAttemptStore attempts;
    private final ServiceUpgradeAdmissionService admission;
    private final ServiceUpgradeRecoveryService recovery;
    private final ClusterServiceRoleInstanceService roleInstances;
    private final ClusterServiceRoleInstanceWebuisService roleWebuis;

    @Override
    public ServiceUpgradeCandidateResponse candidates(Integer clusterId, Integer serviceInstanceId) {
        return admission.candidates(clusterId, serviceInstanceId);
    }

    @Override
    public ServiceUpgradeConfigPreviewResponse configPreview(Integer clusterId, Integer serviceInstanceId,
                                                             Integer targetFrameServiceId) {
        return admission.configPreview(clusterId, serviceInstanceId, targetFrameServiceId);
    }

    @Override
    public ServiceUpgradeStatusResponse prepare(Integer clusterId, ServiceUpgradePrepareRequest request, String username) {
        return admission.prepare(clusterId, request, username);
    }

    @Override
    public ServiceUpgradeExecuteResponse executeUpgrade(Integer clusterId, String upgradeId, String username) {
        return admission.executeUpgrade(clusterId, upgradeId, username);
    }

    @Override
    public ServiceUpgradeStatusResponse current(Integer clusterId, Integer serviceInstanceId) {
        return admission.current(clusterId, serviceInstanceId);
    }

    @Override
    public ServiceUpgradeStatusResponse status(Integer clusterId, String upgradeId) {
        return admission.status(clusterId, upgradeId);
    }

    @Override
    public ServiceUpgradeStatusResponse cancel(Integer clusterId, String upgradeId, String username) {
        return recovery.cancel(clusterId, upgradeId, username);
    }

    @Override
    public ServiceUpgradeStatusResponse closeFailedInstall(Integer clusterId, String upgradeId, Boolean confirmed,
                                                           String username) {
        return recovery.closeFailedInstall(clusterId, upgradeId, confirmed, username);
    }

    @Override
    public ServiceUpgradeStatusResponse closeFailedInstall(Integer clusterId, String upgradeId, Boolean confirmed,
                                                           Boolean cleanupConfirmed, String cleanupReason, String username) {
        return recovery.closeFailedInstall(clusterId, upgradeId, confirmed, cleanupConfirmed, cleanupReason, username);
    }

    @Override
    public ServiceUpgradeReconcileResponse reconcileInterrupted(Integer clusterId, String upgradeId, String commandId,
                                                                Boolean confirmed, String username) {
        return recovery.reconcileInterrupted(clusterId, upgradeId, commandId, confirmed, username);
    }

    @Override
    public ServiceUpgradeStatusResponse accept(Integer clusterId, String upgradeId, Boolean confirmed, String username) {
        return recovery.accept(clusterId, upgradeId, confirmed, username);
    }

    @Override
    public ServiceUpgradeStatusResponse confirmRollbackStop(Integer clusterId, String upgradeId, Boolean confirmed,
                                                            String username) {
        return recovery.confirmRollbackStop(clusterId, upgradeId, confirmed, username);
    }

    @Override
    public ServiceUpgradeStatusResponse confirmBackupRestored(Integer clusterId, String upgradeId, Boolean confirmed,
                                                              String backupReference, String username) {
        return recovery.confirmBackupRestored(clusterId, upgradeId, confirmed, backupReference, username);
    }

    @Override
    public ServiceUpgradeStatusResponse rollbackStateless(Integer clusterId, String upgradeId, Boolean confirmed,
                                                          String username) {
        return recovery.rollbackStateless(clusterId, upgradeId, confirmed, username);
    }

    @Override
    public ClusterServiceInstanceEntity lockInstanceForCommand(ClusterServiceInstanceEntity instance) {
        return admission.lockInstanceForCommand(instance);
    }

    @Override
    public void assertDeploymentAdmission(ClusterServiceInstanceEntity instance, FrameServiceEntity target,
                                          CommandType commandType) {
        admission.assertDeploymentAdmission(instance, target, commandType);
    }

    @Override
    public void registerDeployment(ClusterServiceInstanceEntity instance, FrameServiceEntity target,
                                   CommandType commandType, String commandId) {
        admission.registerDeployment(instance, target, commandType, commandId);
    }

    @Override
    public void assertCommandAdmission(ClusterServiceInstanceEntity instance, CommandType commandType, String commandId) {
        admission.assertCommandAdmission(instance, commandType, commandId);
    }

    @Override
    public void assertReplayAdmission(ServiceNode serviceNode) {
        admission.assertReplayAdmission(serviceNode);
    }

    @Override
    public void assertCommandAllowed(Integer serviceInstanceId, String commandId, CommandType commandType) {
        admission.assertCommandAllowed(serviceInstanceId, commandId, commandType);
    }

    @Override
    public void bindTargetRoles(String upgradeId, List<ServiceRoleInfo> targetRoles) {
        admission.bindTargetRoles(upgradeId, targetRoles);
    }

    @Override
    public ServiceUpgradeAttemptEntity operatorStopAttempt(Integer serviceInstanceId, String commandId) {
        return admission.operatorStopAttempt(serviceInstanceId, commandId);
    }

    @Override
    public boolean requiresLifecycleGuard(Integer serviceInstanceId) {
        return admission.requiresLifecycleGuard(serviceInstanceId);
    }

    @Override
    public List<ServiceRoleInfo> targetRolesForOperatorStop(ServiceUpgradeAttemptEntity attempt,
                                                            List<String> selectedRoleHosts) {
        return admission.targetRolesForOperatorStop(attempt, selectedRoleHosts);
    }

    @Override
    public void finishOperatorStop(Integer serviceInstanceId, String commandId) {
        admission.finishOperatorStop(serviceInstanceId, commandId);
    }

    @Override
    public ServiceUpgradeAttemptEntity findByCommandId(String commandId) {
        return admission.findByCommandId(commandId);
    }

    @Override
    public String upgradeIdForCommand(String commandId) {
        return admission.upgradeIdForCommand(commandId);
    }

    @Override
    public String packageShaForCommand(String commandId) {
        return admission.packageShaForCommand(commandId);
    }

    @Override
    public boolean isUpgradeCommand(String commandId) {
        return admission.isUpgradeCommand(commandId);
    }

    @Override
    public void executeWithInstanceLock(Integer serviceInstanceId, String commandId, CommandType commandType,
                                        Runnable execution) {
        if (serviceInstanceId == null || StringUtils.isBlank(commandId)) {
            throw new BusinessException("DAG 命令缺少服务实例或命令 ID，拒绝执行");
        }
        attempts.withExecutionLock(serviceInstanceId, () -> {
            assertCommandAllowed(serviceInstanceId, commandId, commandType);
            attempts.claimDagExecution(serviceInstanceId, commandId, commandType);
            ServiceUpgradeAttemptEntity active = attempts.findActive(serviceInstanceId);
            DsCommandIdentity identity = active == null ? null
                    : new DsCommandIdentity(active.getClusterId(), serviceInstanceId, active.getUpgradeId(), commandId);
            DsCommandDispatchContext.run(identity, execution);
            attempts.assertExecutionLockHeld(serviceInstanceId);
            return null;
        });
    }

    @Override
    public void assertExecutionLockHeld(Integer serviceInstanceId) {
        attempts.assertExecutionLockHeld(serviceInstanceId);
    }

    @Override
    public ServiceUpgradeAttemptEntity beginDeployment(String commandId) {
        ServiceUpgradeAttemptEntity attempt = findByCommandId(commandId);
        if (attempt == null || ServiceUpgradePhase.valueOf(attempt.getPhase()) != ServiceUpgradePhase.PREPARED) {
            throw new BusinessException("部署尝试不存在或已开始，禁止自动重跑副作用步骤");
        }
        if ("UPGRADE".equals(attempt.getOperationKind())
                && ServiceUpgradePolicy.UpgradeMode.STATEFUL_FULL_STOP.name().equals(attempt.getUpgradeMode())) {
            assertBackupConfirmation(attempt);
        }
        return attempt;
    }

    @Override
    public void assertBackupConfirmation(ServiceUpgradeAttemptEntity attempt) {
        if (attempt == null || !"UPGRADE".equals(attempt.getOperationKind())
                || !Boolean.TRUE.equals(attempt.getDrainConfirmed())
                || !Boolean.TRUE.equals(attempt.getBackupRecoverabilityConfirmed())
                || StringUtils.isBlank(attempt.getBackupReference())
                || StringUtils.isBlank(attempt.getBackupConfirmedBy())
                || attempt.getBackupConfirmedTime() == null) {
            throw new BusinessException("有状态升级缺少持久化的排空或备份可恢复证明，拒绝停机");
        }
    }

    @Override
    public void assertTargetRolesMatch(ServiceUpgradeAttemptEntity attempt, List<ServiceRoleInfo> roles) {
        admission.assertTargetRolesMatch(attempt, roles);
    }

    @Override
    public void pinNodePlan(ServiceUpgradeAttemptEntity attempt) {
        admission.pinNodePlan(attempt);
    }

    @Override
    public void openCommandFence(ServiceUpgradeAttemptEntity attempt, String commandId) {
        admission.openCommandFence(attempt, commandId);
    }

    @Override
    public void closeRejectedPreflight(ServiceUpgradeAttemptEntity attempt, String commandId, String error) {
        attempts.closeRejectedPreflight(attempt.getClusterId(), attempt.getUpgradeId(), commandId, error);
    }

    @Override
    public void retainBeforeDispatchFailure(String upgradeId, String commandId, String error) {
        attempts.retainBeforeDispatchFailure(upgradeId, commandId, error);
    }

    @Override
    public void restoreTargetRoleGroupCache(ServiceUpgradeAttemptEntity attempt) {
        admission.restoreTargetRoleGroupCache(attempt);
    }

    @Override
    public ServiceUpgradePolicy resolveTargetPolicy(ServiceUpgradeAttemptEntity attempt) {
        return admission.resolveTargetPolicy(attempt);
    }

    @Override
    public ServiceMigrationAdapter resolveMigrationAdapter(String serviceName, ServiceUpgradePolicy policy) {
        return admission.resolveMigrationAdapter(serviceName, policy);
    }

    @Override
    public List<ServiceRoleInfo> sourceRoles(ServiceUpgradeAttemptEntity attempt) {
        return admission.sourceRoles(attempt);
    }

    @Override
    public List<ServiceRoleInfo> targetRoles(ServiceUpgradeAttemptEntity attempt) {
        return admission.targetRoles(attempt);
    }

    @Override
    public ServiceRoleInfo sourceMaster(ServiceUpgradeAttemptEntity attempt) {
        return admission.sourceMaster(attempt);
    }

    @Override
    public Map<Generators, List<ServiceConfig>> targetConfigFileMap(ServiceUpgradeAttemptEntity attempt,
                                                                    ClusterServiceRoleGroupConfig savedConfig) {
        return admission.targetConfigFileMap(attempt, savedConfig);
    }

    @Override
    public ServiceUpgradeRequest nodeRequest(ServiceUpgradeAttemptEntity attempt, ServiceUpgradeOperation operation,
                                             ServiceRoleInfo role) {
        return admission.nodeRequest(attempt, operation, role);
    }

    @Override
    public boolean nodeReceiptMatches(ServiceUpgradeAttemptEntity attempt, String hostname, ServiceUpgradeOperation operation,
                                      ServiceUpgradeReply reply) {
        return attempts.nodeReceiptMatches(attempt.getUpgradeId(), hostname, operation, reply);
    }

    @Override
    public void recordOperation(String upgradeId, String operation, String hostname, String roleName,
                                String result, ServiceUpgradeReply reply) {
        attempts.recordOperation(upgradeId, operation, hostname, roleName, result, reply);
    }

    @Override
    public void stopWithFailure(String upgradeId, boolean indeterminate, String operation, String error) {
        attempts.stopWithFailure(upgradeId, indeterminate, operation, error);
    }

    @Override
    public void advance(String upgradeId, ServiceUpgradePhase expected, ServiceUpgradePhase next, String operation) {
        attempts.transition(upgradeId, expected, next, operation, "IN_PROGRESS", "");
    }

    @Override
    public void finish(String upgradeId, ServiceUpgradePhase expected, ServiceUpgradePhase next, String operation,
                       String result) {
        attempts.transition(upgradeId, expected, next, operation, result, "");
    }

    @Override
    public void updateObservedSchema(String upgradeId, String schemaVersion, String schemaFingerprint) {
        ServiceUpgradeAttemptEntity attempt = admission.requireAttempt(upgradeId);
        if (StringUtils.isBlank(schemaVersion) || StringUtils.isBlank(schemaFingerprint)
                || !Objects.equals(attempt.getTargetProgramVersion(), schemaVersion)
                || ("UPGRADE".equals(attempt.getOperationKind())
                        && !Objects.equals(attempt.getSchemaFingerprint(), schemaFingerprint))) {
            throw new BusinessException("Schema 回执缺少版本或与已固定库身份不一致");
        }
        attempts.updateSchemaIdentity(upgradeId, schemaVersion, schemaFingerprint);
    }

    @Override
    public void finalizeAutoAcceptance(String upgradeId, String username) {
        attempts.finalizeAutoAcceptance(upgradeId, username, new Date());
    }

    @Override
    public boolean beginTargetRoleMetadataSave(ServiceUpgradeAttemptEntity attempt, ServiceRoleInfo role) {
        if (!"UPGRADE".equals(attempt.getOperationKind())) {
            return false;
        }
        if (isSourceRole(attempt, role)) {
            ClusterServiceRoleInstanceEntity existing = roleInstances.getOneServiceRole(
                    role.getName(), role.getHostname(), attempt.getClusterId());
            if (!matchesRoleInstance(existing, attempt, role)) {
                throw new BusinessException("原有角色元数据行缺失，拒绝覆盖固定快照");
            }
            return false;
        }
        ClusterServiceRoleInstanceEntity existing = roleInstances.getOneServiceRole(
                role.getName(), role.getHostname(), attempt.getClusterId());
        if (existing != null) {
            throw new BusinessException("新增目标角色已有未归属元数据行，拒绝认领或覆盖");
        }
        recordOperation(attempt.getUpgradeId(), "TARGET_ROLE_METADATA_CREATE", role.getHostname(),
                role.getName(), "IN_PROGRESS", null);
        return true;
    }

    @Override
    public void recordTargetRoleMetadataCreated(ServiceUpgradeAttemptEntity attempt, ServiceRoleInfo role) {
        ClusterServiceRoleInstanceEntity instance = roleInstances.getOneServiceRole(
                role.getName(), role.getHostname(), attempt.getClusterId());
        if (!matchesRoleInstance(instance, attempt, role)) {
            recordOperation(attempt.getUpgradeId(), "TARGET_ROLE_METADATA_CREATE", role.getHostname(),
                    role.getName(), "INDETERMINATE", null);
            stopWithFailure(attempt.getUpgradeId(), true, "TARGET_ROLE_METADATA_CREATE", "INDETERMINATE");
            throw new BusinessException("新增角色元数据行写入结果无法确认");
        }
        ClusterServiceRoleInstanceWebuis webui = roleWebuis.getRoleInstanceWebUi(instance.getId());
        if (webui != null && (!Objects.equals(webui.getServiceRoleInstanceId(), instance.getId())
                || !Objects.equals(webui.getServiceInstanceId(), attempt.getServiceInstanceId()))) {
            recordOperation(attempt.getUpgradeId(), "TARGET_ROLE_METADATA_CREATE", role.getHostname(),
                    role.getName(), "INDETERMINATE", null);
            stopWithFailure(attempt.getUpgradeId(), true, "TARGET_ROLE_METADATA_CREATE", "INDETERMINATE");
            throw new BusinessException("新增角色 WebUI 元数据归属无法确认");
        }
        Map<String, Object> created = new LinkedHashMap<>();
        created.put("roleInstanceId", instance.getId());
        created.put("serviceInstanceId", attempt.getServiceInstanceId());
        created.put("serviceRoleName", role.getName());
        created.put("hostname", role.getHostname());
        created.put("webUiId", webui == null ? null : webui.getId());
        recordOperation(attempt.getUpgradeId(), "TARGET_ROLE_METADATA_CREATE", role.getHostname(),
                role.getName(), UpgradeJson.toJson(created), null);
    }

    @Override
    public void markTargetRoleMetadataSaveUnknown(ServiceUpgradeAttemptEntity attempt, ServiceRoleInfo role) {
        recordOperation(attempt.getUpgradeId(), "TARGET_ROLE_METADATA_CREATE", role.getHostname(),
                role.getName(), "INDETERMINATE", null);
        stopWithFailure(attempt.getUpgradeId(), true, "TARGET_ROLE_METADATA_CREATE", "INDETERMINATE");
    }

    @Override
    public String inspectInstallDatabase(ServiceUpgradeAttemptEntity attempt, ServiceRoleInfo role, String commandId) {
        attempts.assertExecutionLockHeld(attempt.getServiceInstanceId());
        ServiceUpgradePolicy policy = resolveTargetPolicy(attempt);
        ServiceMigrationAdapter adapter = resolveMigrationAdapter(attempt.getServiceName(), policy);
        if (adapter == null) {
            return null;
        }
        GenerateServiceConfigCommand command = new GenerateServiceConfigCommand();
        command.setClusterId(attempt.getClusterId());
        command.setServiceName(attempt.getServiceName());
        command.setServiceRoleName(role.getName());
        command.setMetaPath(role.getMetaPath());
        command.setExpectedPackageSha256(attempt.getTargetPackageSha256());
        command.setCofigFileMap(role.getConfigFileMap());
        command.setDsCommandIdentity(new DsCommandIdentity(
                attempt.getClusterId(), attempt.getServiceInstanceId(), attempt.getUpgradeId(), commandId));
        ServiceUpgradeReply reply = null;
        try {
            reply = adapter.inspectEmptyInstall(role.getHostname(), command);
        } catch (Exception e) {
            // 只读预检失败按"未核实空库"拒绝（见下方），但根因必须留痕，否则用户只能看到笼统提示
            log.warn("安装前空库预检调用失败 host={} upgradeId={} commandId={}: {}",
                    role.getHostname(), attempt.getUpgradeId(), commandId, e.getMessage(), e);
        }
        attempts.recordInstallPreflight(attempt.getUpgradeId(), commandId, role.getHostname(), reply);
        if (reply == null || reply.getResult() != ServiceUpgradeResult.SCHEMA_EMPTY
                || !commandId.equals(reply.getCommandId())
                || !attempt.getUpgradeId().equals(reply.getUpgradeId())
                || !StringUtils.equalsIgnoreCase(attempt.getTargetPackageSha256(), reply.getTargetPackageSha256())
                || !reply.getSchemaFingerprint().matches("(?i)[0-9a-f]{64}")) {
            throw new BusinessException("安装前未核实专用空库，未派发安装：" + role.getHostname());
        }
        return reply.getSchemaFingerprint();
    }

    @Override
    public void verifySourceBeforeMutation(ServiceUpgradeAttemptEntity attempt) {
        ServiceUpgradePolicy policy = resolveTargetPolicy(attempt);
        ServiceMigrationAdapter adapter = resolveMigrationAdapter(attempt.getServiceName(), policy);
        if (adapter == null) {
            return;
        }
        try {
            adapter.verifySourceBeforeMutation(attempt, sourceMaster(attempt), policy, this::recordOperation);
        } catch (BusinessException e) {
            stopWithFailure(attempt.getUpgradeId(), true, "SOURCE_SCHEMA_RECHECK", "INDETERMINATE");
            throw e;
        }
    }

    private boolean isSourceRole(ServiceUpgradeAttemptEntity attempt, ServiceRoleInfo role) {
        RoleSnapshotPayload payload = UpgradeJson.fromJson(attempt.getRoleSnapshotJson(), RoleSnapshotPayload.class);
        if (payload == null || payload.source() == null) {
            return false;
        }
        for (RoleSnapshotItem item : payload.source()) {
            if (item != null && Objects.equals(item.roleName(), role.getName())
                    && Objects.equals(item.hostname(), role.getHostname())) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesRoleInstance(ClusterServiceRoleInstanceEntity instance,
                                               ServiceUpgradeAttemptEntity attempt, ServiceRoleInfo role) {
        return instance != null && instance.getId() != null
                && Objects.equals(instance.getServiceId(), attempt.getServiceInstanceId())
                && Objects.equals(instance.getClusterId(), attempt.getClusterId())
                && Objects.equals(instance.getServiceRoleName(), role.getName())
                && Objects.equals(instance.getHostname(), role.getHostname());
    }
}
