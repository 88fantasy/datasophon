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

package com.datasophon.api.master.inspection;

import com.datasophon.api.grpc.RpcCallOutcome;
import com.datasophon.common.utils.ProbeOutcome;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.enums.ServiceRoleState;
import com.datasophon.grpc.api.ExecResultPb.ReasonCode;

import java.util.Date;

// Only a structurally validated EXITED response can use the legacy statusRunner exit convention.
record RoleObservation(ProbeOutcome status, String reason) {

    static RoleObservation from(RpcCallOutcome outcome) {
        if (outcome == null) {
            return new RoleObservation(ProbeOutcome.UNKNOWN, "PROBE_EXCEPTION");
        }
        if (outcome.localFailure() != null) {
            return new RoleObservation(ProbeOutcome.UNKNOWN, outcome.localFailure().name());
        }
        if (outcome.transportCode() != null) {
            return new RoleObservation(ProbeOutcome.UNKNOWN, "TRANSPORT_" + outcome.transportCode().name());
        }
        var reply = outcome.response();
        if (reply == null || !reply.hasExecutionStatus() || !reply.hasProbeStatus() || !reply.hasReasonCode()) {
            return new RoleObservation(ProbeOutcome.UNKNOWN, "MISSING_CONTRACT_FIELDS");
        }
        ReasonCode reason = reply.getReasonCode();
        if (outcome.state() != RpcCallOutcome.State.EXITED || !reply.hasExitCode()) {
            if (outcome.state() == RpcCallOutcome.State.UNKNOWN && reason != ReasonCode.EXECUTION_ERROR) {
                return new RoleObservation(ProbeOutcome.UNKNOWN, "INVALID_REPLY");
            }
            return new RoleObservation(ProbeOutcome.UNKNOWN, reason.name());
        }
        if (reason == ReasonCode.NO_CONTRACT) {
            return reply.getExitCode() == 0
                    ? new RoleObservation(ProbeOutcome.RUNNING, "NO_CONTRACT_EXIT_ZERO")
                    : new RoleObservation(ProbeOutcome.STOPPED, "NO_CONTRACT_EXIT_NONZERO");
        }
        return new RoleObservation(outcome.probe(), reason.name());
    }

    ClusterServiceRoleInstanceEntity toUpdate(ClusterServiceRoleInstanceEntity role, long sequence) {
        // Never copy a stale state or timestamp into an UNKNOWN update.
        ClusterServiceRoleInstanceEntity update = new ClusterServiceRoleInstanceEntity();
        update.setId(role.getId());
        update.setServiceId(role.getServiceId());
        update.setServiceName(role.getServiceName());
        update.setHostname(role.getHostname());
        update.setServiceRoleName(role.getServiceRoleName());
        update.setObservationSeq(sequence);
        update.setLastProbeStatus(status);
        update.setLastProbeReason(reason);
        if (status != ProbeOutcome.UNKNOWN) {
            ServiceRoleState state = status == ProbeOutcome.RUNNING ? ServiceRoleState.RUNNING : ServiceRoleState.STOP;
            update.setServiceRoleState(state);
            update.setLastReliableTime(new Date());
        }
        return update;
    }
}
