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

package com.datasophon.api.service.upgrade;

import com.datasophon.api.dto.upgrade.ServiceUpgradeCandidateResponse;
import com.datasophon.api.dto.upgrade.ServiceUpgradeConfigPreviewResponse;
import com.datasophon.api.dto.upgrade.ServiceUpgradeExecuteResponse;
import com.datasophon.api.dto.upgrade.ServiceUpgradePrepareRequest;
import com.datasophon.api.dto.upgrade.ServiceUpgradeReconcileResponse;
import com.datasophon.api.dto.upgrade.ServiceUpgradeStatusResponse;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.model.Generators;
import com.datasophon.common.model.ServiceConfig;
import com.datasophon.common.model.ServiceNode;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.model.ServiceUpgradePolicy;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceRoleGroupConfig;
import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.grpc.api.ServiceUpgradeOperation;
import com.datasophon.grpc.api.ServiceUpgradeReply;
import com.datasophon.grpc.api.ServiceUpgradeRequest;

import java.util.List;
import java.util.Map;

/**
 * Facade and lifecycle runtime coordinator for generic service upgrades across both
 * {@code STATELESS_DIRECT} and {@code STATEFUL_FULL_STOP} modes.
 */
public interface ServiceUpgradeService {

    ServiceUpgradeCandidateResponse candidates(Integer clusterId, Integer serviceInstanceId);

    ServiceUpgradeConfigPreviewResponse configPreview(Integer clusterId, Integer serviceInstanceId,
                                                      Integer targetFrameServiceId);

    ServiceUpgradeStatusResponse prepare(Integer clusterId, ServiceUpgradePrepareRequest request, String username);

    ServiceUpgradeExecuteResponse executeUpgrade(Integer clusterId, String upgradeId, String username);

    ServiceUpgradeStatusResponse current(Integer clusterId, Integer serviceInstanceId);

    ServiceUpgradeStatusResponse status(Integer clusterId, String upgradeId);

    ServiceUpgradeStatusResponse cancel(Integer clusterId, String upgradeId, String username);

    ServiceUpgradeStatusResponse closeFailedInstall(Integer clusterId, String upgradeId, Boolean confirmed,
                                                    String username);

    ServiceUpgradeStatusResponse closeFailedInstall(Integer clusterId, String upgradeId, Boolean confirmed,
                                                    Boolean cleanupConfirmed, String cleanupReason, String username);

    ServiceUpgradeReconcileResponse reconcileInterrupted(Integer clusterId, String upgradeId, String commandId,
                                                         Boolean confirmed, String username);

    ServiceUpgradeStatusResponse accept(Integer clusterId, String upgradeId, Boolean confirmed, String username);

    ServiceUpgradeStatusResponse confirmRollbackStop(Integer clusterId, String upgradeId, Boolean confirmed,
                                                     String username);

    ServiceUpgradeStatusResponse confirmBackupRestored(Integer clusterId, String upgradeId, Boolean confirmed,
                                                       String backupReference, String username);

    ServiceUpgradeStatusResponse rollbackStateless(Integer clusterId, String upgradeId, Boolean confirmed,
                                                   String username);

    ClusterServiceInstanceEntity lockInstanceForCommand(ClusterServiceInstanceEntity instance);

    void assertDeploymentAdmission(ClusterServiceInstanceEntity instance, FrameServiceEntity target,
                                   CommandType commandType);

    void registerDeployment(ClusterServiceInstanceEntity instance, FrameServiceEntity target,
                            CommandType commandType, String commandId);

    void assertCommandAdmission(ClusterServiceInstanceEntity instance, CommandType commandType, String commandId);

    void assertReplayAdmission(ServiceNode serviceNode);

    void assertCommandAllowed(Integer serviceInstanceId, String commandId, CommandType commandType);

    void bindTargetRoles(String upgradeId, List<ServiceRoleInfo> targetRoles);

