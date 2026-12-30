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
import static com.datasophon.api.grpc.CommandReplyFixtures.SAME_ERROR;
import static com.datasophon.api.grpc.CommandReplyFixtures.failure;
import static com.datasophon.api.grpc.CommandReplyFixtures.otelExit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datasophon.api.master.recovery.CommandSteps;
import com.datasophon.common.command.FileOperateCommand;
import com.datasophon.common.command.GenerateServiceConfigCommand;
import com.datasophon.common.command.InstallServiceRoleCommand;
import com.datasophon.common.command.OtelInstall;
import com.datasophon.common.command.ServiceRoleOperateCommand;
import com.datasophon.common.command.remote.CreateUnixGroupCommand;
import com.datasophon.common.command.remote.CreateUnixUserCommand;
import com.datasophon.common.command.remote.DelUnixGroupCommand;
import com.datasophon.common.command.remote.DelUnixUserCommand;
import com.datasophon.common.enums.HookType;
import com.datasophon.common.enums.ServiceRoleType;
import com.datasophon.common.model.ConfigFileEntry;
import com.datasophon.common.model.DsCommandIdentity;
import com.datasophon.common.model.Generators;
import com.datasophon.common.model.HookConfig;
import com.datasophon.common.model.ServiceConfig;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.common.utils.ProbeOutcome;
import com.datasophon.grpc.api.CommandReceiptReply;
import com.datasophon.grpc.api.CommandReceiptRequest;
import com.datasophon.grpc.api.ExecResultPb;
import com.datasophon.grpc.api.ExecResultPb.ExecutionStatus;
import com.datasophon.grpc.api.ExecResultPb.ProbeStatus;
import com.datasophon.grpc.api.ExecResultPb.ReasonCode;
import com.datasophon.grpc.api.ExecuteCmdRequest;
import com.datasophon.grpc.api.FileOperateRequest;
import com.datasophon.grpc.api.GetLogRequest;
import com.datasophon.grpc.api.PingRequest;
import com.datasophon.grpc.api.ServiceNodeKind;
import com.datasophon.grpc.api.ServiceRoleRequest;
import com.datasophon.grpc.api.ServiceUpgradeOperation;
import com.datasophon.grpc.api.ServiceUpgradeReply;
import com.datasophon.grpc.api.ServiceUpgradeRequest;
import com.datasophon.grpc.api.ServiceUpgradeResult;
import com.datasophon.grpc.api.UnixGroupRequest;
import com.datasophon.grpc.api.UnixUserRequest;
import com.datasophon.grpc.api.WorkerCommandServiceGrpc;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.DescriptorProtos;
import com.google.protobuf.Descriptors;
import com.google.protobuf.DynamicMessage;

import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;

/**
 * WorkerCommandClient 单元测试（Phase 1 + Phase 2）。
 *
 * <p>通过 {@code grpc-inprocess} 启动一个假 Worker gRPC 服务端，
 * 用 {@link TestableWorkerCommandClient} 覆盖 {@code buildChannel()} 注入
 * in-process channel，无需真实 TCP 连接或外部进程。</p>
 *
 * <p>测试重点：</p>
 * <ul>
 *   <li>proto 请求字段是否按预期填充（commands vs commandLine 区分）</li>
 *   <li>响应正确映射为 {@link ExecResult}</li>
 *   <li>Worker 未注册时 client 返回 error 而非抛出异常</li>
 *   <li>Phase 2: cofigFileMap 序列化/反序列化正确性</li>
 * </ul>
 */
class WorkerCommandClientTest {

    private static final String SERVER_NAME = "test-worker-client";
    private static final String HOSTNAME = "worker-host";
    private static final DsCommandIdentity IDENTITY = new DsCommandIdentity(5, 17, "sample-upgrade", "sample-command");
    private static final String PACKAGE_SHA256 = "a".repeat(64);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final WorkerEndpoint registeredEndpoint = new WorkerEndpoint(HOSTNAME, "10.0.0.1", 18082, "x86_64", 1);
    private FakeWorkerCommandService fakeService;
    private Server inProcessServer;
    private ManagedChannel inProcessChannel;
    private WorkerCommandClient client;
    private WorkerRegistry registry;
    private CommandDispatchStore store;

