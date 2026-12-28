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

import com.datasophon.api.dto.upgrade.ServiceUpgradeReconcileResponse;
import com.datasophon.api.dto.upgrade.ServiceUpgradeReconcileResponse.Check;
import com.datasophon.api.dto.upgrade.ServiceUpgradeStatusResponse;
import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.load.GlobalVariables;
import com.datasophon.api.master.handler.service.ServiceStartHandler;
import com.datasophon.api.master.handler.service.ServiceStatusHandler;
import com.datasophon.api.master.strategy.ServiceRoleExecutor;
import com.datasophon.api.master.transport.DsCommandDispatchContext;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.service.ClusterServiceRoleInstanceWebuisService;
import com.datasophon.api.service.upgrade.ServiceMigrationAdapter;
import com.datasophon.api.service.upgrade.ServiceRoleStopHelper;
import com.datasophon.api.service.upgrade.ServiceUpgradeAdmissionService;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore.ReconciliationSnapshot;
import com.datasophon.api.service.upgrade.ServiceUpgradePhase;
import com.datasophon.api.service.upgrade.ServiceUpgradeRecoveryService;
import com.datasophon.api.service.upgrade.UpgradeJson;
import com.datasophon.api.service.upgrade.impl.UpgradeOperationEvent.StoredEvent;
import com.datasophon.api.utils.ServiceCommandUtils;
import com.datasophon.api.utils.ServiceConfigUtils;
import com.datasophon.common.Constants;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.enums.ServiceRoleType;
import com.datasophon.common.model.DsCommandIdentity;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.model.ServiceUpgradePolicy;
import com.datasophon.common.model.upgrade.NodePlanEntry;
import com.datasophon.common.model.upgrade.RoleSnapshotPayload;
import com.datasophon.common.model.upgrade.RoleSnapshotPayload.RoleSnapshotItem;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.common.utils.Sha256Utils;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceWebuis;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.dao.enums.ServiceRoleState;
import com.datasophon.grpc.api.ServiceNodeKind;
import com.datasophon.grpc.api.ServiceRecoveryStage;
import com.datasophon.grpc.api.ServiceUpgradeOperation;
import com.datasophon.grpc.api.ServiceUpgradeReply;
import com.datasophon.grpc.api.ServiceUpgradeRequest;
import com.datasophon.grpc.api.ServiceUpgradeResult;

import org.apache.commons.lang3.StringUtils;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;

/**
 * Upgrade acceptance, safe cancellation, failed-install closure, interrupted reconciliation,
 * two-phase stateful rollback, and single-step stateless rollback.
 */
@Service
@RequiredArgsConstructor
public class ServiceUpgradeRecoveryServiceImpl implements ServiceUpgradeRecoveryService {

    private static final Set<ServiceUpgradePhase> STATEFUL_FIRST_STEP_RESUME =
            Set.of(ServiceUpgradePhase.ROLLBACK_STOPPING_TARGET);
    private static final Set<ServiceUpgradePhase> STATELESS_ROLLBACK_RESUME = Set.of(
            ServiceUpgradePhase.ROLLBACK_STOPPING_TARGET,
            ServiceUpgradePhase.ROLLBACK_RESTORING_NODES,
            ServiceUpgradePhase.ROLLBACK_STARTING_OLD);
    private static final Set<ServiceUpgradePhase> BACKUP_RESTORE_PHASES = Set.of(
            ServiceUpgradePhase.ROLLBACK_WAIT_BACKUP_RESTORE,
            ServiceUpgradePhase.ROLLBACK_RESTORING_NODES,
            ServiceUpgradePhase.ROLLBACK_STARTING_OLD);

    private final ServiceUpgradeAttemptStore attempts;
    private final ServiceUpgradeAdmissionService admission;
    private final WorkerCallAdapter workerCalls;
    private final ClusterServiceRoleInstanceService roleInstances;
    private final ClusterServiceRoleInstanceWebuisService roleWebuis;
    @Lazy
    private final ServiceRoleExecutor serviceRoleExecutor;

    /** Only the manager-confirmed entry below may revoke a command and commit reconciliation. */
    @Override
    public HintResult inspectCommandHint(CommandHint hint) {
        return attempts.withExecutionLock(hint.instanceId(), () -> {
            attempts.assertExecutionLockHeld(hint.instanceId());
            var current = attempts.findActive(hint.instanceId());
            var result = classifyHint(hint, current);
            attempts.assertExecutionLockHeld(hint.instanceId());
            return result;
        });
    }

    private static HintResult classifyHint(CommandHint hint, ServiceUpgradeAttemptEntity current) {
        if (current == null || !Objects.equals(current.getUpgradeId(), hint.upgradeId())
                || !Objects.equals(current.getLockVersion(), hint.lockVersion()) || !Objects.equals(current.getPhase(), hint.phase())
                || !Objects.equals(current.getActiveServiceInstanceId(), hint.instanceId())) {
            return HintResult.STALE;
        }
        if (!Objects.equals(current.getClusterId(), hint.clusterId()) || !Objects.equals(current.getServiceInstanceId(), hint.instanceId())
                || !Objects.equals(current.getServiceName(), hint.serviceName()) || hint.conflictingEvidence()
                || !("INSTALL".equals(current.getOperationKind()) || "UPGRADE".equals(current.getOperationKind()))) {
            return HintResult.CONFLICT;
        }
        ServiceUpgradePhase phase = ServiceUpgradePhase.valueOf(current.getPhase());
        if (phase.isTerminal()) {
            return HintResult.STALE;
        }
        boolean stop = hint.commandId().equals(current.getOperatorStopCommandId());
        boolean deployment = hint.commandId().equals(current.getCommandId());
        if (stop || deployment) {
            var expected = stop ? CommandType.STOP_SERVICE
                    : "INSTALL".equals(current.getOperationKind()) ? CommandType.INSTALL_SERVICE : CommandType.UPGRADE_SERVICE;
            if (hint.commandType() != expected.getValue() || (stop && (deployment || !"UPGRADE".equals(current.getOperationKind())))) {
                return HintResult.CONFLICT;
            }
            var history = StoredEvent.read(current);
            if (history == null || history.stream().anyMatch(Objects::isNull)
                    || history.stream().filter(event -> event.matchesFence(current, hint.commandId(), "COMMAND_FENCE_V1_REQUIRED")).count() != 1) {
                return HintResult.CONFLICT;
            }
            if (history.stream().anyMatch(event -> event.matchesFence(current, hint.commandId(), "RECONCILE_INTERRUPTED"))) {
                return HintResult.REVOKED;
            }
        }
        if (phase.name().startsWith("ROLLBACK_") || current.getRecoveryCommandId() != null) {
            return HintResult.ROLLBACK;
        }
        if (phase == ServiceUpgradePhase.STOPPING_OPERATOR || phase == ServiceUpgradePhase.STOPPED_OPERATOR) {
            return HintResult.OPERATOR_STOP;
        }
        return deployment || stop ? HintResult.MANUAL_REVIEW : HintResult.CONFLICT;
    }

    @Override
    public ServiceUpgradeStatusResponse cancel(Integer clusterId, String upgradeId, String username) {
        ServiceUpgradeAttemptEntity attempt = requireRecoveryAttempt(clusterId, upgradeId, "UPGRADE", username);
        return attempts.withExecutionLock(attempt.getServiceInstanceId(), () -> ServiceUpgradeStatusResponse.from(
                attempts.cancelPrepared(clusterId, attempt.getServiceInstanceId(), upgradeId, username.trim())));
    }

