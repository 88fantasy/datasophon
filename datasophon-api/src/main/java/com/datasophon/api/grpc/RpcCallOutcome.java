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

package com.datasophon.api.grpc;

import com.datasophon.common.utils.ProbeOutcome;
import com.datasophon.grpc.api.ExecResultPb;
import com.datasophon.grpc.api.ExecResultPb.ExecutionStatus;
import com.datasophon.grpc.api.ExecResultPb.ProbeStatus;
import com.datasophon.grpc.api.ExecResultPb.ReasonCode;
import com.datasophon.grpc.api.ExecuteCmdRequest;

import io.grpc.Status;

/**
 * ExecuteCmd 的调用事实。response 保留原始字段存在性，只有本地失败或传输失败时为空。
 * state 表示命令执行情况，角色状态只看 probe。
 */
public record RpcCallOutcome(
        State state,
        ProbeOutcome probe,
        ExecResultPb response,
        LocalFailure localFailure,
        Status.Code transportCode) {

    static RpcCallOutcome notSent(LocalFailure failure) {
        return new RpcCallOutcome(State.NOT_SENT, ProbeOutcome.UNKNOWN, null, failure, null);
    }

    static RpcCallOutcome transportFailure(Status.Code code) {
        return new RpcCallOutcome(State.UNKNOWN, ProbeOutcome.UNKNOWN, null, null, code);
    }

    static RpcCallOutcome received(ExecuteCmdRequest request, ExecResultPb reply) {
        State state = executionState(reply);
        ProbeOutcome probe = ProbeOutcome.UNKNOWN;
        if (state == State.EXITED && reply.getReasonCode() == ReasonCode.OTELCOLLECTOR_0_157_0_STATUS
                && request.getCommandLine().isEmpty() && ProbeOutcome.isOtelStatus(request.getCommandsList())) {
            ProbeOutcome expected = ProbeOutcome.fromOtelStatusExit(reply.getExitCode());
            if ((expected == ProbeOutcome.STOPPED && reply.getProbeStatus() == ProbeStatus.STOPPED)
                    || (expected == ProbeOutcome.RUNNING && reply.getProbeStatus() == ProbeStatus.RUNNING)) {
                probe = expected;
            }
        }
        return new RpcCallOutcome(state, probe, reply, null, null);
    }

    private static State executionState(ExecResultPb reply) {
        if (!reply.hasExecutionStatus() || !reply.hasReasonCode() || !reply.hasProbeStatus()
                || reply.getProbeStatus() == ProbeStatus.UNRECOGNIZED || reply.getProbeStatus() == ProbeStatus.PROBE_UNSPECIFIED) {
            return State.UNKNOWN;
        }
        ReasonCode reason = reply.getReasonCode();
        if (reply.getExecutionStatus() == ExecutionStatus.EXITED) {
            if (!reply.hasExitCode() || reply.getExecResult() != (reply.getExitCode() == 0)) {
                return State.UNKNOWN;
            }
            return reason == ReasonCode.NO_CONTRACT || reason == ReasonCode.OTELCOLLECTOR_0_157_0_STATUS
                    ? State.EXITED
                    : State.UNKNOWN;
        }
        if (reply.hasExitCode() || reply.getExecResult() || reply.getProbeStatus() != ProbeStatus.PROBE_UNKNOWN) {
            return State.UNKNOWN;
        }
        return switch (reply.getExecutionStatus()) {
            case REJECTED -> reason == ReasonCode.INVALID_COMMAND || reason == ReasonCode.WORKER_OVERLOADED
                    ? State.REJECTED
                    : State.UNKNOWN;
            case START_FAILED -> reason == ReasonCode.PROCESS_START_FAILED ? State.START_FAILED : State.UNKNOWN;
            case TIMED_OUT -> reason == ReasonCode.PROCESS_TIMEOUT ? State.TIMED_OUT : State.UNKNOWN;
            default -> State.UNKNOWN;
        };
    }

    public enum State {
        NOT_SENT, REJECTED, UNKNOWN, START_FAILED, TIMED_OUT, EXITED
    }

    public enum LocalFailure {
        INVALID_REQUEST, WORKER_NOT_REGISTERED, CLIENT_SETUP_FAILED
    }
}
