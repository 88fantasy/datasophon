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

package com.datasophon.worker.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.datasophon.common.Constants;
import com.datasophon.common.command.InstallServiceRoleCommand;
import com.datasophon.common.command.ServiceRoleOperateCommand;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.model.ConfigFileEntry;
import com.datasophon.common.model.DsCommandIdentity;
import com.datasophon.common.model.Generators;
import com.datasophon.common.model.ServiceConfig;
import com.datasophon.common.utils.ConfigurationPayloadDigest;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.common.utils.ProbeOutcome;
import com.datasophon.common.utils.Sha256Utils;
import com.datasophon.common.utils.ShellUtils;
import com.datasophon.grpc.api.CommandReceiptReply;
import com.datasophon.grpc.api.CommandReceiptRequest;
import com.datasophon.grpc.api.ExecResultPb;
import com.datasophon.grpc.api.ExecResultPb.ExecutionStatus;
import com.datasophon.grpc.api.ExecResultPb.ProbeStatus;
import com.datasophon.grpc.api.ExecResultPb.ReasonCode;
import com.datasophon.grpc.api.ExecuteCmdRequest;
import com.datasophon.grpc.api.GetLogRequest;
import com.datasophon.grpc.api.PingRequest;
import com.datasophon.grpc.api.RestartInspectionRequest;
import com.datasophon.grpc.api.ServiceRoleRequest;
import com.datasophon.grpc.api.ServiceUpgradeOperation;
import com.datasophon.grpc.api.ServiceUpgradeReply;
import com.datasophon.grpc.api.ServiceUpgradeRequest;
import com.datasophon.grpc.api.ServiceUpgradeResult;
import com.datasophon.grpc.api.WorkerCommandServiceGrpc;
import com.datasophon.worker.handler.InstallServiceHandler;
import com.datasophon.worker.handler.StatusProgram;
import com.datasophon.worker.hook.HookUtils;
import com.datasophon.worker.strategy.AbstractDolphinSchedulerRoleStrategy;
import com.datasophon.worker.strategy.DSAlertHandlerStrategy;
import com.datasophon.worker.strategy.DSApiHandlerStrategy;
import com.datasophon.worker.strategy.DSMasterHandlerStrategy;
import com.datasophon.worker.strategy.DSWorkerHandlerStrategy;
import com.datasophon.worker.strategy.DolphinSchedulerRoleStopVerifier;
import com.datasophon.worker.strategy.DsCommandExecutionJournal;
import com.datasophon.worker.strategy.DsSchemaMigration;
import com.datasophon.worker.strategy.OtelCollectorRoleStopVerifier;
import com.datasophon.worker.strategy.ServiceNodeDeployment;
import com.datasophon.worker.strategy.ServiceRoleStrategy;
import com.datasophon.worker.strategy.ServiceRoleStrategyContext;
import com.datasophon.worker.utils.TaskConstants;

import java.io.IOException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import cn.hutool.core.util.ServiceLoaderUtil;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;

/**
 * WorkerCommandGrpcService 单元测试。
 *
 * <p>使用 {@code grpc-inprocess} 在同一 JVM 内创建 gRPC 服务端/客户端，
 * 无需真实 TCP 端口，全程不依赖外部进程。</p>
 *
 * <p>PropertyUtils 说明：其静态初始化块在找不到 common.properties 时会调用
 * {@code System.exit(1)}。通过 static 块（比任何 @BeforeEach 更早运行）提前
 * 设置 {@code commonPropertiesLocation} 系统属性，指向测试资源文件，确保
 * PropertyUtils 在 {@link #getLog_absolutePathExists_returnsContent} 中首次
 * 加载时能成功读取到配置。</p>
 */
class WorkerCommandGrpcServiceTest {

