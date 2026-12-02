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

package com.datasophon.api.master.strategy;

import static com.datasophon.common.enums.CommandType.INSTALL_SERVICE;
import static com.datasophon.common.enums.CommandType.RESTART_SERVICE;
import static com.datasophon.common.enums.CommandType.RESTART_WITH_CONFIG;
import static com.datasophon.common.enums.CommandType.START_SERVICE;
import static com.datasophon.common.enums.CommandType.START_WITH_CONFIG;
import static com.datasophon.common.enums.CommandType.STOP_SERVICE;
import static com.datasophon.common.enums.CommandType.UPGRADE_SERVICE;

import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.master.handler.service.ServiceConfigureHandler;
import com.datasophon.api.master.handler.service.ServiceStartHandler;
import com.datasophon.api.master.handler.service.ServiceStatusHandler;
import com.datasophon.api.master.handler.service.ServiceUpgradeHandler;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.ClusterServiceRoleGroupConfigService;
import com.datasophon.api.service.dsupgrade.DsUpgradePhase;
import com.datasophon.api.service.dsupgrade.DsUpgradeService;
import com.datasophon.api.utils.ServiceCommandUtils;
import com.datasophon.api.utils.ServiceLifecycleUtils;
import com.datasophon.common.cache.CacheUtils;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.enums.ServiceRoleType;
import com.datasophon.common.model.ServiceNode;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.dao.entity.ClusterServiceRoleGroupConfig;
import com.datasophon.dao.entity.DsUpgradeAttemptEntity;
import com.datasophon.grpc.api.DsUpgradeOperation;
import com.datasophon.grpc.api.DsUpgradeReply;
import com.datasophon.grpc.api.DsUpgradeRequest;
import com.datasophon.grpc.api.DsUpgradeResult;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

@Component
@RequiredArgsConstructor
public class DsServiceLifecycleStrategy implements ServiceLifecycleStrategy {

    private final DsUpgradeService dsUpgradeService;
    private final WorkerCallAdapter workerCallAdapter;
    private final ServiceRoleExecutor serviceRoleExecutor;
    private final ClusterServiceRoleGroupConfigService roleGroupConfigService;

    @Override
    public boolean supports(ServiceNode serviceNode) {
        if (serviceNode == null || !"DS".equalsIgnoreCase(serviceNode.getServiceName())) {
            return false;
        }
        CommandType commandType = serviceNode.getCommandType();
        return INSTALL_SERVICE.equals(commandType) || UPGRADE_SERVICE.equals(commandType)
                || START_SERVICE.equals(commandType) || STOP_SERVICE.equals(commandType)
                || RESTART_SERVICE.equals(commandType) || START_WITH_CONFIG.equals(commandType)
                || RESTART_WITH_CONFIG.equals(commandType);
    }

    @Override
    public void execute(ServiceNode serviceNode) {
        if (!supports(serviceNode)) {
            throw new BusinessException("DS 服务生命周期策略不支持该服务节点");
        }
        List<ServiceRoleInfo> roles = orderedRoles(serviceNode, false);
        Integer serviceInstanceId = roles.isEmpty() ? null : roles.getFirst().getServiceInstanceId();
        if (serviceInstanceId == null || roles.stream().anyMatch(role -> !Objects.equals(serviceInstanceId, role.getServiceInstanceId()))) {
            throw new BusinessException("DS 服务节点的角色必须属于同一个服务实例");
        }
        dsUpgradeService.executeWithInstanceLock(serviceInstanceId, serviceNode.getCommandId(), serviceNode.getCommandType(),
                () -> executeLocked(serviceNode, serviceInstanceId, roles));
    }

    private void executeLocked(ServiceNode serviceNode, Integer serviceInstanceId, List<ServiceRoleInfo> roles) {
        if (INSTALL_SERVICE.equals(serviceNode.getCommandType()) || UPGRADE_SERVICE.equals(serviceNode.getCommandType())) {
            executeDeployment(serviceNode);
            return;
        }

        DsUpgradeAttemptEntity operatorStop = STOP_SERVICE.equals(serviceNode.getCommandType())
                ? dsUpgradeService.operatorStopAttempt(serviceInstanceId, serviceNode.getCommandId())
                : null;
        boolean reservedOperatorStop = operatorStop != null;
        if (reservedOperatorStop) {
            dsUpgradeService.openCommandFence(operatorStop, serviceNode.getCommandId());
        }
        for (ServiceRoleInfo role : roles) {
            if (!reservedOperatorStop) {
                role.setUpgradeId(null);
                role.setExpectedPackageSha256(null);
            }
        }
        serviceRoleExecutor.execute(serviceNode, () -> dsUpgradeService.assertExecutionLockHeld(serviceInstanceId));
        if (reservedOperatorStop) {
            dsUpgradeService.finishOperatorStop(serviceInstanceId, serviceNode.getCommandId());
        }
    }

