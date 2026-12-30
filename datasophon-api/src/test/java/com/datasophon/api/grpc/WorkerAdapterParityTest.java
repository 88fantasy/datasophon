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
import static com.datasophon.api.grpc.CommandReplyFixtures.failure;
import static com.datasophon.api.grpc.CommandReplyFixtures.otelExit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.datasophon.api.grpc.CommandDispatchStore.Attempt;
import com.datasophon.api.grpc.CommandDispatchStore.Outcome;
import com.datasophon.api.grpc.CommandDispatchStore.Pending;
import com.datasophon.api.master.transport.DsCommandDispatchContext;
import com.datasophon.api.master.transport.GrpcWorkerCallAdapter;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.common.command.ExecuteCmdCommand;
import com.datasophon.common.command.FileOperateCommand;
import com.datasophon.common.command.GenerateServiceConfigCommand;
import com.datasophon.common.command.InstallServiceRoleCommand;
import com.datasophon.common.command.ServiceRoleOperateCommand;
import com.datasophon.common.model.DsCommandIdentity;
import com.datasophon.common.model.Generators;
import com.datasophon.common.model.ServiceConfig;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.common.utils.ProbeOutcome;
import com.datasophon.grpc.api.CommandReceiptReply;
import com.datasophon.grpc.api.CommandReceiptRequest;
import com.datasophon.grpc.api.ExecResultPb;
import com.datasophon.grpc.api.ExecResultPb.ExecutionStatus;
import com.datasophon.grpc.api.ExecResultPb.ProbeStatus;
import com.datasophon.grpc.api.ExecResultPb.ReasonCode;
import com.datasophon.grpc.api.InstallInspectionReply;
import com.datasophon.grpc.api.InstallInspectionRequest;
import com.datasophon.grpc.api.RestartInspectionReply;
import com.datasophon.grpc.api.RestartInspectionRequest;
import com.datasophon.grpc.api.ServiceUpgradeOperation;
import com.datasophon.grpc.api.ServiceUpgradeReply;
import com.datasophon.grpc.api.ServiceUpgradeRequest;
import com.datasophon.grpc.api.ServiceUpgradeResult;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.grpc.Context;
import io.grpc.ForwardingServerCallListener;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;

class WorkerAdapterParityTest {

    private static final String HOST = "node-a";
    private static final DsCommandIdentity OWNER = new DsCommandIdentity(5, 17, "upgrade", "owner");
    private static final Attempt ATTEMPT = new Attempt("logical-command", "attempt");
    private static final ExecResultPb OK = ExecResultPb.newBuilder().setExecResult(true).setExecOut("done").setExecErrOut("warning").build();

    private final CommandDispatchStore store = mock(CommandDispatchStore.class);
    private final List<Call> calls = new ArrayList<>();
    private Status receiptFailure;
    private final WorkerCommandClientTest.FakeWorkerCommandService worker = new WorkerCommandClientTest.FakeWorkerCommandService() {
        @Override
        public void inspectRoleRestart(RestartInspectionRequest request, StreamObserver<RestartInspectionReply> observer) {
            observer.onNext(RestartInspectionReply.newBuilder().setIdentity(request).setSupported(true).build());
            observer.onCompleted();
        }

        @Override
        public void inspectRoleInstall(InstallInspectionRequest request, StreamObserver<InstallInspectionReply> observer) {
            observer.onNext(InstallInspectionReply.newBuilder().setIdentity(request).setFilesMatch(false).build());
            observer.onCompleted();
        }

        @Override
        public void queryCommandReceipt(CommandReceiptRequest request, StreamObserver<CommandReceiptReply> observer) {
            if (receiptFailure != null) {
                observer.onError(receiptFailure.asRuntimeException());
                return;
            }
            observer.onNext(CommandReceiptReply.newBuilder().setStatus(CommandReceiptReply.Status.COMPLETED).setSucceeded(false).build());
            observer.onCompleted();
        }
    };

    private Server server;
    private WorkerCommandClient client;
    private WorkerCallAdapter adapter;

    private record Call(String host, String method, long deadlineSeconds, Object request) {
    }