    @BeforeEach
    void setUp() throws IOException {
        fakeService = new FakeWorkerCommandService();
        inProcessServer = InProcessServerBuilder.forName(SERVER_NAME)
                .directExecutor()
                .addService(fakeService)
                .build()
                .start();
        inProcessChannel = InProcessChannelBuilder.forName(SERVER_NAME)
                .directExecutor()
                .build();

        registry = mock(WorkerRegistry.class);
        when(registry.getEndpoint(HOSTNAME)).thenReturn(Optional.of(registeredEndpoint));

        store = mock(CommandDispatchStore.class);
        when(store.prepare(any(), any())).thenAnswer(invocation -> new CommandDispatchStore.Pending(
                new CommandDispatchStore.Attempt(UUID.randomUUID().toString(), UUID.randomUUID().toString()), invocation.getArgument(0)));
        when(store.claim(any())).thenReturn(true);
        client = new TestableWorkerCommandClient(registry, MAPPER, store, inProcessChannel);
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        client.destroy();
        inProcessChannel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        inProcessServer.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    // ─── Phase 1: ping ────────────────────────────────────────────────────────

    @Test
    @DisplayName("ping: 成功响应映射为 ExecResult{true, 'pong'}")
    void ping_mapsResponseToExecResult() {
        fakeService.pingResponse = ExecResultPb.newBuilder()
                .setExecResult(true).setExecOut("pong").build();

        ExecResult result = client.ping(HOSTNAME);

        assertThat(result.getExecResult()).isTrue();
        assertThat(result.getExecOut()).isEqualTo("pong");
    }

    @Test
    @DisplayName("ping: Worker 未注册 → 返回 error ExecResult（不抛异常）")
    void ping_workerNotRegistered_returnsErrorResult() {
        when(registry.getEndpoint(HOSTNAME)).thenReturn(Optional.empty());
        
        ExecResult result = client.ping(HOSTNAME);
        
        assertThat(result.getExecResult()).isFalse();
        assertThat(result.getExecOut()).contains("not registered");
    }

    // ─── Phase 1: executeCmd ─────────────────────────────────────────────────

    @Test
    void invalidArgumentsAndEncodingNeverReachTheWorker() {
        for (List<String> command : List.of(List.<String>of(), List.of(" "), List.of("echo", "\uD800"),
                List.of("echo", "\0"), java.util.Arrays.asList("echo", null))) {
            var invalid = client.executeCmdOutcome(HOSTNAME, command, 30);
            assertThat(invalid.state()).isEqualTo(RpcCallOutcome.State.NOT_SENT);
            assertThat(invalid.localFailure()).isEqualTo(RpcCallOutcome.LocalFailure.INVALID_REQUEST);
            assertThat(invalid.probe()).isEqualTo(ProbeOutcome.UNKNOWN);
        }
        assertThat(client.executeCmdOutcome(HOSTNAME, OTEL_STATUS, 0).state()).isEqualTo(RpcCallOutcome.State.NOT_SENT);
        assertThat(client.executeCmdLineOutcome(HOSTNAME, null).state()).isEqualTo(RpcCallOutcome.State.NOT_SENT);
        assertThat(fakeService.commandCalls).isZero();
    }

    @Test
    void anUnregisteredWorkerCannotReceiveCommandsEvenWithACachedChannel() {
        client.ping(HOSTNAME);
        when(registry.getEndpoint(HOSTNAME)).thenReturn(Optional.empty());
        var outcome = client.executeCmdOutcome(HOSTNAME, OTEL_STATUS, 30);
        assertThat(outcome.state()).isEqualTo(RpcCallOutcome.State.NOT_SENT);
        assertThat(outcome.localFailure()).isEqualTo(RpcCallOutcome.LocalFailure.WORKER_NOT_REGISTERED);
        assertThat(outcome.response()).isNull();
        assertThat(fakeService.commandCalls).isZero();
    }

    @Test
    void identicalErrorsAreClassifiedByDispatchAndProcessEvidence() {
        when(registry.getEndpoint("broken")).thenThrow(new IllegalStateException(SAME_ERROR));
        var unsent = client.executeCmdOutcome("broken", OTEL_STATUS, 30);
        assertThat(unsent.state()).isEqualTo(RpcCallOutcome.State.NOT_SENT);
        assertThat(unsent.localFailure()).isEqualTo(RpcCallOutcome.LocalFailure.CLIENT_SETUP_FAILED);
        assertThat(fakeService.commandCalls).isZero();

        var rejected = callWith(failure(ExecutionStatus.REJECTED, ReasonCode.INVALID_COMMAND));
        assertThat(rejected.state()).isEqualTo(RpcCallOutcome.State.REJECTED);
        assertThat(rejected.probe()).isEqualTo(ProbeOutcome.UNKNOWN);
        assertThat(fakeService.commandCalls).isOne();

        AtomicInteger effects = new AtomicInteger();
        fakeService.commandHandler = observer -> {
            effects.incrementAndGet();
            observer.onError(Status.UNAVAILABLE.withDescription(SAME_ERROR).asRuntimeException());
        };
        var lost = client.executeCmdOutcome(HOSTNAME, OTEL_STATUS, 30);
        assertThat(effects.get()).isOne();
        assertThat(lost.state()).isEqualTo(RpcCallOutcome.State.UNKNOWN);
        assertThat(lost.transportCode()).isEqualTo(Status.Code.UNAVAILABLE);
        assertThat(lost.response()).isNull();
        assertThat(lost.probe()).isEqualTo(ProbeOutcome.UNKNOWN);
        fakeService.commandHandler = null;

        var failed = callWith(failure(ExecutionStatus.START_FAILED, ReasonCode.PROCESS_START_FAILED));
        var timeout = callWith(failure(ExecutionStatus.TIMED_OUT, ReasonCode.PROCESS_TIMEOUT));
        assertThat(failed.state()).isEqualTo(RpcCallOutcome.State.START_FAILED);
        assertThat(timeout.state()).isEqualTo(RpcCallOutcome.State.TIMED_OUT);
        assertThat(failed.response().hasExitCode()).isFalse();
        assertThat(timeout.response().hasExitCode()).isFalse();
        var unknown = callWith(otelExit(42, ProbeStatus.PROBE_UNKNOWN));
        assertThat(unknown.state()).isEqualTo(RpcCallOutcome.State.EXITED);
        assertThat(unknown.response().getExitCode()).isEqualTo(42);
        for (var outcome : List.of(failed, timeout, unknown)) {
            assertThat(outcome.probe()).isEqualTo(ProbeOutcome.UNKNOWN);
        }
        var stopped = callWith(otelExit(3, ProbeStatus.STOPPED));
        assertThat(stopped.state()).isEqualTo(RpcCallOutcome.State.EXITED);
        assertThat(stopped.probe()).isEqualTo(ProbeOutcome.STOPPED);
        assertThat(stopped.response().getExitCode()).isEqualTo(3);
        assertThat(callWith(otelExit(0, ProbeStatus.RUNNING)).probe()).isEqualTo(ProbeOutcome.RUNNING);
    }

    @Test
    void onlyAnExplicitConsistentOverloadReplyProvesNonExecution() {
        var overload = failure(ExecutionStatus.REJECTED, ReasonCode.WORKER_OVERLOADED);
        var rejected = callWith(overload);
        assertThat(rejected.state()).isEqualTo(RpcCallOutcome.State.REJECTED);
        assertThat(rejected.probe()).isEqualTo(ProbeOutcome.UNKNOWN);
        assertThat(rejected.response().hasExitCode()).isFalse();
        for (var contradictory : List.of(overload.toBuilder().setExitCode(0).build(),
                overload.toBuilder().setExecResult(true).build(), overload.toBuilder().setProbeStatus(ProbeStatus.STOPPED).build(),
                overload.toBuilder().clearReasonCode().build(), overload.toBuilder().setExecutionStatus(ExecutionStatus.TIMED_OUT).build())) {
            assertThat(callWith(contradictory).state()).isEqualTo(RpcCallOutcome.State.UNKNOWN);
        }
        fakeService.commandHandler = observer -> observer.onError(Status.UNAVAILABLE.withDescription("WORKER_OVERLOADED").asRuntimeException());
        assertThat(client.executeCmdOutcome(HOSTNAME, OTEL_STATUS, 5).state()).isEqualTo(RpcCallOutcome.State.UNKNOWN);
        assertThat(fakeService.commandCalls).isEqualTo(7);
    }

    @Test
    void deadlineAfterDispatchLeavesOneUnconfirmedExecution() {
        var started = new AtomicInteger();
        fakeService.commandHandler = observer -> started.incrementAndGet();
        var result = client.executeCmdOutcome(HOSTNAME, OTEL_STATUS, 1);
        assertThat(result.state()).isEqualTo(RpcCallOutcome.State.UNKNOWN);
        assertThat(result.transportCode()).isEqualTo(Status.Code.DEADLINE_EXCEEDED);
        assertThat(result.response()).isNull();
        assertThat(started).hasValue(1);
    }

    @Test
    void configurationOverloadAndLostReplyFinishDifferentAttemptsWithoutReplay() {
        var command = new GenerateServiceConfigCommand();
        command.setServiceName("FIXTURE");
        command.setServiceRoleName("FixtureRole");
        command.setClusterId(5);
        command.setServiceInstanceId(17);
        command.setCofigFileMap(sampleConfig());
        fakeService.serviceRoleResponse = failure(ExecutionStatus.REJECTED, ReasonCode.WORKER_OVERLOADED);
        assertThat(client.configureServiceRole(HOSTNAME, command).getExecResult()).isFalse();
        verify(store).finish(lastAttempt(), CommandDispatchStore.Outcome.REJECTED);
        fakeService.failNextServiceRoleCall = true;
        assertThat(client.configureServiceRole(HOSTNAME, command).getExecResult()).isFalse();
        verify(store).finish(lastAttempt(), CommandDispatchStore.Outcome.UNKNOWN);
        assertThat(fakeService.serviceRoleRequests).hasSize(2);
    }

    private CommandDispatchStore.Attempt lastAttempt() {
        var request = fakeService.lastServiceRoleRequest;
        return new CommandDispatchStore.Attempt(request.getLogicalCommandId(), request.getAttemptId());
    }

    @Test
    void grpcErrorsAloneNeverProveRejectionOrStop() {
        for (var status : List.of(Status.CANCELLED, Status.INVALID_ARGUMENT, Status.RESOURCE_EXHAUSTED, Status.DEADLINE_EXCEEDED)) {
            fakeService.commandHandler = observer -> observer.onError(status.withDescription(SAME_ERROR).asRuntimeException());
            var result = client.executeCmdOutcome(HOSTNAME, OTEL_STATUS, 30);
            assertThat(result.state()).isEqualTo(RpcCallOutcome.State.UNKNOWN);
            assertThat(result.probe()).isEqualTo(ProbeOutcome.UNKNOWN);
            assertThat(result.transportCode()).isEqualTo(status.getCode());
        }
        assertThat(fakeService.commandCalls).isEqualTo(4);
    }

    @Test
    void inProcessRpcPreservesOldMessagesAndFutureEnums() throws IOException {
        for (var reply : List.of(CommandReplyFixtures.legacy(false, "", ""),
                CommandReplyFixtures.legacy(false, SAME_ERROR, SAME_ERROR),
                otelExit(3, ProbeStatus.STOPPED).toBuilder().setProbeStatusValue(99).build())) {
            var result = callWith(reply);
            assertThat(result.state()).isEqualTo(RpcCallOutcome.State.UNKNOWN);
            assertThat(result.probe()).isEqualTo(ProbeOutcome.UNKNOWN);
            assertThat(result.response()).isEqualTo(reply);
            var legacy = client.executeCmd(HOSTNAME, OTEL_STATUS);
            assertThat(legacy.getExecResult()).isFalse();
            assertThat(legacy.getExecOut()).isEqualTo(reply.getExecOut());
            assertThat(legacy.getExecErrOut()).isEqualTo(reply.getExecErrOut());
        }
    }

    private RpcCallOutcome callWith(ExecResultPb reply) {
        fakeService.executeCmdResponse = reply;
        return client.executeCmdOutcome(HOSTNAME, OTEL_STATUS, 30);
    }

    @Test
    @DisplayName("executeCmd: 命令列表模式 → proto.commands 填充，commandLine 为空")
    void executeCmd_sendsCommandsListAndMapsResponse() {
        fakeService.serviceRoleResponse = ExecResultPb.newBuilder()
                .setExecResult(true).setExecOut("done").build();
        fakeService.executeCmdResponse = ExecResultPb.newBuilder()
                .setExecResult(true).setExecOut("done").build();

        ExecResult result = client.executeCmd(HOSTNAME,
                List.of("yarn", "rmadmin", "-refreshQueues"));

        assertThat(result.getExecResult()).isTrue();
        assertThat(result.getExecOut()).isEqualTo("done");
        assertThat(fakeService.lastExecuteCmdRequest.getCommandsList())
                .containsExactly("yarn", "rmadmin", "-refreshQueues");
        assertThat(fakeService.lastExecuteCmdRequest.getCommandLine()).isEmpty();
    }

    @Test
    @DisplayName("executeCmdLine: 单行命令模式 → proto.commandLine 填充，commands 为空")
    void executeCmdLine_sendsCommandLineAndMapsResponse() {
        fakeService.executeCmdResponse = ExecResultPb.newBuilder()
                .setExecResult(true).setExecOut("active").build();

        ExecResult result = client.executeCmdLine(HOSTNAME,
                "hdfs haadmin -getServiceState nn1");

        assertThat(result.getExecResult()).isTrue();
        assertThat(result.getExecOut()).isEqualTo("active");
        assertThat(fakeService.lastExecuteCmdRequest.getCommandLine())
                .isEqualTo("hdfs haadmin -getServiceState nn1");
        assertThat(fakeService.lastExecuteCmdRequest.getCommandsList()).isEmpty();
    }

    // ─── Phase 1: getLog ─────────────────────────────────────────────────────

    @Test
    @DisplayName("getLog: 正确填充 logFile + baseDir，返回日志内容")
    void getLog_sendsRequestFieldsAndMapsResponse() {
        fakeService.getLogResponse = ExecResultPb.newBuilder()
                .setExecResult(true).setExecOut("ERROR out of memory").build();

        ExecResult result = client.getLog(HOSTNAME,
                "logs/hdfs/NameNode.log", "/opt/datasophon/worker");

        assertThat(result.getExecResult()).isTrue();
        assertThat(result.getExecOut()).isEqualTo("ERROR out of memory");
        assertThat(fakeService.lastGetLogRequest.getLogFile())
                .isEqualTo("logs/hdfs/NameNode.log");
        assertThat(fakeService.lastGetLogRequest.getBaseDir())
                .isEqualTo("/opt/datasophon/worker");
    }

    // ─── Phase 2: 重复发送安装和配置命令 ──────────────────────────────────────

    private enum FirstCall {
        SUCCESS, UNAVAILABLE, NOT_REGISTERED
    }

    @ParameterizedTest
    @EnumSource(FirstCall.class)
    void installServiceRole_preservesConfigAcrossRepeatedCalls(FirstCall first) throws IOException {
        org.springframework.test.util.ReflectionTestUtils.setField(client, "upgradeInstallTimeoutSeconds", 1200L);
        InstallServiceRoleCommand cmd = new InstallServiceRoleCommand();
        cmd.setServiceName("DS");
        cmd.setServiceRoleName("MasterServer");
        cmd.setClusterId(IDENTITY.clusterId());
        cmd.setUpgradeId(IDENTITY.upgradeId());
        cmd.setExpectedPackageSha256(PACKAGE_SHA256);
        cmd.setDsCommandIdentity(IDENTITY);
        cmd.setCofigFileMap(sampleConfig());
        assertRepeatedCalls(first, () -> client.installServiceRole(HOSTNAME, cmd), cmd::getCofigFileMap, 1200L);
    }

    @ParameterizedTest
    @EnumSource(FirstCall.class)
    void configureServiceRole_preservesConfigAcrossRepeatedCalls(FirstCall first) throws IOException {
        ReflectionTestUtils.setField(client, "installTimeoutSeconds", 600L);
        GenerateServiceConfigCommand cmd = new GenerateServiceConfigCommand();
        cmd.setServiceName("DS");
        cmd.setServiceRoleName("MasterServer");
        cmd.setClusterId(IDENTITY.clusterId());
        cmd.setUpgradeId(IDENTITY.upgradeId());
        cmd.setExpectedPackageSha256(PACKAGE_SHA256);
        cmd.setDsCommandIdentity(IDENTITY);
        cmd.setCofigFileMap(sampleConfig());
        assertRepeatedCalls(first, () -> client.configureServiceRole(HOSTNAME, cmd), cmd::getCofigFileMap, 180L);
    }

    private static Map<Generators, List<ServiceConfig>> sampleConfig() {
        Generators generator = new Generators();
        generator.setFilename("sample.properties");
        generator.setOutputDirectory("sample-conf");
        ServiceConfig config = new ServiceConfig();
        config.setName("sample.key");
        config.setValue("sample-value");
        return Map.of(generator, List.of(config));
    }

    // Generators.equals 只比较文件名，用独立的 JSON 树保留配置和生成器的全部字段。
    private static JsonNode configSnapshot(Map<Generators, List<ServiceConfig>> config) {
        return MAPPER.valueToTree(ConfigFileEntry.fromMap(config));
    }

    private void assertRepeatedCalls(FirstCall first, Supplier<ExecResult> send,
                                     Supplier<Map<Generators, List<ServiceConfig>>> config, long timeoutSeconds) throws IOException {
        fakeService.serviceRoleResponse = ExecResultPb.newBuilder().setExecResult(true).build();
        fakeService.failNextServiceRoleCall = first == FirstCall.UNAVAILABLE;
        if (first == FirstCall.NOT_REGISTERED) {
            when(registry.getEndpoint(HOSTNAME)).thenReturn(Optional.empty()).thenReturn(Optional.of(registeredEndpoint));
        }
        var requests = fakeService.serviceRoleRequests;
        var original = config.get();
        JsonNode expected = configSnapshot(original);

        ExecResult result = send.get();
        assertThat(result.getExecResult()).isEqualTo(first == FirstCall.SUCCESS);
        if (first != FirstCall.SUCCESS) {
            assertThat(result.getExecOut()).contains(first == FirstCall.UNAVAILABLE ? "UNAVAILABLE" : "not registered");
        }
        int firstRequestCount = first == FirstCall.NOT_REGISTERED ? 0 : 1;
        assertThat(requests).hasSize(firstRequestCount);
        if (!requests.isEmpty()) {
            assertThat(fakeService.lastDeadlineSeconds).isBetween(timeoutSeconds - 5, timeoutSeconds);
            assertRequestConfig(requests.getFirst(), expected);
        }
        var afterFirst = config.get();
        JsonNode firstSnapshot = configSnapshot(afterFirst);

        assertThat(send.get().getExecResult()).isTrue();
        assertThat(requests).hasSize(firstRequestCount + 1);
        assertThat(fakeService.lastDeadlineSeconds).isBetween(timeoutSeconds - 5, timeoutSeconds);

        assertAll(
                () -> assertThat(afterFirst).as("首次发送后的原配置").isSameAs(original),
                () -> assertThat(firstSnapshot).isEqualTo(expected),
                () -> assertThat(config.get()).as("第二次发送后的原配置").isSameAs(original),
                () -> assertThat(configSnapshot(config.get())).isEqualTo(expected),
                () -> assertRequestConfig(requests.getLast(), expected));
        if (firstRequestCount == 1) {
            var latest = requests.getLast();
            var originalRequest = requests.getFirst();
            if (latest.hasLogicalCommandId()) {
                assertThat(latest.getAttemptId()).isNotEqualTo(originalRequest.getAttemptId());
                assertThat(latest.getLogicalCommandId()).isNotEqualTo(originalRequest.getLogicalCommandId());
                assertThat(latest.toBuilder().clearLogicalCommandId().clearAttemptId().build())
                        .isEqualTo(originalRequest.toBuilder().clearLogicalCommandId().clearAttemptId().build());
            } else {
                assertThat(latest).isEqualTo(originalRequest);
            }
        }
    }

    private static void assertRequestConfig(ServiceRoleRequest request, JsonNode expected) throws IOException {
        assertThat(request.getJsonPayload()).doesNotContain("cofigFileMap", "sample.properties", "sample-conf", "sample.key", "sample-value");
        JsonNode payload = MAPPER.readTree(request.getJsonPayload());
        assertThat(payload.path("upgradeId").asText()).isEqualTo(IDENTITY.upgradeId());
        assertThat(payload.path("expectedPackageSha256").asText()).isEqualTo(PACKAGE_SHA256);
        assertThat(MAPPER.treeToValue(payload.get("dsCommandIdentity"), DsCommandIdentity.class)).isEqualTo(IDENTITY);
        var decoded = decodeConfig(request);
        assertThat(decoded).as("Worker 解码 %s", request.getConfigMapJson()).hasSize(1);
        assertThat(configSnapshot(decoded)).isEqualTo(expected);
    }

    private static Map<Generators, List<ServiceConfig>> decodeConfig(ServiceRoleRequest request) throws IOException {
        List<ConfigFileEntry> entries = MAPPER.readValue(request.getConfigMapJson(), new TypeReference<>() {
        });
        return ConfigFileEntry.toMap(entries);
    }

    private static List<Map<Generators, List<ServiceConfig>>> emptyConfigMaps() {
        return List.of(Map.of(), new LinkedHashMap<>());
    }

    @ParameterizedTest
    @NullSource
    @MethodSource("emptyConfigMaps")
    void nullOrEmptyConfigKeepsItsOriginalForm(Map<Generators, List<ServiceConfig>> config) throws IOException {
        fakeService.serviceRoleResponse = ExecResultPb.newBuilder().setExecResult(true).build();
        InstallServiceRoleCommand install = new InstallServiceRoleCommand();
        install.setCofigFileMap(config);
        GenerateServiceConfigCommand configure = new GenerateServiceConfigCommand();
        configure.setClusterId(5);
        configure.setServiceInstanceId(17);
        configure.setServiceName("DS");
        configure.setServiceRoleName("MasterServer");
        configure.setCofigFileMap(config);

        assertThat(client.installServiceRole(HOSTNAME, install).getExecResult()).isTrue();
        assertThat(install.getCofigFileMap()).isSameAs(config);
        assertThat(client.configureServiceRole(HOSTNAME, configure).getExecResult()).isTrue();
        assertThat(configure.getCofigFileMap()).isSameAs(config);
        assertThat(config).isNullOrEmpty();
        assertThat(fakeService.serviceRoleRequests).hasSize(2);
        for (ServiceRoleRequest request : fakeService.serviceRoleRequests) {
            assertThat(request.getJsonPayload()).doesNotContain("cofigFileMap");
            assertThat(request.getConfigMapJson()).isEqualTo("[]");
            assertThat(decodeConfig(request)).isEmpty();
        }
    }

    // ─── Phase 2: installServiceRole ─────────────────────────────────────────

    @Test
    @DisplayName("installServiceRole: cofigFileMap 单独序列化并成功映射响应")
    void installServiceRole_serializedAndMapsResponse() throws Exception {
        fakeService.serviceRoleResponse = ExecResultPb.newBuilder()
                .setExecResult(true).setExecOut("installed").build();

        InstallServiceRoleCommand cmd = new InstallServiceRoleCommand();
        cmd.setServiceName("ZOOKEEPER");
        cmd.setServiceRoleName("zkserver");
        Generators generator = new Generators();
        generator.setFilename("zoo.cfg");
        ServiceConfig config = new ServiceConfig();
        config.setName("clientPort");
        config.setValue("2181");
        cmd.setCofigFileMap(java.util.Map.of(generator, List.of(config)));

        ExecResult result = client.installServiceRole(HOSTNAME, cmd);

        assertThat(result.getExecResult()).isTrue();
        assertThat(result.getExecOut()).isEqualTo("installed");
        assertThat(fakeService.lastServiceRoleRequest.getServiceName()).isEqualTo("ZOOKEEPER");
        assertThat(fakeService.lastServiceRoleRequest.getServiceRoleName()).isEqualTo("zkserver");
        // JSON payload 应包含服务名
        assertThat(fakeService.lastServiceRoleRequest.getJsonPayload()).contains("ZOOKEEPER");
        assertThat(fakeService.lastServiceRoleRequest.getJsonPayload()).doesNotContain("cofigFileMap");
        assertThat(fakeService.lastServiceRoleRequest.getJsonPayload()).doesNotContain("upgradeId");
        assertThat(fakeService.lastServiceRoleRequest.getJsonPayload()).doesNotContain("expectedPackageSha256");
        InstallServiceRoleCommand decoded = MAPPER.readValue(
                fakeService.lastServiceRoleRequest.getJsonPayload(), InstallServiceRoleCommand.class);
        assertThat(decoded.getCofigFileMap()).isNull();
        assertThat(decoded.getUpgradeId()).isNull();
        assertThat(decoded.getExpectedPackageSha256()).isNull();
        List<ConfigFileEntry> entries = MAPPER.readValue(
                fakeService.lastServiceRoleRequest.getConfigMapJson(),
                new TypeReference<List<ConfigFileEntry>>() {
                });
        assertThat(entries).singleElement().satisfies(entry -> {
            assertThat(entry.getGenerators().getFilename()).isEqualTo("zoo.cfg");
            assertThat(entry.getConfigs()).singleElement().extracting(ServiceConfig::getValue).isEqualTo("2181");
        });
    }

    @Test
    @DisplayName("DS 安装命令会传递尝试 ID 和 SHA-256，普通服务不携带 DS 字段")
    void installServiceRole_serializesDsOwnershipFields() throws Exception {
        fakeService.serviceRoleResponse = ExecResultPb.newBuilder()
                .setExecResult(true).setExecOut("installed").build();

        InstallServiceRoleCommand cmd = new InstallServiceRoleCommand();
        cmd.setServiceName("DS");
        cmd.setServiceRoleName("MasterServer");
        cmd.setUpgradeId("upgrade-123");
        cmd.setExpectedPackageSha256("a".repeat(64));

        ExecResult result = client.installServiceRole(HOSTNAME, cmd);

        assertThat(result.getExecResult()).isTrue();
        InstallServiceRoleCommand decoded = MAPPER.readValue(
                fakeService.lastServiceRoleRequest.getJsonPayload(), InstallServiceRoleCommand.class);
        assertThat(decoded.getUpgradeId()).isEqualTo("upgrade-123");
        assertThat(decoded.getExpectedPackageSha256()).isEqualTo("a".repeat(64));
    }

    @Test
    void ordinaryAndPinnedInstallsUseIndependentTimeouts() {
        InstallServiceRoleCommand ordinary = new InstallServiceRoleCommand();
        ordinary.setServiceName("ZOOKEEPER");
        assertInstallDeadline(ordinary, 900);
        ReflectionTestUtils.setField(client, "installTimeoutSeconds", 600L);
        assertInstallDeadline(ordinary, 600);

        InstallServiceRoleCommand pinned = new InstallServiceRoleCommand();
        pinned.setServiceName("ZOOKEEPER");
        pinned.setExpectedPackageSha256(PACKAGE_SHA256);
        assertInstallDeadline(pinned, 900);
        ReflectionTestUtils.setField(client, "upgradeInstallTimeoutSeconds", 1200L);
        assertInstallDeadline(pinned, 1200);

        InstallServiceRoleCommand owned = new InstallServiceRoleCommand();
        owned.setServiceName("OTELCOLLECTOR");
        owned.setUpgradeId("upgrade-timeout");
        assertInstallDeadline(owned, 1200);
        assertInstallDeadline(ordinary, 600);
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -5})
    void nonPositiveInstallTimeoutsFallBackToTheDefault(long invalid) {
        ReflectionTestUtils.setField(client, "installTimeoutSeconds", invalid);
        ReflectionTestUtils.setField(client, "upgradeInstallTimeoutSeconds", invalid);
        var command = new InstallServiceRoleCommand();
        assertInstallDeadline(command, 900);
        command.setUpgradeId("upgrade-timeout");
        assertInstallDeadline(command, 900);
    }

