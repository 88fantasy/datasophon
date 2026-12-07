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

import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.common.enums.CommandType;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.dao.enums.CommandState;
import com.datasophon.grpc.api.DsUpgradeReply;

import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import com.baomidou.mybatisplus.extension.service.IService;

/**
 * Persistence and concurrency store for {@code t_ddh_service_upgrade_attempt}.
 *
 * <p>Execution and recovery mutations use an instance-level MySQL named lock.
 * Admission and command reservations serialize on database rows and use {@code lock_version}.
 */
public interface ServiceUpgradeAttemptStore extends IService<ServiceUpgradeAttemptEntity> {

    class ExecutionLockException extends BusinessException {
        public ExecutionLockException(String message) {
            super(message);
        }

        protected ExecutionLockException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    class ExecutionLockAcquireException extends ExecutionLockException {
        public ExecutionLockAcquireException(String message) {
            super(message);
        }

        public ExecutionLockAcquireException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    final class ExecutionLockBusyException extends ExecutionLockAcquireException {
        public ExecutionLockBusyException() {
            super("服务实例当前已有升级或恢复操作正在执行，请稍后重试");
        }

        public ExecutionLockBusyException(String message) {
            super(message);
        }
    }

    final class ExecutionLockLostException extends ExecutionLockException {
        public ExecutionLockLostException(String message) {
            super(message);
        }

        public ExecutionLockLostException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    record ReconciliationSnapshot(
            ServiceUpgradeAttemptEntity attempt,
            String commandId,
            CommandState commandState,
            boolean beforeDispatch,
            boolean alreadyReconciled,
            List<String> hosts) {
    }

    <T> T withExecutionLock(Integer serviceInstanceId, Supplier<T> action);

    void assertExecutionLockHeld(Integer serviceInstanceId);

    void claimDagExecution(Integer serviceInstanceId, String commandId, CommandType commandType);

    ServiceUpgradeAttemptEntity findActive(Integer serviceInstanceId);

    /**
     * Active service instance ids from the current attempt table and, when present, the legacy DS table.
     */
    Set<Integer> findActiveServiceInstanceIds();

    /**
     * Whether the legacy DS attempt table still holds an active row for the instance.
     * Missing mapper (test fixtures and fresh installs) is treated as no legacy attempt.
     */
    boolean hasLegacyActiveAttempt(Integer serviceInstanceId);

    ServiceUpgradeAttemptEntity findByUpgradeId(String upgradeId);

    ServiceUpgradeAttemptEntity findByCommandId(String commandId);

    ServiceUpgradeAttemptEntity findCurrentByInstance(Integer clusterId, Integer serviceInstanceId);

    Map<Integer, ServiceUpgradeAttemptEntity> findCurrentSummaries(Integer clusterId, List<Integer> instanceIds);

    Map<Integer, ServiceUpgradeAttemptEntity> findAcceptedVersionTimes(Integer clusterId, List<Integer> instanceIds);

    ServiceUpgradeAttemptEntity findActiveByOperatorStopCommand(String commandId);

    ClusterServiceInstanceEntity lockServiceInstance(Integer serviceInstanceId);

    boolean hasPendingCommand(Integer serviceInstanceId);

    boolean hasOtherPendingCommand(Integer serviceInstanceId, String excludedCommandId);

    ServiceUpgradeAttemptEntity createAfterAdmission(ServiceUpgradeAttemptEntity attempt);

    void createInstallAfterAdmission(ServiceUpgradeAttemptEntity attempt);

    void bindDeployment(String upgradeId, Integer targetFrameServiceId, String targetVersion,
                        String targetDdlMd5, String commandId);

    void recordInstallPreflight(String upgradeId, String commandId, String hostname, DsUpgradeReply reply);

    ReconciliationSnapshot reconciliationSnapshot(Integer clusterId, String upgradeId, String commandId);

    void finishReconciliation(ReconciliationSnapshot snapshot, String operator, Object checks,
                              Map<String, DsUpgradeReply> nodeReplies);

    ServiceUpgradeAttemptEntity cancelPrepared(Integer clusterId, Integer instanceId, String upgradeId, String operator);

    void closeRejectedPreflight(Integer clusterId, String upgradeId, String commandId, String error);

    ServiceUpgradeAttemptEntity closeFailedInstall(Integer clusterId, Integer instanceId, String upgradeId, String operator);

    ServiceUpgradeAttemptEntity forceCloseFailedInstall(Integer clusterId, Integer instanceId, String upgradeId,
                                                        String operator, String reason);

    void transition(String upgradeId, ServiceUpgradePhase expected, ServiceUpgradePhase next,
                    String operation, String result, String error);

    void updateReceipts(String upgradeId, String nodeStateJson, String operationHistoryJson,
                        String receiptJson, String operation, String result, String error);

    void recordOperation(String upgradeId, String operation, String hostname, String roleName,
                         String result, DsUpgradeReply reply);

    void stopWithFailure(String upgradeId, boolean indeterminate, String operation, String error);

    void retainInstallBeforeDispatchFailure(String upgradeId, String error);

    void finalizeAutoAcceptance(String upgradeId, String username, Date acceptedAt);

    boolean nodeReceiptMatches(String upgradeId, String hostname, com.datasophon.grpc.api.DsUpgradeOperation operation,
                               DsUpgradeReply reply);

    void updateRoleSnapshot(String upgradeId, String roleSnapshotJson);

    void updateNodePlan(String upgradeId, String nodePlanJson);

    void pinCommandFenceReady(String upgradeId, String commandId, String expectedNodePlan, List<String> hosts);

    ServiceUpgradeAttemptEntity requireCommandFenceEnrollment(String upgradeId, String commandId);

    String ensureRecoveryCommandId(String upgradeId);

    void beginRollbackAfterAdmission(String upgradeId, Set<ServiceUpgradePhase> resumablePhases);

    void reserveOperatorStop(String upgradeId, Integer serviceInstanceId, String commandId);

    void finishOperatorStop(String upgradeId, String commandId);

    void finishRollbackStop(String upgradeId, String user, Date confirmedAt, String operation, String result);

    void beginBackupRestore(String upgradeId, String user, Date confirmedAt);

    void updateSchemaIdentity(String upgradeId, String schemaVersion, String schemaFingerprint);

    void finalizeAcceptance(String upgradeId, String username, Date acceptedAt);

    void finishRollback(String upgradeId);

    void rollbackMetadata(Runnable action);
}
