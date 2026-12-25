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

import static com.datasophon.common.enums.CommandType.START_SERVICE;

import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.master.handler.service.ServiceConfigureHandler;
import com.datasophon.api.master.handler.service.ServiceStartHandler;
import com.datasophon.api.master.handler.service.ServiceStatusHandler;
import com.datasophon.api.master.handler.service.ServiceUpgradeHandler;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.ClusterServiceRoleGroupConfigService;
import com.datasophon.api.service.upgrade.ServiceRoleStopHelper;
import com.datasophon.api.service.upgrade.ServiceUpgradeAdmissionService;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore.ExecutionLockLostException;
import com.datasophon.api.service.upgrade.ServiceUpgradePhase;
import com.datasophon.api.service.upgrade.ServiceUpgradeService;
import com.datasophon.api.service.upgrade.UpgradeJson;
import com.datasophon.api.utils.ServiceCommandUtils;
import com.datasophon.common.cache.CacheUtils;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.enums.ServiceRoleType;
import com.datasophon.common.model.ServiceNode;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.model.upgrade.RoleSnapshotPayload;
import com.datasophon.common.model.upgrade.RoleSnapshotPayload.RoleSnapshotItem;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.dao.entity.ClusterServiceRoleGroupConfig;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.dao.enums.ServiceRoleState;
import com.datasophon.grpc.api.ServiceUpgradeOperation;
import com.datasophon.grpc.api.ServiceUpgradeReply;
import com.datasophon.grpc.api.ServiceUpgradeRequest;
import com.datasophon.grpc.api.ServiceUpgradeResult;

import org.apache.commons.lang3.exception.ExceptionUtils;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;

import io.grpc.Status;

/**
 * Shared role execution, node preparation, stop verification, and metadata persistence helpers
 * for both {@link StatelessDirectUpgradeStrategy} and {@link StatefulFullStopUpgradeStrategy}.
 */
final class UpgradeStrategySupport {

    private UpgradeStrategySupport() {
    }