    @Test
    void pilotInstallUsesTheOrdinaryTimeoutEvenWithAPinnedPackage() {
        var command = new InstallServiceRoleCommand();
        command.setClusterId(5);
        command.setHostCommandId("role");
        command.setServiceName(OtelInstall.SERVICE);
        command.setServiceRoleName(OtelInstall.ROLE);
        command.setServiceRoleType(ServiceRoleType.WORKER);
        command.setPackageName(OtelInstall.PACKAGE);
        command.setDecompressPackageName(OtelInstall.DIRECTORY);
        command.setCreateDecompressDir(true);
        command.setExpectedPackageSha256(PACKAGE_SHA256);
        command.setInstallTarget(new OtelInstall(714, HOSTNAME, OtelInstall.VERSION, "c".repeat(64)));
        var hook = new HookConfig();
        hook.setType(HookType.POST_INSTALL);
        hook.setAction("download");
        hook.setParams(Map.of("from", "script/control.sh", "to", "control.sh", "md5", "b".repeat(32)));
        command.setHooks(List.of(hook));

        when(store.prepareInstall(any())).thenReturn(new CommandDispatchStore.Attempt("install", "attempt"));
        ReflectionTestUtils.setField(client, "upgradeInstallTimeoutSeconds", 1200L);
        try (var steps = mockStatic(CommandSteps.class)) {
            steps.when(CommandSteps::isInstallPilot).thenReturn(true);
            assertInstallDeadline(command, 900);
            ReflectionTestUtils.setField(client, "installTimeoutSeconds", 600L);
            assertInstallDeadline(command, 600);
            ReflectionTestUtils.setField(client, "installTimeoutSeconds", 0L);
            assertInstallDeadline(command, 900);
        }
    }