    @Override
    public ServiceUpgradeStatusResponse closeFailedInstall(Integer clusterId, String upgradeId, Boolean confirmed,
                                                           Boolean cleanupConfirmed, String cleanupReason, String username) {
        if (!Boolean.TRUE.equals(confirmed)) {
            throw new BusinessException("必须明确确认收口失败新装尝试");
        }
        ServiceUpgradeAttemptEntity initial = requireRecoveryAttempt(clusterId, upgradeId, "INSTALL", username);
        return attempts.withExecutionLock(initial.getServiceInstanceId(), () -> {
            ServiceUpgradeAttemptEntity attempt = requireRecoveryAttempt(clusterId, upgradeId, "INSTALL", username);
            ServiceUpgradePhase phase = ServiceUpgradePhase.valueOf(attempt.getPhase());
            if (phase == ServiceUpgradePhase.CANCELLED
                    || (phase == ServiceUpgradePhase.PREPARED && !Boolean.TRUE.equals(cleanupConfirmed))) {
                return ServiceUpgradeStatusResponse.from(attempts.closeFailedInstall(
                        clusterId, attempt.getServiceInstanceId(), upgradeId, username.trim()));
            }
            if (!Boolean.TRUE.equals(cleanupConfirmed) || StringUtils.isBlank(cleanupReason)) {
                throw new BusinessException("必须明确确认已清理失败新装的现场目录和外部数据库，并填写清理说明");
            }
            if (phase != ServiceUpgradePhase.PREPARED && phase != ServiceUpgradePhase.INSTALLING_TARGET
                    && phase != ServiceUpgradePhase.CONFIGURING_TARGET
                    && phase != ServiceUpgradePhase.INITIALIZING_SCHEMA
                    && phase != ServiceUpgradePhase.VERIFYING_SCHEMA
                    && phase != ServiceUpgradePhase.STARTING_TARGET
                    && phase != ServiceUpgradePhase.FAILED && phase != ServiceUpgradePhase.INDETERMINATE) {
                throw new BusinessException("新装尝试不处于可收口阶段：" + phase);
            }
            if (attempts.hasOtherPendingCommand(attempt.getServiceInstanceId(), attempt.getCommandId())) {
                throw new BusinessException("服务仍有在途命令，不能收口失败新装");
            }
            ReconciliationSnapshot snapshot = attempts.reconciliationSnapshot(clusterId, upgradeId, attempt.getCommandId());
            if (snapshot.beforeDispatch()) {
                return ServiceUpgradeStatusResponse.from(attempts.closeFailedInstall(
                        clusterId, attempt.getServiceInstanceId(), upgradeId, username.trim()));
            }
            List<Check> checks = new ArrayList<>();
            if (!snapshot.alreadyReconciled()) {
                revokeCommand(attempt, snapshot.commandId(), snapshot.hosts(), checks);
            }
            if (checks.stream().anyMatch(check -> !check.verified())) {
                throw new BusinessException("未核实全部固定主机的命令均已撤销，保留实例占位");
            }
            List<ServiceRoleInfo> roles = admission.targetRoles(attempt);
            Set<String> plannedHosts = UpgradeJson.planHosts(attempt.getNodePlanJson());
            Set<String> roleHosts = roles.stream().map(ServiceRoleInfo::getHostname).collect(java.util.stream.Collectors.toSet());
            if (roles.isEmpty() || !roleHosts.equals(plannedHosts)) {
                throw new BusinessException("失败新装目标角色快照或主机范围不完整，保留实例占位");
            }
            for (ServiceRoleInfo role : roles) {
                try {
                    attempts.assertExecutionLockHeld(attempt.getServiceInstanceId());
                    inspectReconciliationRole(attempt, attempt.getCommandId(), role, false, true, true, checks);
                } catch (ServiceUpgradeAttemptStore.ExecutionLockException e) {
                    throw e;
                } catch (Exception e) {
                    throw new BusinessException("失败新装角色状态无法核实，保留实例占位：" + role.getHostname());
                }
            }
            if (checks.stream().anyMatch(check -> !check.verified())) {
                throw new BusinessException("失败新装角色仍在运行或状态未知，保留实例占位");
            }
            attempts.assertExecutionLockHeld(attempt.getServiceInstanceId());
            if (!snapshot.alreadyReconciled()) {
                attempts.finishReconciliation(snapshot, username.trim(), checks, Map.of());
            }
            return ServiceUpgradeStatusResponse.from(attempts.forceCloseFailedInstall(clusterId,
                    attempt.getServiceInstanceId(), upgradeId, username.trim(), cleanupReason.trim()));
        });
    }

    @Override
    public ServiceUpgradeReconcileResponse reconcileInterrupted(Integer clusterId, String upgradeId, String commandId,
                                                                Boolean confirmed, String username) {
        ServiceUpgradeAttemptEntity attempt = admission.requireAttempt(upgradeId);
        if (!Boolean.TRUE.equals(confirmed) || StringUtils.isAnyBlank(commandId, username)
                || !Objects.equals(clusterId, attempt.getClusterId())) {
            throw new BusinessException("中断核对必须明确确认同一集群、尝试、命令和操作人");
        }
        return attempts.withExecutionLock(attempt.getServiceInstanceId(), () -> {
            List<Check> checks = new ArrayList<>();
            ReconciliationSnapshot snapshot;
            try {
                snapshot = attempts.reconciliationSnapshot(clusterId, upgradeId, commandId);
            } catch (ServiceUpgradeAttemptStore.ExecutionLockException e) {
                throw e;
            } catch (BusinessException e) {
                checks.add(new Check("ADMISSION", null, false, e.getMessage()));
                return reconcileResponse(upgradeId, commandId, false, checks);
            }
            if (snapshot.alreadyReconciled()) {
                checks.add(new Check("COMMAND", null, true, "ALREADY_RECONCILED"));
                return reconcileResponse(upgradeId, commandId, true, checks);
            }
            Map<String, ServiceUpgradeReply> nodeReplies = new HashMap<>();
            if (snapshot.beforeDispatch()) {
                checks.add(new Check("DISPATCH", null, true, "DURABLE_ORDER_PROVES_NO_SERVICE_MUTATION"));
            } else {
                revokeCommand(attempt, commandId, snapshot.hosts(), checks);
                if (checks.stream().allMatch(Check::verified)) {
                    inspectReconciliationState(snapshot.attempt(), commandId, checks, nodeReplies);
                }
            }
            if (checks.stream().anyMatch(check -> !check.verified())) {
                return reconcileResponse(upgradeId, commandId, false, checks);
            }
            try {
                attempts.finishReconciliation(snapshot, username.trim(), checks, nodeReplies);
            } catch (ServiceUpgradeAttemptStore.ExecutionLockException e) {
                throw e;
            } catch (BusinessException e) {
                checks.add(new Check("COMMIT", null, false, e.getMessage()));
                return reconcileResponse(upgradeId, commandId, false, checks);
            }
            return reconcileResponse(upgradeId, commandId, true, checks);
        });
    }

    @Override
    public ServiceUpgradeStatusResponse accept(Integer clusterId, String upgradeId, Boolean confirmed, String username) {
        if (!Boolean.TRUE.equals(confirmed) || StringUtils.isBlank(username)) {
            throw new BusinessException("升级验收必须明确确认且提供操作人");
        }
        ServiceUpgradeAttemptEntity initial = admission.requireAttempt(upgradeId);
        if (!Objects.equals(clusterId, initial.getClusterId()) || !"UPGRADE".equals(initial.getOperationKind())) {
            throw new BusinessException("升级尝试不属于指定集群或不是升级操作");
        }
        return attempts.withExecutionLock(initial.getServiceInstanceId(), () -> {
            if (attempts.hasPendingCommand(initial.getServiceInstanceId())) {
                throw new BusinessException("服务仍有等待或执行中的命令，不能执行验收");
            }
            ServiceUpgradeAttemptEntity attempt = admission.requireAttempt(upgradeId);
            if (ServiceUpgradePhase.valueOf(attempt.getPhase()) != ServiceUpgradePhase.AWAITING_ACCEPTANCE) {
                throw new BusinessException("升级尝试当前不在待验收阶段：" + attempt.getPhase());
            }
            verifyRolesForAcceptance(attempt, admission.sourceRoles(attempt), true);
            List<ServiceRoleInfo> targetRoles = admission.targetRoles(attempt);
            verifyRolesForAcceptance(attempt, targetRoles, false);

            ServiceUpgradePolicy policy = admission.resolveTargetPolicy(attempt);
            ServiceMigrationAdapter adapter = admission.resolveMigrationAdapter(attempt.getServiceName(), policy);
            if (adapter != null) {
                attempts.assertExecutionLockHeld(attempt.getServiceInstanceId());
                adapter.verifyPostMigration(attempt, targetRoles, policy, attempts::recordOperation);
                attempts.assertExecutionLockHeld(attempt.getServiceInstanceId());
            }
            attempts.finalizeAcceptance(upgradeId, username.trim(), new Date(), policy != null && policy.requiresSchemaMigration());
            return ServiceUpgradeStatusResponse.from(admission.requireAttempt(upgradeId));
        });
    }