    ServiceUpgradeAttemptEntity operatorStopAttempt(Integer serviceInstanceId, String commandId);

    boolean requiresLifecycleGuard(Integer serviceInstanceId);

    List<ServiceRoleInfo> targetRolesForOperatorStop(ServiceUpgradeAttemptEntity attempt,
                                                     List<String> selectedRoleHosts);

    void finishOperatorStop(Integer serviceInstanceId, String commandId);

    ServiceUpgradeAttemptEntity findByCommandId(String commandId);

    String upgradeIdForCommand(String commandId);

    String packageShaForCommand(String commandId);

    boolean isUpgradeCommand(String commandId);

    void executeWithInstanceLock(Integer serviceInstanceId, String commandId, CommandType commandType,
                                 Runnable execution);

    void assertExecutionLockHeld(Integer serviceInstanceId);

    ServiceUpgradeAttemptEntity beginDeployment(String commandId);

    void assertBackupConfirmation(ServiceUpgradeAttemptEntity attempt);

    void assertTargetRolesMatch(ServiceUpgradeAttemptEntity attempt, List<ServiceRoleInfo> roles);

    void pinNodePlan(ServiceUpgradeAttemptEntity attempt);

    void openCommandFence(ServiceUpgradeAttemptEntity attempt, String commandId);

    void closeRejectedPreflight(ServiceUpgradeAttemptEntity attempt, String commandId, String error);

    void retainBeforeDispatchFailure(String upgradeId, String commandId, String error);

    void restoreTargetRoleGroupCache(ServiceUpgradeAttemptEntity attempt);

    ServiceUpgradePolicy resolveTargetPolicy(ServiceUpgradeAttemptEntity attempt);

    ServiceMigrationAdapter resolveMigrationAdapter(String serviceName, ServiceUpgradePolicy policy);

    List<ServiceRoleInfo> sourceRoles(ServiceUpgradeAttemptEntity attempt);

    List<ServiceRoleInfo> targetRoles(ServiceUpgradeAttemptEntity attempt);

    ServiceRoleInfo sourceMaster(ServiceUpgradeAttemptEntity attempt);

    Map<Generators, List<ServiceConfig>> targetConfigFileMap(ServiceUpgradeAttemptEntity attempt,
                                                             ClusterServiceRoleGroupConfig savedConfig);

    ServiceUpgradeRequest nodeRequest(ServiceUpgradeAttemptEntity attempt, ServiceUpgradeOperation operation,
                                      ServiceRoleInfo role);

    boolean nodeReceiptMatches(ServiceUpgradeAttemptEntity attempt, String hostname, ServiceUpgradeOperation operation,
                               ServiceUpgradeReply reply);

    void recordOperation(String upgradeId, String operation, String hostname, String roleName,
                         String result, ServiceUpgradeReply reply);

    void stopWithFailure(String upgradeId, boolean indeterminate, String operation, String error);

    void advance(String upgradeId, ServiceUpgradePhase expected, ServiceUpgradePhase next, String operation);

    void finish(String upgradeId, ServiceUpgradePhase expected, ServiceUpgradePhase next, String operation,
                String result);

    void updateObservedSchema(String upgradeId, String schemaVersion, String schemaFingerprint);

    void finalizeAutoAcceptance(String upgradeId, String username);

    boolean beginTargetRoleMetadataSave(ServiceUpgradeAttemptEntity attempt, ServiceRoleInfo role);

    void recordTargetRoleMetadataCreated(ServiceUpgradeAttemptEntity attempt, ServiceRoleInfo role);

    void markTargetRoleMetadataSaveUnknown(ServiceUpgradeAttemptEntity attempt, ServiceRoleInfo role);

    String inspectInstallDatabase(ServiceUpgradeAttemptEntity attempt, ServiceRoleInfo role, String commandId);

    void verifySourceBeforeMutation(ServiceUpgradeAttemptEntity attempt);
}
