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
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.ClusterServiceRoleGroupConfigService;
import com.datasophon.api.service.upgrade.ServiceUpgradePhase;
import com.datasophon.api.service.upgrade.ServiceUpgradeService;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.enums.ServiceRoleType;
import com.datasophon.common.model.ServiceNode;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.model.ServiceUpgradePolicy.UpgradeMode;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.grpc.api.DsUpgradeOperation;
import com.datasophon.grpc.api.DsUpgradeReply;
import com.datasophon.grpc.api.DsUpgradeRequest;
import com.datasophon.grpc.api.DsUpgradeResult;

import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

/**
 * Stateful full-stop upgrade and managed initial installation lifecycle strategy
 * (replacing legacy {@code DsServiceLifecycleStrategy}).
 */
@Component
@RequiredArgsConstructor
public class StatefulFullStopUpgradeStrategy implements ServiceLifecycleStrategy {

    private static final EnumSet<CommandType> SUPPORTED_COMMANDS = EnumSet.of(
            INSTALL_SERVICE, UPGRADE_SERVICE,
            START_SERVICE, STOP_SERVICE, RESTART_SERVICE,
            START_WITH_CONFIG, RESTART_WITH_CONFIG);

    private final ServiceUpgradeService upgradeService;
    private final WorkerCallAdapter workerCalls;
    private final ServiceRoleExecutor serviceRoleExecutor;
    private final ClusterServiceRoleGroupConfigService roleGroupConfigService;

    @Override
    public boolean supports(ServiceNode serviceNode) {
        if (serviceNode == null || !SUPPORTED_COMMANDS.contains(serviceNode.getCommandType())) {
            return false;
        }
        if (serviceNode.getCommandType() == INSTALL_SERVICE || serviceNode.getCommandType() == UPGRADE_SERVICE) {
            ServiceUpgradeAttemptEntity attempt = upgradeService.findByCommandId(serviceNode.getCommandId());
            if (attempt != null) {
                return UpgradeMode.STATEFUL_FULL_STOP.name().equals(attempt.getUpgradeMode());
            }
            return "DS".equalsIgnoreCase(serviceNode.getServiceName());
        }
        if ("DS".equalsIgnoreCase(serviceNode.getServiceName())) {
            return true;
        }
        Integer serviceInstanceId = UpgradeStrategySupport.resolveServiceInstanceId(serviceNode);
        return serviceNode.getCommandType() == STOP_SERVICE
                && serviceInstanceId != null
                && upgradeService.operatorStopAttempt(serviceInstanceId, serviceNode.getCommandId()) != null;
    }

    @Override
    public void execute(ServiceNode serviceNode) {
        Integer serviceInstanceId = UpgradeStrategySupport.resolveServiceInstanceId(serviceNode);
        if (serviceInstanceId == null) {
            throw new BusinessException("有状态部署 DAG 节点缺少服务实例 ID");
        }
        upgradeService.executeWithInstanceLock(serviceInstanceId, serviceNode.getCommandId(),
                serviceNode.getCommandType(), () -> {
                    if (INSTALL_SERVICE.equals(serviceNode.getCommandType())
                            || UPGRADE_SERVICE.equals(serviceNode.getCommandType())) {
                        executeDeployment(serviceNode);
                    } else {
                        executeRoleLifecycle(serviceNode, serviceInstanceId);
                    }
                });
    }

    private void executeRoleLifecycle(ServiceNode serviceNode, Integer serviceInstanceId) {
        boolean reservedOperatorStop = STOP_SERVICE.equals(serviceNode.getCommandType())
                && upgradeService.operatorStopAttempt(serviceInstanceId, serviceNode.getCommandId()) != null;
        if (!reservedOperatorStop) {
            UpgradeStrategySupport.orderedRoles(serviceNode, false).forEach(role -> {
                role.setUpgradeId(null);
                role.setExpectedPackageSha256(null);
            });
        }
        upgradeService.assertExecutionLockHeld(serviceInstanceId);
        serviceRoleExecutor.execute(serviceNode, () -> upgradeService.assertExecutionLockHeld(serviceInstanceId));
        if (reservedOperatorStop) {
            upgradeService.finishOperatorStop(serviceInstanceId, serviceNode.getCommandId());
        }
    }