    @Override
    public ServiceUpgradeStatusResponse confirmRollbackStop(Integer clusterId, String upgradeId,
                                                            Boolean confirmed, String username) {
        if (!Boolean.TRUE.equals(confirmed) || StringUtils.isBlank(username)) {
            throw new BusinessException("必须先明确确认停止新版服务再开始回滚");
        }
        ServiceUpgradeAttemptEntity initial = requireUpgradeAttempt(clusterId, upgradeId);
        if (ServiceUpgradePolicy.UpgradeMode.STATELESS_DIRECT.name().equals(initial.getUpgradeMode())) {
            throw new BusinessException("无状态直接更新模式请调用一键回滚接口");
        }
        return attempts.withExecutionLock(initial.getServiceInstanceId(), () -> {
            ServiceUpgradeAttemptEntity current = admission.requireAttempt(upgradeId);
            assertRollbackScopeInitialized(current);
            ServiceUpgradePolicy policy = admission.resolveTargetPolicy(current);
            ServiceMigrationAdapter adapter = admission.resolveMigrationAdapter(current.getServiceName(), policy);
            String recoveryId = prepareRecoveryGrant(current, ServiceRecoveryStage.RECOVERY_STOP);
            attempts.beginRollbackAfterAdmission(upgradeId, STATEFUL_FIRST_STEP_RESUME);
            ServiceUpgradeAttemptEntity locked = admission.requireAttempt(upgradeId);
            DsCommandDispatchContext.runRecovery(recoveryIdentity(locked, recoveryId), () -> {
                RollbackTargetPlan rollbackPlan = resolveRollbackTargetPlan(locked, "ROLLBACK_STOP_TARGET");
                List<ServiceRoleInfo> targetsToStop = rollbackPlan.targetsToStop();
                stopRolesAndEnsureQuiescent(locked, targetsToStop, "ROLLBACK_STOP_TARGET");
                List<ServiceRoleInfo> sourceRoles = ensureSourceRolesStopped(locked, rollbackPlan.preparedHosts());

                if (adapter != null) {
                    ServiceRoleInfo anchor = admission.sourceMaster(locked);
                    ServiceUpgradeReply schema;
                    try {
                        schema = adapter.verifyQuiescence(locked, anchor, policy);
                    } catch (RuntimeException e) {
                        attempts.recordOperation(locked.getUpgradeId(), "ROLLBACK_VERIFY_QUIESCENCE", anchor.getHostname(),
                                null, "INDETERMINATE", null);
                        attempts.stopWithFailure(locked.getUpgradeId(), true, "ROLLBACK_VERIFY_QUIESCENCE", "INDETERMINATE");
                        throw new BusinessException("数据库迁移静默检查结果不确定，禁止进入备份恢复");
                    }
                    boolean quiet = schema != null && schema.getResult() == ServiceUpgradeResult.MIGRATION_QUIESCENT
                            && locked.getUpgradeId().equals(schema.getUpgradeId())
                            && StringUtils.equalsIgnoreCase(locked.getSchemaFingerprint(), schema.getSchemaFingerprint())
                            && StringUtils.equalsIgnoreCase(locked.getTargetPackageSha256(), schema.getTargetPackageSha256());
                    attempts.recordOperation(locked.getUpgradeId(), "ROLLBACK_VERIFY_QUIESCENCE", anchor.getHostname(),
                            null, schema == null ? "INDETERMINATE" : schema.getResult().name(), schema);
                    if (!quiet) {
                        attempts.stopWithFailure(locked.getUpgradeId(), true, "ROLLBACK_STOP_TARGET", "INDETERMINATE");
                        throw new BusinessException("数据库迁移活动尚未完全停止，禁止进入备份恢复");
                    }
                }
                markRoleInstancesStopped(locked, mergeUniqueRoles(targetsToStop, sourceRoles));
                attempts.finishRollbackStop(locked.getUpgradeId(), username.trim(), new Date(),
                        "ROLLBACK_STOP_TARGET", targetsToStop.isEmpty() ? "NO_TARGET_DEPLOYED" : "STOPPED");
            });
            return ServiceUpgradeStatusResponse.from(admission.requireAttempt(upgradeId));
        });
    }

    @Override
    public ServiceUpgradeStatusResponse confirmBackupRestored(Integer clusterId, String upgradeId, Boolean confirmed,
                                                              String backupReference, String username) {
        if (!Boolean.TRUE.equals(confirmed) || StringUtils.isBlank(username) || StringUtils.isBlank(backupReference)) {
            throw new BusinessException("必须提供备份恢复确认人及备份标识");
        }
        ServiceUpgradeAttemptEntity initial = requireUpgradeAttempt(clusterId, upgradeId);
        return attempts.withExecutionLock(initial.getServiceInstanceId(), () -> {
            ServiceUpgradeAttemptEntity current = admission.requireAttempt(upgradeId);
            if (ServiceUpgradePolicy.UpgradeMode.STATELESS_DIRECT.name().equals(current.getUpgradeMode())) {
                throw new BusinessException("无状态直接更新模式请调用一键回滚接口");
            }
            String reference = backupReference.trim();
            ServiceUpgradePhase phase = ServiceUpgradePhase.valueOf(current.getPhase());
            if (!Objects.equals(current.getBackupReference(), reference)) {
                throw new BusinessException("回滚备份标识与升级前记录不匹配");
            }
            if (phase == ServiceUpgradePhase.ROLLED_BACK) {
                return ServiceUpgradeStatusResponse.from(current);
            }
            if (!BACKUP_RESTORE_PHASES.contains(phase)) {
                throw new BusinessException("第二次回滚确认阶段不正确：" + phase);
            }
            assertRollbackScopeInitialized(current);
            if (attempts.hasPendingCommand(current.getServiceInstanceId())) {
                throw new BusinessException("仍有等待或执行中的命令，暂不能开始回滚确认");
            }
            try {
                ServiceUpgradeAttemptEntity attempt = admission.requireAttempt(upgradeId);
                ServiceUpgradePolicy policy = admission.resolveTargetPolicy(attempt);
                ServiceMigrationAdapter adapter = admission.resolveMigrationAdapter(attempt.getServiceName(), policy);
                if (adapter != null) {
                    ServiceRoleInfo anchor = admission.sourceMaster(attempt);
                    ServiceUpgradeReply reply = adapter.verifyRollbackSource(attempt, anchor, policy);
                    boolean versionMatches = reply != null && upgradeId.equals(reply.getUpgradeId())
                            && reply.getResult() == ServiceUpgradeResult.SCHEMA_VERSION_READ
                            && Objects.equals(attempt.getSchemaFingerprint(), reply.getSchemaFingerprint())
                            && Objects.equals(attempt.getSourceSchemaVersion(), reply.getSchemaVersion());
                    attempts.recordOperation(upgradeId, "ROLLBACK_VERIFY_BACKUP_RESTORE", anchor.getHostname(), null,
                            versionMatches ? "SCHEMA_RESTORED" : "INDETERMINATE", reply);
                    if (!versionMatches) {
                        throw new BusinessException("恢复后数据库版本或库身份与旧版记录不一致，拒绝启动旧服务");
                    }
                }
                attempts.beginBackupRestore(upgradeId, username.trim(), new Date());
                attempt = admission.requireAttempt(upgradeId);
                if (!closeHealthyRollback(attempt)) {
                    String recoveryId = prepareRecoveryGrant(attempt, ServiceRecoveryStage.RECOVERY_RESTORE_AND_START);
                    ServiceUpgradeAttemptEntity ready = admission.requireAttempt(upgradeId);
                    DsCommandDispatchContext.runRecovery(recoveryIdentity(ready, recoveryId),
                            () -> restoreNodesMetadataAndStartOldRoles(ready));
                    closeRecoveryAndFinish(admission.requireAttempt(upgradeId));
                }
                return ServiceUpgradeStatusResponse.from(admission.requireAttempt(upgradeId));
            } catch (RuntimeException e) {
                closeOpenRollback(upgradeId, "ROLLBACK_BACKUP_RESTORE", e);
                throw e;
            }
        });
    }

    @Override
    public ServiceUpgradeStatusResponse rollbackStateless(Integer clusterId, String upgradeId,
                                                          Boolean confirmed, String username) {
        if (!Boolean.TRUE.equals(confirmed) || StringUtils.isBlank(username)) {
            throw new BusinessException("无状态一键回滚必须明确确认并提供操作人");
        }
        ServiceUpgradeAttemptEntity initial = requireUpgradeAttempt(clusterId, upgradeId);
        if (!ServiceUpgradePolicy.UpgradeMode.STATELESS_DIRECT.name().equals(initial.getUpgradeMode())) {
            throw new BusinessException("有状态服务必须执行停服与备份恢复两步回滚");
        }
        return attempts.withExecutionLock(initial.getServiceInstanceId(), () -> {
            ServiceUpgradeAttemptEntity attempt = admission.requireAttempt(upgradeId);
            if (ServiceUpgradePhase.ROLLED_BACK.name().equals(attempt.getPhase())) {
                return ServiceUpgradeStatusResponse.from(attempt);
            }
            assertRollbackScopeInitialized(attempt);
            try {
                if (ServiceUpgradePhase.ROLLBACK_STARTING_OLD.name().equals(attempt.getPhase())) {
                    attempts.beginRollbackAfterAdmission(upgradeId, STATELESS_ROLLBACK_RESUME);
                }
                if (closeHealthyRollback(attempt)) {
                    return ServiceUpgradeStatusResponse.from(admission.requireAttempt(upgradeId));
                }
                ServiceUpgradePhase phase = ServiceUpgradePhase.valueOf(attempt.getPhase());
                if (!STATELESS_ROLLBACK_RESUME.contains(phase) || phase == ServiceUpgradePhase.ROLLBACK_STOPPING_TARGET) {
                    prepareRecoveryGrant(attempt, ServiceRecoveryStage.RECOVERY_STOP);
                }
                attempts.beginRollbackAfterAdmission(upgradeId, STATELESS_ROLLBACK_RESUME);
                ServiceUpgradeAttemptEntity locked = admission.requireAttempt(upgradeId);
                if (ServiceUpgradePhase.ROLLBACK_STOPPING_TARGET.name().equals(locked.getPhase())) {
                    DsCommandDispatchContext.runRecovery(recoveryIdentity(locked, locked.getRecoveryCommandId()), () -> {
                        RollbackTargetPlan rollbackPlan = resolveRollbackTargetPlan(locked, "STATELESS_ROLLBACK_STOP");
                        List<ServiceRoleInfo> targetsToStop = rollbackPlan.targetsToStop();
                        stopRolesAndEnsureQuiescent(locked, targetsToStop, "STATELESS_ROLLBACK_STOP");
                        List<ServiceRoleInfo> sources = ensureSourceRolesStopped(locked, rollbackPlan.preparedHosts());
                        markRoleInstancesStopped(locked, mergeUniqueRoles(targetsToStop, sources));
                        attempts.transition(upgradeId, ServiceUpgradePhase.ROLLBACK_STOPPING_TARGET,
                                ServiceUpgradePhase.ROLLBACK_RESTORING_NODES, "STATELESS_ROLLBACK", "RESTORING", "");
                    });
                }
                ServiceUpgradeAttemptEntity restoring = admission.requireAttempt(upgradeId);
                String recoveryId = prepareRecoveryGrant(restoring, ServiceRecoveryStage.RECOVERY_RESTORE_AND_START);
                DsCommandDispatchContext.runRecovery(recoveryIdentity(restoring, recoveryId),
                        () -> restoreNodesMetadataAndStartOldRoles(restoring));
                closeRecoveryAndFinish(admission.requireAttempt(upgradeId));
                return ServiceUpgradeStatusResponse.from(admission.requireAttempt(upgradeId));
            } catch (RuntimeException e) {
                closeOpenRollback(upgradeId, "STATELESS_ROLLBACK", e);
                throw e;
            }
        });
    }