    private void assertInstallDeadline(InstallServiceRoleCommand command, long seconds) {
        fakeService.serviceRoleResponse = ExecResultPb.newBuilder().setExecResult(true).build();
        assertThat(client.installServiceRole(HOSTNAME, command).getExecResult()).isTrue();
        assertThat(fakeService.lastDeadlineSeconds).isBetween(seconds - 5, seconds);
    }

    @Test
    void declaredScriptTimeoutAddsHeadroomWithoutShorteningConfiguredDeadlines() {
        for (var op : List.of(ServiceUpgradeOperation.MIGRATE_SCHEMA, ServiceUpgradeOperation.INITIALIZE_SCHEMA)) {
            var request = ServiceUpgradeRequest.newBuilder().setOperation(op);
            client.executeServiceUpgrade(HOSTNAME, request.setMigrationTimeoutSeconds(1200).build(), 17);
            assertThat(fakeService.lastDeadlineSeconds).isBetween(1315L, 1320L);
            client.executeServiceUpgrade(HOSTNAME, request.setMigrationTimeoutSeconds(60).build(), 17);
            assertThat(fakeService.lastDeadlineSeconds).isBetween(895L, 900L);
            client.executeServiceUpgrade(HOSTNAME, request.setMigrationTimeoutSeconds(86400).build(), 17);
            assertThat(fakeService.lastDeadlineSeconds).isBetween(86515L, 86520L);
            client.executeServiceUpgrade(HOSTNAME, request.setOperation(ServiceUpgradeOperation.VERIFY_SCHEMA).build(), 17);
            assertThat(fakeService.lastDeadlineSeconds).isBetween(12L, 17L);
        }
    }