    private static final Path OTEL_CONTROL = Path.of("../package/raw/meta/datacluster-physical/OTELCOLLECTOR/0.157.0/script/control.sh");

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3})
    void stableHealthRejectsTheFirstFailedSingleProbe(int failedProbe) throws Exception {
        AtomicInteger initial = new AtomicInteger();
        AtomicInteger probes = new AtomicInteger();
        ServiceRoleStrategy strategy = new ServiceRoleStrategy() {
            @Override
            public ExecResult status(ServiceRoleOperateCommand command) {
                initial.incrementAndGet();
                return ExecResult.success("initial running");
            }

            public ExecResult statusOnce(ServiceRoleOperateCommand command) {
                return probes.incrementAndGet() == failedProbe ? ExecResult.error("exited") : ExecResult.success();
            }
        };
        ExecResultPb result = stableStatus(stableHealthService(0), strategy, true);
        assertThat(result.getExecResult()).isFalse();
        assertThat(initial).hasValue(1);
        assertThat(probes).hasValue(failedProbe);
    }

    @Test
    void shutdownClosesTheSchemaMutationExecutor() throws Exception {
        var service = new WorkerCommandGrpcService(schemaMigration, new DsCommandExecutionJournal(commandJournalDirectory));
        var executorField = WorkerCommandGrpcService.class.getDeclaredField("schemaMutationExecutor");
        executorField.setAccessible(true);
        var executor = (java.util.concurrent.ExecutorService) executorField.get(service);
        assertThat(executor.isShutdown()).isFalse();

        service.shutdown();

        assertThat(executor.isShutdown()).isTrue();
    }

    @Test
    void stableHealthChecksExactlyThreeTimesAfterInitialSuccess() throws Exception {
        ServiceRoleStrategy strategy = mock(ServiceRoleStrategy.class);
        when(strategy.status(any())).thenReturn(ExecResult.success("initial"));
        when(strategy.statusOnce(any())).thenReturn(ExecResult.success());
        assertThat(stableStatus(stableHealthService(0), strategy, true).getExecResult()).isTrue();
        verify(strategy, times(1)).status(any());
        verify(strategy, times(3)).statusOnce(any());
    }

    @Test
    void stableHealthUsesTheExistingDolphinSchedulerSingleProbe() throws Exception {
        var strategy = new DSAlertHandlerStrategy("DS", "AlertServer");
        try (var verifier = mockStatic(DolphinSchedulerRoleStopVerifier.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
            verifier.when(() -> DolphinSchedulerRoleStopVerifier.status(any(), any())).thenReturn(ExecResult.success("DS_RUNNING_VERIFIED"));
            verifier.clearInvocations();
            assertThat(stableStatus(stableHealthService(0), strategy, stableRequest(true, "DS", "AlertServer")).getExecResult()).isTrue();
            verifier.verify(() -> DolphinSchedulerRoleStopVerifier.status(any(), any()), times(4));
        }
    }

    @Test
    void ordinaryStatusAndInitialFailuresNeverEnterTheStabilityWindow() throws Exception {
        ServiceRoleStrategy strategy = mock(ServiceRoleStrategy.class);
        when(strategy.status(any())).thenReturn(ExecResult.success(), ExecResult.error("stopped"), null);
        assertThat(stableStatus(stableHealthService(0), strategy, false).getExecResult()).isTrue();
        assertThat(stableStatus(stableHealthService(0), strategy, true).getExecResult()).isFalse();
        assertThat(stableStatus(stableHealthService(0), strategy, true).getExecResult()).isFalse();
        verify(strategy, times(3)).status(any());
        verify(strategy, org.mockito.Mockito.never()).statusOnce(any());
        assertThat(new ObjectMapper().readValue("{}", ServiceRoleOperateCommand.class).isVerifyStableHealth()).isFalse();
    }

    @Test
    void stableHealthRejectsAMissingProbeAndCancellationDuringTheFinalProbe() throws Exception {
        ServiceRoleStrategy strategy = mock(ServiceRoleStrategy.class);
        when(strategy.status(any())).thenReturn(ExecResult.success());
        assertThat(stableStatus(stableHealthService(0), strategy, true).getExecResult()).isFalse();
        verify(strategy, times(1)).statusOnce(any());
        var context = io.grpc.Context.current().withCancellation();
        AtomicInteger probes = new AtomicInteger();
        when(strategy.statusOnce(any())).thenAnswer(call -> {
            if (probes.incrementAndGet() == 3) {
                context.cancel(null);
            }
            return ExecResult.success();
        });
        var previous = context.attach();
        try {
            assertThat(stableStatus(stableHealthService(0), strategy, true).getExecResult()).isFalse();
            assertThat(probes).hasValue(3);
        } finally {
            context.detach(previous);
            context.cancel(null);
        }
    }

    @Test
    void cancellationDuringStabilityWaitStopsBeforeTheNextProbe() throws Exception {
        ServiceRoleStrategy strategy = mock(ServiceRoleStrategy.class);
        CountDownLatch started = new CountDownLatch(1);
        when(strategy.status(any())).thenAnswer(call -> {
            started.countDown();
            return ExecResult.success();
        });
        var context = io.grpc.Context.current().withCancellation();
        var scheduler = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var cancelled = scheduler.submit(() -> {
                assertThat(started.await(1, TimeUnit.SECONDS)).isTrue();
                Thread.sleep(10);
                context.cancel(null);
                return true;
            });
            var previous = context.attach();
            try {
                assertThat(stableStatus(stableHealthService(100), strategy, true).getExecResult()).isFalse();
            } finally {
                context.detach(previous);
            }
            assertThat(cancelled.get(1, TimeUnit.SECONDS)).isTrue();
            verify(strategy, org.mockito.Mockito.never()).statusOnce(any());
        } finally {
            context.cancel(null);
            scheduler.shutdownNow();
        }
    }

    @Test
    void interruptionDuringStabilityWaitPreservesTheInterruptedFlag() throws Exception {
        AtomicReference<ExecResultPb> result = new AtomicReference<>();
        AtomicBoolean interrupted = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch started = new CountDownLatch(1);
        ServiceRoleStrategy strategy = new ServiceRoleStrategy() {
            @Override
            public ExecResult status(ServiceRoleOperateCommand command) {
                started.countDown();
                return ExecResult.success();
            }
        };
        Thread thread = new Thread(() -> {
            try {
                result.set(stableStatus(stableHealthService(1000), strategy, true));
                interrupted.set(interruptedDuringStatusReply.get());
            } catch (Throwable error) {
                failure.set(error);
            }
        });
        thread.start();
        try {
            assertThat(started.await(1, TimeUnit.SECONDS)).isTrue();
            thread.interrupt();
            thread.join(1000);
            assertThat(thread.isAlive()).isFalse();
            assertThat(failure.get()).isNull();
            assertThat(result.get().getExecResult()).isFalse();
            assertThat(result.get().getExecOut()).contains("stability check");
            assertThat(interrupted).isTrue();
        } finally {
            thread.interrupt();
            thread.join(1000);
        }
    }

    @Test
    void lastFailedStatusAttemptDoesNotSleepForFiveSeconds() {
        ServiceRoleStrategy strategy = new ServiceRoleStrategy() {
            @Override
            public ExecResult statusOnce(ServiceRoleOperateCommand command) {
                return ExecResult.error("stopped");
            }
        };
        ServiceRoleOperateCommand command = new ServiceRoleOperateCommand();
        command.setTimes(1);
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(1),
                () -> assertThat(strategy.status(command).isSuccess()).isFalse());
    }

    @Test
    void postStopCanVetoButCannotReplaceOrForgeStopEvidence() throws Exception {
        var cmd = new ServiceRoleOperateCommand();
        cmd.setServiceName("APISIX");
        cmd.setServiceRoleName("Apisix");
        cmd.setDecompressPackageName("apisix-test");
        cmd.setCommandType(CommandType.STOP_SERVICE);
        var hook = new com.datasophon.common.model.HookConfig();
        hook.setType(com.datasophon.common.enums.HookType.POST_STOP);
        hook.setAction("test");
        cmd.setHooks(List.of(hook));
        var request = roleRequest(cmd);
        try (
                var strategies = mockStatic(ServiceRoleStrategyContext.class);
                var hooks = mockStatic(HookUtils.class)) {
            var strategy = mock(ServiceRoleStrategy.class);
            strategies.when(() -> ServiceRoleStrategyContext.getServiceRoleHandler("Apisix")).thenReturn(strategy);
            when(strategy.stop(any())).thenReturn(ExecResult.success("STOP_VERIFIED"), ExecResult.success("legacy"), ExecResult.success("STOP_VERIFIED"));
            hooks.when(() -> HookUtils.getMatchedHooks(any(), any())).thenCallRealMethod();
            hooks.when(() -> HookUtils.createContext(any(), any(), any())).thenCallRealMethod();
            hooks.when(() -> HookUtils.isHookEnable(any(), any())).thenReturn(true);
            hooks.when(() -> HookUtils.invokeHook(any(), any())).thenReturn(ExecResult.success("hook output"),
                    ExecResult.success("STOP_VERIFIED"), ExecResult.error("hook failed"));
            assertThat(stub.stopServiceRole(request).getExecOut()).isEqualTo("STOP_VERIFIED");
            assertThat(stub.stopServiceRole(request).getExecOut()).isEqualTo("legacy");
            assertThat(stub.stopServiceRole(request).getExecResult()).isFalse();
        }
    }

    @Test
    void dolphinSchedulerStrategyRetainsItsGenericFallbackWithoutRecursiveStatusCalls() {
        var command = new ServiceRoleOperateCommand();
        command.setServiceName("FIXTURE");
        command.setServiceRoleName("FixtureRole");
        command.setTimes(1);
        var runner = new com.datasophon.common.model.ServiceRoleRunner();
        runner.setProgram("control.sh");
        runner.setArgs(List.of("status"));
        runner.setTimeout("3");
        command.setStatusRunner(runner);
        try (var shell = mockStatic(ShellUtils.class)) {
            shell.when(() -> ShellUtils.executeWithExitCode(anyString(), any(), anyLong(), any()))
                    .thenReturn(new ShellUtils.Execution(ExecResult.error("stopped"), 1, false));
            assertThat(new DSAlertHandlerStrategy("DS", "AlertServer").status(command).isSuccess()).isFalse();
            shell.verify(() -> ShellUtils.executeWithExitCode(anyString(), any(), anyLong(), any()), times(1));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @EnabledOnOs(OS.LINUX)
    void realOtelControlScriptDistinguishesTransientAndStableProcesses(boolean stable) throws Exception {
        Path root = Files.createDirectory(Path.of(Constants.INSTALL_PATH, "test-health-" + java.util.UUID.randomUUID()));
        String officialScripts = System.getenv("DS_OFFICIAL343_SCRIPTS");
        Path control = officialScripts == null
                ? OTEL_CONTROL
                : Path.of(officialScripts, "otel-control.sh");
        ProcessHandle collector = null;
        try {
            Files.copy(control, root.resolve("control.sh"));
            Path binary = root.resolve("otelcol-contrib");
            Files.writeString(binary, "#!/usr/bin/python3\nimport pathlib,time\nroot=pathlib.Path(__file__).parent\nwhile not (root/'release').exists(): time.sleep(.005)\ntime.sleep(.2)\n");
            Files.setPosixFilePermissions(binary, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
            assertThat(new ProcessBuilder("/bin/sh", "control.sh", "start").directory(root.toFile())
                    .redirectOutput(root.resolve("start.out").toFile()).redirectErrorStream(true).start().waitFor()).isZero();
            long pid = Long.parseLong(Files.readString(root.resolve("pid/otelcol.pid")).trim());
            collector = ProcessHandle.of(pid).orElseThrow();
            assertThat(collector.isAlive()).isTrue();
            assertThat(new ProcessBuilder("/bin/sh", "control.sh", "status").directory(root.toFile())
                    .redirectOutput(root.resolve("initial-status.out").toFile()).redirectErrorStream(true).start().waitFor()).isZero();
            var command = new ServiceRoleOperateCommand();
            command.setClusterId(5);
            command.setServiceName("OTELCOLLECTOR");
            command.setServiceRoleName("OtelCollector");
            command.setDecompressPackageName(root.getFileName().toString());
            command.setDsCommandIdentity(new DsCommandIdentity(5, 17, "health-fixture", "health-command"));
            command.setTimes(1);
            command.setVerifyStableHealth(true);
            var runner = new com.datasophon.common.model.ServiceRoleRunner();
            runner.setProgram("control.sh");
            runner.setArgs(List.of("status"));
            runner.setTimeout("3");
            command.setStatusRunner(runner);
            AtomicInteger initial = new AtomicInteger();
            AtomicInteger probes = new AtomicInteger();
            ServiceRoleStrategy strategy = new ServiceRoleStrategy() {
                @Override
                public ExecResult status(ServiceRoleOperateCommand cmd) {
                    initial.incrementAndGet();
                    ExecResult result = ServiceRoleStrategy.super.status(cmd);
                    assertThat(result.isSuccess()).isTrue();
                    if (!stable) {
                        try {
                            Files.createFile(root.resolve("release"));
                        } catch (IOException e) {
                            throw new java.io.UncheckedIOException(e);
                        }
                    }
                    return result;
                }

                @Override
                public ExecResult statusOnce(ServiceRoleOperateCommand cmd) {
                    probes.incrementAndGet();
                    return ServiceRoleStrategy.super.statusOnce(cmd);
                }
            };
            long start = System.nanoTime();
            var result = stableStatus(new WorkerCommandGrpcService(schemaMigration, new DsCommandExecutionJournal(commandJournalDirectory)),
                    strategy, roleRequest(command));
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertThat(result.getExecResult()).isEqualTo(stable);
            assertThat(initial).hasValue(1);
            assertThat(probes).hasValue(stable ? 4 : 2);
            assertThat(elapsed).isBetween(stable ? 2900L : 900L, stable ? 4900L : 2900L);
            assertThat(collector.isAlive()).isEqualTo(stable);
        } finally {
            if (collector != null && collector.isAlive()) {
                collector.destroy();
                collector.onExit().get(3, TimeUnit.SECONDS);
            }
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(path);
                }
            }
        }
    }

    private WorkerCommandGrpcService stableHealthService(long intervalMillis) {
        return new WorkerCommandGrpcService(schemaMigration, new DsCommandExecutionJournal(commandJournalDirectory),
                new ServiceNodeDeployment(), new com.datasophon.worker.strategy.OtelCollectorRoleStopVerifier(), intervalMillis);
    }

    private static ServiceRoleRequest stableRequest(boolean enabled, String service, String role) {
        return ServiceRoleRequest.newBuilder().setJsonPayload("{\"serviceName\":\"" + service
                + "\",\"serviceRoleName\":\"" + role + "\",\"verifyStableHealth\":" + enabled + "}").build();
    }

    private ExecResultPb stableStatus(WorkerCommandGrpcService service, ServiceRoleStrategy strategy, boolean enabled) throws Exception {
        return stableStatus(service, strategy, stableRequest(enabled, "FIXTURE", "FixtureRole"));
    }

    private ExecResultPb stableStatus(WorkerCommandGrpcService service, ServiceRoleStrategy strategy, ServiceRoleRequest request) throws Exception {
        AtomicReference<ExecResultPb> result = new AtomicReference<>();
        try (var strategies = mockStatic(ServiceRoleStrategyContext.class)) {
            String role = new ObjectMapper().readTree(request.getJsonPayload()).get("serviceRoleName").asText();
            strategies.when(() -> ServiceRoleStrategyContext.getServiceRoleHandler(role)).thenReturn(strategy);
            service.serviceRoleStatus(request, new io.grpc.stub.StreamObserver<>() {
                public void onNext(ExecResultPb value) {
                    interruptedDuringStatusReply.set(Thread.currentThread().isInterrupted());
                    result.set(value);
                }

                public void onError(Throwable error) {
                    throw new AssertionError(error);
                }

                public void onCompleted() {
                }
            });
        }
        return result.get();
    }

    // ─── PropertyUtils 预置（必须在任何测试运行前完成） ──────────────────────────
    static {
        URL url = WorkerCommandGrpcServiceTest.class.getClassLoader()
                .getResource("common-test.properties");
        if (url != null) {
            System.setProperty("commonPropertiesLocation", url.getPath());
        }
    }

    private static final String SERVER_NAME = "test-worker-service";

    private final AtomicBoolean interruptedDuringStatusReply = new AtomicBoolean();

    private Server server;
    private ManagedChannel channel;
    private WorkerCommandServiceGrpc.WorkerCommandServiceBlockingStub stub;
    private DsSchemaMigration schemaMigration;
    @TempDir
    private Path commandJournalDirectory;
    private final Path nodeLockDirectory = Path.of(Constants.INSTALL_PATH, ".datasophon-node-deployments");
    private boolean nodeLockDirectoryExisted;
    private final List<Path> testLockFiles = new ArrayList<>();
    private boolean installRootExisted;

    @Test
    void recoveryGrantSurvivesRestartWithoutEnrollmentAndCannotBeOpenedAsOrdinaryCommand() throws Exception {
        assertThat(stub.executeServiceUpgrade(commandRequest(ServiceUpgradeOperation.OPEN_COMMAND)).getResult()).isEqualTo(ServiceUpgradeResult.COMMAND_FENCE_READY);
        var request = recoveryRequest();
        var ready = stub.executeServiceUpgrade(request);
        assertThat(ready.getResult()).isEqualTo(ServiceUpgradeResult.RECOVERY_FENCE_READY);
        assertThat(ready.getRecoveryStage()).isEqualTo(com.datasophon.grpc.api.ServiceRecoveryStage.RECOVERY_STOP);
        assertThat(ready.getOriginalCommandId()).isEqualTo("command");
        assertThat(ready.getCommandId()).isEqualTo("recovery");
        Path directory = commandJournalDirectory.resolve(Sha256Utils.sha256Hex("5\n17\nrecovery"));
        assertThat(directory.resolve("recovery-grant.properties")).isRegularFile();
        assertThat(directory.resolve("enrolled")).doesNotExist();
        var restarted = new DsCommandExecutionJournal(commandJournalDirectory);
        var identity = new DsCommandIdentity(5, 17, "upgrade", "recovery");
        assertThatThrownBy(() -> restarted.execute(identity, () -> ExecResult.success(), ExecResult::isSuccess)).isInstanceOf(DsCommandExecutionJournal.RejectedException.class);
        assertThatThrownBy(() -> restarted.open(identity)).isInstanceOf(DsCommandExecutionJournal.RejectedException.class);
        assertThat(stub.executeServiceUpgrade(request.toBuilder().setNodePlanDigest("c".repeat(64)).build()).getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
        assertThat(stub.executeServiceUpgrade(request.toBuilder().setOperation(ServiceUpgradeOperation.ADVANCE_RECOVERY)
                .setRecoveryStage(com.datasophon.grpc.api.ServiceRecoveryStage.RECOVERY_RESTORE_AND_START).build()).getResult()).isEqualTo(ServiceUpgradeResult.RECOVERY_FENCE_READY);
        assertThat(stub.executeServiceUpgrade(request).getRecoveryStage()).isEqualTo(com.datasophon.grpc.api.ServiceRecoveryStage.RECOVERY_RESTORE_AND_START);
        var close = request.toBuilder().setOperation(ServiceUpgradeOperation.CLOSE_RECOVERY).build();
        assertThat(stub.executeServiceUpgrade(close).getResult()).isEqualTo(ServiceUpgradeResult.RECOVERY_CLOSED);
        assertThat(stub.executeServiceUpgrade(close).getResult()).isEqualTo(ServiceUpgradeResult.RECOVERY_CLOSED);
        assertThat(stub.executeServiceUpgrade(request).getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
        assertThat(directory.resolve("revoked")).isRegularFile();
        assertThat(directory.resolve("enrolled")).doesNotExist();
    }

    @Test
    void legacyActiveCommandCannotIssueRecoveryGrantOrLoseItsEvidence() throws Exception {
        var journal = new DsCommandExecutionJournal(commandJournalDirectory);
        var identity = new DsCommandIdentity(5, 17, "upgrade", "command");
        journal.open(identity);
        journal.execute(identity, () -> ExecResult.error("unknown child"), ExecResult::isSuccess);
        assertThat(stub.executeServiceUpgrade(recoveryRequest()).getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
        Path original = commandJournalDirectory.resolve(Sha256Utils.sha256Hex("5\n17\ncommand"));
        assertThat(original.resolve("active")).isRegularFile();
        assertThat(original.resolve("revoked")).isRegularFile();
        Path recovery = commandJournalDirectory.resolve(Sha256Utils.sha256Hex("5\n17\nrecovery"));
        assertThat(recovery.resolve("recovery-grant.properties")).doesNotExist();
    }

    @Test
    void recoveryStopIsUsableButForbiddenRpcMethodsCannotReachStrategies() throws Exception {
        assertThat(stub.executeServiceUpgrade(commandRequest(ServiceUpgradeOperation.OPEN_COMMAND)).getResult()).isEqualTo(ServiceUpgradeResult.COMMAND_FENCE_READY);
        var grant = recoveryRequest().toBuilder().setServiceName("OTELCOLLECTOR").clearPinnedSourceRoles().clearPinnedTargetRoles()
                .addPinnedSourceRoles("OtelCollector").addPinnedTargetRoles("OtelCollector").setStableLink("otelcollector").build();
        assertThat(stub.executeServiceUpgrade(grant).getResult()).isEqualTo(ServiceUpgradeResult.RECOVERY_FENCE_READY);
        var command = new ServiceRoleOperateCommand();
        command.setClusterId(5);
        command.setServiceName("OTELCOLLECTOR");
        command.setServiceRoleName("OtelCollector");
        command.setDecompressPackageName("ds-3.4.1");
        command.setDsCommandIdentity(new DsCommandIdentity(5, 17, "upgrade", "recovery"));
        command.setCommandType(CommandType.STOP_SERVICE);
        var mapper = new ObjectMapper();
        try (var strategies = mockStatic(ServiceRoleStrategyContext.class)) {
            ServiceRoleStrategy strategy = mock(ServiceRoleStrategy.class);
            when(strategy.stop(any())).thenReturn(ExecResult.success("stopped"));
            strategies.when(() -> ServiceRoleStrategyContext.getServiceRoleHandler("OtelCollector")).thenReturn(strategy);
            var request = ServiceRoleRequest.newBuilder().setJsonPayload(mapper.writeValueAsString(command)).build();
            assertThat(stub.stopServiceRole(request).getExecResult()).isTrue();
            assertThat(stub.installServiceRole(request).getExecResult()).isFalse();
            assertThat(stub.configureServiceRole(request).getExecResult()).isFalse();
            assertThat(stub.restartServiceRole(request).getExecResult()).isFalse();
            assertThat(stub.inspectServiceInstall(request).getResult()).isIn(ServiceUpgradeResult.REJECTED, ServiceUpgradeResult.INDETERMINATE);
            for (var operation : List.of(ServiceUpgradeOperation.PREPARE_NODE, ServiceUpgradeOperation.MIGRATE_SCHEMA, ServiceUpgradeOperation.INITIALIZE_SCHEMA,
                    ServiceUpgradeOperation.RESTORE_NODE)) {
                assertThat(stub.executeServiceUpgrade(grant.toBuilder().setOperation(operation).build()).getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
            }
            var hook = new com.datasophon.common.model.HookConfig();
            hook.setType(com.datasophon.common.enums.HookType.PRE_STOP);
            hook.setAction("execShell");
            command.setHooks(List.of(hook));
            assertThat(stub.stopServiceRole(ServiceRoleRequest.newBuilder().setJsonPayload(mapper.writeValueAsString(command)).build()).getExecResult()).isFalse();
            command.setHooks(List.of());
            command.setServiceRoleName("OtherRole");
            assertThat(stub.stopServiceRole(ServiceRoleRequest.newBuilder().setJsonPayload(mapper.writeValueAsString(command)).build()).getExecResult()).isFalse();
            command.setServiceRoleName("OtelCollector");
            command.setDecompressPackageName("foreign-directory");
            assertThat(stub.stopServiceRole(ServiceRoleRequest.newBuilder().setJsonPayload(mapper.writeValueAsString(command)).build()).getExecResult()).isFalse();
            verify(strategy, times(1)).stop(any());
            verify(strategy, org.mockito.Mockito.never()).handler(any());
            verify(strategy, org.mockito.Mockito.never()).restart(any());
        }
    }

    @Test
    void emptyCommandIdentityCannotBypassRecoveryNodeAndRoleFences() throws Exception {
        assertThat(stub.executeServiceUpgrade(commandRequest(ServiceUpgradeOperation.OPEN_COMMAND)).getResult()).isEqualTo(ServiceUpgradeResult.COMMAND_FENCE_READY);
        var restore = recoveryRequest().toBuilder().setOperation(ServiceUpgradeOperation.RESTORE_NODE).clearCommandId().build();
        var reply = stub.executeServiceUpgrade(restore);
        assertThat(reply.getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
        assertThat(reply.getDetail()).contains("command");
        var command = new ServiceRoleOperateCommand();
        command.setClusterId(5);
        command.setServiceName("DS");
        command.setServiceRoleName("AlertServer");
        command.setUpgradeId("upgrade");
        command.setExpectedPackageSha256("a".repeat(64));
        command.setDecompressPackageName("ds-3.4.3");
        var result = stub.stopServiceRole(ServiceRoleRequest.newBuilder().setJsonPayload(new ObjectMapper().writeValueAsString(command)).build());
        assertThat(result.getExecResult()).isFalse();
        assertThat(result.getExecOut()).contains("identity");
    }

    @Test
    void recoveryStartRequiresUntouchedSourceAndExactStartMethodScope(@TempDir Path root) throws Exception {
        var ctor = ServiceNodeDeployment.class.getDeclaredConstructor(Path.class);
        ctor.setAccessible(true);
        ServiceNodeDeployment deployment = ctor.newInstance(root);
        String name = "recovery-source-start";
        Server localServer = InProcessServerBuilder.forName(name).directExecutor()
                .addService(new WorkerCommandGrpcService(schemaMigration, new DsCommandExecutionJournal(commandJournalDirectory), deployment)).build().start();
        ManagedChannel localChannel = InProcessChannelBuilder.forName(name).directExecutor().build();
        var local = WorkerCommandServiceGrpc.newBlockingStub(localChannel);
        try (var strategies = mockStatic(ServiceRoleStrategyContext.class)) {
            var strategy = mock(ServiceRoleStrategy.class);
            when(strategy.handler(any())).thenReturn(ExecResult.success("source started"));
            strategies.when(() -> ServiceRoleStrategyContext.getServiceRoleHandler("OtelCollector")).thenReturn(strategy);
            var open = recoveryRequest().toBuilder().setServiceName("OTELCOLLECTOR").setStableLink("otelcollector")
                    .clearPinnedSourceRoles().addPinnedSourceRoles("OtelCollector").clearPinnedTargetRoles().addPinnedTargetRoles("OtelCollector").build();
            local.executeServiceUpgrade(commandRequest(ServiceUpgradeOperation.OPEN_COMMAND));
            assertThat(local.executeServiceUpgrade(open).getResult()).isEqualTo(ServiceUpgradeResult.RECOVERY_FENCE_READY);
            var cmd = new ServiceRoleOperateCommand();
            cmd.setServiceName("OTELCOLLECTOR");
            cmd.setServiceRoleName("OtelCollector");
            cmd.setClusterId(5);
            cmd.setDsCommandIdentity(new DsCommandIdentity(5, 17, "upgrade", "recovery"));
            cmd.setCommandType(CommandType.START_SERVICE);
            cmd.setDecompressPackageName("ds-3.4.1");
            assertThat(local.startServiceRole(roleRequest(cmd)).getExecResult()).isFalse();
            assertThat(local.executeServiceUpgrade(open.toBuilder().setOperation(ServiceUpgradeOperation.ADVANCE_RECOVERY)
                    .setRecoveryStage(com.datasophon.grpc.api.ServiceRecoveryStage.RECOVERY_RESTORE_AND_START).build()).getResult()).isEqualTo(ServiceUpgradeResult.RECOVERY_FENCE_READY);
            Files.createDirectory(root.resolve("ds-3.4.1"));
            Files.createSymbolicLink(root.resolve("otelcollector"), Path.of("ds-3.4.1"));
            for (CommandType type : List.of(CommandType.RESTART_SERVICE, CommandType.RESTART_WITH_CONFIG)) {
                cmd.setCommandType(type);
                assertThat(local.startServiceRole(roleRequest(cmd)).getExecResult()).isFalse();
            }
            cmd.setCommandType(null);
            assertThat(local.startServiceRole(roleRequest(cmd)).getExecResult()).isFalse();
            cmd.setCommandType(CommandType.START_SERVICE);
            cmd.setUpgradeId("upgrade");
            cmd.setExpectedPackageSha256("a".repeat(64));
            assertThat(local.startServiceRole(roleRequest(cmd)).getExecResult()).isFalse();
            cmd.setUpgradeId(null);
            cmd.setExpectedPackageSha256(null);
            var hook = new com.datasophon.common.model.HookConfig();
            hook.setType(com.datasophon.common.enums.HookType.POST_START);
            hook.setAction("execShell");
            cmd.setHooks(List.of(hook));
            assertThat(local.startServiceRole(roleRequest(cmd)).getExecResult()).isFalse();
            cmd.setHooks(List.of());
            assertThat(local.startServiceRole(roleRequest(cmd)).getExecResult()).isTrue();
            Files.delete(root.resolve("otelcollector"));
            assertThat(local.startServiceRole(roleRequest(cmd)).getExecResult()).isFalse();
            verify(strategy, times(1)).handler(any());
            assertThat(local.executeServiceUpgrade(open.toBuilder().setOperation(ServiceUpgradeOperation.CLOSE_RECOVERY).build()).getResult()).isEqualTo(ServiceUpgradeResult.RECOVERY_CLOSED);
            assertThat(local.startServiceRole(roleRequest(cmd)).getExecResult()).isFalse();
            assertThat(local.stopServiceRole(roleRequest(cmd)).getExecResult()).isFalse();
        } finally {
            localChannel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
            localServer.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    private static ServiceRoleRequest roleRequest(ServiceRoleOperateCommand command) throws Exception {
        return ServiceRoleRequest.newBuilder().setJsonPayload(new ObjectMapper().writeValueAsString(command)).build();
    }

    @Test
    void downloadMd5FailureClearsOnlyItsOwnActiveAndLaterShellFailureStaysUncertain() throws Exception {
        var command = new InstallServiceRoleCommand();
        command.setClusterId(5);
        command.setServiceName("DS");
        command.setServiceRoleName("AlertServer");
        command.setFrameCode("DDH");
        command.setPackageName("test.tar.gz");
        String directory = "test-download-" + java.util.UUID.randomUUID();
        command.setDecompressPackageName(directory);
        command.setDsCommandIdentity(new DsCommandIdentity(5, 17, "upgrade", "command"));
        var hook = new com.datasophon.common.model.HookConfig();
        hook.setType(com.datasophon.common.enums.HookType.PRE_INSTALL);
        hook.setAction("download");
        hook.setParams(java.util.Map.of("from", "control.sh", "to", "control.sh", "md5", "0".repeat(32)));
        command.setHooks(List.of(hook));
        var storage = mock(com.datasophon.common.storage.MetaStorage.class);
        doAnswer(call -> {
            com.datasophon.common.storage.MetaStorage.OutputStreamSupplier supplier = call.getArgument(2);
            try (var out = supplier.get()) {
                out.write("wrong checksum".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            return null;
        }).when(storage).downResource(any(), anyString(), any());
        Path journal = commandJournalDirectory.resolve(Sha256Utils.sha256Hex("5\n17\ncommand"));
        try (var storages = mockStatic(com.datasophon.common.storage.StorageUtils.class); var shell = mockStatic(ShellUtils.class)) {
            storages.when(com.datasophon.common.storage.StorageUtils::getMetaStorage).thenReturn(storage);
            shell.when(() -> ShellUtils.execShell("fixture failure")).thenReturn(ExecResult.error("unknown child"));
            stub.executeServiceUpgrade(commandRequest(ServiceUpgradeOperation.OPEN_COMMAND));
            var failed = stub.installServiceRole(ServiceRoleRequest.newBuilder().setJsonPayload(new ObjectMapper().writeValueAsString(command)).build());
            assertThat(failed.getExecResult()).isFalse();
            assertThat(failed.getExecOut()).contains("MD5");
            assertThat(journal.resolve("active")).doesNotExist();
            shell.verifyNoInteractions();
            hook.setAction("execShell");
            hook.setParams(java.util.Map.of("commands", List.of("fixture failure")));
            command.setHooks(List.of(hook));
            assertThat(stub.installServiceRole(ServiceRoleRequest.newBuilder().setJsonPayload(new ObjectMapper().writeValueAsString(command)).build()).getExecResult()).isFalse();
            assertThat(journal.resolve("active")).isRegularFile();
            assertThat(journal.resolve("exit_confirmed")).doesNotExist();
            assertThat(stub.executeServiceUpgrade(commandRequest(ServiceUpgradeOperation.REVOKE_COMMAND)).getResult()).isEqualTo(ServiceUpgradeResult.INDETERMINATE);
        } finally {
            Path owned = Path.of(Constants.INSTALL_PATH, directory);
            if (Files.isDirectory(owned)) {
                Files.delete(owned);
            }
        }
    }

    @Test
    void longUpgradeInstallBlocksRoleStatusButNotTheScheduledRunner() throws Exception {
        String upgrade = "test-busy-" + java.util.UUID.randomUUID();
        String target = upgrade + "-target";
        var plan = commandRequest(ServiceUpgradeOperation.PREPARE_NODE).toBuilder().setUpgradeId(upgrade)
                .setNodeKind(com.datasophon.grpc.api.ServiceNodeKind.ADDED).setServiceName("DS")
                .setTargetInstallDir(target).setStableLink(upgrade + "-link").setSourceProgramVersion("3.4.1").build();
        var deployment = new ServiceNodeDeployment();
        var command = new InstallServiceRoleCommand();
        command.setClusterId(5);
        command.setServiceName("DS");
        command.setServiceRoleName("MasterServer");
        command.setUpgradeId(upgrade);
        command.setExpectedPackageSha256(plan.getTargetPackageSha256());
        command.setDecompressPackageName(target);
        command.setDsCommandIdentity(new DsCommandIdentity(5, 17, upgrade, "command"));
        var request = ServiceRoleRequest.newBuilder().setJsonPayload(new ObjectMapper().writeValueAsString(command)).build();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var installer = mock(InstallServiceHandler.class);
        when(installer.match(any())).thenReturn(true);
        when(installer.installWithOutcome(any())).thenAnswer(call -> {
            entered.countDown();
            assertThat(release.await(20, TimeUnit.SECONDS)).isTrue();
            return com.datasophon.worker.utils.ActionOutcome.confirmedExit(ExecResult.success());
        });
        when(installer.createLink(any())).thenReturn(ExecResult.success());
        assertThat(stub.executeServiceUpgrade(plan.toBuilder().setOperation(ServiceUpgradeOperation.OPEN_COMMAND).build()).getResult())
                .isEqualTo(ServiceUpgradeResult.COMMAND_FENCE_READY);
        assertThat(stub.executeServiceUpgrade(plan).getResult()).isEqualTo(ServiceUpgradeResult.NODE_PREPARED);
        try (var executor = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var install = executor.submit(() -> {
                try (var loaders = mockStatic(ServiceLoaderUtil.class)) {
                    loaders.when(() -> ServiceLoaderUtil.loadList(InstallServiceHandler.class)).thenReturn(new ArrayList<>(List.of(installer)));
                    return stub.installServiceRole(request);
                }
            });
            try (var shell = mockStatic(ShellUtils.class)) {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                var status = new ServiceRoleOperateCommand();
                status.setServiceName("DS");
                status.setServiceRoleName("MasterServer");
                status.setCommandType(CommandType.CHECK_STATUS);
                var busy = stub.serviceRoleStatus(roleRequest(status));
                assertThat(busy.getExecResult()).isFalse();
                assertThat(busy.getExecOut()).isEqualTo("检查服务状态失败: 节点有操作正在执行，请稍后重试");
                var args = List.of("ds/old-status.sh", "master");
                shell.when(() -> ShellUtils.execWithOutcome(Constants.INSTALL_PATH, args, 60L))
                        .thenReturn(new ShellUtils.Outcome(ExecResult.success("running"), ShellUtils.ProcessStatus.EXITED, 0));
                var probe = stub.executeCmd(ExecuteCmdRequest.newBuilder().addAllCommands(args).build());
                assertThat(probe.getExecResult()).isTrue();
                assertThat(probe.getExecOut()).isEqualTo("running");
                assertThat(install.isDone()).isFalse();
            } finally {
                release.countDown();
            }
            var installed = install.get(5, TimeUnit.SECONDS);
            assertThat(installed.getExecResult()).withFailMessage(installed.getExecOut()).isTrue();
        } finally {
            assertThat(deployment.execute(plan.toBuilder().setOperation(ServiceUpgradeOperation.RESTORE_NODE).build()).getResult())
                    .isEqualTo(ServiceUpgradeResult.NODE_RESTORED);
            Files.delete(nodeLockDirectory.resolve(upgrade + ".properties"));
        }
    }

    @Test
    void reservedTargetStopRejectsHooksBeforeAnyShellOrStrategy() throws Exception {
        String target = "test-reserved-" + java.util.UUID.randomUUID();
        var plan = commandRequest(ServiceUpgradeOperation.PREPARE_NODE).toBuilder().setNodeKind(com.datasophon.grpc.api.ServiceNodeKind.ADDED)
                .setServiceName("DS").setTargetInstallDir(target).setStableLink("test-reserved-link").setSourceProgramVersion("3.4.1").build();
        var deployment = new ServiceNodeDeployment();
        try (var shell = mockStatic(ShellUtils.class); var strategies = mockStatic(ServiceRoleStrategyContext.class)) {
            stub.executeServiceUpgrade(commandRequest(ServiceUpgradeOperation.OPEN_COMMAND));
            assertThat(stub.executeServiceUpgrade(plan).getResult()).isEqualTo(ServiceUpgradeResult.NODE_PREPARED);
            var command = new ServiceRoleOperateCommand();
            command.setClusterId(5);
            command.setServiceName("DS");
            command.setServiceRoleName("AlertServer");
            command.setUpgradeId("upgrade");
            command.setExpectedPackageSha256("a".repeat(64));
            command.setDecompressPackageName(target);
            command.setDsCommandIdentity(new DsCommandIdentity(5, 17, "upgrade", "command"));
            var hook = new com.datasophon.common.model.HookConfig();
            hook.setType(com.datasophon.common.enums.HookType.PRE_STOP);
            hook.setAction("execShell");
            hook.setParams(java.util.Map.of("commands", List.of("forbidden hook")));
            shell.when(() -> ShellUtils.execShell("forbidden hook")).thenReturn(ExecResult.success("must not run"));
            command.setHooks(List.of(hook));
            var result = stub.stopServiceRole(roleRequest(command));
            assertThat(result.getExecResult()).isFalse();
            assertThat(result.getExecOut()).contains("forbids hooks");
            shell.verifyNoInteractions();
            strategies.verifyNoInteractions();
            assertThat(stub.executeServiceUpgrade(commandRequest(ServiceUpgradeOperation.REVOKE_COMMAND)).getResult()).isEqualTo(ServiceUpgradeResult.COMMAND_REVOKED_QUIESCENT);
        } finally {
            assertThat(deployment.execute(plan.toBuilder().setOperation(ServiceUpgradeOperation.RESTORE_NODE).build()).getResult()).isEqualTo(ServiceUpgradeResult.NODE_RESTORED);
            Files.delete(Path.of(Constants.INSTALL_PATH, ".datasophon-node-deployments", "upgrade.properties"));
        }
    }

    @Test
    void restoredSourceStatusCannotUseProcessOnlyRunningEvidence() throws Exception {
        String suffix = java.util.UUID.randomUUID().toString();
        String upgradeId = "test-status-" + suffix;
        Path root = Path.of(Constants.INSTALL_PATH);
        Path source = Files.createDirectory(root.resolve("test-source-" + suffix + "-3.4.1"));
        Path link = root.resolve("test-link-" + suffix);
        Files.createSymbolicLink(link, source.getFileName());
        var plan = recoveryRequest().toBuilder().setOperation(ServiceUpgradeOperation.PREPARE_NODE).setUpgradeId(upgradeId)
                .setSourceProgramVersion("3.4.1").setCurrentInstallDir(source.getFileName().toString())
                .setTargetInstallDir("test-target-" + suffix + "-3.4.3").setStableLink(link.getFileName().toString()).build();
        var deployment = new ServiceNodeDeployment();
        var command = new ServiceRoleOperateCommand();
        command.setClusterId(5);
        command.setServiceName("DS");
        command.setServiceRoleName("AlertServer");
        command.setDecompressPackageName(source.getFileName().toString());
        command.setDsCommandIdentity(new DsCommandIdentity(5, 17, upgradeId, "recovery"));
        var strategy = new DSAlertHandlerStrategy("DS", "AlertServer");
        try (var verifier = mockStatic(DolphinSchedulerRoleStopVerifier.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
            verifier.when(() -> DolphinSchedulerRoleStopVerifier.sourceStatus(eq(command), any())).thenReturn(ExecResult.success("orphan JVM running"));
            assertThat(deployment.execute(plan).getResult()).isEqualTo(ServiceUpgradeResult.NODE_PREPARED);
            assertThat(strategy.status(command).isSuccess()).isTrue();
            assertThat(deployment.execute(plan.toBuilder().setOperation(ServiceUpgradeOperation.RESTORE_NODE).build()).getResult()).isEqualTo(ServiceUpgradeResult.NODE_RESTORED);
            // No daemon/PID evidence exists: process-only evidence must not make this restored source healthy.
            assertThat(strategy.status(command).isSuccess()).isFalse();
            verifier.verify(() -> DolphinSchedulerRoleStopVerifier.sourceStatus(eq(command), any()), times(1));
            verifier.verify(() -> DolphinSchedulerRoleStopVerifier.status(eq(command), any()), times(1));
        } finally {
            Files.deleteIfExists(link);
            Files.deleteIfExists(source);
            Files.deleteIfExists(root.resolve(".datasophon-node-deployments").resolve(upgradeId + ".properties"));
        }
    }

    @Test
    void recoveryStopsReservedOtelTargetWithoutControlScript(@TempDir Path root) throws Exception {
        var ctor = ServiceNodeDeployment.class.getDeclaredConstructor(Path.class);
        ctor.setAccessible(true);
        ServiceNodeDeployment deployment = ctor.newInstance(root);
        Files.createDirectory(root.resolve("otel-0.156.0"));
        Files.createSymbolicLink(root.resolve("otelcollector"), Path.of("otel-0.156.0"));
        var plan = recoveryRequest().toBuilder().setServiceName("OTELCOLLECTOR").setCurrentInstallDir("otel-0.156.0")
                .setTargetInstallDir("otel-0.157.0").setStableLink("otelcollector").setSourceProgramVersion("0.156.0")
                .clearPinnedSourceRoles().addPinnedSourceRoles("OtelCollector")
                .clearPinnedTargetRoles().addPinnedTargetRoles("OtelCollector").build();
        assertThat(deployment.execute(plan.toBuilder().setOperation(ServiceUpgradeOperation.PREPARE_NODE).build()).getResult())
                .isEqualTo(ServiceUpgradeResult.NODE_PREPARED);
        Files.createSymbolicLink(root.resolve("otelcollector"), Path.of("otel-0.157.0"));
        String name = "reserved-otel-stop";
        Server localServer = InProcessServerBuilder.forName(name).directExecutor()
                .addService(new WorkerCommandGrpcService(schemaMigration, new DsCommandExecutionJournal(commandJournalDirectory), deployment,
                        new com.datasophon.worker.strategy.OtelCollectorRoleStopVerifier(root, Files.createDirectory(root.resolve("proc")))))
                .build().start();
        ManagedChannel localChannel = InProcessChannelBuilder.forName(name).directExecutor().build();
        var local = WorkerCommandServiceGrpc.newBlockingStub(localChannel);
        try {
            local.executeServiceUpgrade(commandRequest(ServiceUpgradeOperation.OPEN_COMMAND));
            assertThat(local.executeServiceUpgrade(plan).getResult()).isEqualTo(ServiceUpgradeResult.RECOVERY_FENCE_READY);
            var cmd = new ServiceRoleOperateCommand();
            cmd.setClusterId(5);
            cmd.setServiceName("OTELCOLLECTOR");
            cmd.setServiceRoleName("OtelCollector");
            cmd.setCommandType(CommandType.STOP_SERVICE);
            cmd.setDecompressPackageName("otel-0.157.0");
            cmd.setUpgradeId("upgrade");
            cmd.setExpectedPackageSha256("a".repeat(64));
            cmd.setDsCommandIdentity(new DsCommandIdentity(5, 17, "upgrade", "recovery"));
            var stopped = local.stopServiceRole(roleRequest(cmd));
            assertThat(stopped.getExecResult()).isTrue();
            assertThat(stopped.getExecOut()).isEqualTo("OTEL_RESERVED_STOP_VERIFIED");
            assertThat(root.resolve("otel-0.157.0/control.sh")).doesNotExist();
            assertThat(local.serviceRoleStatus(roleRequest(cmd)).getExecResult()).isFalse();
            var hook = new com.datasophon.common.model.HookConfig();
            hook.setType(com.datasophon.common.enums.HookType.PRE_STOP);
            hook.setAction("execShell");
            cmd.setHooks(List.of(hook));
            assertThat(local.stopServiceRole(roleRequest(cmd)).getExecResult()).isFalse();
            cmd.setHooks(List.of());
            assertThat(local.executeServiceUpgrade(plan.toBuilder().setOperation(ServiceUpgradeOperation.OPEN_COMMAND).setCommandId("ordinary").build())
                    .getResult()).isEqualTo(ServiceUpgradeResult.COMMAND_FENCE_READY);
            cmd.setDsCommandIdentity(new DsCommandIdentity(5, 17, "upgrade", "ordinary"));
            assertThat(local.stopServiceRole(roleRequest(cmd)).getExecResult()).isFalse();
            cmd.setDsCommandIdentity(new DsCommandIdentity(5, 17, "upgrade", "recovery"));
            assertThat(local.executeServiceUpgrade(plan.toBuilder().setOperation(ServiceUpgradeOperation.ADVANCE_RECOVERY)
                    .setRecoveryStage(com.datasophon.grpc.api.ServiceRecoveryStage.RECOVERY_RESTORE_AND_START).build()).getResult())
                    .isEqualTo(ServiceUpgradeResult.RECOVERY_FENCE_READY);
            assertThat(local.stopServiceRole(roleRequest(cmd)).getExecResult()).isFalse();
        } finally {
            localChannel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
            localServer.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void reservedDsRecoveryStillUsesDsStopProof(@TempDir Path root) throws Exception {
        var ctor = ServiceNodeDeployment.class.getDeclaredConstructor(Path.class);
        ctor.setAccessible(true);
        ServiceNodeDeployment deployment = ctor.newInstance(root);
        Files.createDirectory(root.resolve("ds-3.4.1"));
        Files.createSymbolicLink(root.resolve("ds"), Path.of("ds-3.4.1"));
        var plan = recoveryRequest().toBuilder().setSourceProgramVersion("3.4.1").build();
        assertThat(deployment.execute(plan.toBuilder().setOperation(ServiceUpgradeOperation.PREPARE_NODE).build()).getResult())
                .isEqualTo(ServiceUpgradeResult.NODE_PREPARED);
        String name = "reserved-ds-proof";
        Server localServer = InProcessServerBuilder.forName(name).directExecutor()
                .addService(new WorkerCommandGrpcService(schemaMigration, new DsCommandExecutionJournal(commandJournalDirectory), deployment,
                        new com.datasophon.worker.strategy.OtelCollectorRoleStopVerifier(root, Files.createDirectory(root.resolve("proc")))))
                .build().start();
        ManagedChannel localChannel = InProcessChannelBuilder.forName(name).directExecutor().build();
        var local = WorkerCommandServiceGrpc.newBlockingStub(localChannel);
        try (var processes = mockStatic(DolphinSchedulerRoleStopVerifier.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
            processes.when(() -> DolphinSchedulerRoleStopVerifier.stop(any(ServiceRoleOperateCommand.class), any(Logger.class)))
                    .thenReturn(ExecResult.success("DS_STOP_VERIFIED"));
            local.executeServiceUpgrade(commandRequest(ServiceUpgradeOperation.OPEN_COMMAND));
            assertThat(local.executeServiceUpgrade(plan).getResult()).isEqualTo(ServiceUpgradeResult.RECOVERY_FENCE_READY);
            var command = new ServiceRoleOperateCommand();
            command.setClusterId(5);
            command.setServiceName("DS");
            command.setServiceRoleName("AlertServer");
            command.setCommandType(CommandType.STOP_SERVICE);
            command.setUpgradeId("upgrade");
            command.setExpectedPackageSha256("a".repeat(64));
            command.setDecompressPackageName("ds-3.4.3");
            command.setDsCommandIdentity(new DsCommandIdentity(5, 17, "upgrade", "recovery"));
            var result = local.stopServiceRole(roleRequest(command));
            assertThat(result.getExecResult()).isTrue();
            assertThat(result.getExecOut()).isEqualTo("DS_STOP_VERIFIED");
        } finally {
            localChannel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
            localServer.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void recoveryRestoresPreparedNodeAndStartsOnlyItsPinnedOldRole(@TempDir Path root) throws Exception {
        var ctor = ServiceNodeDeployment.class.getDeclaredConstructor(Path.class);
        ctor.setAccessible(true);
        ServiceNodeDeployment deployment = ctor.newInstance(root);
        Files.createDirectory(root.resolve("otel-0.156.0"));
        Files.writeString(root.resolve("otel-0.156.0/config.yaml"), "retained config");
        Files.createSymbolicLink(root.resolve("otelcollector"), Path.of("otel-0.156.0"));
        var plan = recoveryRequest().toBuilder().setServiceName("OTELCOLLECTOR").setCurrentInstallDir("otel-0.156.0")
                .setTargetInstallDir("otel-0.157.0").setStableLink("otelcollector").setSourceProgramVersion("0.156.0")
                .clearPinnedSourceRoles().addPinnedSourceRoles("OtelCollector").clearPinnedTargetRoles().addPinnedTargetRoles("OtelCollector").build();
        assertThat(deployment.execute(plan.toBuilder().setOperation(ServiceUpgradeOperation.PREPARE_NODE).build()).getResult()).isEqualTo(ServiceUpgradeResult.NODE_PREPARED);
        String name = "restore-prepared-node";
        Server localServer = InProcessServerBuilder.forName(name).directExecutor()
                .addService(new WorkerCommandGrpcService(schemaMigration, new DsCommandExecutionJournal(commandJournalDirectory), deployment)).build().start();
        ManagedChannel localChannel = InProcessChannelBuilder.forName(name).directExecutor().build();
        var local = WorkerCommandServiceGrpc.newBlockingStub(localChannel);
        try (var strategies = mockStatic(ServiceRoleStrategyContext.class)) {
            var strategy = mock(ServiceRoleStrategy.class);
            when(strategy.handler(any())).thenReturn(ExecResult.success("running"));
            strategies.when(() -> ServiceRoleStrategyContext.getServiceRoleHandler("OtelCollector")).thenReturn(strategy);
            local.executeServiceUpgrade(commandRequest(ServiceUpgradeOperation.OPEN_COMMAND));
            assertThat(local.executeServiceUpgrade(plan).getResult()).isEqualTo(ServiceUpgradeResult.RECOVERY_FENCE_READY);
            var cmd = new ServiceRoleOperateCommand();
            cmd.setClusterId(5);
            cmd.setServiceName("OTELCOLLECTOR");
            cmd.setServiceRoleName("OtelCollector");
            cmd.setCommandType(CommandType.START_SERVICE);
            cmd.setDecompressPackageName("otel-0.156.0");
            cmd.setDsCommandIdentity(new DsCommandIdentity(5, 17, "upgrade", "recovery"));
            assertThat(local.executeServiceUpgrade(plan.toBuilder().setOperation(ServiceUpgradeOperation.ADVANCE_RECOVERY)
                    .setRecoveryStage(com.datasophon.grpc.api.ServiceRecoveryStage.RECOVERY_RESTORE_AND_START).build()).getResult()).isEqualTo(ServiceUpgradeResult.RECOVERY_FENCE_READY);
            assertThat(local.startServiceRole(roleRequest(cmd)).getExecResult()).isFalse();
            for (var invalid : List.of(plan.toBuilder().setTargetInstallDir("foreign-dir").build(), plan.toBuilder().setTargetPackageSha256("c".repeat(64)).build())) {
                assertThat(local.executeServiceUpgrade(invalid.toBuilder().setOperation(ServiceUpgradeOperation.RESTORE_NODE).build()).getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
            }
            var restored = local.executeServiceUpgrade(plan.toBuilder().setOperation(ServiceUpgradeOperation.RESTORE_NODE).build());
            assertThat(restored.getResult()).isEqualTo(ServiceUpgradeResult.NODE_RESTORED);
            assertThat(restored.getCommandId()).isEqualTo("recovery");
            assertThat(Files.readString(root.resolve("otel-0.156.0/config.yaml"))).isEqualTo("retained config");
            assertThat(root.resolve("otel-0.157.0")).doesNotExist();
            assertThat(local.startServiceRole(roleRequest(cmd)).getExecResult()).isTrue();
            verify(strategy, times(1)).handler(any());
            assertThat(local.executeServiceUpgrade(plan.toBuilder().setOperation(ServiceUpgradeOperation.RESTORE_NODE).setCommandId("command").build()).getResult())
                    .isEqualTo(ServiceUpgradeResult.REJECTED);
            assertThat(local.executeServiceUpgrade(plan.toBuilder().setOperation(ServiceUpgradeOperation.CLOSE_RECOVERY).build()).getResult()).isEqualTo(ServiceUpgradeResult.RECOVERY_CLOSED);
            assertThat(local.executeServiceUpgrade(plan.toBuilder().setOperation(ServiceUpgradeOperation.RESTORE_NODE).build()).getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
            assertThat(local.serviceRoleStatus(roleRequest(cmd)).getExecResult()).isFalse();
        } finally {
            localChannel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
            localServer.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void timedOutInstallerShellAndConfigurationFailuresRetainActive(@TempDir Path root) throws Exception {
        Path tar = root.resolve("tar");
        Files.writeString(tar, "#!/bin/sh\nsleep 5 &\nwait\n");
        Files.setPosixFilePermissions(tar, java.util.Set.of(java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                java.nio.file.attribute.PosixFilePermission.OWNER_WRITE, java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE));
        var installer = new InstallServiceHandler() {
            @Override
            public ExecResult install(InstallServiceRoleCommand command) {
                return runCommand(List.of(tar.toString()), 1);
            }
        };
        var command = new InstallServiceRoleCommand();
        command.setClusterId(5);
        command.setServiceName("DS");
        command.setServiceRoleName("AlertServer");
        command.setDecompressPackageName("fixture-missing-install");
        command.setFrameCode("DDH");
        command.setPackageName("fixture.tar.gz");
        try (var loaders = mockStatic(ServiceLoaderUtil.class, org.mockito.Mockito.CALLS_REAL_METHODS); var shell = mockStatic(ShellUtils.class)) {
            loaders.when(() -> ServiceLoaderUtil.loadList(InstallServiceHandler.class)).thenReturn(new ArrayList<>(List.of(installer)));
            shell.when(() -> ShellUtils.exec(anyString(), any(), eq(60L))).thenReturn(ExecResult.error("unknown shell child"));
            for (String mode : List.of("tar-timeout", "shell-failure", "config-failure")) {
                var identity = new DsCommandIdentity(5, 17, "upgrade", mode);
                command.setDsCommandIdentity(identity);
                command.setHooks(List.of());
                stub.executeServiceUpgrade(commandRequest(ServiceUpgradeOperation.OPEN_COMMAND).toBuilder().setCommandId(mode).build());
                ExecResultPb result;
                if ("config-failure".equals(mode)) {
                    var config = new com.datasophon.common.command.GenerateServiceConfigCommand();
                    config.setServiceName("DS");
                    config.setServiceRoleName("AlertServer");
                    config.setClusterId(5);
                    config.setDecompressPackageName("fixture-missing-install");
                    config.setDsCommandIdentity(identity);
                    result = stub.configureServiceRole(ServiceRoleRequest.newBuilder().setJsonPayload(new ObjectMapper().writeValueAsString(config)).build());
                } else {
                    if ("shell-failure".equals(mode)) {
                        var hook = new com.datasophon.common.model.HookConfig();
                        hook.setType(com.datasophon.common.enums.HookType.PRE_INSTALL);
                        hook.setAction("sh");
                        hook.setParams(java.util.Map.of("commands", List.of(List.of("fixture", "fail"))));
                        command.setHooks(List.of(hook));
                    }
                    result = stub.installServiceRole(ServiceRoleRequest.newBuilder().setJsonPayload(new ObjectMapper().writeValueAsString(command)).build());
                }
                assertThat(result.getExecResult()).as(mode).isFalse();
                if ("tar-timeout".equals(mode)) {
                    assertThat(result.getExecOut()).contains("command timed out:", tar.toString());
                }
                Path journal = commandJournalDirectory.resolve(Sha256Utils.sha256Hex("5\n17\n" + mode));
                assertThat(journal.resolve("active")).isRegularFile();
                assertThat(stub.executeServiceUpgrade(commandRequest(ServiceUpgradeOperation.REVOKE_COMMAND).toBuilder().setCommandId(mode).build()).getResult())
                        .isEqualTo(ServiceUpgradeResult.INDETERMINATE);
            }
        }
    }

    @Test
    void postInstallMd5FailureAfterRealInstallCanRevokeButUnknownPreHookCannot(@TempDir Path root) throws Exception {
        String suffix = java.util.UUID.randomUUID().toString().replace("-", "");
        String directory = "test-post-" + suffix;
        String service = "TEST" + suffix;
        trackTestLock("operation-" + service.toUpperCase(java.util.Locale.ROOT) + ".lock");
        Path archive = root.resolve("fixture.zip");
        try (var zip = new java.util.zip.ZipOutputStream(Files.newOutputStream(archive))) {
            zip.putNextEntry(new java.util.zip.ZipEntry("fixture.conf"));
            zip.write("installed".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        var download = new com.datasophon.common.storage.vo.DownloadResult();
        download.setTarget(archive.toString());
        download.setChange(false);
        var packages = mock(com.datasophon.common.storage.PackageStorage.class);
        when(packages.downloadPackageToLocal("fixture.zip")).thenReturn(download);
        var metadata = mock(com.datasophon.common.storage.MetaStorage.class);
        doAnswer(call -> {
            com.datasophon.common.storage.MetaStorage.OutputStreamSupplier supplier = call.getArgument(2);
            try (var out = supplier.get()) {
                out.write("wrong md5".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            return null;
        }).when(metadata).downResource(any(), anyString(), any());
        var command = new InstallServiceRoleCommand();
        command.setClusterId(5);
        command.setServiceName(service);
        command.setServiceRoleName("FixtureRole");
        command.setFrameCode("DDH");
        command.setPackageName("fixture.zip");
        command.setCreateDecompressDir(true);
        command.setDecompressPackageName(directory);
        command.setDsCommandIdentity(new DsCommandIdentity(5, 17, "upgrade", "command"));
        var post = new com.datasophon.common.model.HookConfig();
        post.setType(com.datasophon.common.enums.HookType.POST_INSTALL);
        post.setAction("download");
        post.setParams(java.util.Map.of("from", "control.sh", "to", "control.sh", "md5", "0".repeat(32)));
        command.setHooks(List.of(post));
        Path installed = Path.of(Constants.INSTALL_PATH, directory);
        Path link = Path.of(Constants.INSTALL_PATH, service.toLowerCase(java.util.Locale.ROOT));
        try (
                var storages = mockStatic(com.datasophon.common.storage.StorageUtils.class);
                var loaders = mockStatic(ServiceLoaderUtil.class, org.mockito.Mockito.CALLS_REAL_METHODS);
                var shell = mockStatic(ShellUtils.class)) {
            storages.when(com.datasophon.common.storage.StorageUtils::getPackageStorage).thenReturn(packages);
            storages.when(com.datasophon.common.storage.StorageUtils::getMetaStorage).thenReturn(metadata);
            loaders.when(() -> ServiceLoaderUtil.loadList(InstallServiceHandler.class)).thenReturn(new ArrayList<>(List.of(new InstallServiceHandler())));
            shell.when(() -> ShellUtils.execShell("unknown successful hook")).thenReturn(ExecResult.success("could leave child"));
            stub.executeServiceUpgrade(commandRequest(ServiceUpgradeOperation.OPEN_COMMAND));
            var result = stub.installServiceRole(ServiceRoleRequest.newBuilder().setJsonPayload(new ObjectMapper().writeValueAsString(command)).build());
            assertThat(result.getExecResult()).isFalse();
            assertThat(result.getExecOut()).contains("MD5");
            assertThat(Files.readString(installed.resolve("fixture.conf"))).isEqualTo("installed");
            assertThat(link).isSymbolicLink();
            assertThat(stub.executeServiceUpgrade(commandRequest(ServiceUpgradeOperation.REVOKE_COMMAND)).getResult()).isEqualTo(ServiceUpgradeResult.COMMAND_REVOKED_QUIESCENT);
            command.setDsCommandIdentity(new DsCommandIdentity(5, 17, "upgrade", "unknown-pre"));
            var pre = new com.datasophon.common.model.HookConfig();
            pre.setType(com.datasophon.common.enums.HookType.PRE_INSTALL);
            pre.setAction("execShell");
            pre.setParams(java.util.Map.of("commands", List.of("unknown successful hook")));
            command.setHooks(List.of(pre, post));
            stub.executeServiceUpgrade(commandRequest(ServiceUpgradeOperation.OPEN_COMMAND).toBuilder().setCommandId("unknown-pre").build());
            result = stub.installServiceRole(ServiceRoleRequest.newBuilder().setJsonPayload(new ObjectMapper().writeValueAsString(command)).build());
            assertThat(result.getExecResult()).isFalse();
            assertThat(result.getExecOut()).contains("MD5");
            assertThat(stub.executeServiceUpgrade(commandRequest(ServiceUpgradeOperation.REVOKE_COMMAND).toBuilder().setCommandId("unknown-pre").build()).getResult())
                    .isEqualTo(ServiceUpgradeResult.INDETERMINATE);
        } finally {
            Files.deleteIfExists(link);
            if (Files.isDirectory(installed, LinkOption.NOFOLLOW_LINKS)) {
                try (var walk = Files.walk(installed)) {
                    for (Path path : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                        Files.delete(path);
                    }
                }
            }
            Files.deleteIfExists(Path.of(Constants.INSTALL_PATH, ".install_meta", directory + ".md5"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rollbackGrantRequiresOperatorStopEnrollmentEvenWhenNoRoleWasStopped(boolean enrolled) {
        var open = commandRequest(ServiceUpgradeOperation.OPEN_COMMAND);
        assertThat(stub.executeServiceUpgrade(open).getResult()).isEqualTo(ServiceUpgradeResult.COMMAND_FENCE_READY);
        var stop = open.toBuilder().setCommandId("operator-stop").build();
        if (enrolled) {
            assertThat(stub.executeServiceUpgrade(stop).getResult()).isEqualTo(ServiceUpgradeResult.COMMAND_FENCE_READY);
        }
        var revoke = commandRequest(ServiceUpgradeOperation.REVOKE_COMMAND);
        assertThat(stub.executeServiceUpgrade(revoke).getResult()).isEqualTo(ServiceUpgradeResult.COMMAND_REVOKED_QUIESCENT);
        var revokeStop = revoke.toBuilder().setCommandId(stop.getCommandId()).build();
        assertThat(stub.executeServiceUpgrade(revokeStop).getResult()).isEqualTo(enrolled
                ? ServiceUpgradeResult.COMMAND_REVOKED_QUIESCENT
                : ServiceUpgradeResult.INDETERMINATE);
        var grant = stub.executeServiceUpgrade(recoveryRequest().toBuilder().setOperatorStopCommandId(stop.getCommandId()).build());
        assertThat(grant.getResult()).isEqualTo(enrolled ? ServiceUpgradeResult.RECOVERY_FENCE_READY : ServiceUpgradeResult.REJECTED);
        if (!enrolled) {
            assertThat(grant.getDetail()).contains("not durably revoked and quiescent");
            assertThat(stub.executeServiceUpgrade(stop).getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
            assertThat(stub.executeServiceUpgrade(revokeStop).getResult()).isEqualTo(ServiceUpgradeResult.INDETERMINATE);
        }
    }

    private static ServiceUpgradeRequest recoveryRequest() {
        return commandRequest(ServiceUpgradeOperation.OPEN_RECOVERY).toBuilder().setCommandId("recovery")
                .setOriginalCommandId("command").setServiceName("DS").setNodeKind(com.datasophon.grpc.api.ServiceNodeKind.EXISTING)
                .setCurrentInstallDir("ds-3.4.1").setTargetInstallDir("ds-3.4.3").setStableLink("ds")
                .setNodePlanDigest("b".repeat(64)).addPinnedSourceRoles("AlertServer").addPinnedTargetRoles("AlertServer")
                .setRecoveryStage(com.datasophon.grpc.api.ServiceRecoveryStage.RECOVERY_STOP).build();
    }

    @Test
    void installAdmissionUsesTypedConfigurationAndIsDeniedAfterDurableRevocation() throws Exception {
        var identity = new com.datasophon.common.model.DsCommandIdentity(5, 17, "install-admission", "install-command");
        var command = new com.datasophon.common.command.GenerateServiceConfigCommand();
        command.setClusterId(5);
        command.setServiceName("DS");
        command.setServiceRoleName("MasterServer");
        command.setExpectedPackageSha256("a".repeat(64));
        command.setDsCommandIdentity(identity);
        var config = new com.datasophon.common.model.ServiceConfig();
        config.setName("databaseUrl");
        config.setValue("jdbc:mysql://database:3306/ds");
        var generator = new com.datasophon.common.model.Generators();
        generator.setFilename("env.sh");
        command.setCofigFileMap(java.util.Map.of(generator, List.of(config)));
        var mapper = new ObjectMapper();
        var request = ServiceRoleRequest.newBuilder().setJsonPayload(mapper.writeValueAsString(command))
                .setConfigMapJson(mapper.writeValueAsString(com.datasophon.common.model.ConfigFileEntry.fromMap(command.getCofigFileMap()))).build();
        org.mockito.Mockito.doAnswer(call -> {
            com.datasophon.common.command.GenerateServiceConfigCommand actual = call.getArgument(0);
            assertThat(actual.getDsCommandIdentity()).isEqualTo(identity);
            assertThat(actual.getCofigFileMap().values().iterator().next().getFirst().getValue()).isEqualTo(config.getValue());
            return ServiceUpgradeReply.newBuilder().setResult(ServiceUpgradeResult.SCHEMA_EMPTY).setSchemaFingerprint("b".repeat(64))
                    .setTargetPackageSha256("a".repeat(64)).build();
        }).when(schemaMigration).inspectEmptyInstall(any(), any(), any());
        var fence = ServiceUpgradeRequest.newBuilder().setClusterId(5).setServiceInstanceId(17).setUpgradeId(identity.upgradeId())
                .setCommandId(identity.commandId()).setTargetPackageSha256("a".repeat(64));
        assertThat(stub.executeServiceUpgrade(fence.setOperation(ServiceUpgradeOperation.OPEN_COMMAND).build()).getResult()).isEqualTo(ServiceUpgradeResult.COMMAND_FENCE_READY);
        var reply = stub.inspectServiceInstall(request);
        assertThat(reply.getResult()).isEqualTo(ServiceUpgradeResult.SCHEMA_EMPTY);
        assertThat(reply.getCommandId()).isEqualTo(identity.commandId());
        assertThat(reply.getUpgradeId()).isEqualTo(identity.upgradeId());
        assertThat(stub.executeServiceUpgrade(fence.setOperation(ServiceUpgradeOperation.REVOKE_COMMAND).build()).getResult()).isEqualTo(ServiceUpgradeResult.COMMAND_REVOKED_QUIESCENT);
        assertThat(stub.inspectServiceInstall(request).getResult()).isEqualTo(ServiceUpgradeResult.INDETERMINATE);
        verify(schemaMigration, times(1)).inspectEmptyInstall(any(), any(), any());
    }

    private void trackTestLock(String name) {
        Path file = nodeLockDirectory.resolve(name);
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
            testLockFiles.add(file);
        }
    }

    @BeforeEach
    void setUp(@TempDir Path receipts) throws IOException {
        installRootExisted = Files.isDirectory(Path.of(Constants.INSTALL_PATH));
        Files.createDirectories(Path.of(Constants.INSTALL_PATH));
        nodeLockDirectoryExisted = Files.exists(nodeLockDirectory);
        for (String name : List.of("operation.lock", "operation-GLOBAL.lock", "operation-DS.lock",
                "operation-APISIX.lock", "operation-FIXTURE.lock", "operation-OTELCOLLECTOR.lock")) {
            trackTestLock(name);
        }
        schemaMigration = spy(new DsSchemaMigration());
        server = InProcessServerBuilder.forName(SERVER_NAME)
                .directExecutor()
                .addService(new WorkerCommandGrpcService(schemaMigration, new DsCommandExecutionJournal(commandJournalDirectory),
                        new ServiceNodeDeployment(), new OtelCollectorRoleStopVerifier(), 1000L,
                        new ConfigurationReceipts(receipts, Clock.systemUTC(), Duration.ofDays(14))))
                .build()
                .start();
        channel = InProcessChannelBuilder.forName(SERVER_NAME)
                .directExecutor()
                .build();
        stub = WorkerCommandServiceGrpc.newBlockingStub(channel);
    }

    @AfterEach
    void tearDown() throws Exception {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        for (Path lockFile : testLockFiles) {
            Files.deleteIfExists(lockFile);
        }
        if (!nodeLockDirectoryExisted && Files.isDirectory(nodeLockDirectory)) {
            boolean empty;
            try (var children = Files.list(nodeLockDirectory)) {
                empty = children.findAny().isEmpty();
            }
            if (empty) {
                Files.delete(nodeLockDirectory);
            }
        }
        if (!installRootExisted && Files.isDirectory(Path.of(Constants.INSTALL_PATH))) {
            boolean empty;
            try (var children = Files.list(Path.of(Constants.INSTALL_PATH))) {
                empty = children.findAny().isEmpty();
            }
            if (empty) {
                Files.delete(Path.of(Constants.INSTALL_PATH));
            }
        }
    }

    @Test
    void restartProbeIsReadOnlyAndIncompleteIdentitiesNeverReachLegacyStrategies() throws Exception {
        try (var strategies = mockStatic(ServiceRoleStrategyContext.class)) {
            var strategy = mock(ServiceRoleStrategy.class);
            strategies.when(() -> ServiceRoleStrategyContext.getServiceRoleHandler("OtelCollector")).thenReturn(strategy);
            var probe = RestartInspectionRequest.newBuilder().setPreflight(true).build();
            var answer = stub.inspectRoleRestart(probe);
            assertThat(answer.getIdentity()).isEqualTo(probe);
            assertThat(answer.hasStop()).isFalse();
            assertThat(answer.hasStart()).isFalse();
            var cmd = new ServiceRoleOperateCommand();
            cmd.setServiceName("OTELCOLLECTOR");
            cmd.setServiceRoleName("OtelCollector");
            var incomplete = roleRequest(cmd).toBuilder().setAttemptId("partial").build();
            assertThat(stub.stopServiceRole(incomplete).getExecutionStatus()).isEqualTo(ExecResultPb.ExecutionStatus.REJECTED);
            assertThat(stub.startServiceRole(incomplete).getExecutionStatus()).isEqualTo(ExecResultPb.ExecutionStatus.REJECTED);
            verifyNoInteractions(strategy);
            when(strategy.restart(any())).thenReturn(ExecResult.success());
            assertThat(stub.restartServiceRole(roleRequest(cmd)).getExecResult()).isTrue();
            verify(strategy).restart(any());
            org.mockito.Mockito.verifyNoMoreInteractions(strategy);
        }
    }

    // ─── Ping ────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("ping 返回 execResult=true, execOut=pong")
    void ping_returnsPong() {
        ExecResultPb result = stub.ping(PingRequest.newBuilder().setMessage("ping").build());

        assertThat(result.getExecResult()).isTrue();
        assertThat(result.getExecOut()).isEqualTo("pong");
    }

    // ─── ExecuteCmd ──────────────────────────────────────────────────────────

    @Test
    @DisplayName("executeCmd: commandLine 优先并保留原来的标准输出约定")
    void executeCmd_withCommandLine_routesToExecShell() {
        ExecResultPb result = stub.executeCmd(ExecuteCmdRequest.newBuilder()
                .setCommandLine("echo active").addCommands("unused").build());
        assertThat(result.getExecResult()).isTrue();
        assertThat(result.getExecOut()).isEqualTo("active");
        assertThat(result.getExecErrOut()).isEmpty();
        assertThat(result.hasExitCode()).isTrue();
        assertThat(result.getExitCode()).isZero();
        assertThat(result.getExecutionStatus()).isEqualTo(ExecutionStatus.EXITED);
        assertThat(result.getProbeStatus()).isEqualTo(ProbeStatus.PROBE_UNKNOWN);
    }

    @Test
    void executeCmdWithoutContractDoesNotTreatExitThreeAsStopped() {
        ExecResultPb result = stub.executeCmd(ExecuteCmdRequest.newBuilder()
                .addAllCommands(List.of("sh", "-c", "printf same; exit 3")).build());
        assertThat(result.getExecResult()).isFalse();
        assertThat(result.getExecOut()).isEqualTo("same");
        assertThat(result.getExecErrOut()).isEmpty();
        assertThat(result.getExecutionStatus()).isEqualTo(ExecutionStatus.EXITED);
        assertThat(result.getExitCode()).isEqualTo(3);
        assertThat(result.getReasonCode()).isEqualTo(ReasonCode.NO_CONTRACT);
        assertThat(result.getProbeStatus()).isEqualTo(ProbeStatus.PROBE_UNKNOWN);
    }

    @Test
    void admissionRepliesOnceEvenIfTheHandlerFailsOrTheTransportCloses() throws Exception {
        var pool = new WorkerCommandPool("worker-reply-test-", 1, 1);
        var terminal = new CountDownLatch(2);
        class Observer implements StreamObserver<ExecResultPb> {
            final List<String> callbacks = new ArrayList<>();

            @Override
            public void onNext(ExecResultPb value) {
                callbacks.add("next");
            }

            @Override
            public void onError(Throwable error) {
                callbacks.add("error");
                terminal.countDown();
            }

            @Override
            public void onCompleted() {
                callbacks.add("completed");
                terminal.countDown();
                throw new IllegalStateException("client closed");
            }
        }
        var closed = new Observer();
        var failed = new Observer();
        try {
            pool.submit(closed, ExecResultPb.getDefaultInstance(), reply -> {
                reply.onNext(ExecResultPb.getDefaultInstance());
                reply.onCompleted();
            });
            pool.submit(failed, ExecResultPb.getDefaultInstance(), reply -> {
                throw new IllegalStateException("handler failed");
            });
            assertThat(terminal.await(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdown();
        }
        assertThat(closed.callbacks).containsExactly("next", "completed");
        assertThat(failed.callbacks).containsExactly("error");
        assertThat(pool.snapshot().completed()).isEqualTo(2);
        assertThat(pool.snapshot().inFlight()).isZero();
    }

    @Test
    void emptyCommandIsExplicitlyRejectedBeforeExecution() {
        try (var shell = mockStatic(ShellUtils.class)) {
            var result = stub.executeCmd(ExecuteCmdRequest.getDefaultInstance());
            assertThat(result.getExecutionStatus()).isEqualTo(ExecutionStatus.REJECTED);
            assertThat(result.getReasonCode()).isEqualTo(ReasonCode.INVALID_COMMAND);
            assertThat(result.hasExitCode()).isFalse();
            assertThat(result.getExecResult()).isFalse();
            assertThat(result.getProbeStatus()).isEqualTo(ProbeStatus.PROBE_UNKNOWN);
            shell.verifyNoInteractions();
        }
    }

    @Test
    void startFailureAndTimeoutDoNotInventAnExitCode() {
        var request = ExecuteCmdRequest.newBuilder().addCommands("/no-such-directory/ao02/missing").build();
        var failed = stub.executeCmd(request);
        assertThat(failed.getExecutionStatus()).isEqualTo(ExecutionStatus.START_FAILED);
        assertThat(failed.getReasonCode()).isEqualTo(ReasonCode.PROCESS_START_FAILED);
        assertThat(failed.getExecErrOut()).contains("IOException");
        assertThat(failed.hasExitCode()).isFalse();
        assertThat(failed.getProbeStatus()).isEqualTo(ProbeStatus.PROBE_UNKNOWN);
        try (var shell = mockStatic(ShellUtils.class)) {
            shell.when(() -> ShellUtils.execWithOutcome(Constants.INSTALL_PATH, request.getCommandsList(), 60L))
                    .thenReturn(new ShellUtils.Outcome(ExecResult.error("same"), ShellUtils.ProcessStatus.TIMED_OUT, null));
            var timeout = stub.executeCmd(request);
            assertThat(timeout.getExecutionStatus()).isEqualTo(ExecutionStatus.TIMED_OUT);
            assertThat(timeout.getReasonCode()).isEqualTo(ReasonCode.PROCESS_TIMEOUT);
            assertThat(timeout.hasExitCode()).isFalse();
            assertThat(timeout.getProbeStatus()).isEqualTo(ProbeStatus.PROBE_UNKNOWN);
        }
    }

    @Test
    void otelStatusRequiresVersionAndReviewedScript(@TempDir Path root) throws IOException {
        var command = List.of("otelcollector/control.sh", "status");
        Path home = Files.createDirectory(root.resolve(ProbeOutcome.OTEL_HOME));
        Path script = Files.copy(OTEL_CONTROL, home.resolve("control.sh"));
        Path link = Files.createSymbolicLink(root.resolve("otelcollector"), home);
        assertThat(StatusProgram.trustedOtelStatus(root, command)).isTrue();
        Files.delete(link);
        Files.createSymbolicLink(link, Files.move(home, root.resolve("other-version")));
        assertThat(StatusProgram.trustedOtelStatus(root, command)).isFalse();
        Files.move(root.resolve("other-version"), home);
        Files.writeString(script, "#!/bin/sh\nexit 3\n");
        assertThat(StatusProgram.trustedOtelStatus(root, List.of(ProbeOutcome.OTEL_HOME + "/control.sh", "status"))).isFalse();
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 3, 4, 42})
    void otelStatusRequiresEvidenceBeforeAndAfterExecution(int code) {
        var command = List.of("otelcollector/control.sh", "status");
        var request = ExecuteCmdRequest.newBuilder().addAllCommands(command).build();
        try (var programs = mockStatic(StatusProgram.class); var shell = mockStatic(ShellUtils.class)) {
            programs.when(() -> StatusProgram.trustedOtelStatus(Path.of(Constants.INSTALL_PATH), command))
                    .thenReturn(true, true, true, false);
            shell.when(() -> ShellUtils.execWithOutcome(Constants.INSTALL_PATH, command, 60L))
                    .thenReturn(new ShellUtils.Outcome(code == 0 ? ExecResult.success("same") : ExecResult.error("same"),
                            ShellUtils.ProcessStatus.EXITED, code));
            var result = stub.executeCmd(request);
            assertThat(result.hasExitCode()).isTrue();
            assertThat(result.getExitCode()).isEqualTo(code);
            assertThat(result.getExecutionStatus()).isEqualTo(ExecutionStatus.EXITED);
            assertThat(result.getReasonCode()).isEqualTo(ReasonCode.OTELCOLLECTOR_0_157_0_STATUS);
            assertThat(result.getProbeStatus()).isEqualTo(switch (code) {
                case 0 -> ProbeStatus.RUNNING;
                case 3 -> ProbeStatus.STOPPED;
                default -> ProbeStatus.PROBE_UNKNOWN;
            });
            var changed = stub.executeCmd(request);
            assertThat(changed.getReasonCode()).isEqualTo(ReasonCode.NO_CONTRACT);
            assertThat(changed.getProbeStatus()).isEqualTo(ProbeStatus.PROBE_UNKNOWN);
        }
    }

    // ─── GetLog ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("getLog: 绝对路径文件存在 → 返回文件内容")
    void getLog_absolutePathExists_returnsContent(@TempDir Path tempDir) throws IOException {
        Path logFile = tempDir.resolve("service.log");
        Files.writeString(logFile, "INFO startup\nWARN slow query\nERROR disk full\n");

        ExecResultPb result = stub.getLog(
                GetLogRequest.newBuilder()
                        .setLogFile(logFile.toString())
                        .setBaseDir("/some/base")
                        .build());

        assertThat(result.getExecResult()).isTrue();
        assertThat(result.getExecOut())
                .contains("INFO startup")
                .contains("WARN slow query")
                .contains("ERROR disk full");
    }

    @Test
    @DisplayName("getLog: 文件不存在 → 返回 'can not find log file'")
    void getLog_fileNotFound_returnsFallbackMessage() {
        ExecResultPb result = stub.getLog(
                GetLogRequest.newBuilder()
                        .setLogFile("/absolute/nonexistent/path/service.log")
                        .setBaseDir("/base")
                        .build());

        assertThat(result.getExecResult()).isTrue();
        assertThat(result.getExecOut()).isEqualTo("can not find log file");
    }

    @Test
    @DisplayName("getLog: 相对路径 → 拼接 baseDir 后读取")
    void getLog_relativePath_usesBaseDir(@TempDir Path tempDir) throws IOException {
        // 相对路径（不以 / 开头）→ baseDir + "/" + "/" + logFile
        Path logFile = tempDir.resolve("app.log");
        Files.writeString(logFile, "relative log line\n");

        ExecResultPb result = stub.getLog(
                GetLogRequest.newBuilder()
                        .setLogFile("app.log")
                        .setBaseDir(tempDir.toString())
                        .build());

        // 路径拼接为 baseDir + // + "app.log" = tempDir//app.log（Linux 下等价于 tempDir/app.log）
        assertThat(result.getExecResult()).isTrue();
        assertThat(result.getExecOut()).contains("relative log line");
    }

    @Test
    @DisplayName("DS 四角色的 start 和 restart 都在执行命令前经过 schema 只读门禁")
    void allDolphinSchedulerRolesRequireSchemaGateBeforeStartAndRestart() throws Exception {
        for (String role : List.of("MasterServer", "ApiServer", "WorkerServer", "AlertServer")) {
            ExecResultPb start = stub.startServiceRole(dsRoleRequest(role, CommandType.UPGRADE_SERVICE));
            ExecResultPb restart = stub.restartServiceRole(dsRoleRequest(role, CommandType.RESTART_SERVICE));

            assertThat(start.getExecResult()).as(role + " start").isFalse();
            assertThat(start.getExecOut()).as(role + " start").contains("无法验证 DolphinScheduler 元数据库");
            assertThat(restart.getExecResult()).as(role + " restart").isFalse();
            assertThat(restart.getExecOut()).as(role + " restart").contains("无法验证 DolphinScheduler 元数据库");
        }
    }

    @Test
    @DisplayName("DS 四角色全部归口至 ServiceRoleStrategyContext 且按角色实例 logger 分流任务日志")
    void allDolphinSchedulerRolesRouteThroughStrategyContextWithTaskScopedLogger() throws Exception {
        Map<String, Class<?>> expected = Map.of(
                "MasterServer", DSMasterHandlerStrategy.class,
                "ApiServer", DSApiHandlerStrategy.class,
                "WorkerServer", DSWorkerHandlerStrategy.class,
                "AlertServer", DSAlertHandlerStrategy.class);
        for (var entry : expected.entrySet()) {
            ServiceRoleStrategy strategy = ServiceRoleStrategyContext.getServiceRoleHandler(entry.getKey());
            assertThat(strategy).isInstanceOf(entry.getValue());
            AbstractDolphinSchedulerRoleStrategy dsStrategy = (AbstractDolphinSchedulerRoleStrategy) strategy;
            assertThat(dsStrategy.getLogger().getName()).isEqualTo(
                    TaskConstants.createLoggerName("DS", entry.getKey(), entry.getValue()));

            ServiceRoleOperateCommand lowercaseDs = new ServiceRoleOperateCommand();
            lowercaseDs.setServiceName("ds");
            lowercaseDs.setServiceRoleName(entry.getKey());
            lowercaseDs.setDecompressPackageName("missing-ds-schema-gate-package");
            lowercaseDs.setCommandType(CommandType.START_SERVICE);
            ExecResultPb start = stub.startServiceRole(ServiceRoleRequest.newBuilder()
                    .setJsonPayload(new ObjectMapper().writeValueAsString(lowercaseDs))
                    .build());
            assertThat(start.getExecResult()).isFalse();
            assertThat(start.getExecOut()).contains("无法验证 DolphinScheduler 元数据库");
        }
    }

    @Test
    @DisplayName("DS 状态 RPC 不把缺失安装或未证实进程当成 running")
    void dsStatusRequiresVerifiedRunningProcess() throws Exception {
        ExecResultPb result = stub.serviceRoleStatus(dsRoleRequest("WorkerServer", CommandType.START_SERVICE));

        Path root = Path.of(Constants.INSTALL_PATH).toAbsolutePath().normalize();
        if (Files.isDirectory(root)) {
            root = root.toRealPath();
        }
        boolean absent = !Files.exists(root.resolve("missing-ds-schema-gate-package"), LinkOption.NOFOLLOW_LINKS)
                && !Files.exists(root.resolve("ds"), LinkOption.NOFOLLOW_LINKS);
        assertThat(result.getExecResult()).isFalse();
        if (!absent) {
            assertThat(result.getExecOut()).contains("status could not be verified");
        } else if (!Files.isDirectory(Path.of("/proc"))) {
            assertThat(result.getExecOut()).isEqualTo("Linux process information is unavailable");
        } else {
            assertThat(result.getExecOut()).isIn(
                    DolphinSchedulerRoleStopVerifier.VERIFIED_ABSENT_STOP,
                    "DolphinScheduler role JVM is still alive after install directory removal",
                    "Linux process information is unavailable");
        }
        assertThat(result.getExecOut()).doesNotContain("DS_STOP_VERIFIED");
    }

    @Test
    @DisplayName("DS stop RPC 的缺失进程证据不会返回停机回执")
    void dsStopFailsClosedWithoutPhysicalRoleEvidence() throws Exception {
        ExecResultPb result = stub.stopServiceRole(dsRoleRequest("ApiServer", CommandType.STOP_SERVICE));

        assertThat(result.getExecResult()).isFalse();
        assertThat(result.getExecOut()).doesNotContain("DS_STOP_VERIFIED");
    }

    @Test
    @DisplayName("ExecuteServiceUpgrade RPC 把未知/空操作作为 REJECTED 回执返回")
    void executeServiceUpgradeRoutesToSchemaExecutor() {
        ServiceUpgradeReply reply = stub.executeServiceUpgrade(ServiceUpgradeRequest.getDefaultInstance());

        assertThat(reply.getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
        assertThat(reply.getDetail()).contains("operation");
    }

    private static Stream<Arguments> schemaOperationsWithAndWithoutCommand() {
        return Stream.of(ServiceUpgradeOperation.INSPECT_SCHEMA, ServiceUpgradeOperation.VERIFY_SCHEMA,
                ServiceUpgradeOperation.VERIFY_MIGRATION_QUIESCENCE, ServiceUpgradeOperation.INITIALIZE_SCHEMA,
                ServiceUpgradeOperation.MIGRATE_SCHEMA)
                .flatMap(operation -> Stream.of(Arguments.of(operation, "command"), Arguments.of(operation, "")));
    }

    @ParameterizedTest
    @MethodSource("schemaOperationsWithAndWithoutCommand")
    void colonInUpgradeIdIsRejectedBeforeSchemaDispatch(ServiceUpgradeOperation operation, String commandId) {
        var request = commandRequest(operation).toBuilder().setUpgradeId("upgrade:343").setCommandId(commandId).build();
        var reply = stub.executeServiceUpgrade(request);

        assertThat(reply.getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
        assertThat(reply.getDetail()).contains(commandId.isEmpty() ? "升级 ID" : "Invalid DS command identity");
        verifyNoInteractions(schemaMigration);
    }

    @Test
    void schemaMutationDoesNotOccupyTheRpcExecutorOrQueueAnotherWriter() throws Exception {
        ServiceUpgradeRequest request = ServiceUpgradeRequest.newBuilder()
                .setOperation(ServiceUpgradeOperation.INITIALIZE_SCHEMA).setUpgradeId("first-writer").build();
        CountDownLatch writerStarted = new CountDownLatch(1);
        CountDownLatch writerFinished = new CountDownLatch(1);
        ServiceUpgradeReply firstReply = ServiceUpgradeReply.newBuilder().setUpgradeId(request.getUpgradeId())
                .setResult(ServiceUpgradeResult.SCHEMA_INITIALIZED).build();
        doAnswer(call -> {
            writerStarted.countDown();
            if (!writerFinished.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("schema writer was not released");
            }
            return firstReply;
        }).when(schemaMigration).execute(eq(request), any(), any(), any());

        var first = WorkerCommandServiceGrpc.newFutureStub(channel).withDeadlineAfter(8, TimeUnit.SECONDS)
                .executeServiceUpgrade(request);
        try {
            assertThat(writerStarted.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(first.isDone()).isFalse();
            assertThat(stub.withDeadlineAfter(2, TimeUnit.SECONDS).ping(PingRequest.getDefaultInstance())
                    .getExecResult()).isTrue();
            ServiceUpgradeReply other = stub.withDeadlineAfter(2, TimeUnit.SECONDS).executeServiceUpgrade(
                    request.toBuilder().setUpgradeId("second-writer").build());
            assertThat(other.getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
            assertThat(other.getDetail()).contains("executor is busy");
        } finally {
            writerFinished.countDown();
        }
        assertThat(first.get(3, TimeUnit.SECONDS)).isEqualTo(firstReply);
    }

    @Test
    void quiescenceOperationRequiresAnExplicitDispatchFactOverRpc() {
        ServiceUpgradeReply reply = stub.executeServiceUpgrade(ServiceUpgradeRequest.newBuilder()
                .setOperation(ServiceUpgradeOperation.VERIFY_MIGRATION_QUIESCENCE)
                .setUpgradeId("quiescence-17").setClusterId(1).setServiceInstanceId(17)
                .setCurrentInstallDir("missing-ds").setSourceProgramVersion("3.4.1")
                .setExpectedSchemaFingerprint("b".repeat(64)).setTargetPackageSha256("a".repeat(64)).build());

        assertThat(reply.getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
        assertThat(reply.getDetail()).contains("schema_mutation_dispatched");
    }

    @Test
    void nodeOperationsReachTheNodeDeploymentValidator() {
        for (ServiceUpgradeOperation operation : List.of(ServiceUpgradeOperation.PREPARE_NODE, ServiceUpgradeOperation.RESTORE_NODE)) {
            ServiceUpgradeReply reply = stub.executeServiceUpgrade(ServiceUpgradeRequest.newBuilder()
                    .setOperation(operation)
                    .setUpgradeId("known-attempt")
                    .build());

            assertThat(reply.getResult()).as(operation.name()).isEqualTo(ServiceUpgradeResult.REJECTED);
            assertThat(reply.getUpgradeId()).isEqualTo("known-attempt");
            if (operation == ServiceUpgradeOperation.RESTORE_NODE) {
                assertThat(reply.getDetail()).contains("command identity");
            } else {
                assertThat(reply.getDetail()).contains("cluster_id", "service_instance_id");
            }
        }
    }

    @Test
    void pinnedFirstInstallUsesWorkerResolvedDirectoryUnderCommandFence() throws Exception {
        assertThat(stub.executeServiceUpgrade(commandRequest(ServiceUpgradeOperation.OPEN_COMMAND)).getResult())
                .isEqualTo(ServiceUpgradeResult.COMMAND_FENCE_READY);
        String directory = "apache-dolphinscheduler-3.4.3-bin";
        InstallServiceRoleCommand command = new InstallServiceRoleCommand();
        command.setClusterId(5);
        command.setServiceName("DS");
        command.setServiceRoleName("MasterServer");
        command.setDecompressPackageName(directory);
        command.setExpectedPackageSha256("a".repeat(64));
        command.setDsCommandIdentity(new com.datasophon.common.model.DsCommandIdentity(5, 17, "upgrade", "command"));
        ServiceRoleRequest request = ServiceRoleRequest.newBuilder()
                .setJsonPayload(new ObjectMapper().writeValueAsString(command))
                .build();

        InstallServiceHandler handler = mock(InstallServiceHandler.class);
        when(handler.match(any())).thenReturn(true);
        when(handler.installWithOutcome(any())).thenAnswer(call -> com.datasophon.worker.utils.ActionOutcome.uncertain(handler.install(call.getArgument(0))));
        when(handler.install(any())).thenAnswer(call -> {
            InstallServiceRoleCommand actual = call.getArgument(0);
            assertThat(actual.getNormalPkgDir()).isEqualTo(directory);
            assertThat(actual.getExpectedPackageSha256()).isEqualTo(command.getExpectedPackageSha256());
            return ExecResult.success();
        });
        when(handler.createLink(any())).thenReturn(ExecResult.success("link created"));
        try (MockedStatic<ServiceLoaderUtil> loaders = mockStatic(ServiceLoaderUtil.class)) {
            loaders.when(() -> ServiceLoaderUtil.loadList(InstallServiceHandler.class))
                    .thenReturn(new ArrayList<>(List.of(handler)));
            ExecResultPb result = stub.installServiceRole(request);
            assertThat(result.getExecResult()).withFailMessage(result.getExecOut()).isTrue();
            verify(handler).install(any());
            verify(handler).createLink(any());
        }
    }

    @Test
    void unknownConfigurationIsNotFoundWithoutSuccessEvidence() {
        var query = CommandReceiptRequest.newBuilder().setLogicalCommandId(UUID.randomUUID().toString()).setAttemptId(UUID.randomUUID().toString())
                .setPayloadDigest("b".repeat(64)).build();
        var reply = stub.queryCommandReceipt(query);
        assertThat(reply.getStatus()).isEqualTo(CommandReceiptReply.Status.NOT_FOUND);
        assertThat(reply.hasSucceeded()).isFalse();
    }

    @Test
    void malformedConfigIsRefusedWithoutEchoingItsContents() {
        var reply = stub.configureServiceRole(ServiceRoleRequest.newBuilder()
                .setJsonPayload("{\"serviceName\":\"FIXTURE\"}").setConfigMapJson("synthetic-malformed-value").build());
        assertThat(reply.getExecResult()).isFalse();
        assertThat(reply.getExecutionStatus()).isEqualTo(ExecutionStatus.REJECTED);
        assertThat(reply.getExecOut()).doesNotContain("synthetic-malformed-value");
    }

    @Test
    void oldAndIdentifiedCommandsWriteTheSameConfigurationWithoutLoggingValues(@TempDir Path target) throws Exception {
        String passwordMarker = java.util.UUID.randomUUID().toString();
        String opaqueMarker = java.util.UUID.randomUUID().toString();
        var generator = new Generators();
        generator.setFilename("config.yaml");
        generator.setConfigFormat("yaml");
        generator.setOutputDirectory(target.toString());
        generator.setIncludeParams(List.of("password", "opaque"));
        var password = new ServiceConfig();
        password.setName("password");
        password.setType(Constants.INPUT);
        password.setValue(passwordMarker);
        var opaque = new ServiceConfig();
        opaque.setName("opaque");
        opaque.setType(Constants.INPUT);
        opaque.setValue(opaqueMarker);
        var files = ConfigFileEntry.fromMap(Map.of(generator, List.of(password, opaque)));
        var request = ServiceRoleRequest.newBuilder().setServiceName("FIXTURE").setServiceRoleName("FixtureRole")
                .setJsonPayload("""
                        {"clusterId":5,"serviceName":"FIXTURE","serviceRoleName":"FixtureRole","decompressPackageName":"fixture"}
                        """).setConfigMapJson(new ObjectMapper().writeValueAsString(files)).build();
        var tagged = request.toBuilder().setLogicalCommandId(UUID.randomUUID().toString()).setAttemptId(UUID.randomUUID().toString())
                .setPayloadDigest(ConfigurationPayloadDigest.sha256(request.getJsonPayload(), request.getConfigMapJson())).build();
        var capture = new ListAppender<ILoggingEvent>();
        capture.start();
        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        logger.addAppender(capture);
        try {
            Path file = target.resolve("config.yaml");
            assertThat(stub.configureServiceRole(request).getExecResult()).isTrue();
            String legacy = Files.readString(file);
            assertThat(legacy).contains(passwordMarker, opaqueMarker);
            Files.delete(file);
            assertThat(stub.configureServiceRole(tagged).getExecResult()).isTrue();
            assertThat(Files.readString(file)).isEqualTo(legacy);
            assertThat(capture.list).isNotEmpty().allSatisfy(event -> assertThat(event.getFormattedMessage()).doesNotContain(passwordMarker, opaqueMarker));
        } finally {
            logger.detachAppender(capture);
            capture.stop();
        }
    }

    @Test
    void pinnedRoleOperationsRejectInvalidOwnershipBeforeRunningActions() {
        ServiceRoleRequest request = ServiceRoleRequest.newBuilder().setJsonPayload("""
                {"serviceName":"DS","serviceRoleName":"ApiServer","upgradeId":"invalid/id",
                 "expectedPackageSha256":"%s","decompressPackageName":"apache-dolphinscheduler-3.4.3-bin"}
                """.formatted("a".repeat(64))).build();

        assertOwnershipRejected(stub.installServiceRole(request));
        assertOwnershipRejected(stub.configureServiceRole(request));
        assertOwnershipRejected(stub.startServiceRole(request));
        assertOwnershipRejected(stub.stopServiceRole(request));
        assertOwnershipRejected(stub.restartServiceRole(request));
    }

    @Test
    void revokedCommandRejectsAllLateRoleMutationsIncludingUnownedSourceStop() throws Exception {
        assertThat(stub.executeServiceUpgrade(commandRequest(ServiceUpgradeOperation.OPEN_COMMAND)).getResult())
                .isEqualTo(ServiceUpgradeResult.COMMAND_FENCE_READY);
        ServiceUpgradeReply fence = stub.executeServiceUpgrade(commandRequest(ServiceUpgradeOperation.REVOKE_COMMAND));
        assertThat(fence.getResult()).isEqualTo(ServiceUpgradeResult.COMMAND_REVOKED_QUIESCENT);
        assertThat(fence.getCommandId()).isEqualTo("command");
        ServiceRoleOperateCommand command = new ServiceRoleOperateCommand();
        command.setClusterId(5);
        command.setServiceName("DS");
        command.setServiceRoleName("MasterServer");
        command.setDecompressPackageName("unowned-source");
        command.setDsCommandIdentity(new com.datasophon.common.model.DsCommandIdentity(5, 17, "upgrade", "command"));
        ServiceRoleRequest request = ServiceRoleRequest.newBuilder().setJsonPayload(new ObjectMapper().writeValueAsString(command)).build();
        for (ExecResultPb result : List.of(stub.installServiceRole(request), stub.configureServiceRole(request),
                stub.startServiceRole(request), stub.stopServiceRole(request), stub.restartServiceRole(request))) {
            assertThat(result.getExecResult()).isFalse();
            assertThat(result.getExecOut()).contains("revoked");
        }
    }

    @Test
    void genericNonDsRoleMutationsHonorOpenAndRevokedCommandFenceAndRejectClusterMismatch() throws Exception {
        assertThat(stub.executeServiceUpgrade(commandRequest(ServiceUpgradeOperation.OPEN_COMMAND)).getResult())
                .isEqualTo(ServiceUpgradeResult.COMMAND_FENCE_READY);

        ServiceRoleOperateCommand wrongCluster = new ServiceRoleOperateCommand();
        wrongCluster.setClusterId(99);
        wrongCluster.setServiceName("OTELCOLLECTOR");
        wrongCluster.setServiceRoleName("OtelCollector");
        wrongCluster.setDecompressPackageName("otelcol-contrib_0.156.0");
        wrongCluster.setDsCommandIdentity(new com.datasophon.common.model.DsCommandIdentity(5, 17, "upgrade", "command"));
        ExecResultPb mismatch = stub.stopServiceRole(ServiceRoleRequest.newBuilder()
                .setJsonPayload(new ObjectMapper().writeValueAsString(wrongCluster)).build());
        assertThat(mismatch.getExecResult()).isFalse();
        assertThat(mismatch.getExecOut()).contains("does not match");

        ServiceRoleOperateCommand validOtel = new ServiceRoleOperateCommand();
        validOtel.setClusterId(5);
        validOtel.setServiceName("OTELCOLLECTOR");
        validOtel.setServiceRoleName("OtelCollector");
        validOtel.setDecompressPackageName("otelcol-contrib_0.156.0");
        validOtel.setDsCommandIdentity(new com.datasophon.common.model.DsCommandIdentity(5, 17, "upgrade", "command"));
        ServiceRoleRequest validReq = ServiceRoleRequest.newBuilder()
                .setJsonPayload(new ObjectMapper().writeValueAsString(validOtel)).build();
        try (MockedStatic<ServiceRoleStrategyContext> strategies = mockStatic(ServiceRoleStrategyContext.class)) {
            ServiceRoleStrategy otelStrategy = org.mockito.Mockito.mock(ServiceRoleStrategy.class);
            org.mockito.Mockito.when(otelStrategy.stop(any())).thenReturn(ExecResult.success("stopped"));
            strategies.when(() -> ServiceRoleStrategyContext.getServiceRoleHandler("OtelCollector")).thenReturn(otelStrategy);

            ExecResultPb openResult = stub.stopServiceRole(validReq);
            assertThat(openResult.getExecResult()).isTrue();
            assertThat(openResult.getExecOut()).isEqualTo("stopped");

            assertThat(stub.executeServiceUpgrade(commandRequest(ServiceUpgradeOperation.REVOKE_COMMAND)).getResult())
                    .isEqualTo(ServiceUpgradeResult.COMMAND_REVOKED_QUIESCENT);
            ExecResultPb revokedResult = stub.stopServiceRole(validReq);
            assertThat(revokedResult.getExecResult()).isFalse();
            assertThat(revokedResult.getExecOut()).contains("revoked");
            verify(otelStrategy, times(1)).stop(any());
        }
    }

    @Test
    void upgradeIdMismatchInsideTheCommandFenceDoesNotRunTheRoleAction(@TempDir Path journalDir) throws Exception {
        WorkerCommandGrpcService service = new WorkerCommandGrpcService(
                mock(DsSchemaMigration.class), new DsCommandExecutionJournal(journalDir));
        var method = WorkerCommandGrpcService.class.getDeclaredMethod("cancellableUpgradeAction",
                String.class, String.class, Integer.class, DsCommandIdentity.class, Callable.class);
        method.setAccessible(true);
        AtomicBoolean ran = new AtomicBoolean();
        @SuppressWarnings("unchecked")
        Callable<ExecResult> action = (Callable<ExecResult>) method.invoke(service, "attempt-a", "DS", 5,
                new DsCommandIdentity(5, 17, "attempt-b", "command"),
                (Callable<ExecResult>) () -> {
                    ran.set(true);
                    return ExecResult.success();
                });

        assertThatThrownBy(action::call)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("does not match");
        assertThat(ran).isFalse();
    }

    @Test
    void schemaRevocationWaitsForInFlightChainAndFencesDelayedReplay() throws Exception {
        ServiceUpgradeRequest request = commandRequest(ServiceUpgradeOperation.INITIALIZE_SCHEMA);
        assertThat(stub.executeServiceUpgrade(commandRequest(ServiceUpgradeOperation.OPEN_COMMAND)).getResult())
                .isEqualTo(ServiceUpgradeResult.COMMAND_FENCE_READY);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        doAnswer(call -> {
            started.countDown();
            if (!finish.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("writer not released");
            }
            return ServiceUpgradeReply.newBuilder().setUpgradeId("upgrade").setResult(ServiceUpgradeResult.SCHEMA_INITIALIZED).build();
        }).when(schemaMigration).execute(eq(request), any(), any(), any());
        var first = WorkerCommandServiceGrpc.newFutureStub(channel).executeServiceUpgrade(request);
        try {
            assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(stub.executeServiceUpgrade(commandRequest(ServiceUpgradeOperation.REVOKE_COMMAND)).getResult())
                    .isEqualTo(ServiceUpgradeResult.INDETERMINATE);
        } finally {
            finish.countDown();
        }
        assertThat(first.get(3, TimeUnit.SECONDS).getCommandId()).isEqualTo("command");
        assertThat(stub.executeServiceUpgrade(commandRequest(ServiceUpgradeOperation.REVOKE_COMMAND)).getResult())
                .isEqualTo(ServiceUpgradeResult.COMMAND_REVOKED_QUIESCENT);
        ServiceUpgradeReply replay = stub.executeServiceUpgrade(request);
        assertThat(replay.getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
        assertThat(replay.getCommandId()).isEqualTo("command");
        verify(schemaMigration, times(1)).execute(eq(request), any(), any(), any());
    }

    @Test
    void initializeSchemaFailureExitLetsRevokeProveQuiescence() {
        ServiceUpgradeRequest request = commandRequest(ServiceUpgradeOperation.INITIALIZE_SCHEMA);
        assertThat(stub.executeServiceUpgrade(commandRequest(ServiceUpgradeOperation.OPEN_COMMAND)).getResult())
                .isEqualTo(ServiceUpgradeResult.COMMAND_FENCE_READY);
        doAnswer(call -> {
            Runnable onFailedMigrationExit = call.getArgument(3);
            onFailedMigrationExit.run();
            return ServiceUpgradeReply.newBuilder().setUpgradeId("upgrade").setResult(ServiceUpgradeResult.INDETERMINATE).build();
        }).when(schemaMigration).execute(eq(request), any(), any(), any());

        ServiceUpgradeReply failed = stub.executeServiceUpgrade(request);

        assertThat(failed.getResult()).isEqualTo(ServiceUpgradeResult.INDETERMINATE);
        assertThat(stub.executeServiceUpgrade(commandRequest(ServiceUpgradeOperation.REVOKE_COMMAND)).getResult())
                .isEqualTo(ServiceUpgradeResult.COMMAND_REVOKED_QUIESCENT);
    }

    @Test
    void rejectedSchemaMutationClearsActiveSoRevokeCanProveQuiescence() {
        ServiceUpgradeRequest request = commandRequest(ServiceUpgradeOperation.INITIALIZE_SCHEMA);
        assertThat(stub.executeServiceUpgrade(commandRequest(ServiceUpgradeOperation.OPEN_COMMAND)).getResult())
                .isEqualTo(ServiceUpgradeResult.COMMAND_FENCE_READY);
        doAnswer(call -> ServiceUpgradeReply.newBuilder().setUpgradeId("upgrade").setResult(ServiceUpgradeResult.REJECTED)
                .setDetail("schema admission rejected").build())
                .when(schemaMigration).execute(eq(request), any(), any(), any());

        ServiceUpgradeReply rejected = stub.executeServiceUpgrade(request);

        assertThat(rejected.getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
        assertThat(rejected.getDetail()).contains("schema admission rejected");
        assertThat(stub.executeServiceUpgrade(commandRequest(ServiceUpgradeOperation.REVOKE_COMMAND)).getResult())
                .isEqualTo(ServiceUpgradeResult.COMMAND_REVOKED_QUIESCENT);
    }

    @Test
    void thrownRejectedExceptionWithNullMessageClearsActiveFence() throws Exception {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        var constructor = ServiceNodeDeployment.RejectedException.class.getDeclaredConstructor(String.class);
        constructor.setAccessible(true);
        Exception rejected = (Exception) constructor.newInstance(new Object[]{null});
        ServiceNodeDeployment deployment = new ServiceNodeDeployment() {
            @Override
            public <T> T withInspectionSource(ServiceUpgradeRequest request,
                                              java.util.function.Function<ServiceUpgradeRequest, T> action) throws Exception {
                throw rejected;
            }
        };
        String name = "rejected-null-message";
        Server localServer = InProcessServerBuilder.forName(name).directExecutor()
                .addService(new WorkerCommandGrpcService(schemaMigration,
                        new com.datasophon.worker.strategy.DsCommandExecutionJournal(commandJournalDirectory), deployment))
                .build()
                .start();
        ManagedChannel localChannel = InProcessChannelBuilder.forName(name).directExecutor().build();
        try {
            var localStub = WorkerCommandServiceGrpc.newBlockingStub(localChannel);
            ServiceUpgradeRequest request = commandRequest(ServiceUpgradeOperation.INITIALIZE_SCHEMA);
            assertThat(localStub.executeServiceUpgrade(commandRequest(ServiceUpgradeOperation.OPEN_COMMAND)).getResult())
                    .isEqualTo(ServiceUpgradeResult.COMMAND_FENCE_READY);

            ServiceUpgradeReply reply = localStub.executeServiceUpgrade(request);

            assertThat(reply.getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
            assertThat(reply.getDetail()).isEqualTo(ServiceNodeDeployment.RejectedException.class.getSimpleName());
            assertThat(localStub.executeServiceUpgrade(commandRequest(ServiceUpgradeOperation.REVOKE_COMMAND)).getResult())
                    .isEqualTo(ServiceUpgradeResult.COMMAND_REVOKED_QUIESCENT);
        } finally {
            localChannel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
            localServer.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void unknownCommandRevocationAndUnenrolledMutationCannotReturnSafetyProof() {
        ServiceUpgradeReply reply = stub.executeServiceUpgrade(commandRequest(ServiceUpgradeOperation.REVOKE_COMMAND));
        assertThat(reply.getResult()).isEqualTo(ServiceUpgradeResult.INDETERMINATE);
        assertThat(stub.executeServiceUpgrade(commandRequest(ServiceUpgradeOperation.OPEN_COMMAND)).getResult())
                .isEqualTo(ServiceUpgradeResult.REJECTED);
        ServiceUpgradeRequest unknown = commandRequest(ServiceUpgradeOperation.INITIALIZE_SCHEMA).toBuilder().setCommandId("another-command").build();
        assertThat(stub.executeServiceUpgrade(unknown).getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
    }

    @Test
    void upgradeScopedStatusUsesVersionedDirectoryWhileNormalStatusUsesStableLink() {
        ServiceRoleOperateCommand normal = new ServiceRoleOperateCommand();
        normal.setServiceName("OTELCOLLECTOR");
        normal.setServiceRoleName("OtelCollector");
        normal.setDecompressPackageName("otelcol-contrib_0.156.0");

        ServiceRoleOperateCommand sourceCheck = new ServiceRoleOperateCommand();
        sourceCheck.setServiceName("OTELCOLLECTOR");
        sourceCheck.setServiceRoleName("OtelCollector");
        sourceCheck.setDecompressPackageName("otelcol-contrib_0.156.0");
        sourceCheck.setDsCommandIdentity(new com.datasophon.common.model.DsCommandIdentity(1, 30, "u1", "c1"));

        ServiceRoleOperateCommand targetCheck = new ServiceRoleOperateCommand();
        targetCheck.setServiceName("OTELCOLLECTOR");
        targetCheck.setServiceRoleName("OtelCollector");
        targetCheck.setDecompressPackageName("otelcol-contrib_0.157.0");
        targetCheck.setUpgradeId("u1");

        assertThat(com.datasophon.worker.handler.ServiceHandler.resolveStatusWorkDir(normal))
                .isEqualTo("otelcollector");
        assertThat(com.datasophon.worker.handler.ServiceHandler.resolveStatusWorkDir(sourceCheck))
                .isEqualTo("otelcol-contrib_0.156.0");
        assertThat(com.datasophon.worker.handler.ServiceHandler.resolveStatusWorkDir(targetCheck))
                .isEqualTo("otelcol-contrib_0.157.0");
    }

    private static ServiceUpgradeRequest commandRequest(ServiceUpgradeOperation operation) {
        return ServiceUpgradeRequest.newBuilder().setOperation(operation).setClusterId(5).setServiceInstanceId(17)
                .setUpgradeId("upgrade").setCommandId("command").setTargetPackageSha256("a".repeat(64)).build();
    }

    private static void assertOwnershipRejected(ExecResultPb result) {
        assertThat(result.getExecResult()).isFalse();
        assertThat(result.getExecOut()).contains("升级 ID、制品摘要或目标目录无效");
    }

    private static ServiceRoleRequest dsRoleRequest(String roleName, CommandType commandType) throws Exception {
        ServiceRoleOperateCommand command = new ServiceRoleOperateCommand();
        command.setServiceName("DS");
        command.setServiceRoleName(roleName);
        command.setDecompressPackageName("missing-ds-schema-gate-package");
        command.setCommandType(commandType);
        return ServiceRoleRequest.newBuilder()
                .setJsonPayload(new ObjectMapper().writeValueAsString(command))
                .build();
    }
}