    private DsCommandIdentity recoveryIdentity(ServiceUpgradeAttemptEntity attempt, String commandId) {
        return new DsCommandIdentity(attempt.getClusterId(), attempt.getServiceInstanceId(), attempt.getUpgradeId(), commandId);
    }

    private ServiceUpgradeRequest recoveryNodeRequest(ServiceUpgradeAttemptEntity attempt, ServiceUpgradeOperation operation,
                                                      ServiceRoleInfo role) {
        return admission.nodeRequest(attempt, operation, role).toBuilder()
                .setCommandId(attempt.getRecoveryCommandId()).build();
    }

    private String prepareRecoveryGrant(ServiceUpgradeAttemptEntity attempt, ServiceRecoveryStage targetStage) {
        attempts.assertExecutionLockHeld(attempt.getServiceInstanceId());
        List<String> hosts = ServiceUpgradeAttemptStoreImpl.commandFenceHosts(attempt, attempt.getCommandId(),
                StoredEvent.readLenient(attempt));
        if (attempts.hasPendingCommand(attempt.getServiceInstanceId())) {
            throw new BusinessException("仍有等待或执行中的命令，暂不能授权恢复");
        }
        List<Check> checks = new ArrayList<>();
        revokeCommand(attempt, attempt.getCommandId(), hosts, checks);
        if (StringUtils.isNotBlank(attempt.getOperatorStopCommandId())) {
            revokeCommand(attempt, attempt.getOperatorStopCommandId(), hosts, checks);
        }
        for (Check check : checks) {
            attempts.recordOperation(attempt.getUpgradeId(), "RECOVERY_REVOKE_COMMAND", check.hostname(), null,
                    check.verified() ? "COMMAND_REVOKED_QUIESCENT" : "INDETERMINATE", null);
        }
        if (checks.stream().anyMatch(check -> !check.verified())) {
            throw new BusinessException("未核实全部固定主机的原命令均已撤销且静默，保留实例占位，不发放恢复授权");
        }
        String recoveryId = attempts.ensureRecoveryCommandId(attempt.getUpgradeId());
        attempt.setRecoveryCommandId(recoveryId);
        Map<String, NodePlanEntry> plan = UpgradeJson.nodePlan(attempt.getNodePlanJson());
        Map<String, NodePlanEntry> canonical = new java.util.TreeMap<>();
        plan.forEach((host, entry) -> canonical.put(host, new NodePlanEntry(entry.nodeKind(), entry.currentInstallDir(),
                entry.targetInstallDir(), entry.stableLink(), sortedRoles(entry.sourceRoleNames()), sortedRoles(entry.targetRoleNames()))));
        String digest = Sha256Utils.sha256Hex(UpgradeJson.toJson(canonical).getBytes(StandardCharsets.UTF_8));
        List<ServiceRoleInfo> sources = admission.sourceRoles(attempt);
        List<ServiceRoleInfo> targets = admission.targetRoles(attempt);
        Map<String, ServiceUpgradeRequest> requests = new java.util.LinkedHashMap<>();
        for (String host : hosts) {
            NodePlanEntry entry = plan.get(host);
            ServiceUpgradeRequest request = ServiceUpgradeRequest.newBuilder()
                    .setOperation(ServiceUpgradeOperation.OPEN_RECOVERY).setRecoveryStage(ServiceRecoveryStage.RECOVERY_STOP)
                    .setClusterId(attempt.getClusterId()).setServiceInstanceId(attempt.getServiceInstanceId())
                    .setServiceName(attempt.getServiceName()).setUpgradeId(attempt.getUpgradeId()).setCommandId(recoveryId)
                    .setOriginalCommandId(attempt.getCommandId())
                    .setOperatorStopCommandId(StringUtils.defaultString(attempt.getOperatorStopCommandId()))
                    .setTargetPackageSha256(attempt.getTargetPackageSha256()).setNodePlanDigest(digest)
                    .setNodeKind("ADDED".equals(entry.nodeKind()) ? ServiceNodeKind.ADDED : ServiceNodeKind.EXISTING)
                    .setCurrentInstallDir(StringUtils.defaultString(entry.currentInstallDir()))
                    .setTargetInstallDir(StringUtils.defaultString(entry.targetInstallDir()))
                    .setStableLink(StringUtils.defaultString(entry.stableLink()))
                    .addAllPinnedSourceRoles(rolesOnHost(sources, host)).addAllPinnedTargetRoles(rolesOnHost(targets, host)).build();
            requests.put(host, request);
            recoveryControl(host, request, targetStage == ServiceRecoveryStage.RECOVERY_RESTORE_AND_START);
        }
        if (targetStage == ServiceRecoveryStage.RECOVERY_RESTORE_AND_START) {
            for (String host : hosts) {
                ServiceUpgradeRequest request = requests.get(host).toBuilder()
                        .setOperation(ServiceUpgradeOperation.ADVANCE_RECOVERY).setRecoveryStage(targetStage).build();
                recoveryControl(host, request, false);
            }
        }
        return recoveryId;
    }

    private static List<String> sortedRoles(List<String> roles) {
        return roles == null ? List.of() : roles.stream().sorted().distinct().toList();
    }

    private static List<String> rolesOnHost(List<ServiceRoleInfo> roles, String host) {
        return roles.stream().filter(role -> host.equals(role.getHostname())).map(ServiceRoleInfo::getName).sorted().distinct().toList();
    }

    private void recoveryControl(String host, ServiceUpgradeRequest request, boolean allowAdvanced) {
        attempts.assertExecutionLockHeld(request.getServiceInstanceId());
        ServiceUpgradeReply reply;
        try {
            reply = workerCalls.executeServiceUpgrade(host, request, 30);
            attempts.assertExecutionLockHeld(request.getServiceInstanceId());
        } catch (ServiceUpgradeAttemptStore.ExecutionLockException e) {
            throw e;
        } catch (RuntimeException e) {
            attempts.recordOperation(request.getUpgradeId(), request.getOperation().name(), host, null, "INDETERMINATE", null);
            throw new BusinessException("恢复授权 RPC 结果不确定，保留实例占位：" + host, e);
        }
        boolean closing = request.getOperation() == ServiceUpgradeOperation.CLOSE_RECOVERY;
        boolean matched = reply != null && reply.getResult() == (closing ? ServiceUpgradeResult.RECOVERY_CLOSED : ServiceUpgradeResult.RECOVERY_FENCE_READY)
                && request.getUpgradeId().equals(reply.getUpgradeId()) && request.getCommandId().equals(reply.getCommandId())
                && request.getOriginalCommandId().equals(reply.getOriginalCommandId())
                && request.getTargetPackageSha256().equalsIgnoreCase(reply.getTargetPackageSha256())
                && (reply.getRecoveryStage() == request.getRecoveryStage()
                        || allowAdvanced && reply.getRecoveryStage() == ServiceRecoveryStage.RECOVERY_RESTORE_AND_START);
        attempts.recordOperation(request.getUpgradeId(), request.getOperation().name(), host, null,
                matched ? (closing ? "RECOVERY_CLOSED" : "RECOVERY_FENCE_READY") : "INDETERMINATE", reply);
        if (!matched) {
            throw new BusinessException("恢复授权回执不匹配或 Worker 不支持恢复协议，保留实例占位：" + host);
        }
    }

    private boolean closeHealthyRollback(ServiceUpgradeAttemptEntity attempt) {
        if (!ServiceUpgradePhase.ROLLBACK_STARTING_OLD.name().equals(attempt.getPhase())
                || StringUtils.isBlank(attempt.getRecoveryCommandId())) {
            return false;
        }
        List<ServiceRoleInfo> sources = admission.sourceRoles(attempt);
        if (sources.isEmpty()) {
            throw new BusinessException("升级尝试缺少源角色快照，保留实例占位");
        }
        for (ServiceRoleInfo role : sources.stream().sorted(Comparator.comparing(ServiceRoleInfo::getSortNum,
                Comparator.nullsLast(Comparator.naturalOrder()))).toList()) {
            role.setUpgradeId(null);
            role.setExpectedPackageSha256(null);
            serviceRoleExecutor.prepareRoleInfo(role);
            if (role.getRoleType() != ServiceRoleType.CLIENT && !oldRoleAlreadyRunning(attempt.getUpgradeId(), role)) {
                return false;
            }
        }
        for (ServiceRoleInfo role : sources) {
            attempts.recordOperation(attempt.getUpgradeId(), "ROLLBACK_START_OLD_ROLE", role.getHostname(), role.getName(), "RUNNING", null);
            ServiceCommandUtils.updateServiceRoleState(CommandType.START_SERVICE, role.getName(), role.getHostname(),
                    role.getClusterId(), ServiceRoleState.RUNNING);
        }
        closeRecoveryAndFinish(attempt);
        return true;
    }