    private void executeDeployment(ServiceNode serviceNode) {
        DsUpgradeAttemptEntity attempt = dsUpgradeService.beginDeployment(serviceNode.getCommandId());
        assertExecutionLockHeld(attempt);
        boolean upgrade = "UPGRADE".equals(attempt.getOperationKind());
        if (upgrade != UPGRADE_SERVICE.equals(serviceNode.getCommandType())) {
            throw new BusinessException("DS 服务节点命令与持久化尝试类型不一致");
        }
        if (upgrade) {
            dsUpgradeService.assertBackupConfirmation(attempt);
        }

        List<ServiceRoleInfo> targetRoles = orderedRoles(serviceNode, false);
        if (targetRoles.isEmpty()) {
            throw new BusinessException("DS 部署节点没有目标角色");
        }
        ServiceRoleInfo targetMaster = requireMaster(targetRoles);
        dsUpgradeService.assertTargetRolesMatch(attempt, targetRoles);
        dsUpgradeService.pinNodePlan(attempt);
        dsUpgradeService.openCommandFence(attempt, serviceNode.getCommandId());
        if (!upgrade) {
            String fingerprint = null;
            java.util.Set<String> inspected = new java.util.HashSet<>();
            for (ServiceRoleInfo role : targetRoles) {
                if (!inspected.add(role.getHostname())) {
                    continue;
                }
                role.setCommandType(serviceNode.getCommandType());
                prepareTargetRoleInfo(attempt, role);
                String actual = dsUpgradeService.inspectInstallDatabase(attempt, role, serviceNode.getCommandId());
                if (fingerprint != null && !fingerprint.equalsIgnoreCase(actual)) {
                    throw new BusinessException("DS 各节点空库身份不一致，未派发安装");
                }
                fingerprint = actual;
            }
            attempt.setSchemaFingerprint(fingerprint);
        }

        String upgradeId = attempt.getUpgradeId();
        String digest = attempt.getTargetPackageSha256();
        for (ServiceRoleInfo role : targetRoles) {
            role.setExpectedPackageSha256(digest);
            role.setUpgradeId(upgrade ? upgradeId : null);
        }

        if (upgrade) {
            ServiceRoleInfo sourceMaster = dsUpgradeService.sourceMaster(attempt);
            dsUpgradeService.verifySourceBeforeMutation(attempt);
            dsUpgradeService.advance(upgradeId, DsUpgradePhase.PREPARED,
                    DsUpgradePhase.STOPPING_OLD_ROLES, "STOP_OLD_ROLES");
            stopOldRoles(attempt);
            dsUpgradeService.advance(upgradeId, DsUpgradePhase.STOPPING_OLD_ROLES,
                    DsUpgradePhase.MIGRATING_SCHEMA, "MIGRATE_SCHEMA");
            DsUpgradeReply migrated = executeDsOperation(attempt, sourceMaster,
                    DsUpgradeOperation.MIGRATE_SCHEMA, DsUpgradeResult.SCHEMA_MIGRATED,
                    attempt.getTargetProgramVersion(), attempt.getSchemaFingerprint(), 900);
            dsUpgradeService.updateObservedSchema(upgradeId, migrated.getSchemaVersion(),
                    migrated.getSchemaFingerprint());
            dsUpgradeService.finish(upgradeId, DsUpgradePhase.MIGRATING_SCHEMA,
                    DsUpgradePhase.SCHEMA_MIGRATED, "MIGRATE_SCHEMA", "SCHEMA_MIGRATED");

            dsUpgradeService.advance(upgradeId, DsUpgradePhase.SCHEMA_MIGRATED,
                    DsUpgradePhase.PREPARING_NODES, "PREPARE_NODES");
            prepareUpgradeNodes(attempt, targetRoles);
            dsUpgradeService.finish(upgradeId, DsUpgradePhase.PREPARING_NODES,
                    DsUpgradePhase.INSTALLING_TARGET, "PREPARE_NODES", "NODE_PREPARED");
        } else {
            dsUpgradeService.advance(upgradeId, DsUpgradePhase.PREPARED,
                    DsUpgradePhase.INSTALLING_TARGET, "INSTALL_TARGET");
        }

        installTargetRoles(attempt, serviceNode, targetRoles);
        dsUpgradeService.finish(upgradeId, DsUpgradePhase.INSTALLING_TARGET,
                DsUpgradePhase.CONFIGURING_TARGET, "INSTALL_TARGET", "SUCCEEDED");

        configureTargetRoles(attempt, serviceNode, targetRoles);
        DsUpgradePhase verifying = upgrade ? DsUpgradePhase.VERIFYING_SCHEMA : DsUpgradePhase.INITIALIZING_SCHEMA;
        dsUpgradeService.finish(upgradeId, DsUpgradePhase.CONFIGURING_TARGET, verifying,
                "CONFIGURE_TARGET", "SUCCEEDED");

        if (!upgrade) {
            DsUpgradeReply initialized = executeDsOperation(attempt, targetMaster,
                    DsUpgradeOperation.INITIALIZE_SCHEMA, DsUpgradeResult.SCHEMA_INITIALIZED,
                    attempt.getTargetProgramVersion(), null, 900);
            dsUpgradeService.updateObservedSchema(upgradeId, initialized.getSchemaVersion(),
                    initialized.getSchemaFingerprint());
            attempt.setObservedSchemaVersion(initialized.getSchemaVersion());
            attempt.setSchemaFingerprint(initialized.getSchemaFingerprint());
            dsUpgradeService.finish(upgradeId, DsUpgradePhase.INITIALIZING_SCHEMA,
                    DsUpgradePhase.VERIFYING_SCHEMA, "INITIALIZE_SCHEMA", "SCHEMA_INITIALIZED");
        }

        verifyTargetNodes(attempt, targetRoles);
        dsUpgradeService.finish(upgradeId, DsUpgradePhase.VERIFYING_SCHEMA,
                DsUpgradePhase.STARTING_TARGET, "VERIFY_SCHEMA", "SCHEMA_VERIFIED");
        startTargetRoles(attempt, targetRoles);

        for (ServiceRoleInfo role : targetRoles) {
            role.setCommandType(serviceNode.getCommandType());
            assertExecutionLockHeld(attempt);
            boolean createsRoleRow;
            try {
                createsRoleRow = dsUpgradeService.beginTargetRoleMetadataSave(attempt, role);
            } catch (RuntimeException e) {
                dsUpgradeService.stopWithFailure(upgradeId, true, "TARGET_ROLE_METADATA_CREATE", "INDETERMINATE");
                throw e;
            }
            assertExecutionLockHeld(attempt);
            try {
                ServiceCommandUtils.saveServiceInstallInfo(role);
            } catch (RuntimeException e) {
                if (createsRoleRow) {
                    dsUpgradeService.markTargetRoleMetadataSaveUnknown(attempt, role);
                } else {
                    dsUpgradeService.stopWithFailure(upgradeId, true,
                            "TARGET_ROLE_METADATA_SAVE", "INDETERMINATE");
                }
                throw new BusinessException("DS 目标角色元数据写入结果不确定，阻断后续阶段");
            }
            assertExecutionLockHeld(attempt);
            if (createsRoleRow) {
                dsUpgradeService.recordTargetRoleMetadataCreated(attempt, role);
            }
            ServiceCommandUtils.updateServiceRoleState(role.getCommandType(), role.getName(), role.getHostname(),
                    role.getClusterId(), com.datasophon.dao.enums.ServiceRoleState.RUNNING);
            assertExecutionLockHeld(attempt);
            ServiceCommandUtils.handleCommandResult(role.getHostCommandId(), true, "success");
        }
        dsUpgradeService.finish(upgradeId, DsUpgradePhase.STARTING_TARGET,
                upgrade ? DsUpgradePhase.AWAITING_ACCEPTANCE : DsUpgradePhase.SUCCEEDED,
                "START_TARGET", upgrade ? "AWAITING_ACCEPTANCE" : "SUCCEEDED");
    }

