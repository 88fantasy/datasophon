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

package com.datasophon.dao.entity;

import java.io.Serializable;
import java.util.Date;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import lombok.Data;

@TableName("t_ddh_ds_upgrade_attempt")
@Data
public class DsUpgradeAttemptEntity implements Serializable {

    private static final long serialVersionUID = 1L;

    @TableId(type = IdType.AUTO)
    private Long id;

    private String upgradeId;

    private Integer clusterId;

    private Integer serviceInstanceId;

    private Integer activeServiceInstanceId;

    private String serviceName;

    private String operationKind;

    private String commandId;

    private String operatorStopCommandId;

    private Integer sourceFrameServiceId;

    private String sourceDdlMd5;

    private Integer targetFrameServiceId;

    private String sourceProgramVersion;

    private String sourceSchemaVersion;

    private String observedSchemaVersion;

    private String targetProgramVersion;

    private String targetDdlMd5;

    private String targetPackageSha256;

    private String currentInstallDir;

    private String targetInstallDir;

    private String stableLink;

    private String schemaFingerprint;

    private String backupReference;

    private Boolean backupRecoverabilityConfirmed;

    private String backupConfirmedBy;

    private Date backupConfirmedTime;

    private Boolean drainConfirmed;

    private String preparedBy;

    private Date preparedTime;

    private String rollbackStopConfirmedBy;

    private Date rollbackStopConfirmedTime;

    private String backupRestoreConfirmedBy;

    private Date backupRestoreConfirmedTime;

    private String acceptedBy;

    private Date acceptedTime;

    private String phase;

    private String lastOperation;

    private String lastResult;

    private String lastError;

    private String lastReceiptJson;

    private String roleSnapshotJson;

    private String nodeStateJson;

    private String nodePlanJson;

    private String operationHistoryJson;

    private Date createTime;

    private Date updateTime;
}
