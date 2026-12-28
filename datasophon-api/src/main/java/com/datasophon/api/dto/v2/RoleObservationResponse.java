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

import com.datasophon.common.utils.ProbeOutcome;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.enums.ServiceRoleState;

import java.util.Date;

import lombok.Data;

/** 主机和服务查询共用的角色登记状态与巡检结果。命令、告警也会更新登记状态。 */
@Data
public abstract class RoleObservationResponse {

    private String serviceRoleState;
    private Integer serviceRoleStateCode;
    private ProbeOutcome lastProbeStatus;
    /** 未观测为 null，UNKNOWN 为 false，RUNNING / STOPPED 为 true。 */
    private Boolean probeValid;
    private String lastProbeReason;
    /** 上次有效探测时间，不能用来证明当时的状态等于当前登记状态。 */
    private Date lastReliableTime;
    private Long observationSeq;

    protected void readObservation(ClusterServiceRoleInstanceEntity entity) {
        ServiceRoleState state = entity.getServiceRoleState();
        serviceRoleState = state == null ? null : state.name();
        serviceRoleStateCode = state == null ? entity.getServiceRoleStateCode() : Integer.valueOf(state.getValue());
        lastProbeStatus = entity.getLastProbeStatus();
        probeValid = lastProbeStatus == null ? null : lastProbeStatus != ProbeOutcome.UNKNOWN;
        setLastProbeReason(entity.getLastProbeReason());
        lastReliableTime = entity.getLastReliableTime();
        observationSeq = entity.getObservationSeq();
    }

    /** 只透出巡检约定的原因码。传输错误也精确匹配，不能放行带前缀的任意文本。 */
    public void setLastProbeReason(String reason) {
        lastProbeReason = switch (reason) {
            case null -> null;
            case "PROBE_EXCEPTION", "INVALID_REQUEST", "WORKER_NOT_REGISTERED", "WORKER_OVERLOADED", "CLIENT_SETUP_FAILED",
                    "MISSING_CONTRACT_FIELDS", "INVALID_REPLY", "INVALID_COMMAND", "PROCESS_START_FAILED",
                    "PROCESS_TIMEOUT", "EXECUTION_ERROR", "NO_CONTRACT_EXIT_ZERO", "NO_CONTRACT_EXIT_NONZERO",
                    "OTELCOLLECTOR_0_157_0_STATUS",
                    "TRANSPORT_CANCELLED", "TRANSPORT_UNKNOWN", "TRANSPORT_INVALID_ARGUMENT",
                    "TRANSPORT_DEADLINE_EXCEEDED", "TRANSPORT_NOT_FOUND", "TRANSPORT_ALREADY_EXISTS",
                    "TRANSPORT_PERMISSION_DENIED", "TRANSPORT_RESOURCE_EXHAUSTED", "TRANSPORT_FAILED_PRECONDITION",
                    "TRANSPORT_ABORTED", "TRANSPORT_OUT_OF_RANGE", "TRANSPORT_UNIMPLEMENTED", "TRANSPORT_INTERNAL",
                    "TRANSPORT_UNAVAILABLE", "TRANSPORT_DATA_LOSS", "TRANSPORT_UNAUTHENTICATED" ->
                reason;
            default -> "UNKNOWN_REASON";
        };
    }
}