    private void stopOldRoles(DsUpgradeAttemptEntity attempt) {
        List<ServiceRoleInfo> oldRoles = dsUpgradeService.sourceRoles(attempt);
        if (oldRoles.isEmpty()) {
            dsUpgradeService.stopWithFailure(attempt.getUpgradeId(), false, "STOP_OLD_ROLES", "NO_ROLES");
            throw new BusinessException("DS 升级尝试缺少旧角色快照");
        }
        oldRoles.sort(Comparator.comparing(ServiceRoleInfo::getSortNum,
                Comparator.nullsLast(Comparator.reverseOrder())));
        for (ServiceRoleInfo role : oldRoles) {
            role.setCommandType(STOP_SERVICE);
            role.setUpgradeId(null);
            role.setExpectedPackageSha256(null);
            boolean client = role.getRoleType() == ServiceRoleType.CLIENT;
            dsUpgradeService.recordOperation(attempt.getUpgradeId(), "STOP_OLD_ROLE", role.getHostname(),
                    role.getName(), "IN_PROGRESS", null);
            assertExecutionLockHeld(attempt);
            try {
                ExecResult result = ServiceLifecycleUtils.stopService(role);
                assertExecutionLockHeld(attempt);
                boolean stopped = client || (result != null && result.isSuccess()
                        && "DS_STOP_VERIFIED".equals(result.getExecOut()));
                dsUpgradeService.recordOperation(attempt.getUpgradeId(), "STOP_OLD_ROLE", role.getHostname(),
                        role.getName(), stopped ? (client ? "CLIENT_NO_PROCESS" : "DS_STOP_VERIFIED")
                                : "INDETERMINATE",
                        null);
                if (!stopped) {
                    dsUpgradeService.stopWithFailure(attempt.getUpgradeId(), true,
                            "STOP_OLD_ROLE", "INDETERMINATE");
                    throw new BusinessException("旧版 DS 角色没有明确进程退出回执");
                }
                if (!client) {
                    ServiceCommandUtils.updateServiceRoleState(STOP_SERVICE, role.getName(), role.getHostname(),
                            role.getClusterId(), com.datasophon.dao.enums.ServiceRoleState.STOP);
                }
            } catch (BusinessException e) {
                throw e;
            } catch (Exception e) {
                dsUpgradeService.stopWithFailure(attempt.getUpgradeId(), true,
                        "STOP_OLD_ROLE", "INDETERMINATE");
                throw new BusinessException("旧版 DS 角色停止结果不确定，阻断 Schema 迁移");
            }
        }
    }