    private void closeRecoveryAndFinish(ServiceUpgradeAttemptEntity attempt) {
        List<String> hosts = ServiceUpgradeAttemptStoreImpl.commandFenceHosts(attempt, attempt.getCommandId(),
                StoredEvent.readLenient(attempt));
        for (String host : hosts) {
            recoveryControl(host, ServiceUpgradeRequest.newBuilder().setOperation(ServiceUpgradeOperation.CLOSE_RECOVERY)
                    .setClusterId(attempt.getClusterId()).setServiceInstanceId(attempt.getServiceInstanceId())
                    .setUpgradeId(attempt.getUpgradeId()).setServiceName(attempt.getServiceName())
                    .setCommandId(attempt.getRecoveryCommandId()).setOriginalCommandId(attempt.getCommandId())
                    .setTargetPackageSha256(attempt.getTargetPackageSha256())
                    .setRecoveryStage(ServiceRecoveryStage.RECOVERY_STAGE_CLOSED).build(), false);
        }
        attempts.finishRollback(attempt.getUpgradeId());
    }

    private void closeOpenRollback(String upgradeId, String operation, RuntimeException error) {
        if (org.apache.commons.lang3.exception.ExceptionUtils.indexOfType(error,
                ServiceUpgradeAttemptStore.ExecutionLockException.class) >= 0) {
            return;
        }
        ServiceUpgradeAttemptEntity latest = admission.requireAttempt(upgradeId);
        ServiceUpgradePhase phase = ServiceUpgradePhase.valueOf(latest.getPhase());
        if (BACKUP_RESTORE_PHASES.contains(phase)) {
            attempts.updateReceipts(upgradeId, latest.getNodeStateJson(), latest.getOperationHistoryJson(),
                    latest.getLastReceiptJson(), operation, "RETRY_REQUIRED", error.getMessage());
            return;
        }
        if (!phase.isTerminal() && phase != ServiceUpgradePhase.INDETERMINATE) {
            attempts.stopWithFailure(upgradeId, true, operation, error.getMessage());
        }
    }

    private void restoreNodesMetadataAndStartOldRoles(ServiceUpgradeAttemptEntity attempt) {
        String upgradeId = attempt.getUpgradeId();
        List<ServiceRoleInfo> sourceRoles = admission.sourceRoles(attempt);
        if (sourceRoles.isEmpty()) {
            attempts.stopWithFailure(upgradeId, true, "ROLLBACK_RESTORE", "NO_SOURCE_ROLES");
            throw new BusinessException("升级尝试缺少源角色快照，无法回滚启动旧服务");
        }

        ServiceUpgradePhase phase = ServiceUpgradePhase.valueOf(attempt.getPhase());
        if (phase != ServiceUpgradePhase.ROLLBACK_STARTING_OLD) {
            restoreNodesAndMetadata(attempt, sourceRoles);
        }
        if (phase != ServiceUpgradePhase.ROLLBACK_STARTING_OLD) {
            attempts.transition(upgradeId, phase, ServiceUpgradePhase.ROLLBACK_STARTING_OLD,
                    "ROLLBACK_START_OLD", "IN_PROGRESS", "");
        }
        startOldRoles(upgradeId, sourceRoles);
    }

    private void restoreNodesAndMetadata(ServiceUpgradeAttemptEntity attempt, List<ServiceRoleInfo> sourceRoles) {
        String upgradeId = attempt.getUpgradeId();
        List<ServiceRoleInfo> targetRoles = admission.targetRoles(attempt);
        Map<String, NodePlanEntry> plan = UpgradeJson.nodePlan(attempt.getNodePlanJson());
        UpgradeNodeState nodeStates = UpgradeNodeState.read(attempt);
        for (String hostname : plan.keySet().stream().sorted().toList()) {
            var state = nodeStates.service(hostname);
            if (state.restored()) {
                continue;
            }
            ServiceRoleInfo anyRole = targetRoles.stream()
                    .filter(r -> hostname.equals(r.getHostname())).findFirst()
                    .orElseGet(() -> sourceRoles.stream().filter(r -> hostname.equals(r.getHostname()))
                            .findFirst().orElseThrow());
            boolean prepareTouched = state.hasPrepareEvidence();
            ServiceUpgradeOperation op = prepareTouched ? ServiceUpgradeOperation.RESTORE_NODE : ServiceUpgradeOperation.INSPECT_NODE;
            ServiceUpgradeRequest request = recoveryNodeRequest(attempt, op, anyRole);
            attempts.recordOperation(upgradeId, op.name(), hostname, null, "IN_PROGRESS", null);
            ServiceUpgradeReply reply;
            try {
                attempts.assertExecutionLockHeld(attempt.getServiceInstanceId());
                reply = workerCalls.executeServiceUpgrade(hostname, request, 60);
                attempts.assertExecutionLockHeld(attempt.getServiceInstanceId());
            } catch (ServiceUpgradeAttemptStore.ExecutionLockException e) {
                throw e;
            } catch (RuntimeException e) {
                attempts.recordOperation(upgradeId, op.name(), hostname, null, "INDETERMINATE", null);
                throw new BusinessException("节点目录恢复 RPC 结果不确定，可在当前阶段重试：" + hostname, e);
            }
            boolean matched;
            if (prepareTouched) {
                matched = reply != null && upgradeId.equals(reply.getUpgradeId())
                        && reply.getResult() == ServiceUpgradeResult.NODE_RESTORED
                        && attempts.nodeReceiptMatches(upgradeId, hostname, ServiceUpgradeOperation.RESTORE_NODE, reply);
                attempts.recordOperation(upgradeId, "RESTORE_NODE", hostname, null,
                        matched ? "NODE_RESTORED" : "INDETERMINATE", reply);
            } else {
                matched = reply != null && upgradeId.equals(reply.getUpgradeId())
                        && reply.getResult() == ServiceUpgradeResult.NODE_UNTOUCHED;
                attempts.recordOperation(upgradeId, "INSPECT_NODE", hostname, null,
                        matched ? "NODE_UNTOUCHED" : "INDETERMINATE", reply);
            }
            if (!matched) {
                throw new BusinessException("节点目录恢复回执与原状不一致，可在当前阶段重试：" + hostname);
            }
        }

        // Roll back target-only role metadata and restore global variables/WebUIs.
        attempts.rollbackMetadata(() -> removeCreatedTargetRoleMetadata(attempt, targetRoles));
        restoreSourceMetadata(attempt, sourceRoles);
    }

    private void startOldRoles(String upgradeId, List<ServiceRoleInfo> sourceRoles) {
        List<ServiceRoleInfo> sortedSources = new ArrayList<>(sourceRoles);
        sortedSources.sort(Comparator.comparing(ServiceRoleInfo::getSortNum,
                Comparator.nullsLast(Comparator.naturalOrder())));
        for (ServiceRoleInfo role : sortedSources) {
            role.setCommandType(CommandType.START_SERVICE);
            role.setUpgradeId(null);
            role.setExpectedPackageSha256(null);
            serviceRoleExecutor.prepareRoleInfo(role);
            attempts.recordOperation(upgradeId, "ROLLBACK_START_OLD_ROLE", role.getHostname(), role.getName(),
                    "IN_PROGRESS", null);
            if (role.getRoleType() != ServiceRoleType.CLIENT && oldRoleAlreadyRunning(upgradeId, role)) {
                attempts.recordOperation(upgradeId, "ROLLBACK_START_OLD_ROLE", role.getHostname(), role.getName(),
                        "RUNNING", null);
                ServiceCommandUtils.updateServiceRoleState(CommandType.START_SERVICE, role.getName(),
                        role.getHostname(), role.getClusterId(), ServiceRoleState.RUNNING);
                continue;
            }
            boolean ok;
            try {
                ExecResult started = new ServiceStartHandler().handlerRequest(role);
                ServiceStatusHandler health = new ServiceStatusHandler();
                health.setVerifyStableHealth(true);
                ExecResult checked = started != null && started.isSuccess()
                        ? health.handlerRequest(role)
                        : started;
                ok = checked != null && checked.isSuccess();
            } catch (ServiceUpgradeAttemptStore.ExecutionLockException e) {
                throw e;
            } catch (Exception e) {
                attempts.recordOperation(upgradeId, "ROLLBACK_START_OLD_ROLE", role.getHostname(), role.getName(),
                        "INDETERMINATE", null);
                throw new BusinessException("回滚启动旧版角色 RPC 结果不确定，可在当前阶段重试：" + role.getName() + " @ " + role.getHostname(), e);
            }
            attempts.recordOperation(upgradeId, "ROLLBACK_START_OLD_ROLE", role.getHostname(), role.getName(),
                    ok ? "RUNNING" : "INDETERMINATE", null);
            if (!ok) {
                throw new BusinessException("回滚启动旧版角色失败：" + role.getName() + " @ " + role.getHostname());
            }
            ServiceCommandUtils.updateServiceRoleState(CommandType.START_SERVICE, role.getName(),
                    role.getHostname(), role.getClusterId(), ServiceRoleState.RUNNING);
        }
    }