    @Test
    void schemaOperationsUseIndependentConfiguredTimeouts() {
        org.springframework.test.util.ReflectionTestUtils.setField(client, "migrateSchemaTimeoutSeconds", 1234L);
        org.springframework.test.util.ReflectionTestUtils.setField(client, "initializeSchemaTimeoutSeconds", 2345L);
        client.executeServiceUpgrade(HOSTNAME, ServiceUpgradeRequest.newBuilder().setOperation(ServiceUpgradeOperation.MIGRATE_SCHEMA).build(), 60);
        assertThat(fakeService.lastDeadlineSeconds).isBetween(1229L, 1234L);
        client.executeServiceUpgrade(HOSTNAME, ServiceUpgradeRequest.newBuilder().setOperation(ServiceUpgradeOperation.INITIALIZE_SCHEMA).build(), 60);
        assertThat(fakeService.lastDeadlineSeconds).isBetween(2340L, 2345L);
        client.executeServiceUpgrade(HOSTNAME, ServiceUpgradeRequest.newBuilder().setOperation(ServiceUpgradeOperation.PREPARE_NODE).build(), 17);
        assertThat(fakeService.lastDeadlineSeconds).isBetween(12L, 17L);
    }

    @Test
    @DisplayName("executeServiceUpgrade 保留操作回执和固定的实例/尝试标识")
    void executeServiceUpgrade_sendsRequestAndReturnsReceipt() {
        ServiceUpgradeRequest request = ServiceUpgradeRequest.newBuilder()
                .setOperation(ServiceUpgradeOperation.INSPECT_SCHEMA)
                .setUpgradeId("upgrade-123")
                .setClusterId(7)
                .setServiceInstanceId(12)
                .setCurrentInstallDir("apache-dolphinscheduler-3.4.1-bin")
                .build();
        fakeService.serviceUpgradeReply = ServiceUpgradeReply.newBuilder()
                .setResult(ServiceUpgradeResult.SCHEMA_VERSION_READ)
                .setUpgradeId("upgrade-123")
                .setSchemaVersion("3.4.1")
                .setSchemaFingerprint("mysql://host/database")
                .build();

        ServiceUpgradeReply reply = client.executeServiceUpgrade(HOSTNAME, request, 10);

        assertThat(reply.getResult()).isEqualTo(ServiceUpgradeResult.SCHEMA_VERSION_READ);
        assertThat(reply.getSchemaVersion()).isEqualTo("3.4.1");
        assertThat(fakeService.lastServiceUpgradeRequest).isEqualTo(request);
    }

    @Test
    void quiescenceOperationPreservesExplicitFalseAndTheDedicatedResultOverRpc() {
        ServiceUpgradeRequest request = ServiceUpgradeRequest.newBuilder()
                .setOperation(ServiceUpgradeOperation.VERIFY_MIGRATION_QUIESCENCE)
                .setUpgradeId("quiescence-17").setClusterId(7).setServiceInstanceId(17)
                .setExpectedSchemaFingerprint("b".repeat(64)).setTargetPackageSha256("a".repeat(64))
                .setSchemaMutationDispatched(false).build();
        fakeService.serviceUpgradeReply = ServiceUpgradeReply.newBuilder().setUpgradeId("quiescence-17")
                .setResult(ServiceUpgradeResult.MIGRATION_QUIESCENT)
                .setSchemaFingerprint("b".repeat(64)).setTargetPackageSha256("a".repeat(64)).build();

        ServiceUpgradeReply reply = client.executeServiceUpgrade(HOSTNAME, request, 10);

        assertThat(fakeService.lastServiceUpgradeRequest.hasSchemaMutationDispatched()).isTrue();
        assertThat(fakeService.lastServiceUpgradeRequest.getSchemaMutationDispatched()).isFalse();
        assertThat(fakeService.lastServiceUpgradeRequest.getOperation()).isEqualTo(ServiceUpgradeOperation.VERIFY_MIGRATION_QUIESCENCE);
        assertThat(reply.getResult()).isEqualTo(ServiceUpgradeResult.MIGRATION_QUIESCENT);
        assertThat(reply.getSchemaFingerprint()).isEqualTo("b".repeat(64));
        assertThat(reply.getTargetPackageSha256()).isEqualTo("a".repeat(64));
    }

    @Test
    void addedNodeOriginalStateAndKindSurviveInProcessRpc() {
        ServiceUpgradeRequest request = ServiceUpgradeRequest.newBuilder()
                .setOperation(ServiceUpgradeOperation.PREPARE_NODE).setUpgradeId("added-attempt")
                .setClusterId(7).setServiceInstanceId(12).setNodeKind(ServiceNodeKind.ADDED)
                .setTargetInstallDir("apache-dolphinscheduler-3.4.3-bin").build();
        String state = "{\"nodeKind\":\"ADDED\",\"sourceExisted\":false,\"stableLinkExisted\":false}";
        fakeService.serviceUpgradeReply = ServiceUpgradeReply.newBuilder().setResult(ServiceUpgradeResult.NODE_PREPARED)
                .setUpgradeId("added-attempt").setNodeKind(ServiceNodeKind.ADDED).setNodeStateJson(state).build();
        ServiceUpgradeReply reply = client.executeServiceUpgrade(HOSTNAME, request, 10);
        assertThat(fakeService.lastServiceUpgradeRequest.getNodeKind()).isEqualTo(ServiceNodeKind.ADDED);
        assertThat(fakeService.lastServiceUpgradeRequest.getCurrentInstallDir()).isEmpty();
        assertThat(reply.getNodeKind()).isEqualTo(ServiceNodeKind.ADDED);
        assertThat(reply.getNodeStateJson()).isEqualTo(state);
    }