    static Integer resolveServiceInstanceId(ServiceNode node) {
        if (node == null) {
            return null;
        }
        List<Integer> instanceIds = orderedRoles(node, false).stream()
                .map(ServiceRoleInfo::getServiceInstanceId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (instanceIds.size() > 1) {
            throw new BusinessException("服务节点角色必须属于同一个服务实例");
        }
        return instanceIds.isEmpty() ? null : instanceIds.getFirst();
    }

    static List<ServiceRoleInfo> orderedRoles(ServiceNode node, boolean reverse) {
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

    static void stopOldRoles(ServiceUpgradeAdmissionService admission,
                             ServiceUpgradeAttemptStore attempts,
                             ServiceUpgradeAttemptEntity attempt) {
        List<ServiceRoleInfo> oldRoles = admission.sourceRoles(attempt);
        if (oldRoles.isEmpty()) {
            attempts.stopWithFailure(attempt.getUpgradeId(), false, "STOP_OLD_ROLES", "NO_ROLES");
            throw new BusinessException("升级尝试缺少旧角色快照");
        }
        ServiceRoleStopHelper.stopRolesReverseSorted(
                oldRoles,
                attempt.getServiceName(),
                null,
                null,
                "STOP_OLD_ROLE",
                (op, host, roleName, outcome) -> {
                    attempts.assertExecutionLockHeld(attempt.getServiceInstanceId());
                    attempts.recordOperation(attempt.getUpgradeId(), op, host, roleName, outcome, null);
                },
                (op, outcome) -> attempts.stopWithFailure(attempt.getUpgradeId(), true, op, outcome));
        for (ServiceRoleInfo role : oldRoles) {
            if (role.getRoleType() != ServiceRoleType.CLIENT) {
                ServiceCommandUtils.updateServiceRoleState(CommandType.STOP_SERVICE, role.getName(),
                        role.getHostname(), role.getClusterId(), ServiceRoleState.STOP);
            }
        }
    }

    static void prepareUpgradeNodes(ServiceUpgradeAdmissionService admission,
                                    ServiceUpgradeAttemptStore attempts,
                                    WorkerCallAdapter workerCalls,
                                    ServiceUpgradeAttemptEntity attempt,
                                    List<ServiceRoleInfo> roles) {
        List<String> hosts = roles.stream().map(ServiceRoleInfo::getHostname).distinct().sorted().toList();
        for (String hostname : hosts) {
            ServiceRoleInfo targetRole = roles.stream()
                    .filter(role -> hostname.equals(role.getHostname()))
                    .findFirst()
                    .orElseThrow();
            ServiceUpgradeRequest request = admission.nodeRequest(attempt, ServiceUpgradeOperation.PREPARE_NODE, targetRole);
            executeNodeOperation(attempts, workerCalls, attempt, hostname, request,
                    ServiceUpgradeOperation.PREPARE_NODE, ServiceUpgradeResult.NODE_PREPARED,
                    null, null, 60);
        }
    }

    static void installTargetRoles(ServiceUpgradeAdmissionService admission,
                                   ServiceUpgradeAttemptStore attempts,
                                   ServiceRoleExecutor serviceRoleExecutor,
                                   ClusterServiceRoleGroupConfigService roleGroupConfigService,
                                   ServiceUpgradeAttemptEntity attempt,
                                   ServiceNode node,
                                   List<ServiceRoleInfo> roles) {
        for (ServiceRoleInfo role : roles) {
            role.setCommandType(node.getCommandType());
            prepareTargetRoleInfoGuarded(admission, attempts, serviceRoleExecutor, roleGroupConfigService, attempt, role,
                    "INSTALL_TARGET_ROLE", true);
            executeRoleAction(attempts, attempt, role, "INSTALL_TARGET_ROLE",
                    () -> new ServiceUpgradeHandler().handlerRequest(role));
        }
    }

    static void configureTargetRoles(ServiceUpgradeAdmissionService admission,
                                     ServiceUpgradeAttemptStore attempts,
                                     ServiceRoleExecutor serviceRoleExecutor,
                                     ClusterServiceRoleGroupConfigService roleGroupConfigService,
                                     ServiceUpgradeAttemptEntity attempt,
                                     ServiceNode node,
                                     List<ServiceRoleInfo> roles) {
        for (ServiceRoleInfo role : roles) {
            role.setCommandType(node.getCommandType());
            prepareTargetRoleInfoGuarded(admission, attempts, serviceRoleExecutor, roleGroupConfigService, attempt, role,
                    "CONFIGURE_TARGET_ROLE", true);
            executeRoleAction(attempts, attempt, role, "CONFIGURE_TARGET_ROLE",
                    () -> new ServiceConfigureHandler().handlerRequest(role));
        }
    }

    static void startTargetRoles(ServiceUpgradeAdmissionService admission,
                                 ServiceUpgradeAttemptStore attempts,
                                 ServiceRoleExecutor serviceRoleExecutor,
                                 ClusterServiceRoleGroupConfigService roleGroupConfigService,
                                 ServiceUpgradeAttemptEntity attempt,
                                 List<ServiceRoleInfo> roles) {
        for (ServiceRoleInfo role : roles) {
            role.setCommandType(START_SERVICE);
            role.setUpgradeId("UPGRADE".equals(attempt.getOperationKind()) ? attempt.getUpgradeId() : null);
            role.setExpectedPackageSha256(attempt.getTargetPackageSha256());
            prepareTargetRoleInfoGuarded(admission, attempts, serviceRoleExecutor, roleGroupConfigService, attempt, role,
                    "START_TARGET_ROLE", true);
            executeRoleAction(attempts, attempt, role, "START_TARGET_ROLE", () -> {
                ExecResult started = new ServiceStartHandler().handlerRequest(role);
                ServiceStatusHandler health = new ServiceStatusHandler();
                health.setVerifyStableHealth(true);
                return started == null || !started.isSuccess()
                        ? started
                        : health.handlerRequest(role);
            });
        }
    }

    static void persistTargetRoleMetadata(ServiceUpgradeService upgradeService,
                                          ServiceUpgradeAttemptStore attempts,
                                          ServiceUpgradeAttemptEntity attempt,
                                          ServiceNode serviceNode,
                                          List<ServiceRoleInfo> targetRoles) {
        String upgradeId = attempt.getUpgradeId();
        for (ServiceRoleInfo role : targetRoles) {
            role.setCommandType(serviceNode.getCommandType());
            attempts.assertExecutionLockHeld(attempt.getServiceInstanceId());
            boolean createsRoleRow;
            try {
                createsRoleRow = upgradeService.beginTargetRoleMetadataSave(attempt, role);
            } catch (ExecutionLockLostException e) {
                throw e;
            } catch (RuntimeException e) {
                attempts.stopWithFailure(upgradeId, true, "TARGET_ROLE_METADATA_CREATE", "INDETERMINATE");
                throw e;
            }
            attempts.assertExecutionLockHeld(attempt.getServiceInstanceId());
            try {
                ServiceCommandUtils.saveServiceInstallInfo(role);
            } catch (ExecutionLockLostException e) {
                throw e;
            } catch (RuntimeException e) {
                if (createsRoleRow) {
                    upgradeService.markTargetRoleMetadataSaveUnknown(attempt, role);
                } else {
                    attempts.stopWithFailure(upgradeId, true,
                            "TARGET_ROLE_METADATA_SAVE", "INDETERMINATE");
                }
                throw new BusinessException("目标角色元数据写入结果不确定，阻断后续阶段");
            }
            attempts.assertExecutionLockHeld(attempt.getServiceInstanceId());
            if (createsRoleRow) {
                upgradeService.recordTargetRoleMetadataCreated(attempt, role);
            }
            ServiceCommandUtils.updateServiceRoleState(role.getCommandType(), role.getName(), role.getHostname(),
                    role.getClusterId(), ServiceRoleState.RUNNING);
            attempts.assertExecutionLockHeld(attempt.getServiceInstanceId());
        }
    }

    static void completeTargetHostCommands(List<ServiceRoleInfo> targetRoles) {
        for (ServiceRoleInfo role : targetRoles) {
            ServiceCommandUtils.handleCommandResult(role.getHostCommandId(), true, "success");
        }
    }

    static void prepareTargetRoleInfo(ServiceUpgradeAdmissionService admission,
                                      ServiceRoleExecutor serviceRoleExecutor,
                                      ClusterServiceRoleGroupConfigService roleGroupConfigService,
                                      ServiceUpgradeAttemptEntity attempt,
                                      ServiceRoleInfo role) {
        serviceRoleExecutor.prepareRoleInfoWithoutConfig(role);
        RoleSnapshotPayload snapshot = UpgradeJson.fromJson(attempt.getRoleSnapshotJson(), RoleSnapshotPayload.class);
        Integer roleGroupId = null;
        if (snapshot != null) {
            List<RoleSnapshotItem> items = new ArrayList<>();
            if (snapshot.target() != null) {
                items.addAll(snapshot.target());
            }
            if (snapshot.source() != null) {
                items.addAll(snapshot.source());
            }
            roleGroupId = items.stream()
                    .filter(item -> Objects.equals(role.getName(), item.roleName())
                            && Objects.equals(role.getHostname(), item.hostname()))
                    .map(RoleSnapshotItem::roleGroupId)
                    .filter(Objects::nonNull).findFirst().orElse(null);
        }
        if (roleGroupId == null) {
            admission.restoreTargetRoleGroupCache(attempt);
            roleGroupId = (Integer) CacheUtils.get("UseRoleGroup_" + attempt.getServiceInstanceId());
        }
        ClusterServiceRoleGroupConfig savedConfig = roleGroupId == null
                ? null
                : roleGroupConfigService.getConfigByRoleGroupId(roleGroupId);
        role.setConfigFileMap(admission.targetConfigFileMap(attempt, savedConfig));
    }

    /**
     * 初装预检失败释放占位，升级预检失败由策略统一保留待执行状态。
     */
    static void preflightTargetRoles(ServiceUpgradeAdmissionService admission,
                                     ServiceUpgradeAttemptStore attempts,
                                     ServiceRoleExecutor serviceRoleExecutor,
                                     ClusterServiceRoleGroupConfigService roleGroupConfigService,
                                     ServiceUpgradeAttemptEntity attempt,
                                     ServiceNode node,
                                     List<ServiceRoleInfo> roles) {
        for (ServiceRoleInfo role : roles) {
            role.setCommandType(node.getCommandType());
            try {
                prepareTargetRoleInfo(admission, serviceRoleExecutor, roleGroupConfigService, attempt, role);
            } catch (ServiceUpgradeAttemptStore.ExecutionLockException e) {
                throw e;
            } catch (RuntimeException e) {
                String detail = "目标角色配置预检失败：" + role.getName() + " @ " + role.getHostname()
                        + "，" + e.getMessage();
                if ("INSTALL".equals(attempt.getOperationKind())) {
                    attempts.closeRejectedPreflight(attempt.getClusterId(), attempt.getUpgradeId(), node.getCommandId(), detail);
                }
                throw new BusinessException(detail, e);
            }
        }
    }

    /** 准备失败时把尝试落到 FAILED，而不是让异常绕过状态机、停在 IN_PROGRESS。 */
    private static void prepareTargetRoleInfoGuarded(ServiceUpgradeAdmissionService admission,
                                                     ServiceUpgradeAttemptStore attempts,
                                                     ServiceRoleExecutor serviceRoleExecutor,
                                                     ClusterServiceRoleGroupConfigService roleGroupConfigService,
                                                     ServiceUpgradeAttemptEntity attempt,
                                                     ServiceRoleInfo role,
                                                     String operation, boolean indeterminateOnFail) {
        try {
            prepareTargetRoleInfo(admission, serviceRoleExecutor, roleGroupConfigService, attempt, role);
        } catch (ServiceUpgradeAttemptStore.ExecutionLockException e) {
            throw e;
        } catch (RuntimeException e) {
            attempts.recordOperation(attempt.getUpgradeId(), operation, role.getHostname(), role.getName(),
                    "FAILED", null);
            attempts.stopWithFailure(attempt.getUpgradeId(), indeterminateOnFail, operation, e.getMessage());
            throw new BusinessException("目标角色配置准备失败，阻断后续阶段：" + role.getName() + "，" + e.getMessage());
        }
    }

    static ServiceUpgradeReply executeNodeOperation(ServiceUpgradeAttemptStore attempts,
                                                    WorkerCallAdapter workerCalls,
                                                    ServiceUpgradeAttemptEntity attempt,
                                                    String hostname,
                                                    ServiceUpgradeRequest request,
                                                    ServiceUpgradeOperation operation,
                                                    ServiceUpgradeResult expectedResult,
                                                    String expectedVersion,
                                                    String expectedFingerprint,
                                                    long deadlineSeconds) {
        String op = operation.name();
        attempts.recordOperation(attempt.getUpgradeId(), op, hostname, null, "IN_PROGRESS", null);
        attempts.assertExecutionLockHeld(attempt.getServiceInstanceId());
        ServiceUpgradeReply reply;
        try {
            reply = workerCalls.executeServiceUpgrade(hostname, request, deadlineSeconds);
        } catch (ExecutionLockLostException e) {
            throw e;
        } catch (RuntimeException e) {
            if (Status.fromThrowable(e).getCode() == Status.Code.UNIMPLEMENTED) {
                attempts.recordOperation(attempt.getUpgradeId(), op, hostname, null, "REJECTED_UNTOUCHED", null);
                attempts.stopWithFailure(attempt.getUpgradeId(), false, op, "UNIMPLEMENTED");
                throw new BusinessException(op + " 被明确拒绝：Worker 不支持升级协议，请先升级 Worker");
            }
            attempts.recordOperation(attempt.getUpgradeId(), op, hostname, null, "INDETERMINATE", null);
            attempts.stopWithFailure(attempt.getUpgradeId(), true, op, "INDETERMINATE");
            throw new BusinessException(op + " RPC 结果不确定，阻断后续阶段");
        }
        attempts.assertExecutionLockHeld(attempt.getServiceInstanceId());

        if (reply != null && reply.getResult() == ServiceUpgradeResult.REJECTED) {
            attempts.recordOperation(attempt.getUpgradeId(), op, hostname, null, "REJECTED", reply);
            if (!attempt.getUpgradeId().equals(reply.getUpgradeId())) {
                attempts.stopWithFailure(attempt.getUpgradeId(), true, op, "INDETERMINATE");
                throw new BusinessException(op + " 被其他尝试拒绝，结果未知，阻断后续阶段");
            }
            if (operation == ServiceUpgradeOperation.PREPARE_NODE || operation == ServiceUpgradeOperation.MIGRATE_SCHEMA) {
                attempts.recordOperation(attempt.getUpgradeId(), op, hostname,
                        null, "REJECTED_UNTOUCHED", reply);
            }
            attempts.stopWithFailure(attempt.getUpgradeId(), false, op, "REJECTED");
            throw new BusinessException(op + " 被 Worker 明确拒绝，阻断后续阶段");
        }

        boolean matched = reply != null && attempt.getUpgradeId().equals(reply.getUpgradeId())
                && reply.getResult() == expectedResult
                && (expectedVersion == null || expectedVersion.equals(reply.getSchemaVersion()))
                && (expectedFingerprint == null || expectedFingerprint.equals(reply.getSchemaFingerprint()))
                && attempt.getTargetPackageSha256().equalsIgnoreCase(reply.getTargetPackageSha256());
        boolean nodeOperation = operation == ServiceUpgradeOperation.PREPARE_NODE
                || operation == ServiceUpgradeOperation.RESTORE_NODE;
        if (matched && nodeOperation) {
            matched = attempts.nodeReceiptMatches(attempt.getUpgradeId(), hostname, operation, reply);
        }
        String observedResult = reply == null ? "INDETERMINATE" : reply.getResult().name();
        attempts.recordOperation(attempt.getUpgradeId(), op, hostname, null,
                matched ? observedResult : (nodeOperation ? "INDETERMINATE" : observedResult), reply);
        if (!matched) {
            boolean unknown = reply == null || reply.getResult() == ServiceUpgradeResult.INDETERMINATE
                    || operation == ServiceUpgradeOperation.MIGRATE_SCHEMA
                    || operation == ServiceUpgradeOperation.INITIALIZE_SCHEMA
                    || operation == ServiceUpgradeOperation.PREPARE_NODE
                    || operation == ServiceUpgradeOperation.RESTORE_NODE;
            attempts.stopWithFailure(attempt.getUpgradeId(), unknown, op,
                    unknown ? "INDETERMINATE" : "REJECTED");
            throw new BusinessException(op + " 回执与固定尝试不匹配，阻断后续阶段");
        }
        return reply;
    }

    private static void executeRoleAction(ServiceUpgradeAttemptStore attempts,
                                          ServiceUpgradeAttemptEntity attempt,
                                          ServiceRoleInfo role,
                                          String operation,
                                          Callable<ExecResult> action) {
        attempts.recordOperation(attempt.getUpgradeId(), operation,
                role.getHostname(), role.getName(), "IN_PROGRESS", null);
        attempts.assertExecutionLockHeld(attempt.getServiceInstanceId());
        try {
            ExecResult result = action.call();
            attempts.assertExecutionLockHeld(attempt.getServiceInstanceId());
            boolean success = result != null && result.isSuccess();
            attempts.recordOperation(attempt.getUpgradeId(), operation, role.getHostname(), role.getName(),
                    success ? "SUCCEEDED" : "INDETERMINATE", null);
            if (!success) {
                attempts.stopWithFailure(attempt.getUpgradeId(), true, operation, "INDETERMINATE");
                throw new BusinessException("目标角色操作结果不确定，阻断后续阶段：" + role.getName());
            }
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            attempts.recordOperation(attempt.getUpgradeId(), operation, role.getHostname(), role.getName(),
                    "INDETERMINATE", null);
            attempts.stopWithFailure(attempt.getUpgradeId(), true, operation, "INDETERMINATE");
            throw new BusinessException("目标角色操作 RPC 结果不确定，阻断后续阶段：" + role.getName());
        }
    }

    static void stopUnfinishedAttempt(ServiceUpgradeAdmissionService admission,
                                      ServiceUpgradeAttemptStore attempts,
                                      ServiceUpgradeAttemptEntity attempt,
                                      boolean sideEffectStarted, RuntimeException failure) {
        if (ExceptionUtils.indexOfType(failure,
                ExecutionLockLostException.class) >= 0) {
            return;
        }
        try {
            if (!sideEffectStarted && ServiceUpgradePhase.STOPPING_OPERATOR.name().equals(attempt.getPhase())) {
                attempts.retainBeforeDispatchFailure(attempt.getUpgradeId(), attempt.getOperatorStopCommandId(), failure.getMessage());
                return;
            }
            ServiceUpgradeAttemptEntity current = admission.findByCommandId(attempt.getCommandId());
            if (current == null || current.getPhase() == null) {
                return;
            }
            ServiceUpgradePhase phase = ServiceUpgradePhase.valueOf(current.getPhase());
            if (!phase.isTerminal() && phase != ServiceUpgradePhase.FAILED && phase != ServiceUpgradePhase.INDETERMINATE) {
                if (!sideEffectStarted && phase == ServiceUpgradePhase.PREPARED) {
                    attempts.retainBeforeDispatchFailure(attempt.getUpgradeId(), attempt.getCommandId(), failure.getMessage());
                } else {
                    attempts.stopWithFailure(attempt.getUpgradeId(), sideEffectStarted, "DEPLOYMENT",
                            failure.getMessage());
                }
            }
        } catch (ExecutionLockLostException lost) {
            lost.addSuppressed(failure);
            throw lost;
        } catch (RuntimeException cleanup) {
            failure.addSuppressed(cleanup);
        }
    }
}
