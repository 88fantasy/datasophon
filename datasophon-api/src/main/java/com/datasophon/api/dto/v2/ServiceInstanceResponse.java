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

package com.datasophon.api.dto.v2;

import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.DsUpgradeAttemptEntity;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.dao.enums.NeedRestart;
import com.datasophon.dao.enums.ServiceState;

import java.util.Date;
import java.util.List;

import lombok.Data;

/**
 * 服务实例响应体（v2）。
 *
 * <p>屏蔽 {@link ClusterServiceInstanceEntity} 的实体细节：
 * <ul>
 *   <li>{@code serviceState} — 枚举 {@link ServiceState#name()}（英文字符串，如 "RUNNING"）</li>
 *   <li>{@code serviceStateCode} — 枚举 {@link ServiceState#getValue()}（整数，如 2）</li>
 *   <li>{@code needRestart} — {@link NeedRestart#YES} 时为 {@code true}</li>
 * </ul>
 */
@Data
public class ServiceInstanceResponse {

    private Integer id;
    private Integer clusterId;
    private String serviceName;
    private String label;
    /** 枚举英文名，如 "RUNNING" / "WAIT_INSTALL" / "EXISTS_ALARM" / "EXISTS_EXCEPTION"。 */
    private String serviceState;
    /** 枚举数值，如 1 / 2 / 3 / 4。 */
    private Integer serviceStateCode;
    /** 是否需要重启。 */
    private Boolean needRestart;
    private Integer frameServiceId;
    private Integer sortNum;
    private String dashboardUrl;
    private Integer alertNum;
    private String catalog;
    private Date createTime;
    private Date updateTime;
    /** 当前绑定的服务定义版本；不代表运行时版本。 */
    private String registeredProgramVersion;
    /** 当前集群框架内更高的可用目标版本（无更高级版本时为空）。 */
    private String latestAvailableVersion;
    /** 是否存在可用的高版本供升级。 */
    private Boolean upgradeAvailable;
    /** 成功安装或升级的完成时间；DS/有状态升级使用验收完成时间。 */
    private Date versionTime;
    /** INSTALL / UPGRADE；无可靠完成记录时为空。 */
    private String versionTimeType;
    private DsUpgradeSummary dsUpgrade;
    private ServiceUpgradeSummary serviceUpgrade;

    /** Read-only summary available wherever the service itself is visible. */
    @Data
    public static class ServiceUpgradeSummary {
        private String upgradeId;
        private String upgradeMode;
        private String operationKind;
        private String phase;
        private String sourceProgramVersion;
        private String targetProgramVersion;
        private String observedSchemaVersion;
        private boolean configRestricted;
        /** 升级记录更新时间，不是角色健康采样时间。 */
        private Date updateTime;

        public static ServiceUpgradeSummary from(ServiceUpgradeAttemptEntity attempt) {
            if (attempt == null) {
                return null;
            }
            ServiceUpgradeSummary summary = new ServiceUpgradeSummary();
            summary.setUpgradeId(attempt.getUpgradeId());
            summary.setUpgradeMode(attempt.getUpgradeMode());
            summary.setOperationKind(attempt.getOperationKind());
            summary.setPhase(attempt.getPhase());
            summary.setSourceProgramVersion(attempt.getSourceProgramVersion());
            summary.setTargetProgramVersion(attempt.getTargetProgramVersion());
            summary.setObservedSchemaVersion(attempt.getObservedSchemaVersion());
            summary.setConfigRestricted(attempt.getActiveServiceInstanceId() != null
                    && !("UPGRADE".equals(attempt.getOperationKind()) && "PREPARED".equals(attempt.getPhase())
                            && attempt.getCommandId() == null));
            summary.setUpdateTime(attempt.getUpdateTime());
            return summary;
        }
    }

    /** Read-only summary available wherever the service itself is visible. */
    @Data
    public static class DsUpgradeSummary {
        private String operationKind;
        private String phase;
        private String sourceProgramVersion;
        private String targetProgramVersion;
        private String observedSchemaVersion;
        private boolean configRestricted;
        /** 升级记录更新时间，不是角色健康采样时间。 */
        private Date updateTime;

        public static DsUpgradeSummary from(DsUpgradeAttemptEntity attempt) {
            if (attempt == null) {
                return null;
            }
            DsUpgradeSummary summary = new DsUpgradeSummary();
            summary.setOperationKind(attempt.getOperationKind());
            summary.setPhase(attempt.getPhase());
            summary.setSourceProgramVersion(attempt.getSourceProgramVersion());
            summary.setTargetProgramVersion(attempt.getTargetProgramVersion());
            summary.setObservedSchemaVersion(attempt.getObservedSchemaVersion());
            summary.setConfigRestricted(attempt.getActiveServiceInstanceId() != null
                    && !("UPGRADE".equals(attempt.getOperationKind()) && "PREPARED".equals(attempt.getPhase())
                            && attempt.getCommandId() == null));
            summary.setUpdateTime(attempt.getUpdateTime());
            return summary;
        }

        public static DsUpgradeSummary from(ServiceUpgradeAttemptEntity attempt) {
            if (attempt == null) {
                return null;
            }
            DsUpgradeSummary summary = new DsUpgradeSummary();
            summary.setOperationKind(attempt.getOperationKind());
            summary.setPhase(attempt.getPhase());
            summary.setSourceProgramVersion(attempt.getSourceProgramVersion());
            summary.setTargetProgramVersion(attempt.getTargetProgramVersion());
            summary.setObservedSchemaVersion(attempt.getObservedSchemaVersion());
            summary.setConfigRestricted(attempt.getActiveServiceInstanceId() != null
                    && !("UPGRADE".equals(attempt.getOperationKind()) && "PREPARED".equals(attempt.getPhase())
                            && attempt.getCommandId() == null));
            summary.setUpdateTime(attempt.getUpdateTime());
            return summary;
        }
    }

    /**
     * 从实体构建响应体，转换枚举字段。
     */
    public static ServiceInstanceResponse from(ClusterServiceInstanceEntity entity) {
        if (entity == null) {
            return null;
        }
        ServiceInstanceResponse r = new ServiceInstanceResponse();
        r.setId(entity.getId());
        r.setClusterId(entity.getClusterId());
        r.setServiceName(entity.getServiceName());
        r.setLabel(entity.getLabel());

        ServiceState state = entity.getServiceState();
        if (state != null) {
            r.setServiceState(state.name());
            r.setServiceStateCode(state.getValue());
        }

        NeedRestart nr = entity.getNeedRestart();
        r.setNeedRestart(nr == NeedRestart.YES);

        r.setFrameServiceId(entity.getFrameServiceId());
        r.setSortNum(entity.getSortNum());
        r.setDashboardUrl(entity.getDashboardUrl());
        r.setAlertNum(entity.getAlertNum());
        r.setCatalog(entity.getCatalog());
        r.setCreateTime(entity.getCreateTime());
        r.setUpdateTime(entity.getUpdateTime());
        return r;
    }

    public static List<ServiceInstanceResponse> fromList(List<ClusterServiceInstanceEntity> list) {
        if (list == null) {
            return List.of();
        }
        return list.stream().map(ServiceInstanceResponse::from).toList();
    }
}