    private void executeDeployment(ServiceNode serviceNode) {
        ServiceUpgradeAttemptEntity attempt = upgradeService.beginDeployment(serviceNode.getCommandId());
        upgradeService.assertExecutionLockHeld(attempt.getServiceInstanceId());
        boolean upgrade = "UPGRADE".equals(attempt.getOperationKind());
        if (upgrade != UPGRADE_SERVICE.equals(serviceNode.getCommandType())) {
            throw new BusinessException("服务节点命令与持久化尝试类型不一致");
        }
        if (upgrade) {
            upgradeService.assertBackupConfirmation(attempt);
        }

        List<ServiceRoleInfo> targetRoles = UpgradeStrategySupport.orderedRoles(serviceNode, false);
        if (targetRoles.isEmpty()) {
            throw new BusinessException("部署节点没有目标角色");
        }
        ServiceRoleInfo targetMaster = requireMaster(attempt.getServiceName(), targetRoles);
        upgradeService.assertTargetRolesMatch(attempt, targetRoles);
        upgradeService.pinNodePlan(attempt);

        if (!upgrade) {
            upgradeService.openCommandFence(attempt, serviceNode.getCommandId());
            String fingerprint = null;
            Set<String> inspected = new HashSet<>();
            for (ServiceRoleInfo role : targetRoles) {
                if (!inspected.add(role.getHostname())) {
                    continue;
                }
                role.setCommandType(serviceNode.getCommandType());
                UpgradeStrategySupport.prepareTargetRoleInfo(
                        upgradeService, serviceRoleExecutor, roleGroupConfigService, attempt, role);
                String actual = upgradeService.inspectInstallDatabase(attempt, role, serviceNode.getCommandId());
                if (actual != null && fingerprint != null && !fingerprint.equalsIgnoreCase(actual)) {
                    throw new BusinessException("各节点空库身份不一致，未派发安装");
                }
                if (actual != null) {
                    fingerprint = actual;
                }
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
            UpgradeStrategySupport.preflightTargetRoles(
                    upgradeService, serviceRoleExecutor, roleGroupConfigService, attempt, serviceNode, targetRoles);
            upgradeService.openCommandFence(attempt, serviceNode.getCommandId());
            ServiceRoleInfo sourceMaster = upgradeService.sourceMaster(attempt);
            upgradeService.verifySourceBeforeMutation(attempt);
            upgradeService.advance(upgradeId, ServiceUpgradePhase.PREPARED,
                    ServiceUpgradePhase.STOPPING_OLD_ROLES, "STOP_OLD_ROLES");
            UpgradeStrategySupport.stopOldRoles(upgradeService, attempt);
            upgradeService.advance(upgradeId, ServiceUpgradePhase.STOPPING_OLD_ROLES,
                    ServiceUpgradePhase.MIGRATING_SCHEMA, "MIGRATE_SCHEMA");
            DsUpgradeReply migrated = executeNodeOp(attempt, sourceMaster,
                    DsUpgradeOperation.MIGRATE_SCHEMA, DsUpgradeResult.SCHEMA_MIGRATED,
                    attempt.getTargetProgramVersion(), attempt.getSchemaFingerprint(), 900);
            upgradeService.updateObservedSchema(upgradeId, migrated.getSchemaVersion(),
                    migrated.getSchemaFingerprint());
            upgradeService.finish(upgradeId, ServiceUpgradePhase.MIGRATING_SCHEMA,
                    ServiceUpgradePhase.SCHEMA_MIGRATED, "MIGRATE_SCHEMA", "SCHEMA_MIGRATED");

            upgradeService.advance(upgradeId, ServiceUpgradePhase.SCHEMA_MIGRATED,
                    ServiceUpgradePhase.PREPARING_NODES, "PREPARE_NODES");
            UpgradeStrategySupport.prepareUpgradeNodes(upgradeService, workerCalls, attempt, targetRoles);
            upgradeService.finish(upgradeId, ServiceUpgradePhase.PREPARING_NODES,
                    ServiceUpgradePhase.INSTALLING_TARGET, "PREPARE_NODES", "NODE_PREPARED");
        } else {
            upgradeService.advance(upgradeId, ServiceUpgradePhase.PREPARED,
                    ServiceUpgradePhase.INSTALLING_TARGET, "INSTALL_TARGET");
        }

        UpgradeStrategySupport.installTargetRoles(
                upgradeService, serviceRoleExecutor, roleGroupConfigService, attempt, serviceNode, targetRoles);
        upgradeService.finish(upgradeId, ServiceUpgradePhase.INSTALLING_TARGET,
                ServiceUpgradePhase.CONFIGURING_TARGET, "INSTALL_TARGET", "SUCCEEDED");

        UpgradeStrategySupport.configureTargetRoles(
                upgradeService, serviceRoleExecutor, roleGroupConfigService, attempt, serviceNode, targetRoles);
        ServiceUpgradePhase verifying = upgrade
                ? ServiceUpgradePhase.VERIFYING_SCHEMA
                : ServiceUpgradePhase.INITIALIZING_SCHEMA;
        upgradeService.finish(upgradeId, ServiceUpgradePhase.CONFIGURING_TARGET, verifying,
                "CONFIGURE_TARGET", "SUCCEEDED");

        if (!upgrade) {
            DsUpgradeReply initialized = executeNodeOp(attempt, targetMaster,
                    DsUpgradeOperation.INITIALIZE_SCHEMA, DsUpgradeResult.SCHEMA_INITIALIZED,
                    attempt.getTargetProgramVersion(), null, 900);
            upgradeService.updateObservedSchema(upgradeId, initialized.getSchemaVersion(),
                    initialized.getSchemaFingerprint());
            attempt.setObservedSchemaVersion(initialized.getSchemaVersion());
            attempt.setSchemaFingerprint(initialized.getSchemaFingerprint());
            upgradeService.finish(upgradeId, ServiceUpgradePhase.INITIALIZING_SCHEMA,
                    ServiceUpgradePhase.VERIFYING_SCHEMA, "INITIALIZE_SCHEMA", "SCHEMA_INITIALIZED");
        }

        verifyTargetNodes(attempt, targetRoles);
        upgradeService.finish(upgradeId, ServiceUpgradePhase.VERIFYING_SCHEMA,
                ServiceUpgradePhase.STARTING_TARGET, "VERIFY_SCHEMA", "SCHEMA_VERIFIED");

        UpgradeStrategySupport.startTargetRoles(
                upgradeService, serviceRoleExecutor, roleGroupConfigService, attempt, targetRoles);
        UpgradeStrategySupport.persistTargetRoleMetadata(upgradeService, attempt, serviceNode, targetRoles);

        upgradeService.finish(upgradeId, ServiceUpgradePhase.STARTING_TARGET,
                upgrade ? ServiceUpgradePhase.AWAITING_ACCEPTANCE : ServiceUpgradePhase.SUCCEEDED,
                "START_TARGET", upgrade ? "AWAITING_ACCEPTANCE" : "SUCCEEDED");
    }

    private void verifyTargetNodes(ServiceUpgradeAttemptEntity attempt, List<ServiceRoleInfo> roles) {
        for (String hostname : roles.stream().map(ServiceRoleInfo::getHostname).distinct().sorted().toList()) {
            ServiceRoleInfo targetRole = roles.stream()
                    .filter(role -> hostname.equals(role.getHostname()))
                    .findFirst()
                    .orElseThrow();
            DsUpgradeRequest request = upgradeService.nodeRequest(attempt, DsUpgradeOperation.VERIFY_SCHEMA, targetRole);
            UpgradeStrategySupport.executeNodeOperation(upgradeService, workerCalls, attempt, hostname, request,
                    DsUpgradeOperation.VERIFY_SCHEMA, DsUpgradeResult.SCHEMA_VERIFIED,
                    attempt.getTargetProgramVersion(), attempt.getSchemaFingerprint(), 60);
        }
    }

    private DsUpgradeReply executeNodeOp(ServiceUpgradeAttemptEntity attempt, ServiceRoleInfo role,
                                         DsUpgradeOperation operation, DsUpgradeResult expectedResult,
                                         String expectedVersion, String expectedFingerprint,
                                         long deadlineSeconds) {
        DsUpgradeRequest request = upgradeService.nodeRequest(attempt, operation, role);
        return UpgradeStrategySupport.executeNodeOperation(upgradeService, workerCalls, attempt, role.getHostname(),
                request, operation, expectedResult, expectedVersion, expectedFingerprint, deadlineSeconds);
    }

    private static ServiceRoleInfo requireMaster(String serviceName, List<ServiceRoleInfo> roles) {
        if ("DS".equalsIgnoreCase(serviceName)) {
            return roles.stream()
                    .filter(role -> "MasterServer".equalsIgnoreCase(role.getName()))
                    .findFirst()
                    .orElseThrow(() -> new BusinessException("DS 服务定义缺少 MasterServer 角色"));
        }
        return roles.stream()
                .filter(role -> ServiceRoleType.MASTER == role.getRoleType())
                .findFirst()
                .orElse(roles.getFirst());
    }
}