    private boolean oldRoleAlreadyRunning(String upgradeId, ServiceRoleInfo role) {
        try {
            ServiceStatusHandler health = new ServiceStatusHandler();
            health.setVerifyStableHealth(true);
            ExecResult status = health.handlerRequest(role);
            return status != null && status.isSuccess();
        } catch (ServiceUpgradeAttemptStore.ExecutionLockException e) {
            throw e;
        } catch (Exception e) {
            attempts.recordOperation(upgradeId, "ROLLBACK_START_OLD_ROLE", role.getHostname(), role.getName(),
                    "INDETERMINATE", null);
            throw new BusinessException("回滚检查旧版角色状态结果不确定：" + role.getName() + " @ " + role.getHostname());
        }
    }

    private void removeCreatedTargetRoleMetadata(ServiceUpgradeAttemptEntity attempt, List<ServiceRoleInfo> targetRoles) {
        RoleSnapshotPayload snapshot = UpgradeJson.fromJson(attempt.getRoleSnapshotJson(), RoleSnapshotPayload.class);
        Set<String> sourceKeys = new HashSet<>();
        if (snapshot != null && snapshot.source() != null) {
            for (RoleSnapshotItem item : snapshot.source()) {
                sourceKeys.add(item.roleName() + "@" + item.hostname());
            }
        }
        for (ServiceRoleInfo target : targetRoles) {
            if (sourceKeys.contains(target.getName() + "@" + target.getHostname())) {
                continue;
            }
            ClusterServiceRoleInstanceEntity roleInstance = roleInstances.getOneServiceRole(
                    target.getName(), target.getHostname(), attempt.getClusterId());
            if (roleInstance != null && Objects.equals(roleInstance.getServiceId(), attempt.getServiceInstanceId())) {
                ClusterServiceRoleInstanceWebuis webui = roleWebuis.getRoleInstanceWebUi(roleInstance.getId());
                if (webui != null) {
                    roleWebuis.removeById(webui.getId());
                }
                roleInstances.removeById(roleInstance.getId());
            }
        }
    }

    private void restoreSourceMetadata(ServiceUpgradeAttemptEntity attempt, List<ServiceRoleInfo> sourceRoles) {
        Map<String, NodePlanEntry> plan = UpgradeJson.nodePlan(attempt.getNodePlanJson());
        for (ServiceRoleInfo role : sourceRoles) {
            NodePlanEntry node = plan.get(role.getHostname());
            String installDir = node == null ? null : node.currentInstallDir();
            if (StringUtils.isBlank(installDir)) {
                attempts.stopWithFailure(attempt.getUpgradeId(), true, "RESTORE_SOURCE_METADATA", "INDETERMINATE");
                throw new BusinessException("原角色缺少固定安装目录：" + role.getHostname());
            }
            String installHome = Constants.INSTALL_PATH + Constants.SLASH + installDir;
            ServiceConfigUtils.generateClusterVariable(attempt.getClusterId(), GlobalVariables.ROOT,
                    attempt.getServiceName() + "." + GlobalVariables.INSTALL_PATH, installHome);
            ServiceConfigUtils.generateClusterVariable(attempt.getClusterId(), attempt.getServiceName(),
                    role.getName() + "." + GlobalVariables.INSTALL_PATH, installHome);
        }
    }

    private void revokeCommand(ServiceUpgradeAttemptEntity attempt, String commandId, List<String> hosts, List<Check> checks) {
        for (String hostname : hosts) {
            try {
                attempts.assertExecutionLockHeld(attempt.getServiceInstanceId());
                ServiceUpgradeReply reply = workerCalls.executeServiceUpgrade(hostname, ServiceUpgradeRequest.newBuilder()
                        .setOperation(ServiceUpgradeOperation.REVOKE_COMMAND)
                        .setServiceName(attempt.getServiceName()).setUpgradeId(attempt.getUpgradeId()).setCommandId(commandId)
                        .setClusterId(attempt.getClusterId()).setServiceInstanceId(attempt.getServiceInstanceId())
                        .setTargetPackageSha256(attempt.getTargetPackageSha256()).build(), 30);
                attempts.assertExecutionLockHeld(attempt.getServiceInstanceId());
                boolean safe = reply != null && reply.getResult() == ServiceUpgradeResult.COMMAND_REVOKED_QUIESCENT
                        && commandId.equals(reply.getCommandId()) && attempt.getUpgradeId().equals(reply.getUpgradeId())
                        && StringUtils.equalsIgnoreCase(attempt.getTargetPackageSha256(), reply.getTargetPackageSha256());
                checks.add(new Check("REVOKE_COMMAND", hostname, safe, safe ? "RPC_CHAINS_EXITED" : "UNPROVEN"));
            } catch (ServiceUpgradeAttemptStore.ExecutionLockException e) {
                throw e;
            } catch (Exception e) {
                checks.add(new Check("REVOKE_COMMAND", hostname, false, "UNREACHABLE_OR_UNCERTAIN"));
            }
        }
    }

    private void inspectReconciliationState(ServiceUpgradeAttemptEntity attempt, String commandId,
                                            List<Check> checks, Map<String, ServiceUpgradeReply> nodeReplies) {
        try {
            if (!"UPGRADE".equals(attempt.getOperationKind())) {
                checks.add(new Check("INSTALL_SIDE_EFFECTS", null, false, "REQUIRES_VERIFIED_MANUAL_RECOVERY"));
                return;
            }
            List<ServiceRoleInfo> sources = admission.sourceRoles(attempt);
            List<ServiceRoleInfo> targets = admission.targetRoles(attempt);
            ServiceUpgradePolicy policy = admission.resolveTargetPolicy(attempt);
            ServiceMigrationAdapter adapter = admission.resolveMigrationAdapter(attempt.getServiceName(), policy);
            boolean schemaQuiet = true;
            if (adapter != null) {
                ServiceRoleInfo master = admission.sourceMaster(attempt);
                ServiceUpgradeReply schema = adapter.verifyQuiescence(attempt, master, policy);
                schemaQuiet = schema != null && schema.getResult() == ServiceUpgradeResult.MIGRATION_QUIESCENT
                        && attempt.getUpgradeId().equals(schema.getUpgradeId())
                        && commandId.equals(schema.getCommandId())
                        && StringUtils.equalsIgnoreCase(attempt.getSchemaFingerprint(), schema.getSchemaFingerprint())
                        && StringUtils.equalsIgnoreCase(attempt.getTargetPackageSha256(),
                                schema.getTargetPackageSha256());
                checks.add(new Check("MIGRATION_QUIESCENCE", master.getHostname(), schemaQuiet,
                        schemaQuiet ? "QUIESCENT" : "UNPROVEN"));
            }
            for (ServiceRoleInfo source : sources) {
                inspectReconciliationRole(attempt, commandId, source, true, !schemaQuiet, false, checks);
            }
            for (ServiceRoleInfo target : targets) {
                if (!nodeReplies.containsKey(target.getHostname())) {
                    ServiceUpgradeRequest req = admission.nodeRequest(attempt, ServiceUpgradeOperation.INSPECT_NODE, target)
                            .toBuilder().setCommandId(commandId).build();
                    attempts.assertExecutionLockHeld(attempt.getServiceInstanceId());
                    ServiceUpgradeReply reply = workerCalls.executeServiceUpgrade(target.getHostname(), req, 30);
                    attempts.assertExecutionLockHeld(attempt.getServiceInstanceId());
                    boolean prepared = reply != null && reply.getResult() == ServiceUpgradeResult.NODE_PREPARED
                            && attempts.nodeReceiptMatches(attempt.getUpgradeId(), target.getHostname(),
                                    ServiceUpgradeOperation.PREPARE_NODE, reply);
                    boolean untouched = reply != null && reply.getResult() == ServiceUpgradeResult.NODE_UNTOUCHED
                            && attempts.nodeReceiptMatches(attempt.getUpgradeId(), target.getHostname(),
                                    ServiceUpgradeOperation.PREPARE_NODE, reply);
                    boolean matching = reply != null && attempt.getUpgradeId().equals(reply.getUpgradeId())
                            && commandId.equals(reply.getCommandId())
                            && StringUtils.equalsIgnoreCase(attempt.getTargetPackageSha256(),
                                    reply.getTargetPackageSha256());
                    boolean verified = matching && (prepared || untouched);
                    checks.add(new Check("INSPECT_NODE", target.getHostname(), verified,
                            verified ? reply.getResult().name() : "UNPROVEN"));
                    if (verified) {
                        nodeReplies.put(target.getHostname(), reply);
                    }
                }
                boolean operatorStop = Objects.equals(commandId, attempt.getOperatorStopCommandId());
                if (operatorStop || ServiceUpgradePhase.AWAITING_ACCEPTANCE.name().equals(attempt.getPhase())) {
                    inspectReconciliationRole(attempt, commandId, target, false, operatorStop, false, checks);
                }
            }
        } catch (ServiceUpgradeAttemptStore.ExecutionLockException e) {
            throw e;
        } catch (Exception e) {
            checks.add(new Check("READBACK", null, false, "EVIDENCE_UNAVAILABLE"));
        }
    }