    private void prepareUpgradeNodes(DsUpgradeAttemptEntity attempt, List<ServiceRoleInfo> roles) {
        List<String> hosts = roles.stream().map(ServiceRoleInfo::getHostname).distinct().sorted().toList();
        for (String hostname : hosts) {
            ServiceRoleInfo targetRole = roles.stream().filter(role -> hostname.equals(role.getHostname()))
                    .findFirst().orElseThrow();
            DsUpgradeRequest request = dsUpgradeService.nodeRequest(attempt,
                    DsUpgradeOperation.PREPARE_NODE, targetRole);
            executeDsOperation(attempt, hostname, request, DsUpgradeOperation.PREPARE_NODE,
                    DsUpgradeResult.NODE_PREPARED, null, null, 60);
        }
    }

    private void installTargetRoles(DsUpgradeAttemptEntity attempt, ServiceNode node, List<ServiceRoleInfo> roles) {
        for (ServiceRoleInfo role : roles) {
            role.setCommandType(node.getCommandType());
            prepareTargetRoleInfo(attempt, role);
            executeRoleAction(attempt, role, "INSTALL_TARGET_ROLE",
                    () -> new ServiceUpgradeHandler().handlerRequest(role));
        }
    }

    private void configureTargetRoles(DsUpgradeAttemptEntity attempt, ServiceNode node, List<ServiceRoleInfo> roles) {
        for (ServiceRoleInfo role : roles) {
            role.setCommandType(node.getCommandType());
            prepareTargetRoleInfo(attempt, role);
            executeRoleAction(attempt, role, "CONFIGURE_TARGET_ROLE",
                    () -> new ServiceConfigureHandler().handlerRequest(role));
        }
    }