    // Record what reaches the same in-process Worker, including each attempted RPC on failure.
    private class Recorder implements ServerInterceptor {
        @Override
        public <Req, Resp> ServerCall.Listener<Req> interceptCall(ServerCall<Req, Resp> call, Metadata headers,
                                                                  ServerCallHandler<Req, Resp> next) {
            long remaining = Context.current().getDeadline().timeRemaining(TimeUnit.NANOSECONDS);
            long seconds = Math.ceilDiv(remaining, TimeUnit.SECONDS.toNanos(1));
            return new ForwardingServerCallListener.SimpleForwardingServerCallListener<>(next.startCall(call, headers)) {
                @Override
                public void onMessage(Req request) {
                    calls.add(new Call(call.getAuthority(), call.getMethodDescriptor().getBareMethodName(), seconds, request));
                    super.onMessage(request);
                }
            };
        }
    }

    @BeforeEach
    void startWorker() throws IOException {
        String name = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(name).directExecutor().intercept(new Recorder()).addService(worker).build().start();
        WorkerRegistry registry = new WorkerRegistry(event -> {
        });
        registry.register(new WorkerEndpoint(HOST, "", 18082, "test", 5));
        // Keep generated IDs deterministic so the entire configuration request can be compared.
        when(store.prepare(any(), any())).thenAnswer(invocation -> new Pending(ATTEMPT, invocation.getArgument(0)));
        when(store.claim(ATTEMPT)).thenReturn(true);
        client = new WorkerCommandClient(registry, new ObjectMapper(), store) {
            @Override
            protected ManagedChannel buildChannel(String hostname, int port) {
                return InProcessChannelBuilder.forName(name).overrideAuthority(hostname).directExecutor().build();
            }
        };
        adapter = new GrpcWorkerCallAdapter(client);
        worker.pingResponse = OK;
        worker.getLogResponse = OK;
        worker.executeCmdResponse = OK;
        worker.fileOperateResponse = OK;
        worker.serviceRoleResponse = OK;
        worker.serviceUpgradeReply = ServiceUpgradeReply.newBuilder().setResult(ServiceUpgradeResult.NODE_PREPARED)
                .setCommandId(OWNER.commandId()).setUpgradeId(OWNER.upgradeId()).build();
    }

