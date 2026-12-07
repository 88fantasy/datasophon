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

package com.datasophon.api.dto.upgrade;

import com.datasophon.api.dto.dsupgrade.DsUpgradeStatusResponse;
import com.datasophon.api.service.upgrade.UpgradeJson;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;

import lombok.Data;

@Data
public class ServiceUpgradeStatusResponse {

    private String upgradeId;

    private Integer clusterId;

    private Integer serviceInstanceId;

    private String serviceName;

    private String upgradeMode;

    private String operationKind;

    private String commandId;

    private String operatorStopCommandId;

    private String recoveryCommandId;

    private String phase;

    private String sourceProgramVersion;

    private String sourceSchemaVersion;

    private String observedSchemaVersion;

    private String targetProgramVersion;

    private String targetPackageSha256;

    private String schemaFingerprint;

    private String backupReference;

    private Boolean backupRecoverabilityConfirmed;

    private String backupConfirmedBy;

    private Date backupConfirmedTime;

    private String preparedBy;

    private Date preparedTime;

    private String lastOperation;

    private String lastResult;

    private String lastError;

    private String rollbackStopConfirmedBy;

    private Date rollbackStopConfirmedTime;

    private String backupRestoreConfirmedBy;

    private Date backupRestoreConfirmedTime;

    private String acceptedBy;

    private Date acceptedTime;

    private String cancelledBy;

    private Date cancelledTime;

    private String reconciledBy;

    private Date reconciledTime;

    private Date updateTime;

    private List<NodeProgress> nodeProgress = List.of();

    private List<String> pendingConfirmations = List.of();

    public record NodeProgress(String hostname, String roleName, String operation, String result) {
    }

    public static ServiceUpgradeStatusResponse from(ServiceUpgradeAttemptEntity entity) {
        ServiceUpgradeStatusResponse response = new ServiceUpgradeStatusResponse();
        response.setUpgradeId(entity.getUpgradeId());
        response.setClusterId(entity.getClusterId());
        response.setServiceInstanceId(entity.getServiceInstanceId());
        response.setServiceName(entity.getServiceName());
        response.setUpgradeMode(entity.getUpgradeMode());
        response.setOperationKind(entity.getOperationKind());
        response.setCommandId(entity.getCommandId());
        response.setOperatorStopCommandId(entity.getOperatorStopCommandId());
        response.setRecoveryCommandId(entity.getRecoveryCommandId());
        response.setPhase(entity.getPhase());
        response.setSourceProgramVersion(entity.getSourceProgramVersion());
        response.setSourceSchemaVersion(entity.getSourceSchemaVersion());
        response.setObservedSchemaVersion(entity.getObservedSchemaVersion());
        response.setTargetProgramVersion(entity.getTargetProgramVersion());
        response.setTargetPackageSha256(entity.getTargetPackageSha256());
        response.setSchemaFingerprint(entity.getSchemaFingerprint());
        response.setBackupReference(entity.getBackupReference());
        response.setBackupRecoverabilityConfirmed(entity.getBackupRecoverabilityConfirmed());
        response.setBackupConfirmedBy(entity.getBackupConfirmedBy());
        response.setBackupConfirmedTime(entity.getBackupConfirmedTime());
        response.setPreparedBy(entity.getPreparedBy());
        response.setPreparedTime(entity.getPreparedTime());
        response.setLastOperation(entity.getLastOperation());
        response.setLastResult(entity.getLastResult());
        response.setLastError(entity.getLastError());
        response.setRollbackStopConfirmedBy(entity.getRollbackStopConfirmedBy());
        response.setRollbackStopConfirmedTime(entity.getRollbackStopConfirmedTime());
        response.setBackupRestoreConfirmedBy(entity.getBackupRestoreConfirmedBy());
        response.setBackupRestoreConfirmedTime(entity.getBackupRestoreConfirmedTime());
        response.setAcceptedBy(entity.getAcceptedBy());
        response.setAcceptedTime(entity.getAcceptedTime());
        response.setCancelledBy(entity.getCancelledBy());
        response.setCancelledTime(entity.getCancelledTime());
        response.setReconciledBy(entity.getReconciledBy());
        response.setReconciledTime(entity.getReconciledTime());
        response.setUpdateTime(entity.getUpdateTime());
        response.setNodeProgress(readNodeProgress(entity.getNodeStateJson()));
        if ("AWAITING_ACCEPTANCE".equals(entity.getPhase())) {
            response.setPendingConfirmations(List.of("ACCEPTANCE"));
        } else if ("ROLLBACK_WAIT_BACKUP_RESTORE".equals(entity.getPhase())) {
            response.setPendingConfirmations(List.of("BACKUP_RESTORE"));
        }
        return response;
    }

    private static List<NodeProgress> readNodeProgress(String nodeStateJson) {
        List<NodeProgress> progress = new ArrayList<>();
        UpgradeJson.parseObjectOrEmpty(nodeStateJson).forEach((hostname, roles) -> {
            if (roles instanceof Map<?, ?> roleStates) {
                roleStates.forEach((role, state) -> {
                    if (role instanceof String roleName && state instanceof Map<?, ?> operations) {
                        operations.forEach((key, value) -> {
                            if (key instanceof String operation && value instanceof String result
                                    && result.matches("[A-Z][A-Z0-9_]*")) {
                                progress.add(new NodeProgress(hostname, "_service".equals(roleName) ? null : roleName,
                                        operation, result));
                            }
                        });
                    }
                });
            }
        });
        return progress;
    }

    public DsUpgradeStatusResponse toLegacyStatus() {
        DsUpgradeStatusResponse response = new DsUpgradeStatusResponse();
        response.setUpgradeId(upgradeId);
        response.setClusterId(clusterId);
        response.setServiceInstanceId(serviceInstanceId);
        response.setOperationKind(operationKind);
        response.setCommandId(commandId);
        response.setOperatorStopCommandId(operatorStopCommandId);
        response.setRecoveryCommandId(recoveryCommandId);
        response.setPhase(phase);
        response.setSourceProgramVersion(sourceProgramVersion);
        response.setSourceSchemaVersion(sourceSchemaVersion);
        response.setObservedSchemaVersion(observedSchemaVersion);
        response.setTargetProgramVersion(targetProgramVersion);
        response.setTargetPackageSha256(targetPackageSha256);
        response.setSchemaFingerprint(schemaFingerprint);
        response.setBackupReference(backupReference);
        response.setBackupRecoverabilityConfirmed(backupRecoverabilityConfirmed);
        response.setBackupConfirmedBy(backupConfirmedBy);
        response.setBackupConfirmedTime(backupConfirmedTime);
        response.setPreparedBy(preparedBy);
        response.setPreparedTime(preparedTime);
        response.setLastOperation(lastOperation);
        response.setLastResult(lastResult);
        response.setLastError(lastError);
        response.setRollbackStopConfirmedBy(rollbackStopConfirmedBy);
        response.setRollbackStopConfirmedTime(rollbackStopConfirmedTime);
        response.setBackupRestoreConfirmedBy(backupRestoreConfirmedBy);
        response.setBackupRestoreConfirmedTime(backupRestoreConfirmedTime);
        response.setAcceptedBy(acceptedBy);
        response.setAcceptedTime(acceptedTime);
        response.setUpdateTime(updateTime);
        return response;
    }
}
