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

import com.datasophon.grpc.api.ExecResultPb;
import com.datasophon.grpc.api.ExecResultPb.ExecutionStatus;
import com.datasophon.grpc.api.ExecResultPb.ProbeStatus;
import com.datasophon.grpc.api.ExecResultPb.ReasonCode;
import com.datasophon.grpc.api.ExecuteCmdRequest;

import java.io.IOException;
import java.util.List;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.DescriptorValidationException;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.DynamicMessage;

/** 巡检与命令恢复测试共用。旧消息的描述符独立声明，不依赖当前 ExecResultPb 生成器。 */
public final class CommandReplyFixtures {

    public static final List<String> OTEL_STATUS = List.of("otelcollector/control.sh", "status");
    public static final String SAME_ERROR = "same";
    private static final Descriptor LEGACY = legacyDescriptor();

    private CommandReplyFixtures() {
    }

    private static Descriptor legacyDescriptor() {
        var message = DescriptorProto.newBuilder().setName("ExecResultPb")
                .addField(field(1, "exec_result", FieldDescriptorProto.Type.TYPE_BOOL))
                .addField(field(2, "exec_out", FieldDescriptorProto.Type.TYPE_STRING))
                .addField(field(3, "exec_err_out", FieldDescriptorProto.Type.TYPE_STRING));
        var file = FileDescriptorProto.newBuilder().setName("legacy.proto").setSyntax("proto3").addMessageType(message).build();
        try {
            return FileDescriptor.buildFrom(file, new FileDescriptor[0]).getMessageTypes().getFirst();
        } catch (DescriptorValidationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static FieldDescriptorProto field(int number, String name, FieldDescriptorProto.Type type) {
        return FieldDescriptorProto.newBuilder().setNumber(number).setName(name).setType(type).build();
    }

    public static ExecResultPb legacy(boolean success, String out, String err) throws IOException {
        var old = DynamicMessage.newBuilder(LEGACY)
                .setField(LEGACY.findFieldByNumber(1), success)
                .setField(LEGACY.findFieldByNumber(2), out)
                .setField(LEGACY.findFieldByNumber(3), err).build();
        return ExecResultPb.parseFrom(old.toByteArray());
    }

    public static DynamicMessage readAsLegacy(ExecResultPb reply) throws IOException {
        return DynamicMessage.parseFrom(LEGACY, reply.toByteArray());
    }

    public static ExecResultPb failure(ExecutionStatus status, ReasonCode reason) {
        return ExecResultPb.newBuilder().setExecOut(SAME_ERROR).setExecErrOut(SAME_ERROR)
                .setExecutionStatus(status).setReasonCode(reason).setProbeStatus(ProbeStatus.PROBE_UNKNOWN).build();
    }

    public static RpcCallOutcome statusOutcome(ExecResultPb reply) {
        return RpcCallOutcome.received(ExecuteCmdRequest.newBuilder().addAllCommands(OTEL_STATUS).build(), reply);
    }

    public static ExecResultPb noContractExit(int code) {
        return ExecResultPb.newBuilder().setExecResult(code == 0).setExecutionStatus(ExecutionStatus.EXITED)
                .setExitCode(code).setProbeStatus(ProbeStatus.PROBE_UNKNOWN).setReasonCode(ReasonCode.NO_CONTRACT).build();
    }

    public static ExecResultPb otelExit(int code, ProbeStatus probe) {
        return ExecResultPb.newBuilder().setExecResult(code == 0).setExecOut(SAME_ERROR).setExecErrOut(SAME_ERROR)
                .setExecutionStatus(ExecutionStatus.EXITED).setExitCode(code).setProbeStatus(probe)
                .setReasonCode(ReasonCode.OTELCOLLECTOR_0_157_0_STATUS).build();
    }
}