    private void inspectReconciliationRole(ServiceUpgradeAttemptEntity attempt, String commandId,
                                           ServiceRoleInfo role, boolean source, boolean stoppedRequired,
                                           boolean allowAbsentDsStop, List<Check> checks) throws Exception {
        if (role.getRoleType() == ServiceRoleType.CLIENT) {
            checks.add(new Check("ROLE_STATUS", role.getHostname(), true, "CLIENT_NO_PROCESS"));
            return;
        }
        ExecResult status = new ServiceStatusHandler().handlerRequest(role,
                new DsCommandIdentity(attempt.getClusterId(), attempt.getServiceInstanceId(),
                        attempt.getUpgradeId(), commandId));
        boolean strictDs = "DS".equalsIgnoreCase(attempt.getServiceName());
        boolean absentStopped = allowAbsentDsStop && strictDs && status != null && !status.isSuccess()
                && ServiceRoleStopHelper.DS_ABSENT_STOP_VERIFIED.equals(status.getExecOut());
        boolean stopped = absentStopped || ServiceRoleStopHelper.isStoppedStatus(status, strictDs);
        boolean running = status != null && status.isSuccess();
        boolean known = stopped || (running && !stoppedRequired);
        if (!source && ServiceUpgradePhase.AWAITING_ACCEPTANCE.name().equals(attempt.getPhase())) {
            known &= running;
        }
        String detail = absentStopped ? role.getName() + ":STOPPED_ABSENT"
                : stopped ? role.getName() + ":STOPPED"
                        : running ? role.getName() + ":RUNNING" : role.getName() + ":UNPROVEN";
        checks.add(new Check(source ? "SOURCE_ROLE_STATUS" : "TARGET_ROLE_STATUS", role.getHostname(), known, detail));
    }

    private void verifyRolesForAcceptance(ServiceUpgradeAttemptEntity attempt, List<ServiceRoleInfo> roles,
                                          boolean expectStopped) {
        boolean strictDs = "DS".equalsIgnoreCase(attempt.getServiceName());
        for (ServiceRoleInfo role : roles) {
            if (role.getRoleType() == ServiceRoleType.CLIENT) {
                continue;
            }
            try {
                DsCommandIdentity identity = StringUtils.isNotBlank(attempt.getCommandId())
                        ? new DsCommandIdentity(attempt.getClusterId(), attempt.getServiceInstanceId(),
                                attempt.getUpgradeId(), attempt.getCommandId())
                        : null;
                ServiceStatusHandler health = new ServiceStatusHandler();
                health.setVerifyStableHealth(!expectStopped);
                ExecResult status = identity != null
                        ? health.handlerRequest(role, identity)
                        : health.handlerRequest(role);
                if (expectStopped) {
                    boolean stopped = ServiceRoleStopHelper.isStoppedStatus(status, strictDs);
                    if (!stopped) {
                        throw new BusinessException("旧版本角色仍在运行或状态不明确：" + role.getName() + " @ " + role.getHostname());
                    }
                } else if (status == null || !status.isSuccess()) {
                    throw new BusinessException("目标版本角色未健康运行：" + role.getName() + " @ " + role.getHostname());
                }
            } catch (BusinessException e) {
                throw e;
            } catch (Exception e) {
                throw new BusinessException("验收角色状态读回失败：" + role.getName() + " @ " + role.getHostname());
            }
        }
    }

    private void stopRolesAndEnsureQuiescent(ServiceUpgradeAttemptEntity attempt,
                                             List<ServiceRoleInfo> roles,
                                             String operation) {
        ServiceRoleStopHelper.stopRolesReverseSorted(
                roles,
                attempt.getServiceName(),
                attempt.getUpgradeId(),
                attempt.getTargetPackageSha256(),
                operation,
                (op, host, roleName, result) -> attempts.recordOperation(attempt.getUpgradeId(), op, host, roleName, result, null),
                (op, outcome) -> attempts.stopWithFailure(attempt.getUpgradeId(), true, op, outcome));
    }

    private void stopSourceRoles(ServiceUpgradeAttemptEntity attempt,
                                 List<ServiceRoleInfo> roles,
                                 String operation) {
        ServiceRoleStopHelper.stopRolesReverseSorted(
                roles,
                attempt.getServiceName(),
                null,
                null,
                operation,
                (op, host, roleName, result) -> attempts.recordOperation(attempt.getUpgradeId(), op, host, roleName, result, null),
                (op, outcome) -> attempts.stopWithFailure(attempt.getUpgradeId(), true, op, outcome));
    }

    private List<ServiceRoleInfo> ensureSourceRolesStopped(ServiceUpgradeAttemptEntity attempt, Set<String> preparedHosts) {
        List<ServiceRoleInfo> sourceRoles = admission.sourceRoles(attempt);
        if (sourceRoles.isEmpty()) {
            return List.of();
        }
        List<ServiceRoleInfo> unpreparedSources = new ArrayList<>();
        List<ServiceRoleInfo> preparedSources = new ArrayList<>();
        for (ServiceRoleInfo role : sourceRoles) {
            if (preparedHosts.contains(role.getHostname())) {
                preparedSources.add(role);
            } else {
                unpreparedSources.add(role);
            }
        }
        if (!unpreparedSources.isEmpty()) {
            stopSourceRoles(attempt, unpreparedSources, "ROLLBACK_ENSURE_SOURCE_STOPPED");
        }
        if (!preparedSources.isEmpty()) {
            verifyPreparedSourceRolesStopped(attempt, preparedSources);
        }
        return sourceRoles;
    }

    private void verifyPreparedSourceRolesStopped(ServiceUpgradeAttemptEntity attempt, List<ServiceRoleInfo> roles) {
        boolean strictDs = "DS".equalsIgnoreCase(attempt.getServiceName());
        String verifiedState = strictDs ? ServiceRoleStopHelper.DS_STOP_VERIFIED : ServiceRoleStopHelper.STOP_VERIFIED;
        DsCommandIdentity identity = new DsCommandIdentity(attempt.getClusterId(), attempt.getServiceInstanceId(),
                attempt.getUpgradeId(), attempt.getRecoveryCommandId());
        List<ServiceRoleInfo> ordered = roles.stream()
                .sorted(Comparator.comparing(ServiceRoleInfo::getSortNum,
                        Comparator.nullsLast(Comparator.reverseOrder())))
                .toList();
        for (ServiceRoleInfo role : ordered) {
            if (role.getRoleType() == ServiceRoleType.CLIENT) {
                attempts.recordOperation(attempt.getUpgradeId(), "ROLLBACK_ENSURE_SOURCE_STOPPED",
                        role.getHostname(), role.getName(), ServiceRoleStopHelper.CLIENT_NO_PROCESS, null);
                continue;
            }
            role.setUpgradeId(null);
            role.setExpectedPackageSha256(null);
            attempts.recordOperation(attempt.getUpgradeId(), "ROLLBACK_ENSURE_SOURCE_STOPPED",
                    role.getHostname(), role.getName(), "IN_PROGRESS", null);
            try {
                ExecResult status = new ServiceStatusHandler().handlerRequest(role, identity);
                boolean stopped = ServiceRoleStopHelper.isStoppedStatus(status, strictDs);
                attempts.recordOperation(attempt.getUpgradeId(), "ROLLBACK_ENSURE_SOURCE_STOPPED",
                        role.getHostname(), role.getName(), stopped ? verifiedState : "INDETERMINATE", null);
                if (!stopped) {
                    attempts.stopWithFailure(attempt.getUpgradeId(), true, "ROLLBACK_ENSURE_SOURCE_STOPPED", "INDETERMINATE");
                    throw new BusinessException("旧版本角色仍在运行或状态不明确：" + role.getName() + " @ " + role.getHostname());
                }
            } catch (BusinessException e) {
                throw e;
            } catch (Exception e) {
                attempts.recordOperation(attempt.getUpgradeId(), "ROLLBACK_ENSURE_SOURCE_STOPPED",
                        role.getHostname(), role.getName(), "INDETERMINATE", null);
                attempts.stopWithFailure(attempt.getUpgradeId(), true, "ROLLBACK_ENSURE_SOURCE_STOPPED", "INDETERMINATE");
                throw new BusinessException("旧版本角色退出状态读回结果不确定：" + role.getName() + " @ " + role.getHostname());
            }
        }
    }

    private void markRoleInstancesStopped(ServiceUpgradeAttemptEntity attempt, List<ServiceRoleInfo> roles) {
        for (ServiceRoleInfo role : roles) {
            if (role.getRoleType() != ServiceRoleType.CLIENT) {
                ServiceCommandUtils.updateServiceRoleState(CommandType.STOP_SERVICE, role.getName(),
                        role.getHostname(), attempt.getClusterId(), ServiceRoleState.STOP);
            }
        }
    }