    private void verifyTargetNodes(DsUpgradeAttemptEntity attempt, List<ServiceRoleInfo> roles) {
        for (String hostname : roles.stream().map(ServiceRoleInfo::getHostname).distinct().sorted().toList()) {
            ServiceRoleInfo targetRole = roles.stream().filter(role -> hostname.equals(role.getHostname()))
                    .findFirst().orElseThrow();
            DsUpgradeRequest request = dsUpgradeService.nodeRequest(attempt,
                    DsUpgradeOperation.VERIFY_SCHEMA, targetRole);
            executeDsOperation(attempt, hostname, request, DsUpgradeOperation.VERIFY_SCHEMA,
                    DsUpgradeResult.SCHEMA_VERIFIED, attempt.getTargetProgramVersion(),
                    attempt.getSchemaFingerprint(), 60);
        }
    }

    private void startTargetRoles(DsUpgradeAttemptEntity attempt, List<ServiceRoleInfo> roles) {
        for (ServiceRoleInfo role : roles) {
            role.setCommandType(START_SERVICE);
            role.setUpgradeId("UPGRADE".equals(attempt.getOperationKind()) ? attempt.getUpgradeId() : null);
            role.setExpectedPackageSha256(attempt.getTargetPackageSha256());
            prepareTargetRoleInfo(attempt, role);
            executeRoleAction(attempt, role, "START_TARGET_ROLE", () -> {
                ExecResult started = new ServiceStartHandler().handlerRequest(role);
                return started == null || !started.isSuccess()
                        ? started
                        : new ServiceStatusHandler().handlerRequest(role);
            });
        }
    }

    private void prepareTargetRoleInfo(DsUpgradeAttemptEntity attempt, ServiceRoleInfo role) {
        serviceRoleExecutor.prepareRoleInfo(role);
        Integer roleGroupId = (Integer) CacheUtils.get("UseRoleGroup_" + attempt.getServiceInstanceId());
        ClusterServiceRoleGroupConfig savedConfig = roleGroupId == null
                ? null
                : roleGroupConfigService.getConfigByRoleGroupId(roleGroupId);
        role.setConfigFileMap(dsUpgradeService.targetConfigFileMap(attempt, savedConfig));
    }

    private void executeRoleAction(DsUpgradeAttemptEntity attempt, ServiceRoleInfo role,
                                   String operation, Callable<ExecResult> action) {
        dsUpgradeService.recordOperation(attempt.getUpgradeId(), operation,
                role.getHostname(), role.getName(), "IN_PROGRESS", null);
        assertExecutionLockHeld(attempt);
        try {
            ExecResult result = action.call();
            assertExecutionLockHeld(attempt);
            boolean success = result != null && result.isSuccess();
            dsUpgradeService.recordOperation(attempt.getUpgradeId(), operation, role.getHostname(), role.getName(),
                    success ? "SUCCEEDED" : "INDETERMINATE", null);
            if (!success) {
                dsUpgradeService.stopWithFailure(attempt.getUpgradeId(), true, operation, "INDETERMINATE");
                throw new BusinessException("DS 目标角色操作结果不确定，阻断后续阶段");
            }
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            dsUpgradeService.recordOperation(attempt.getUpgradeId(), operation, role.getHostname(), role.getName(),
                    "INDETERMINATE", null);
            dsUpgradeService.stopWithFailure(attempt.getUpgradeId(), true, operation, "INDETERMINATE");
            throw new BusinessException("DS 目标角色操作 RPC 结果不确定，阻断后续阶段");
        }
    }

    private DsUpgradeReply executeDsOperation(DsUpgradeAttemptEntity attempt, ServiceRoleInfo role,
                                              DsUpgradeOperation operation, DsUpgradeResult expectedResult,
                                              String expectedVersion, String expectedFingerprint,
                                              long deadlineSeconds) {
        return executeDsOperation(attempt, role.getHostname(),
                dsUpgradeService.nodeRequest(attempt, operation, role), operation,
                expectedResult, expectedVersion, expectedFingerprint, deadlineSeconds);
    }

