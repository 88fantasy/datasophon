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

package com.datasophon.api.dto.dsupgrade;

import com.datasophon.dao.entity.DsUpgradeAttemptEntity;

import java.util.Date;

import lombok.Data;

@Data
public class DsUpgradeStatusResponse {

    private String upgradeId;

    private Integer clusterId;

    private Integer serviceInstanceId;

    private String operationKind;

    private String commandId;

    private String operatorStopCommandId;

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

    private Date updateTime;

    public static DsUpgradeStatusResponse from(DsUpgradeAttemptEntity entity) {
        DsUpgradeStatusResponse response = new DsUpgradeStatusResponse();
        response.setUpgradeId(entity.getUpgradeId());
        response.setClusterId(entity.getClusterId());
        response.setServiceInstanceId(entity.getServiceInstanceId());
        response.setOperationKind(entity.getOperationKind());
        response.setCommandId(entity.getCommandId());
        response.setOperatorStopCommandId(entity.getOperatorStopCommandId());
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
        response.setUpdateTime(entity.getUpdateTime());
        return response;
    }
}