    private static List<ServiceRoleInfo> mergeUniqueRoles(List<ServiceRoleInfo> primary, List<ServiceRoleInfo> secondary) {
        if (primary.isEmpty()) {
            return secondary;
        }
        if (secondary.isEmpty()) {
            return primary;
        }
        List<ServiceRoleInfo> merged = new ArrayList<>(primary);
        Set<String> seen = new HashSet<>();
        for (ServiceRoleInfo role : primary) {
            seen.add(role.getName() + "@" + role.getHostname());
        }
        for (ServiceRoleInfo role : secondary) {
            if (seen.add(role.getName() + "@" + role.getHostname())) {
                merged.add(role);
            }
        }
        return merged;
    }

    private RollbackTargetPlan resolveRollbackTargetPlan(ServiceUpgradeAttemptEntity attempt, String operation) {
        String upgradeId = attempt.getUpgradeId();
        Map<String, NodePlanEntry> plan = UpgradeJson.nodePlan(attempt.getNodePlanJson());
        UpgradeNodeState nodeStates = UpgradeNodeState.read(attempt);
        List<ServiceRoleInfo> targetRoles = admission.targetRoles(attempt);
        List<ServiceRoleInfo> sourceRoles = admission.sourceRoles(attempt);
        for (ServiceRoleInfo target : targetRoles) {
            if (!plan.containsKey(target.getHostname())) {
                attempts.stopWithFailure(upgradeId, true, operation, "INDETERMINATE");
                throw new BusinessException("目标角色主机不在固定节点计划中：" + target.getHostname());
            }
        }
        List<StoredEvent> history = StoredEvent.readLenient(attempt);
        Set<String> preparedHosts = new HashSet<>();
        Set<String> reservedHosts = new HashSet<>();
        Set<String> restoredHosts = new HashSet<>();
        for (String hostname : plan.keySet().stream().sorted().toList()) {
            var state = nodeStates.service(hostname);
            boolean prepared = state.hasPrepareEvidence();
            boolean noTargetDispatch = targetRoles.stream().anyMatch(role -> hostname.equals(role.getHostname()))
                    && noTargetRoleDispatch(attempt, history, hostname);
            if (prepared && !noTargetDispatch && !state.restoreTouched()) {
                preparedHosts.add(hostname);
                continue;
            }
            ServiceRoleInfo anchorRole = targetRoles.stream()
                    .filter(r -> hostname.equals(r.getHostname())).findFirst()
                    .orElseGet(() -> sourceRoles.stream()
                            .filter(r -> hostname.equals(r.getHostname())).findFirst()
                            .orElseGet(() -> {
                                ServiceRoleInfo placeholder = new ServiceRoleInfo();
                                placeholder.setHostname(hostname);
                                return placeholder;
                            }));
            ServiceUpgradeRequest request = recoveryNodeRequest(attempt, ServiceUpgradeOperation.INSPECT_NODE, anchorRole);
            ServiceUpgradeReply reply;
            try {
                attempts.assertExecutionLockHeld(attempt.getServiceInstanceId());
                reply = workerCalls.executeServiceUpgrade(hostname, request, 30);
                attempts.assertExecutionLockHeld(attempt.getServiceInstanceId());
            } catch (ServiceUpgradeAttemptStore.ExecutionLockException e) {
                throw e;
            } catch (RuntimeException e) {
                attempts.recordOperation(upgradeId, "ROLLBACK_INSPECT_NODE", hostname, null, "INDETERMINATE", null);
                attempts.stopWithFailure(upgradeId, true, operation, "INDETERMINATE");
                throw new BusinessException("未获得新版节点未变更的明确回执：" + hostname);
            }
            boolean identityMatches = reply != null
                    && upgradeId.equals(reply.getUpgradeId())
                    && (StringUtils.isBlank(attempt.getCommandId())
                            || Objects.equals(attempt.getRecoveryCommandId(), reply.getCommandId()))
                    && StringUtils.equalsIgnoreCase(attempt.getTargetPackageSha256(), reply.getTargetPackageSha256());
            if (identityMatches && reply.getResult() == ServiceUpgradeResult.NODE_RESTORED
                    && attempts.nodeReceiptMatches(upgradeId, hostname, ServiceUpgradeOperation.RESTORE_NODE, reply)) {
                attempts.recordOperation(upgradeId, ServiceUpgradeOperation.RESTORE_NODE.name(), hostname, null, "NODE_RESTORED", reply);
                restoredHosts.add(hostname);
                preparedHosts.add(hostname);
                continue;
            }
            if (identityMatches && !prepared && reply.getResult() == ServiceUpgradeResult.NODE_UNTOUCHED) {
                attempts.recordOperation(upgradeId, "ROLLBACK_INSPECT_NODE", hostname, null, "NODE_UNTOUCHED", reply);
                continue;
            }
            if (identityMatches && reply.getResult() == ServiceUpgradeResult.NODE_PREPARED
                    && attempts.nodeReceiptMatches(upgradeId, hostname, ServiceUpgradeOperation.PREPARE_NODE, reply)) {
                if (noTargetDispatch && reply.getTargetInstallReserved()) {
                    attempts.recordOperation(upgradeId, "ROLLBACK_INSPECT_NODE", hostname, null, "TARGET_INSTALL_RESERVED", reply);
                    reservedHosts.add(hostname);
                } else {
                    attempts.recordOperation(upgradeId, ServiceUpgradeOperation.PREPARE_NODE.name(), hostname, null,
                            "NODE_PREPARED", reply);
                }
                preparedHosts.add(hostname);
                continue;
            }
            attempts.recordOperation(upgradeId, "ROLLBACK_INSPECT_NODE", hostname, null, "INDETERMINATE", reply);
            attempts.stopWithFailure(upgradeId, true, operation, "INDETERMINATE");
            throw new BusinessException("未获得新版节点未变更的明确回执：" + hostname);
        }
        List<ServiceRoleInfo> targetsToStop = targetRoles.stream()
                .filter(role -> preparedHosts.contains(role.getHostname()) && !reservedHosts.contains(role.getHostname())
                        && !restoredHosts.contains(role.getHostname()))
                .toList();
        return new RollbackTargetPlan(targetsToStop, Set.copyOf(preparedHosts));
    }

    private static boolean noTargetRoleDispatch(ServiceUpgradeAttemptEntity attempt, List<StoredEvent> history,
                                                String hostname) {
        String commandId = attempt.getCommandId();
        if (StringUtils.isBlank(commandId) || attempt.getUpgradeId() == null || attempt.getClusterId() == null
                || attempt.getServiceInstanceId() == null || history.stream().anyMatch(event -> event == null || event.operation() == null)) {
            return false;
        }
        // The execution lock prevents new dispatch; the persisted IN_PROGRESS record precedes each target role RPC.
        long fences = history.stream().filter(event -> event.matchesFence(attempt, commandId, "COMMAND_FENCE_V1_READY")
                && event.hosts() != null && event.hosts().contains(hostname)).count();
        return fences == 1 && history.stream().noneMatch(event -> event.targetDispatch(hostname));
    }

    private record RollbackTargetPlan(List<ServiceRoleInfo> targetsToStop, Set<String> preparedHosts) {
    }

    /** Block rollback if PREPARED or nodePlanJson is missing/empty before any side-effect RPC. */
    private void assertRollbackScopeInitialized(ServiceUpgradeAttemptEntity attempt) {
        ServiceUpgradePhase phase = ServiceUpgradePhase.valueOf(attempt.getPhase());
        if (phase == ServiceUpgradePhase.PREPARED || phase.isTerminal()) {
            throw new BusinessException("未进入执行阶段或已收口的升级尝试禁止发起回滚（可执行取消）");
        }
        if (UpgradeJson.planHosts(attempt.getNodePlanJson()).isEmpty()) {
            throw new BusinessException("升级节点计划缺失或为空，拒绝发起回滚");
        }
    }

    private ServiceUpgradeAttemptEntity requireUpgradeAttempt(Integer clusterId, String upgradeId) {
        ServiceUpgradeAttemptEntity attempt = admission.requireAttempt(upgradeId);
        if (!Objects.equals(clusterId, attempt.getClusterId()) || !"UPGRADE".equals(attempt.getOperationKind())) {
            throw new BusinessException("回滚尝试不属于指定集群或不是升级操作");
        }
        return attempt;
    }

    private ServiceUpgradeAttemptEntity requireRecoveryAttempt(Integer clusterId, String upgradeId,
                                                               String operationKind, String username) {
        ServiceUpgradeAttemptEntity attempt = admission.requireAttempt(upgradeId);
        if (!Objects.equals(attempt.getClusterId(), clusterId)
                || !operationKind.equals(attempt.getOperationKind())
                || StringUtils.isBlank(username)) {
            throw new BusinessException("尝试不属于指定集群、操作类型或缺少操作人");
        }
        return attempt;
    }

    private ServiceUpgradeReconcileResponse reconcileResponse(String upgradeId, String commandId,
                                                              boolean reconciled, List<Check> checks) {
        return new ServiceUpgradeReconcileResponse(
                reconciled,
                commandId,
                ServiceUpgradeStatusResponse.from(admission.requireAttempt(upgradeId)),
                checks);
    }
}
