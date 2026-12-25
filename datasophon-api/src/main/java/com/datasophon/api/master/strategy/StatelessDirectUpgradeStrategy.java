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

import static com.datasophon.common.enums.CommandType.UPGRADE_SERVICE;

import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.ClusterServiceRoleGroupConfigService;
import com.datasophon.api.service.upgrade.ServiceUpgradeAdmissionService;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore.ExecutionLockLostException;
import com.datasophon.api.service.upgrade.ServiceUpgradePhase;
import com.datasophon.api.service.upgrade.ServiceUpgradeService;
import com.datasophon.common.model.ServiceNode;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.model.ServiceUpgradePolicy;
import com.datasophon.common.model.ServiceUpgradePolicy.UpgradeMode;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;

import org.apache.commons.lang3.StringUtils;

import java.util.List;

import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

/**
 * Stateless direct upgrade lifecycle strategy for physical services declaring
 * {@link UpgradeMode#STATELESS_DIRECT} (stop old roles -> prepare nodes -> install target ->
 * deploy merged configs & switch symlink -> start target roles -> accept or await acceptance).
 */
@Component
@RequiredArgsConstructor
public class StatelessDirectUpgradeStrategy implements ServiceLifecycleStrategy {

    private final ServiceUpgradeService upgradeService;
    private final ServiceUpgradeAdmissionService admission;
    private final ServiceUpgradeAttemptStore attempts;
    private final WorkerCallAdapter workerCalls;
    private final ServiceRoleExecutor serviceRoleExecutor;
    private final ClusterServiceRoleGroupConfigService roleGroupConfigService;

    @Override
    public boolean supports(ServiceNode serviceNode) {
        if (serviceNode == null || serviceNode.getCommandType() != UPGRADE_SERVICE) {
            return false;
        }
        ServiceUpgradeAttemptEntity attempt = admission.findByCommandId(serviceNode.getCommandId());
        return attempt != null && UpgradeMode.STATELESS_DIRECT.name().equals(attempt.getUpgradeMode());
    }

    @Override
    public void execute(ServiceNode serviceNode) {
        Integer serviceInstanceId = UpgradeStrategySupport.resolveServiceInstanceId(serviceNode);
        if (serviceInstanceId == null) {
            throw new BusinessException("无状态升级 DAG 节点缺少服务实例 ID");
        }
        upgradeService.executeWithInstanceLock(serviceInstanceId, serviceNode.getCommandId(),
                serviceNode.getCommandType(), () -> executeUpgrade(serviceNode));
    }

    private void executeUpgrade(ServiceNode serviceNode) {
        ServiceUpgradeAttemptEntity attempt = upgradeService.beginDeployment(serviceNode.getCommandId());
        boolean sideEffectStarted = false;
        boolean completed = false;
        try {
            attempts.assertExecutionLockHeld(attempt.getServiceInstanceId());
            if (!"UPGRADE".equals(attempt.getOperationKind())
                    || !UpgradeMode.STATELESS_DIRECT.name().equals(attempt.getUpgradeMode())) {
                throw new BusinessException("无状态升级策略收到不匹配的升级尝试状态");
            }

            List<ServiceRoleInfo> targetRoles = UpgradeStrategySupport.orderedRoles(serviceNode, false);
            if (targetRoles.isEmpty()) {
                throw new BusinessException("无状态升级节点没有目标角色");
            }
            admission.assertTargetRolesMatch(attempt, targetRoles);
            admission.pinNodePlan(attempt);

            String upgradeId = attempt.getUpgradeId();
            String digest = attempt.getTargetPackageSha256();
            for (ServiceRoleInfo role : targetRoles) {
                role.setExpectedPackageSha256(digest);
                role.setUpgradeId(upgradeId);
            }

            UpgradeStrategySupport.preflightTargetRoles(
                    admission, attempts, serviceRoleExecutor, roleGroupConfigService, attempt, serviceNode, targetRoles);
            admission.openCommandFence(attempt, serviceNode.getCommandId());
            upgradeService.advance(upgradeId, ServiceUpgradePhase.PREPARED,
                    ServiceUpgradePhase.STOPPING_OLD_ROLES, "STOP_OLD_ROLES");
            sideEffectStarted = true;
            UpgradeStrategySupport.stopOldRoles(admission, attempts, attempt);

            upgradeService.advance(upgradeId, ServiceUpgradePhase.STOPPING_OLD_ROLES,
                    ServiceUpgradePhase.PREPARING_NODES, "PREPARE_NODES");
            UpgradeStrategySupport.prepareUpgradeNodes(admission, attempts, workerCalls, attempt, targetRoles);
            upgradeService.finish(upgradeId, ServiceUpgradePhase.PREPARING_NODES,
                    ServiceUpgradePhase.INSTALLING_TARGET, "PREPARE_NODES", "NODE_PREPARED");

            UpgradeStrategySupport.installTargetRoles(
                    admission, attempts, serviceRoleExecutor, roleGroupConfigService, attempt, serviceNode, targetRoles);
            upgradeService.finish(upgradeId, ServiceUpgradePhase.INSTALLING_TARGET,
                    ServiceUpgradePhase.CONFIGURING_TARGET, "INSTALL_TARGET", "SUCCEEDED");

            UpgradeStrategySupport.configureTargetRoles(
                    admission, attempts, serviceRoleExecutor, roleGroupConfigService, attempt, serviceNode, targetRoles);
            upgradeService.finish(upgradeId, ServiceUpgradePhase.CONFIGURING_TARGET,
                    ServiceUpgradePhase.STARTING_TARGET, "CONFIGURE_TARGET", "SUCCEEDED");

            UpgradeStrategySupport.startTargetRoles(
                    admission, attempts, serviceRoleExecutor, roleGroupConfigService, attempt, targetRoles);
            UpgradeStrategySupport.persistTargetRoleMetadata(upgradeService, attempts, attempt, serviceNode, targetRoles);

            ServiceUpgradePolicy policy = admission.resolveTargetPolicy(attempt);
            boolean requiresAcceptance = policy == null || policy.isRequiresAcceptance();
            if (requiresAcceptance) {
                upgradeService.finish(upgradeId, ServiceUpgradePhase.STARTING_TARGET,
                        ServiceUpgradePhase.AWAITING_ACCEPTANCE, "START_TARGET", "AWAITING_ACCEPTANCE");
            } else {
                upgradeService.finalizeAutoAcceptance(upgradeId,
                        StringUtils.defaultIfBlank(attempt.getPreparedBy(), "SYSTEM"));
            }
            completed = true;
            UpgradeStrategySupport.completeTargetHostCommands(targetRoles);
        } catch (ExecutionLockLostException e) {
            throw e;
        } catch (RuntimeException e) {
            if (!completed) {
                UpgradeStrategySupport.stopUnfinishedAttempt(admission, attempts, attempt, sideEffectStarted, e);
            }
            throw e;
        }
    }
}