    @Test
    void installAdmissionSerializesResolvedConfigSeparatelyAndPreservesExecutionIdentity() throws Exception {
        GenerateServiceConfigCommand cmd = new GenerateServiceConfigCommand();
        cmd.setClusterId(5);
        cmd.setServiceName("DS");
        cmd.setServiceRoleName("MasterServer");
        var identity = new com.datasophon.common.model.DsCommandIdentity(5, 17, "upgrade", "command");
        cmd.setDsCommandIdentity(identity);
        cmd.setExpectedPackageSha256("a".repeat(64));
        Generators generator = new Generators();
        generator.setFilename("env.sh");
        ServiceConfig config = new ServiceConfig();
        config.setName("databaseUrl");
        config.setValue("jdbc:mysql://host/ds");
        cmd.setCofigFileMap(java.util.Map.of(generator, List.of(config)));
        fakeService.serviceUpgradeReply = ServiceUpgradeReply.newBuilder().setResult(ServiceUpgradeResult.SCHEMA_EMPTY).build();
        assertThat(client.inspectServiceInstall(HOSTNAME, cmd).getResult()).isEqualTo(ServiceUpgradeResult.SCHEMA_EMPTY);
        ServiceRoleRequest request = fakeService.lastServiceRoleRequest;
        assertThat(request.getJsonPayload()).doesNotContain("cofigFileMap", "jdbc:mysql");
        assertThat(MAPPER.readValue(request.getJsonPayload(), GenerateServiceConfigCommand.class).getDsCommandIdentity()).isEqualTo(identity);
        List<ConfigFileEntry> entries = MAPPER.readValue(request.getConfigMapJson(), new TypeReference<List<ConfigFileEntry>>() {
        });
        assertThat(entries.getFirst().getConfigs().getFirst().getValue()).isEqualTo(config.getValue());
        assertThat(cmd.getCofigFileMap()).hasSize(1);
    }

    // ─── Phase 2: configureServiceRole ───────────────────────────────────────

    @Test
    void receiptSamplesDecodeAndTheFourFieldReaderIgnoresNewTags() throws Exception {
        JsonNode samples;
        try (var input = getClass().getResourceAsStream("/command-receipt-samples.json")) {
            samples = MAPPER.readTree(input);
        }
        var legacy = ServiceRoleRequest.parseFrom(samples.get("legacy").binaryValue());
        var identified = ServiceRoleRequest.parseFrom(samples.get("identified").binaryValue());
        assertThat(legacy.hasLogicalCommandId() || legacy.hasAttemptId() || legacy.hasPayloadDigest()).isFalse();
        assertThat(identified.hasLogicalCommandId() && identified.hasAttemptId() && identified.hasPayloadDigest()).isTrue();
        assertThat(identified.getPayloadDigest()).isEqualTo(ConfigurationCommand.digest(identified));

        var message = DescriptorProtos.DescriptorProto.newBuilder().setName("ServiceRoleRequest");
        for (String name : List.of("service_name", "service_role_name", "json_payload", "config_map_json")) {
            message.addField(DescriptorProtos.FieldDescriptorProto.newBuilder().setName(name)
                    .setNumber(message.getFieldCount() + 1).setType(DescriptorProtos.FieldDescriptorProto.Type.TYPE_STRING));
        }
        var old = Descriptors.FileDescriptor.buildFrom(DescriptorProtos.FileDescriptorProto.newBuilder()
                .setName("legacy.proto").setSyntax("proto3").addMessageType(message).build(), new Descriptors.FileDescriptor[0])
                .findMessageTypeByName("ServiceRoleRequest");
        var decoded = DynamicMessage.parseFrom(old, identified.toByteArray());
        assertThat(decoded.getUnknownFields().asMap().keySet()).containsExactly(5, 6, 7);
        assertThat(decoded.getAllFields()).isEqualTo(DynamicMessage.parseFrom(old, legacy.toByteArray()).getAllFields());
        var config = (String) decoded.getField(old.findFieldByNumber(4));
        assertThat(MAPPER.readTree(config).get(0).path("configs").get(0).path("value").asText()).isEqualTo("sample");
        var query = CommandReceiptRequest.parseFrom(samples.get("query").binaryValue());
        assertThat(query.getLogicalCommandId()).isEqualTo(identified.getLogicalCommandId());
        assertThat(query.getAttemptId()).isEqualTo(identified.getAttemptId());
        assertThat(query.getPayloadDigest()).isEqualTo(identified.getPayloadDigest());
        for (var status : List.of(CommandReceiptReply.Status.UNCONFIRMED, CommandReceiptReply.Status.NOT_FOUND,
                CommandReceiptReply.Status.RUNNING, CommandReceiptReply.Status.COMPLETED, CommandReceiptReply.Status.UNSUPPORTED)) {
            var reply = CommandReceiptReply.parseFrom(samples.path("replies").get(status.name()).binaryValue());
            assertThat(reply.getStatus()).isEqualTo(status);
            assertThat(reply.hasSucceeded()).isEqualTo(status == CommandReceiptReply.Status.COMPLETED);
        }
    }

    @Test
    @DisplayName("configureServiceRole: 空配置通过 config_map_json 传输，json_payload 省略 cofigFileMap")
    void configureServiceRole_cofigFileMapSerializedSeparately() throws Exception {
        fakeService.serviceRoleResponse = ExecResultPb.newBuilder()
                .setExecResult(true).setExecOut("configured").build();

        GenerateServiceConfigCommand cmd = new GenerateServiceConfigCommand();
        cmd.setServiceName("HDFS");
        cmd.setServiceRoleName("NameNode");
        cmd.setClusterId(5);
        cmd.setServiceInstanceId(17);
        // cofigFileMap 为 null（无配置文件映射的简单情况）
        cmd.setCofigFileMap(null);

        ExecResult result = client.configureServiceRole(HOSTNAME, cmd);

        assertThat(result.getExecResult()).isTrue();
        assertThat(result.getExecOut()).isEqualTo("configured");

        ServiceRoleRequest req = fakeService.lastServiceRoleRequest;
        assertThat(req.getServiceName()).isEqualTo("HDFS");
        assertThat(req.getServiceRoleName()).isEqualTo("NameNode");

        // json_payload 应包含 serviceName
        assertThat(req.getJsonPayload()).contains("HDFS");
        assertThat(req.getJsonPayload()).doesNotContain("cofigFileMap");
        assertThat(decodeConfig(req)).isEmpty();
    }

    @Test
    @DisplayName("DS 配置、启动和回滚停止命令携带同一尝试 ID 与制品 SHA")
    void ownershipFieldsPassThroughConfigureStartAndStop() throws Exception {
        String upgradeId = "upgrade-123";
        String sha256 = "b".repeat(64);
        fakeService.serviceRoleResponse = ExecResultPb.newBuilder()
                .setExecResult(true).setExecOut("ok").build();

        GenerateServiceConfigCommand configure = new GenerateServiceConfigCommand();
        configure.setServiceName("DS");
        configure.setServiceRoleName("MasterServer");
        configure.setClusterId(5);
        configure.setServiceInstanceId(17);
        configure.setUpgradeId(upgradeId);
        configure.setExpectedPackageSha256(sha256);
        client.configureServiceRole(HOSTNAME, configure);
        GenerateServiceConfigCommand decodedConfigure = MAPPER.readValue(
                fakeService.lastServiceRoleRequest.getJsonPayload(), GenerateServiceConfigCommand.class);
        assertThat(decodedConfigure.getUpgradeId()).isEqualTo(upgradeId);
        assertThat(decodedConfigure.getExpectedPackageSha256()).isEqualTo(sha256);

        ServiceRoleOperateCommand operate = new ServiceRoleOperateCommand();
        operate.setServiceName("DS");
        operate.setServiceRoleName("MasterServer");
        operate.setUpgradeId(upgradeId);
        operate.setExpectedPackageSha256(sha256);
        client.startServiceRole(HOSTNAME, operate);
        ServiceRoleOperateCommand decodedStart = MAPPER.readValue(
                fakeService.lastServiceRoleRequest.getJsonPayload(), ServiceRoleOperateCommand.class);
        assertThat(decodedStart.getUpgradeId()).isEqualTo(upgradeId);
        assertThat(decodedStart.getExpectedPackageSha256()).isEqualTo(sha256);

        client.stopServiceRole(HOSTNAME, operate);
        ServiceRoleOperateCommand decodedStop = MAPPER.readValue(
                fakeService.lastServiceRoleRequest.getJsonPayload(), ServiceRoleOperateCommand.class);
        assertThat(decodedStop.getUpgradeId()).isEqualTo(upgradeId);
        assertThat(decodedStop.getExpectedPackageSha256()).isEqualTo(sha256);
    }

    // ─── Phase 2: startServiceRole ───────────────────────────────────────────

