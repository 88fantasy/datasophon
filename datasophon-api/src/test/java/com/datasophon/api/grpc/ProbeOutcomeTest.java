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

import static com.datasophon.api.grpc.CommandReplyFixtures.OTEL_STATUS;
import static com.datasophon.api.grpc.CommandReplyFixtures.otelExit;
import static org.assertj.core.api.Assertions.assertThat;

import com.datasophon.common.utils.ProbeOutcome;
import com.datasophon.grpc.api.ExecResultPb;
import com.datasophon.grpc.api.ExecResultPb.ExecutionStatus;
import com.datasophon.grpc.api.ExecResultPb.ProbeStatus;
import com.datasophon.grpc.api.ExecResultPb.ReasonCode;
import com.datasophon.grpc.api.ExecuteCmdRequest;

import java.io.IOException;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ProbeOutcomeTest {

    private static final ExecuteCmdRequest STATUS = ExecuteCmdRequest.newBuilder().addAllCommands(OTEL_STATUS).build();

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void oldMasterOnlyNeedsTheOriginalWireFields(boolean success) throws IOException {
        var reply = otelExit(success ? 0 : 3, success ? ProbeStatus.RUNNING : ProbeStatus.STOPPED)
                .toBuilder().setExecOut("out").setExecErrOut("err").build();
        var legacy = CommandReplyFixtures.readAsLegacy(reply);
        var type = legacy.getDescriptorForType();
        assertThat(type.getFields()).hasSize(3);
        assertThat(legacy.getField(type.findFieldByNumber(1))).isEqualTo(success);
        assertThat(legacy.getField(type.findFieldByNumber(2))).isEqualTo("out");
        assertThat(legacy.getField(type.findFieldByNumber(3))).isEqualTo("err");
        assertThat(legacy.getUnknownFields().asMap()).containsKeys(4, 5, 6, 7);
    }

    @Test
    void legacyFalseIsDifferentFromAnExplicitUnknown() throws IOException {
        var legacy = CommandReplyFixtures.legacy(false, "", "");
        assertThat(legacy.toByteArray()).isEmpty();
        assertThat(legacy.hasExecutionStatus()).isFalse();
        assertThat(legacy.hasProbeStatus()).isFalse();
        assertThat(legacy.hasExitCode()).isFalse();
        assertThat(legacy.hasReasonCode()).isFalse();
        var unknown = CommandReplyFixtures.failure(ExecutionStatus.EXECUTION_UNKNOWN, ReasonCode.EXECUTION_ERROR);
        for (var reply : List.of(legacy, CommandReplyFixtures.legacy(false, "STOPPED", "exit 3"),
                CommandReplyFixtures.legacy(true, "running", ""), unknown)) {
            var outcome = receive(reply);
            assertThat(outcome.state()).isEqualTo(RpcCallOutcome.State.UNKNOWN);
            assertThat(outcome.probe()).isEqualTo(ProbeOutcome.UNKNOWN);
            assertThat(outcome.response().hasExecutionStatus()).isEqualTo(reply == unknown);
        }
    }

    @Test
    void zeroIsPresentAndOnlyAnExplicitMatchingVerdictIsAccepted() throws IOException {
        var running = receive(otelExit(0, ProbeStatus.RUNNING));
        assertThat(running.response().hasExitCode()).isTrue();
        assertThat(running.response().getExitCode()).isZero();
        assertThat(running.probe()).isEqualTo(ProbeOutcome.RUNNING);
        var stopped = receive(otelExit(3, ProbeStatus.STOPPED));
        assertThat(stopped.response().getExitCode()).isEqualTo(3);
        assertThat(stopped.probe()).isEqualTo(ProbeOutcome.STOPPED);
        var missing = otelExit(0, ProbeStatus.RUNNING).toBuilder().clearExitCode().build();
        assertThat(receive(missing).probe()).isEqualTo(ProbeOutcome.UNKNOWN);
    }

    @Test
    void futureEnumNumbersAreRetainedButNeverTrusted() throws IOException {
        var stopped = otelExit(3, ProbeStatus.STOPPED);
        for (var future : List.of(stopped.toBuilder().setExecutionStatusValue(99).build(),
                stopped.toBuilder().setProbeStatusValue(99).build(), stopped.toBuilder().setReasonCodeValue(99).build())) {
            var result = receive(future);
            assertThat(result.state()).isEqualTo(RpcCallOutcome.State.UNKNOWN);
            assertThat(result.probe()).isEqualTo(ProbeOutcome.UNKNOWN);
            assertThat(result.response()).isEqualTo(future);
        }
    }

    @Test
    void missingOrContradictoryEvidenceCannotProveStop() throws IOException {
        var stopped = otelExit(3, ProbeStatus.STOPPED);
        for (var reply : List.of(stopped.toBuilder().clearExitCode().build(), stopped.toBuilder().clearExecutionStatus().build(),
                stopped.toBuilder().clearReasonCode().build(), stopped.toBuilder().clearProbeStatus().build(),
                stopped.toBuilder().setExecutionStatus(ExecutionStatus.TIMED_OUT).build(),
                stopped.toBuilder().setExecutionStatus(ExecutionStatus.START_FAILED).build(),
                stopped.toBuilder().setReasonCode(ReasonCode.NO_CONTRACT).build(),
                stopped.toBuilder().setExecResult(true).build(), otelExit(3, ProbeStatus.PROBE_UNKNOWN),
                otelExit(3, ProbeStatus.RUNNING), otelExit(0, ProbeStatus.STOPPED),
                otelExit(1, ProbeStatus.STOPPED), otelExit(4, ProbeStatus.STOPPED), otelExit(42, ProbeStatus.STOPPED))) {
            assertThat(receive(reply).probe()).as(reply.toString()).isEqualTo(ProbeOutcome.UNKNOWN);
        }
        for (var request : List.of(STATUS.toBuilder().addCommands("extra").build(),
                STATUS.toBuilder().setCommands(0, "other/control.sh").build(),
                STATUS.toBuilder().setCommandLine("exit 3").build())) {
            assertThat(RpcCallOutcome.received(request, stopped).probe()).isEqualTo(ProbeOutcome.UNKNOWN);
        }
    }

    private static RpcCallOutcome receive(ExecResultPb reply) throws IOException {
        return RpcCallOutcome.received(STATUS, ExecResultPb.parseFrom(reply.toByteArray()));
    }
}