    private DsUpgradeReply executeDsOperation(DsUpgradeAttemptEntity attempt, String hostname,
                                              DsUpgradeRequest request, DsUpgradeOperation operation,
                                              DsUpgradeResult expectedResult, String expectedVersion,
                                              String expectedFingerprint, long deadlineSeconds) {
        String op = operation.name();
        dsUpgradeService.recordOperation(attempt.getUpgradeId(), op, hostname, null, "IN_PROGRESS", null);
        assertExecutionLockHeld(attempt);
        DsUpgradeReply reply;
        try {
            reply = workerCallAdapter.executeDsUpgrade(hostname, request, deadlineSeconds);
        } catch (RuntimeException e) {
            dsUpgradeService.recordOperation(attempt.getUpgradeId(), op, hostname, null, "INDETERMINATE", null);
            dsUpgradeService.stopWithFailure(attempt.getUpgradeId(), true, op, "INDETERMINATE");
            throw new BusinessException("DS " + op + " RPC 结果不确定，阻断后续阶段");
        }
        assertExecutionLockHeld(attempt);

        if (reply != null && reply.getResult() == DsUpgradeResult.REJECTED) {
            dsUpgradeService.recordOperation(attempt.getUpgradeId(), op, hostname, null, "REJECTED", reply);
            if (!attempt.getUpgradeId().equals(reply.getUpgradeId())) {
                dsUpgradeService.stopWithFailure(attempt.getUpgradeId(), true, op, "INDETERMINATE");
                throw new BusinessException("DS " + op + " 被其他尝试拒绝，结果未知，阻断后续阶段");
            }
            if (operation == DsUpgradeOperation.PREPARE_NODE || operation == DsUpgradeOperation.MIGRATE_SCHEMA) {
                dsUpgradeService.recordOperation(attempt.getUpgradeId(), op, hostname,
                        null, "REJECTED_UNTOUCHED", reply);
            }
            dsUpgradeService.stopWithFailure(attempt.getUpgradeId(), false, op, "REJECTED");
            throw new BusinessException("DS " + op + " 被 Worker 明确拒绝，阻断后续阶段");
        }

        boolean matched = reply != null && attempt.getUpgradeId().equals(reply.getUpgradeId())
                && reply.getResult() == expectedResult
                && (expectedVersion == null || expectedVersion.equals(reply.getSchemaVersion()))
                && (expectedFingerprint == null || expectedFingerprint.equals(reply.getSchemaFingerprint()))
                && attempt.getTargetPackageSha256().equalsIgnoreCase(reply.getTargetPackageSha256());
        boolean nodeOperation = operation == DsUpgradeOperation.PREPARE_NODE
                || operation == DsUpgradeOperation.RESTORE_NODE;
        if (matched && nodeOperation) {
            matched = dsUpgradeService.nodeReceiptMatches(attempt, hostname, operation, reply);
        }
        String observedResult = reply == null ? "INDETERMINATE" : reply.getResult().name();
        dsUpgradeService.recordOperation(attempt.getUpgradeId(), op, hostname, null,
                matched ? observedResult : (nodeOperation ? "INDETERMINATE" : observedResult), reply);
        if (!matched) {
            boolean unknown = reply == null || reply.getResult() == DsUpgradeResult.INDETERMINATE
                    || operation == DsUpgradeOperation.MIGRATE_SCHEMA
                    || operation == DsUpgradeOperation.INITIALIZE_SCHEMA
                    || operation == DsUpgradeOperation.PREPARE_NODE
                    || operation == DsUpgradeOperation.RESTORE_NODE;
            dsUpgradeService.stopWithFailure(attempt.getUpgradeId(), unknown, op,
                    unknown ? "INDETERMINATE" : "REJECTED");
            throw new BusinessException("DS " + op + " 回执与固定尝试不匹配，阻断后续阶段");
        }
        return reply;
    }

    private List<ServiceRoleInfo> orderedRoles(ServiceNode node, boolean reverse) {
        List<ServiceRoleInfo> roles = new ArrayList<>();
        if (node.getMasterRoles() != null) {
            roles.addAll(node.getMasterRoles());
        }
        if (node.getClientRoles() != null) {
            roles.addAll(node.getClientRoles());
        }
        if (node.getWorkerRoles() != null) {
            roles.addAll(node.getWorkerRoles());
        }
        roles.sort(Comparator.comparing(ServiceRoleInfo::getSortNum,
                reverse ? Comparator.nullsLast(Comparator.reverseOrder())
                        : Comparator.nullsLast(Comparator.naturalOrder())));
        return roles;
    }

    private ServiceRoleInfo requireMaster(List<ServiceRoleInfo> roles) {
        return roles.stream().filter(role -> "MasterServer".equalsIgnoreCase(role.getName()))
                .findFirst().orElseThrow(() -> new BusinessException("DS 服务定义缺少 MasterServer 角色"));
    }

    private void assertExecutionLockHeld(DsUpgradeAttemptEntity attempt) {
        dsUpgradeService.assertExecutionLockHeld(attempt.getServiceInstanceId());
    }
}