    @Test
    @DisplayName("startServiceRole: 请求字段正确填充，响应正确映射")
    void startServiceRole_sendsRequestAndMapsResponse() {
        fakeService.serviceRoleResponse = ExecResultPb.newBuilder()
                .setExecResult(true).setExecOut("started").build();

        ServiceRoleOperateCommand cmd = new ServiceRoleOperateCommand();
        cmd.setServiceName("YARN");
        cmd.setServiceRoleName("ResourceManager");

        ExecResult result = client.startServiceRole(HOSTNAME, cmd);

        assertThat(result.getExecResult()).isTrue();
        assertThat(result.getExecOut()).isEqualTo("started");
        assertThat(fakeService.lastServiceRoleRequest.getServiceName()).isEqualTo("YARN");
        assertThat(fakeService.lastServiceRoleRequest.getJsonPayload()).doesNotContain("upgradeId");
        assertThat(fakeService.lastServiceRoleRequest.getJsonPayload()).doesNotContain("expectedPackageSha256");
        assertThat(fakeService.lastServiceRoleRequest.getServiceRoleName()).isEqualTo("ResourceManager");
    }

    // ─── Phase 2: stopServiceRole ────────────────────────────────────────────

    @Test
    @DisplayName("stopServiceRole: 请求字段正确填充，响应正确映射")
    void stopServiceRole_sendsRequestAndMapsResponse() {
        fakeService.serviceRoleResponse = ExecResultPb.newBuilder()
                .setExecResult(true).setExecOut("stopped").build();

        ServiceRoleOperateCommand cmd = new ServiceRoleOperateCommand();
        cmd.setServiceName("KAFKA");
        cmd.setServiceRoleName("KafkaBroker");

        ExecResult result = client.stopServiceRole(HOSTNAME, cmd);

        assertThat(result.getExecResult()).isTrue();
        assertThat(result.getExecOut()).isEqualTo("stopped");
        assertThat(fakeService.lastServiceRoleRequest.getServiceName()).isEqualTo("KAFKA");
    }

    // ─── Phase 2: serviceRoleStatus ──────────────────────────────────────────

    @Test
    @DisplayName("serviceRoleStatus: 返回 false 时映射为 ExecResult{false}")
    void serviceRoleStatus_failureResponse_mapsCorrectly() {
        fakeService.serviceRoleResponse = ExecResultPb.newBuilder()
                .setExecResult(false).setExecOut("not running").build();

        ServiceRoleOperateCommand cmd = new ServiceRoleOperateCommand();
        cmd.setServiceName("HDFS");
        cmd.setServiceRoleName("DataNode");

        ExecResult result = client.serviceRoleStatus(HOSTNAME, cmd);

        assertThat(result.getExecResult()).isFalse();
        assertThat(result.getExecOut()).isEqualTo("not running");
    }

    // ─── Phase 3: createUnixGroup ────────────────────────────────────────────

    @Test
    @DisplayName("createUnixGroup: group_name 字段正确填充，响应正确映射")
    void createUnixGroup_sendsGroupNameAndMapsResponse() {
        fakeService.unixGroupResponse = ExecResultPb.newBuilder()
                .setExecResult(true).setExecOut("created").build();

        CreateUnixGroupCommand cmd = new CreateUnixGroupCommand();
        cmd.setGroupName("hadoop");

        ExecResult result = client.createUnixGroup(HOSTNAME, cmd);

        assertThat(result.getExecResult()).isTrue();
        assertThat(result.getExecOut()).isEqualTo("created");
        assertThat(fakeService.lastUnixGroupRequest.getGroupName()).isEqualTo("hadoop");
    }

    @Test
    @DisplayName("deleteUnixGroup: group_name 字段正确填充，响应正确映射")
    void deleteUnixGroup_sendsGroupNameAndMapsResponse() {
        fakeService.unixGroupResponse = ExecResultPb.newBuilder()
                .setExecResult(true).setExecOut("deleted").build();

        DelUnixGroupCommand cmd = new DelUnixGroupCommand();
        cmd.setGroupName("oldgroup");

        ExecResult result = client.deleteUnixGroup(HOSTNAME, cmd);

        assertThat(result.getExecResult()).isTrue();
        assertThat(fakeService.lastUnixGroupRequest.getGroupName()).isEqualTo("oldgroup");
    }

    // ─── Phase 3: createUnixUser / deleteUnixUser ────────────────────────────

    @Test
    @DisplayName("createUnixUser: username/mainGroup/otherGroups 字段正确填充")
    void createUnixUser_sendsAllFieldsAndMapsResponse() {
        fakeService.unixUserResponse = ExecResultPb.newBuilder()
                .setExecResult(true).setExecOut("user created").build();

        CreateUnixUserCommand cmd = new CreateUnixUserCommand();
        cmd.setUsername("alice");
        cmd.setMainGroup("hadoop");
        cmd.setOtherGroups("spark,flink");

        ExecResult result = client.createUnixUser(HOSTNAME, cmd);

        assertThat(result.getExecResult()).isTrue();
        assertThat(fakeService.lastUnixUserRequest.getUsername()).isEqualTo("alice");
        assertThat(fakeService.lastUnixUserRequest.getMainGroup()).isEqualTo("hadoop");
        assertThat(fakeService.lastUnixUserRequest.getOtherGroups()).isEqualTo("spark,flink");
    }

    @Test
    @DisplayName("deleteUnixUser: username 字段正确填充")
    void deleteUnixUser_sendsUsernameAndMapsResponse() {
        fakeService.unixUserResponse = ExecResultPb.newBuilder()
                .setExecResult(true).setExecOut("user deleted").build();

        DelUnixUserCommand cmd = new DelUnixUserCommand();
        cmd.setUsername("bob");

        ExecResult result = client.deleteUnixUser(HOSTNAME, cmd);

        assertThat(result.getExecResult()).isTrue();
        assertThat(fakeService.lastUnixUserRequest.getUsername()).isEqualTo("bob");
    }

    // ─── Phase 3: operateFile ────────────────────────────────────────────────

    @Test
    @DisplayName("operateFile: lines 列表正确填充到 proto.lines")
    void operateFile_withLines_sendsLinesFieldCorrectly() {
        fakeService.fileOperateResponse = ExecResultPb.newBuilder()
                .setExecResult(true).setExecOut("written").build();

        FileOperateCommand cmd = new FileOperateCommand();
        java.util.TreeSet<String> lines = new java.util.TreeSet<>();
        lines.add("host1");
        lines.add("host2");
        cmd.setLines(lines);
        cmd.setPath("/etc/hadoop/dfs.include");

        ExecResult result = client.operateFile(HOSTNAME, cmd);

        assertThat(result.getExecResult()).isTrue();
        assertThat(fakeService.lastFileOperateRequest.getPath()).isEqualTo("/etc/hadoop/dfs.include");
        assertThat(fakeService.lastFileOperateRequest.getLinesList()).containsExactly("host1", "host2");
    }

    @Test
    @DisplayName("operateFile: content 模式，lines 为空")
    void operateFile_withContent_sendsContentField() {
        fakeService.fileOperateResponse = ExecResultPb.newBuilder()
                .setExecResult(true).setExecOut("written").build();

        FileOperateCommand cmd = new FileOperateCommand();
        cmd.setContent("some config content");
        cmd.setPath("/etc/prometheus/alerts.yml");

        ExecResult result = client.operateFile(HOSTNAME, cmd);

        assertThat(result.getExecResult()).isTrue();
        assertThat(fakeService.lastFileOperateRequest.getContent()).isEqualTo("some config content");
        assertThat(fakeService.lastFileOperateRequest.getLinesList()).isEmpty();
    }

    // ─── 拨号地址策略（ip 优先，空则回落 hostname）─────────────────────────────

    @Test
    @DisplayName("endpoint 有 ip 时 buildChannel 使用 ip 作为拨号地址")
    void getStub_withIp_dialsByIp() {
        WorkerRegistry mockRegistry = mock(WorkerRegistry.class);
        WorkerEndpoint endpoint = new WorkerEndpoint("dial-host", "10.9.8.7", 18082, "x86_64", 1);
        when(mockRegistry.getEndpoint("dial-host")).thenReturn(Optional.of(endpoint));

        AddressCapturingClient dialClient = new AddressCapturingClient(mockRegistry, MAPPER, inProcessChannel);
        dialClient.ping("dial-host");

        assertThat(dialClient.lastAddress).isEqualTo("10.9.8.7");
    }

    @Test
    @DisplayName("endpoint ip 为空时 buildChannel 回落到 hostname 作为拨号地址")
    void getStub_withEmptyIp_dialsByHostname() {
        WorkerRegistry mockRegistry = mock(WorkerRegistry.class);
        WorkerEndpoint endpoint = new WorkerEndpoint("fallback-host", "", 18082, "x86_64", 1);
        when(mockRegistry.getEndpoint("fallback-host")).thenReturn(Optional.of(endpoint));

        AddressCapturingClient dialClient = new AddressCapturingClient(mockRegistry, MAPPER, inProcessChannel);
        dialClient.ping("fallback-host");

        assertThat(dialClient.lastAddress).isEqualTo("fallback-host");
    }