    @AfterEach
    void stopWorker() throws InterruptedException {
        client.destroy();
        server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    private <T> T compare(String method, long seconds, Supplier<T> direct, Supplier<T> adapted) {
        calls.clear();
        T expected = direct.get();
        assertThat(calls).as("direct %s", method).hasSize(1);
        Call original = calls.getFirst();
        assertThat(original.host()).isEqualTo(HOST);
        assertThat(original.method()).isEqualTo(method);
        assertThat(original.deadlineSeconds()).isEqualTo(seconds);
        calls.clear();
        T actual = adapted.get();
        assertThat(calls).as("adapter %s", method).containsExactly(original);
        if (expected instanceof ExecResult) {
            assertThat(actual).usingRecursiveComparison().isEqualTo(expected);
        } else {
            assertThat(actual).isEqualTo(expected);
        }
        return actual;
    }

    @Test
    void defaultAndShortPingsAndLogPaths() {
        compare("Ping", 30, () -> client.ping(HOST), () -> adapter.ping(HOST));
        compare("Ping", 3, () -> client.ping(HOST, 3), () -> adapter.ping(HOST, 3));
        compare("GetLog", 30, () -> client.getLog(HOST, "logs/role.log", "/opt/ds"),
                () -> adapter.getLog(HOST, "logs/role.log", "/opt/ds"));
    }

    @Test
    void inspectionRetainsTheFullProbeContract() {
        worker.executeCmdResponse = otelExit(3, ProbeStatus.STOPPED);
        RpcCallOutcome outcome = compareProbe();
        assertThat(outcome.probe()).isEqualTo(ProbeOutcome.STOPPED);
        assertThat(outcome.state()).isEqualTo(RpcCallOutcome.State.EXITED);
        assertThat(outcome.response()).isEqualTo(worker.executeCmdResponse);
    }

    @ParameterizedTest
    @EnumSource(value = ReasonCode.class, names = {"WORKER_OVERLOADED", "INVALID_COMMAND"})
    void rejectionRetainsItsReasonWithoutRetry(ReasonCode reason) {
        worker.executeCmdResponse = failure(ExecutionStatus.REJECTED, reason);
        RpcCallOutcome outcome = compareProbe();
        assertThat(outcome.state()).isEqualTo(RpcCallOutcome.State.REJECTED);
        assertThat(outcome.response().getReasonCode()).isEqualTo(reason);
        assertThat(outcome.probe()).isEqualTo(ProbeOutcome.UNKNOWN);
    }

    @ParameterizedTest
    @EnumSource(value = Status.Code.class, names = {"DEADLINE_EXCEEDED", "UNAVAILABLE"})
    void transportFailureStaysUnknownWithoutRetry(Status.Code code) {
        worker.commandHandler = observer -> observer.onError(code.toStatus().asRuntimeException());
        RpcCallOutcome outcome = compareProbe();
        assertThat(outcome.state()).isEqualTo(RpcCallOutcome.State.UNKNOWN);
        assertThat(outcome.transportCode()).isEqualTo(code);
        assertThat(outcome.response()).isNull();
    }

    private RpcCallOutcome compareProbe() {
        return compare("ExecuteCmd", 30, () -> client.executeCmdOutcome(HOST, OTEL_STATUS, 30),
                () -> adapter.executeCmdOutcome(HOST, OTEL_STATUS, 30));
    }

    @ParameterizedTest(name = "invalid argument {index}")
    @ValueSource(strings = {"", "embedded\0nul", "\uD800"})
    void invalidOrUnencodableArgumentsReachTheClientOnceButNeverTheWorker(String argument) {
        List<String> commands = List.of(argument);
        RpcCallOutcome direct = client.executeCmdOutcome(HOST, commands, 30);
        WorkerCommandClient counted = spy(client);
        RpcCallOutcome result = new GrpcWorkerCallAdapter(counted).executeCmdOutcome(HOST, commands, 30);
        assertThat(result).isEqualTo(direct);
        assertThat(result.state()).isEqualTo(RpcCallOutcome.State.NOT_SENT);
        assertThat(result.localFailure()).isEqualTo(RpcCallOutcome.LocalFailure.INVALID_REQUEST);
        verify(counted).executeCmdOutcome(HOST, commands, 30);
        verifyNoMoreInteractions(counted);
        assertThat(calls).isEmpty();
    }

    @Test
    void fanOutFileRefreshAndStrategyCommandsPreserveTheirWireForms() {
        FileOperateCommand file = new FileOperateCommand();
        file.setPath("/opt/hadoop/etc/hadoop/whitelist");
        file.setLines(new TreeSet<>(List.of("node-b", "node-c")));
        compare("OperateFile", 180, () -> client.operateFile(HOST, file), () -> adapter.operateFile(HOST, file));
        List<String> refresh = List.of("/opt/hadoop/bin/hdfs", "dfsadmin", "-refreshNodes");
        compare("ExecuteCmd", 90, () -> client.executeCmd(HOST, refresh), () -> adapter.executeCmd(HOST, refresh));
        String line = "hdfs haadmin -getServiceState nn1";
        compare("ExecuteCmd", 90, () -> client.executeCmdLine(HOST, line), () -> adapter.executeCmdLine(HOST, line));
        ExecuteCmdCommand command = new ExecuteCmdCommand();
        command.setCommands(refresh);
        compare("ExecuteCmd", 90, () -> client.executeCmd(HOST, refresh), () -> adapter.executeCmd(HOST, command));
        command.setCommandLine(line);
        compare("ExecuteCmd", 90, () -> client.executeCmdLine(HOST, line), () -> adapter.executeCmd(HOST, command));
    }

    @Test
    void restartInspectionUsesIndependentReadOnlyRpc() {
        var request = RestartInspectionRequest.newBuilder().setPreflight(true).build();
        var reply = compare("InspectRoleRestart", 5, () -> client.inspectRoleRestart(HOST, request), () -> adapter.inspectRoleRestart(HOST, request));
        assertThat(reply.getIdentity()).isEqualTo(request);
        assertThat(reply.getSupported()).isTrue();
    }

    @Test
    void ordinaryInstallInspectionUsesIndependentReadOnlyRpc() {
        var request = InstallInspectionRequest.newBuilder().setInstall(CommandReceiptRequest.newBuilder()
                .setLogicalCommandId(ATTEMPT.commandId()).setAttemptId(ATTEMPT.attemptId()).setPayloadDigest("a".repeat(64))).build();
        var reply = compare("InspectRoleInstall", 5, () -> client.inspectRoleInstall(HOST, request), () -> adapter.inspectRoleInstall(HOST, request));
        assertThat(reply.getIdentity()).isEqualTo(request);
        assertThat(reply.hasFilesMatch()).isTrue();
        assertThat(reply.getFilesMatch()).isFalse();
    }

    @Test
    void receiptPreservesExplicitFailureAndExposesRpcTimeoutToReconciliation() {
        var request = CommandReceiptRequest.newBuilder().setLogicalCommandId(ATTEMPT.commandId())
                .setAttemptId(ATTEMPT.attemptId()).setPayloadDigest("a".repeat(64)).build();
        var reply = compare("QueryCommandReceipt", 5, () -> client.probeReceipt(HOST, request), () -> adapter.probeReceipt(HOST, request));
        assertThat(reply.hasSucceeded()).isTrue();
        assertThat(reply.getSucceeded()).isFalse();
        receiptFailure = Status.DEADLINE_EXCEEDED;
        var code = compare("QueryCommandReceipt", 5,
                () -> assertThrows(StatusRuntimeException.class, () -> client.probeReceipt(HOST, request)).getStatus().getCode(),
                () -> assertThrows(StatusRuntimeException.class, () -> adapter.probeReceipt(HOST, request)).getStatus().getCode());
        assertThat(code).isEqualTo(Status.Code.DEADLINE_EXCEEDED);
    }

    @Test
    void roleMutationsAttachTheOwnerButReadOnlyStatusDoesNot() {
        DsCommandDispatchContext.run(OWNER, () -> {
            compare("StartServiceRole", 180, () -> client.startServiceRole(HOST, role(OWNER)),
                    () -> adapter.startServiceRole(HOST, role(null)));
            compare("StopServiceRole", 180, () -> client.stopServiceRole(HOST, role(OWNER)),
                    () -> adapter.stopServiceRole(HOST, role(null)));
            compare("RestartServiceRole", 180, () -> client.restartServiceRole(HOST, role(OWNER)),
                    () -> adapter.restartServiceRole(HOST, role(null)));
            compare("ServiceRoleStatus", 180, () -> client.serviceRoleStatus(HOST, role(null)),
                    () -> adapter.serviceRoleStatus(HOST, role(null)));
        });
    }

    @Test
    void installAndConfigurationPreservePayloadOwnerAndAttempt() {
        compare("InstallServiceRole", 900, () -> client.installServiceRole(HOST, install(false)),
                () -> adapter.installServiceRole(HOST, install(false)));
        DsCommandDispatchContext.run(OWNER, () -> {
            var original = install(true);
            original.setDsCommandIdentity(OWNER);
            compare("InstallServiceRole", 900, () -> client.installServiceRole(HOST, original),
                    () -> adapter.installServiceRole(HOST, install(true)));
            compare("InspectServiceInstall", 30, () -> client.inspectServiceInstall(HOST, config(OWNER)),
                    () -> adapter.inspectServiceInstall(HOST, config(null)));
            compare("ConfigureServiceRole", 180, () -> client.configureServiceRole(HOST, config(OWNER)),
                    () -> adapter.configureServiceRole(HOST, config(null)));
        });
        var request = worker.lastServiceRoleRequest;
        assertThat(request.getServiceRoleName()).isEqualTo("MasterServer");
        assertThat(request.getJsonPayload()).contains(OWNER.commandId());
        assertThat(request.getConfigMapJson()).contains("sample.properties", "sample.key", "sample-value");
        assertThat(request.getLogicalCommandId()).isEqualTo(ATTEMPT.commandId());
        assertThat(request.getAttemptId()).isEqualTo(ATTEMPT.attemptId());
        assertThat(request.getPayloadDigest()).hasSize(64);
        verify(store, times(2)).finish(ATTEMPT, Outcome.SUCCEEDED);
    }

    @Test
    void rejectedConfigurationIsRecordedOncePerDispatch() {
        worker.serviceRoleResponse = failure(ExecutionStatus.REJECTED, ReasonCode.WORKER_OVERLOADED);
        ExecResult result = compare("ConfigureServiceRole", 180, () -> client.configureServiceRole(HOST, config(null)),
                () -> adapter.configureServiceRole(HOST, config(null)));
        assertThat(result.getExecOut()).contains("REJECTED");
        verify(store, times(2)).finish(ATTEMPT, Outcome.REJECTED);
    }

    @ParameterizedTest
    @EnumSource(value = ServiceUpgradeOperation.class, names = {"PREPARE_NODE", "INITIALIZE_SCHEMA", "MIGRATE_SCHEMA"})
    void upgradeUsesCallerDeadlineOrTheSchemaBudgetAndAddsTheDagOwner(ServiceUpgradeOperation operation) {
        boolean schema = operation != ServiceUpgradeOperation.PREPARE_NODE;
        var request = upgrade(operation).setMigrationTimeoutSeconds(schema ? 1000 : 0).build();
        var original = request.toBuilder().setCommandId(OWNER.commandId()).build();
        long deadline = schema ? 900 : 60;
        DsCommandDispatchContext.run(OWNER, () -> compare("ExecuteServiceUpgrade", schema ? 1120 : 60,
                () -> client.executeServiceUpgrade(HOST, original, deadline),
                () -> adapter.executeServiceUpgrade(HOST, request, deadline)));
    }

    @Test
    void recoveryAttachesItsOwnCommandAndPreservesExplicitRevocation() {
        DsCommandIdentity recovery = new DsCommandIdentity(5, 17, OWNER.upgradeId(), "recovery");
        var restore = upgrade(ServiceUpgradeOperation.RESTORE_NODE).build();
        var original = restore.toBuilder().setCommandId(recovery.commandId()).build();
        var revoke = upgrade(ServiceUpgradeOperation.REVOKE_COMMAND).setCommandId(OWNER.commandId()).build();
        DsCommandDispatchContext.runRecovery(recovery, () -> {
            compare("ExecuteServiceUpgrade", 60, () -> client.executeServiceUpgrade(HOST, original, 60),
                    () -> adapter.executeServiceUpgrade(HOST, restore, 60));
            compare("ExecuteServiceUpgrade", 30, () -> client.executeServiceUpgrade(HOST, revoke, 30),
                    () -> adapter.executeServiceUpgrade(HOST, revoke, 30));
        });
    }

    private static ServiceUpgradeRequest.Builder upgrade(ServiceUpgradeOperation operation) {
        return ServiceUpgradeRequest.newBuilder().setOperation(operation).setServiceName("DS")
                .setClusterId(OWNER.clusterId()).setServiceInstanceId(OWNER.serviceInstanceId()).setUpgradeId(OWNER.upgradeId());
    }

    private static ServiceRoleOperateCommand role(DsCommandIdentity owner) {
        var command = new ServiceRoleOperateCommand();
        command.setClusterId(OWNER.clusterId());
        command.setServiceName("DS");
        command.setServiceRoleName("MasterServer");
        command.setServiceRoleInstanceId(23);
        command.setDsCommandIdentity(owner);
        return command;
    }

    private static InstallServiceRoleCommand install(boolean upgrading) {
        var command = new InstallServiceRoleCommand();
        command.setClusterId(OWNER.clusterId());
        command.setServiceName("DS");
        command.setServiceRoleName("MasterServer");
        command.setCofigFileMap(files());
        if (upgrading) {
            command.setUpgradeId(OWNER.upgradeId());
        }
        return command;
    }

    private static GenerateServiceConfigCommand config(DsCommandIdentity owner) {
        var command = new GenerateServiceConfigCommand();
        command.setClusterId(OWNER.clusterId());
        command.setServiceInstanceId(OWNER.serviceInstanceId());
        command.setServiceName("DS");
        command.setServiceRoleName("MasterServer");
        command.setCofigFileMap(files());
        command.setDsCommandIdentity(owner);
        return command;
    }

    private static Map<Generators, List<ServiceConfig>> files() {
        var generator = new Generators();
        generator.setFilename("sample.properties");
        var config = new ServiceConfig();
        config.setName("sample.key");
        config.setValue("sample-value");
        return Map.of(generator, List.of(config));
    }
}