    // ─── helpers ─────────────────────────────────────────────────────────────

    /**
     * WorkerCommandClient 测试子类：重写 buildChannel() 注入 in-process channel，
     * 绕过真实 TCP 连接和 WorkerRegistry 端口查找。
     */
    static class TestableWorkerCommandClient extends WorkerCommandClient {
        private final ManagedChannel testChannel;

        TestableWorkerCommandClient(WorkerRegistry registry, ObjectMapper objectMapper, CommandDispatchStore dispatchStore,
                                    ManagedChannel testChannel) {
            super(registry, objectMapper, dispatchStore);
            this.testChannel = testChannel;
        }

        @Override
        protected ManagedChannel buildChannel(String hostname, int port) {
            return testChannel;
        }
    }

    /**
     * 记录 buildChannel() 收到的 address 参数，用于验证拨号地址选择逻辑（ip vs hostname 回落）。
     */
    static class AddressCapturingClient extends WorkerCommandClient {
        private final ManagedChannel testChannel;
        String lastAddress;

        AddressCapturingClient(WorkerRegistry registry, ObjectMapper objectMapper,
                               ManagedChannel testChannel) {
            super(registry, objectMapper, mock(CommandDispatchStore.class));
            this.testChannel = testChannel;
        }

        @Override
        protected ManagedChannel buildChannel(String address, int port) {
            this.lastAddress = address;
            return testChannel;
        }
    }

    /**
     * 可配置响应的假 Worker gRPC 服务端（Phase 1 + Phase 2 + Phase 3）。
     * 记录最后一次收到的请求，供测试断言验证字段填充是否正确。
     */
    static class FakeWorkerCommandService
            extends
                WorkerCommandServiceGrpc.WorkerCommandServiceImplBase {

        ExecResultPb pingResponse;
        ExecResultPb executeCmdResponse;
        ExecResultPb getLogResponse;
        ExecResultPb serviceRoleResponse;
        ExecResultPb unixGroupResponse;
        ExecResultPb unixUserResponse;
        ExecResultPb fileOperateResponse;
        ServiceUpgradeReply serviceUpgradeReply;

        ExecuteCmdRequest lastExecuteCmdRequest;
        int commandCalls;
        Consumer<StreamObserver<ExecResultPb>> commandHandler;
        GetLogRequest lastGetLogRequest;
        final List<ServiceRoleRequest> serviceRoleRequests = new ArrayList<>();
        boolean failNextServiceRoleCall;
        ServiceRoleRequest lastServiceRoleRequest;
        UnixGroupRequest lastUnixGroupRequest;
        UnixUserRequest lastUnixUserRequest;
        FileOperateRequest lastFileOperateRequest;
        ServiceUpgradeRequest lastServiceUpgradeRequest;
        long lastDeadlineSeconds;

        @Override
        public void ping(PingRequest request, StreamObserver<ExecResultPb> obs) {
            obs.onNext(pingResponse != null ? pingResponse : ExecResultPb.getDefaultInstance());
            obs.onCompleted();
        }

        @Override
        public void executeCmd(ExecuteCmdRequest request, StreamObserver<ExecResultPb> obs) {
            commandCalls++;
            lastExecuteCmdRequest = request;
            if (commandHandler != null) {
                commandHandler.accept(obs);
                return;
            }
            obs.onNext(executeCmdResponse != null ? executeCmdResponse : ExecResultPb.getDefaultInstance());
            obs.onCompleted();
        }

        @Override
        public void getLog(GetLogRequest request, StreamObserver<ExecResultPb> obs) {
            lastGetLogRequest = request;
            obs.onNext(getLogResponse != null ? getLogResponse : ExecResultPb.getDefaultInstance());
            obs.onCompleted();
        }

        @Override
        public void installServiceRole(ServiceRoleRequest request, StreamObserver<ExecResultPb> obs) {
            respondToServiceRole(request, obs);
        }

        @Override
        public void configureServiceRole(ServiceRoleRequest request, StreamObserver<ExecResultPb> obs) {
            respondToServiceRole(request, obs);
        }

        private void respondToServiceRole(ServiceRoleRequest request, StreamObserver<ExecResultPb> obs) {
            lastDeadlineSeconds = io.grpc.Context.current().getDeadline().timeRemaining(TimeUnit.SECONDS);
            serviceRoleRequests.add(request);
            lastServiceRoleRequest = request;
            if (failNextServiceRoleCall) {
                failNextServiceRoleCall = false;
                obs.onError(Status.UNAVAILABLE.asRuntimeException());
                return;
            }
            obs.onNext(serviceRoleResponse != null ? serviceRoleResponse : ExecResultPb.getDefaultInstance());
            obs.onCompleted();
        }

        @Override
        public void startServiceRole(ServiceRoleRequest request, StreamObserver<ExecResultPb> obs) {
            lastServiceRoleRequest = request;
            obs.onNext(serviceRoleResponse != null ? serviceRoleResponse : ExecResultPb.getDefaultInstance());
            obs.onCompleted();
        }

        @Override
        public void stopServiceRole(ServiceRoleRequest request, StreamObserver<ExecResultPb> obs) {
            lastServiceRoleRequest = request;
            obs.onNext(serviceRoleResponse != null ? serviceRoleResponse : ExecResultPb.getDefaultInstance());
            obs.onCompleted();
        }

        @Override
        public void restartServiceRole(ServiceRoleRequest request, StreamObserver<ExecResultPb> obs) {
            lastServiceRoleRequest = request;
            obs.onNext(serviceRoleResponse != null ? serviceRoleResponse : ExecResultPb.getDefaultInstance());
            obs.onCompleted();
        }

        @Override
        public void serviceRoleStatus(ServiceRoleRequest request, StreamObserver<ExecResultPb> obs) {
            lastServiceRoleRequest = request;
            obs.onNext(serviceRoleResponse != null ? serviceRoleResponse : ExecResultPb.getDefaultInstance());
            obs.onCompleted();
        }

        @Override
        public void inspectServiceInstall(ServiceRoleRequest request, StreamObserver<ServiceUpgradeReply> observer) {
            lastServiceRoleRequest = request;
            observer.onNext(serviceUpgradeReply);
            observer.onCompleted();
        }

        @Override
        public void executeServiceUpgrade(ServiceUpgradeRequest request, StreamObserver<ServiceUpgradeReply> obs) {
            lastDeadlineSeconds = io.grpc.Context.current().getDeadline().timeRemaining(TimeUnit.SECONDS);
            lastServiceUpgradeRequest = request;
            obs.onNext(serviceUpgradeReply != null ? serviceUpgradeReply : ServiceUpgradeReply.getDefaultInstance());
            obs.onCompleted();
        }

        @Override
        public void createUnixGroup(UnixGroupRequest request, StreamObserver<ExecResultPb> obs) {
            lastUnixGroupRequest = request;
            obs.onNext(unixGroupResponse != null ? unixGroupResponse : ExecResultPb.getDefaultInstance());
            obs.onCompleted();
        }

        @Override
        public void deleteUnixGroup(UnixGroupRequest request, StreamObserver<ExecResultPb> obs) {
            lastUnixGroupRequest = request;
            obs.onNext(unixGroupResponse != null ? unixGroupResponse : ExecResultPb.getDefaultInstance());
            obs.onCompleted();
        }

        @Override
        public void createUnixUser(UnixUserRequest request, StreamObserver<ExecResultPb> obs) {
            lastUnixUserRequest = request;
            obs.onNext(unixUserResponse != null ? unixUserResponse : ExecResultPb.getDefaultInstance());
            obs.onCompleted();
        }

        @Override
        public void deleteUnixUser(UnixUserRequest request, StreamObserver<ExecResultPb> obs) {
            lastUnixUserRequest = request;
            obs.onNext(unixUserResponse != null ? unixUserResponse : ExecResultPb.getDefaultInstance());
            obs.onCompleted();
        }

        @Override
        public void operateFile(FileOperateRequest request, StreamObserver<ExecResultPb> obs) {
            lastFileOperateRequest = request;
            obs.onNext(fileOperateResponse != null ? fileOperateResponse : ExecResultPb.getDefaultInstance());
            obs.onCompleted();
        }

    }
}
