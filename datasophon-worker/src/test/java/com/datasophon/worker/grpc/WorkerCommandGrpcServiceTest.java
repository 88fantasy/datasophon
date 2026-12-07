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
import static org.mockito.Mockito.when;

import com.datasophon.common.Constants;
import com.datasophon.common.command.InstallServiceRoleCommand;
import com.datasophon.common.command.ServiceRoleOperateCommand;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.model.DsCommandIdentity;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.common.utils.ShellUtils;
import com.datasophon.grpc.api.DsUpgradeOperation;
import com.datasophon.grpc.api.DsUpgradeReply;
import com.datasophon.grpc.api.DsUpgradeRequest;
import com.datasophon.grpc.api.DsUpgradeResult;
import com.datasophon.grpc.api.ExecResultPb;
import com.datasophon.grpc.api.ExecuteCmdRequest;
import com.datasophon.grpc.api.GetLogRequest;
import com.datasophon.grpc.api.PingRequest;
import com.datasophon.grpc.api.ServiceRoleRequest;
import com.datasophon.grpc.api.WorkerCommandServiceGrpc;
import com.datasophon.worker.handler.InstallServiceHandler;
import com.datasophon.worker.strategy.AbstractDolphinSchedulerRoleStrategy;
import com.datasophon.worker.strategy.DSAlertHandlerStrategy;
import com.datasophon.worker.strategy.DSApiHandlerStrategy;
import com.datasophon.worker.strategy.DSMasterHandlerStrategy;
import com.datasophon.worker.strategy.DSWorkerHandlerStrategy;
import com.datasophon.worker.strategy.DolphinSchedulerRoleStopVerifier;
import com.datasophon.worker.strategy.DsCommandExecutionJournal;
import com.datasophon.worker.strategy.DsSchemaMigration;
import com.datasophon.worker.strategy.ServiceNodeDeployment;
import com.datasophon.worker.strategy.ServiceRoleStrategy;
import com.datasophon.worker.strategy.ServiceRoleStrategyContext;
import com.datasophon.worker.utils.TaskConstants;

import java.io.IOException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;

import com.fasterxml.jackson.databind.ObjectMapper;

import cn.hutool.core.util.ServiceLoaderUtil;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;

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

    // ─── PropertyUtils 预置（必须在任何测试运行前完成） ──────────────────────────
    static {
        URL url = WorkerCommandGrpcServiceTest.class.getClassLoader()
                .getResource("common-test.properties");
        if (url != null) {
            System.setProperty("commonPropertiesLocation", url.getPath());
        }
    }

    private static final String SERVER_NAME = "test-worker-service";

    private Server server;
    private ManagedChannel channel;
    private WorkerCommandServiceGrpc.WorkerCommandServiceBlockingStub stub;
    private DsSchemaMigration schemaMigration;
    @TempDir
    private Path commandJournalDirectory;
    private final Path nodeLockDirectory = Path.of(Constants.INSTALL_PATH, ".datasophon-node-deployments");
    private boolean nodeLockDirectoryExisted;
    private boolean nodeLockFileExisted;
    private boolean nodeDsLockExisted;
    private boolean nodeGlobalLockExisted;
    private boolean installRootExisted;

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
            return DsUpgradeReply.newBuilder().setResult(DsUpgradeResult.SCHEMA_EMPTY).setSchemaFingerprint("b".repeat(64))
                    .setTargetPackageSha256("a".repeat(64)).build();
        }).when(schemaMigration).inspectEmptyInstall(any(), any(), any());
        var fence = DsUpgradeRequest.newBuilder().setClusterId(5).setServiceInstanceId(17).setUpgradeId(identity.upgradeId())
                .setCommandId(identity.commandId()).setTargetPackageSha256("a".repeat(64));
        assertThat(stub.executeDsUpgrade(fence.setOperation(DsUpgradeOperation.OPEN_COMMAND).build()).getResult()).isEqualTo(DsUpgradeResult.COMMAND_FENCE_READY);
        var reply = stub.inspectDsInstall(request);
        assertThat(reply.getResult()).isEqualTo(DsUpgradeResult.SCHEMA_EMPTY);
        assertThat(reply.getCommandId()).isEqualTo(identity.commandId());
        assertThat(reply.getUpgradeId()).isEqualTo(identity.upgradeId());
        assertThat(stub.executeDsUpgrade(fence.setOperation(DsUpgradeOperation.REVOKE_COMMAND).build()).getResult()).isEqualTo(DsUpgradeResult.COMMAND_REVOKED_QUIESCENT);
        assertThat(stub.inspectDsInstall(request).getResult()).isEqualTo(DsUpgradeResult.INDETERMINATE);
        verify(schemaMigration, times(1)).inspectEmptyInstall(any(), any(), any());
    }

    @BeforeEach
    void setUp() throws IOException {
        installRootExisted = Files.isDirectory(Path.of(Constants.INSTALL_PATH));
        Files.createDirectories(Path.of(Constants.INSTALL_PATH));
        nodeLockDirectoryExisted = Files.exists(nodeLockDirectory);
        nodeLockFileExisted = Files.exists(nodeLockDirectory.resolve("operation.lock"));
        nodeDsLockExisted = Files.exists(nodeLockDirectory.resolve("operation-DS.lock"));
        nodeGlobalLockExisted = Files.exists(nodeLockDirectory.resolve("operation-GLOBAL.lock"));
        schemaMigration = spy(new DsSchemaMigration());
        server = InProcessServerBuilder.forName(SERVER_NAME)
                .directExecutor()
                .addService(new WorkerCommandGrpcService(schemaMigration, new com.datasophon.worker.strategy.DsCommandExecutionJournal(commandJournalDirectory)))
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
        if (!nodeLockFileExisted) {
            Files.deleteIfExists(nodeLockDirectory.resolve("operation.lock"));
        }
        if (!nodeDsLockExisted) {
            Files.deleteIfExists(nodeLockDirectory.resolve("operation-DS.lock"));
        }
        if (!nodeGlobalLockExisted) {
            Files.deleteIfExists(nodeLockDirectory.resolve("operation-GLOBAL.lock"));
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
    @DisplayName("executeCmd: commandLine 非空 → 路由到 ShellUtils.execShell")
    void executeCmd_withCommandLine_routesToExecShell() {
        ExecResult fakeResult = ExecResult.success("active");

        try (MockedStatic<ShellUtils> mocked = mockStatic(ShellUtils.class)) {
            mocked.when(() -> ShellUtils.execShell(anyString())).thenReturn(fakeResult);

            ExecResultPb result = stub.executeCmd(
                    ExecuteCmdRequest.newBuilder()
                            .setCommandLine("yarn rmadmin -getServiceState rm1")
                            .build());

            assertThat(result.getExecResult()).isTrue();
            assertThat(result.getExecOut()).isEqualTo("active");
            // 验证路由正确：调用的是 execShell 而非 exec
            mocked.verify(() -> ShellUtils.execShell("yarn rmadmin -getServiceState rm1"));
        }
    }

    @Test
    @DisplayName("executeCmd: commandLine 为空 → 路由到 ShellUtils.exec（命令列表模式）")
    void executeCmd_withCommandsList_routesToExec() {
        ExecResult fakeResult = ExecResult.success("refreshed");

        try (MockedStatic<ShellUtils> mocked = mockStatic(ShellUtils.class)) {
            mocked.when(() -> ShellUtils.exec(anyString(), any(), anyLong()))
                    .thenReturn(fakeResult);

            ExecResultPb result = stub.executeCmd(
                    ExecuteCmdRequest.newBuilder()
                            .addAllCommands(List.of("yarn", "rmadmin", "-refreshQueues"))
                            .build());

            assertThat(result.getExecResult()).isTrue();
            assertThat(result.getExecOut()).isEqualTo("refreshed");
            // 验证路由正确：调用的是 exec 而非 execShell
            mocked.verify(() -> ShellUtils.exec(anyString(), any(), anyLong()));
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
                    "DolphinScheduler role JVM is still alive after install directory removal");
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
    @DisplayName("ExecuteDsUpgrade RPC 把未知/空操作作为 REJECTED 回执返回")
    void executeDsUpgradeRoutesToSchemaExecutor() {
        DsUpgradeReply reply = stub.executeDsUpgrade(DsUpgradeRequest.getDefaultInstance());

        assertThat(reply.getResult()).isEqualTo(DsUpgradeResult.REJECTED);
        assertThat(reply.getDetail()).contains("operation");
    }

    @Test
    void schemaMutationDoesNotOccupyTheRpcExecutorOrQueueAnotherWriter() throws Exception {
        DsUpgradeRequest request = DsUpgradeRequest.newBuilder()
                .setOperation(DsUpgradeOperation.INITIALIZE_SCHEMA).setUpgradeId("first-writer").build();
        CountDownLatch writerStarted = new CountDownLatch(1);
        CountDownLatch writerFinished = new CountDownLatch(1);
        DsUpgradeReply firstReply = DsUpgradeReply.newBuilder().setUpgradeId(request.getUpgradeId())
                .setResult(DsUpgradeResult.SCHEMA_INITIALIZED).build();
        doAnswer(call -> {
            writerStarted.countDown();
            if (!writerFinished.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("schema writer was not released");
            }
            return firstReply;
        }).when(schemaMigration).execute(eq(request), any(), any(), any());

        var first = WorkerCommandServiceGrpc.newFutureStub(channel).withDeadlineAfter(8, TimeUnit.SECONDS)
                .executeDsUpgrade(request);
        try {
            assertThat(writerStarted.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(first.isDone()).isFalse();
            assertThat(stub.withDeadlineAfter(2, TimeUnit.SECONDS).ping(PingRequest.getDefaultInstance())
                    .getExecResult()).isTrue();
            DsUpgradeReply other = stub.withDeadlineAfter(2, TimeUnit.SECONDS).executeDsUpgrade(
                    request.toBuilder().setUpgradeId("second-writer").build());
            assertThat(other.getResult()).isEqualTo(DsUpgradeResult.REJECTED);
            assertThat(other.getDetail()).contains("executor is busy");
        } finally {
            writerFinished.countDown();
        }
        assertThat(first.get(3, TimeUnit.SECONDS)).isEqualTo(firstReply);
    }

    @Test
    void quiescenceOperationRequiresAnExplicitDispatchFactOverRpc() {
        DsUpgradeReply reply = stub.executeDsUpgrade(DsUpgradeRequest.newBuilder()
                .setOperation(DsUpgradeOperation.VERIFY_MIGRATION_QUIESCENCE)
                .setUpgradeId("quiescence-17").setClusterId(1).setServiceInstanceId(17)
                .setCurrentInstallDir("missing-ds").setSourceProgramVersion("3.4.1")
                .setExpectedSchemaFingerprint("b".repeat(64)).setTargetPackageSha256("a".repeat(64)).build());

        assertThat(reply.getResult()).isEqualTo(DsUpgradeResult.REJECTED);
        assertThat(reply.getDetail()).contains("schema_mutation_dispatched");
    }

    @Test
    void nodeOperationsReachTheNodeDeploymentValidator() {
        for (DsUpgradeOperation operation : List.of(DsUpgradeOperation.PREPARE_NODE, DsUpgradeOperation.RESTORE_NODE)) {
            DsUpgradeReply reply = stub.executeDsUpgrade(DsUpgradeRequest.newBuilder()
                    .setOperation(operation)
                    .setUpgradeId("known-attempt")
                    .build());

            assertThat(reply.getResult()).as(operation.name()).isEqualTo(DsUpgradeResult.REJECTED);
            assertThat(reply.getUpgradeId()).isEqualTo("known-attempt");
            assertThat(reply.getDetail()).contains("cluster_id", "service_instance_id");
        }
    }

    @Test
    void pinnedFirstInstallUsesWorkerResolvedDirectoryUnderCommandFence() throws Exception {
        assertThat(stub.executeDsUpgrade(commandRequest(DsUpgradeOperation.OPEN_COMMAND)).getResult())
                .isEqualTo(DsUpgradeResult.COMMAND_FENCE_READY);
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
        assertThat(stub.executeDsUpgrade(commandRequest(DsUpgradeOperation.OPEN_COMMAND)).getResult())
                .isEqualTo(DsUpgradeResult.COMMAND_FENCE_READY);
        DsUpgradeReply fence = stub.executeDsUpgrade(commandRequest(DsUpgradeOperation.REVOKE_COMMAND));
        assertThat(fence.getResult()).isEqualTo(DsUpgradeResult.COMMAND_REVOKED_QUIESCENT);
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
        assertThat(stub.executeDsUpgrade(commandRequest(DsUpgradeOperation.OPEN_COMMAND)).getResult())
                .isEqualTo(DsUpgradeResult.COMMAND_FENCE_READY);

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

            assertThat(stub.executeDsUpgrade(commandRequest(DsUpgradeOperation.REVOKE_COMMAND)).getResult())
                    .isEqualTo(DsUpgradeResult.COMMAND_REVOKED_QUIESCENT);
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
        DsUpgradeRequest request = commandRequest(DsUpgradeOperation.INITIALIZE_SCHEMA);
        assertThat(stub.executeDsUpgrade(commandRequest(DsUpgradeOperation.OPEN_COMMAND)).getResult())
                .isEqualTo(DsUpgradeResult.COMMAND_FENCE_READY);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        doAnswer(call -> {
            started.countDown();
            if (!finish.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("writer not released");
            }
            return DsUpgradeReply.newBuilder().setUpgradeId("upgrade").setResult(DsUpgradeResult.SCHEMA_INITIALIZED).build();
        }).when(schemaMigration).execute(eq(request), any(), any(), any());
        var first = WorkerCommandServiceGrpc.newFutureStub(channel).executeDsUpgrade(request);
        try {
            assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(stub.executeDsUpgrade(commandRequest(DsUpgradeOperation.REVOKE_COMMAND)).getResult())
                    .isEqualTo(DsUpgradeResult.INDETERMINATE);
        } finally {
            finish.countDown();
        }
        assertThat(first.get(3, TimeUnit.SECONDS).getCommandId()).isEqualTo("command");
        assertThat(stub.executeDsUpgrade(commandRequest(DsUpgradeOperation.REVOKE_COMMAND)).getResult())
                .isEqualTo(DsUpgradeResult.COMMAND_REVOKED_QUIESCENT);
        DsUpgradeReply replay = stub.executeDsUpgrade(request);
        assertThat(replay.getResult()).isEqualTo(DsUpgradeResult.REJECTED);
        assertThat(replay.getCommandId()).isEqualTo("command");
        verify(schemaMigration, times(1)).execute(eq(request), any(), any(), any());
    }

    @Test
    void initializeSchemaFailureExitLetsRevokeProveQuiescence() {
        DsUpgradeRequest request = commandRequest(DsUpgradeOperation.INITIALIZE_SCHEMA);
        assertThat(stub.executeDsUpgrade(commandRequest(DsUpgradeOperation.OPEN_COMMAND)).getResult())
                .isEqualTo(DsUpgradeResult.COMMAND_FENCE_READY);
        doAnswer(call -> {
            Runnable onFailedMigrationExit = call.getArgument(3);
            onFailedMigrationExit.run();
            return DsUpgradeReply.newBuilder().setUpgradeId("upgrade").setResult(DsUpgradeResult.INDETERMINATE).build();
        }).when(schemaMigration).execute(eq(request), any(), any(), any());

        DsUpgradeReply failed = stub.executeDsUpgrade(request);

        assertThat(failed.getResult()).isEqualTo(DsUpgradeResult.INDETERMINATE);
        assertThat(stub.executeDsUpgrade(commandRequest(DsUpgradeOperation.REVOKE_COMMAND)).getResult())
                .isEqualTo(DsUpgradeResult.COMMAND_REVOKED_QUIESCENT);
    }

    @Test
    void rejectedSchemaMutationClearsActiveSoRevokeCanProveQuiescence() {
        DsUpgradeRequest request = commandRequest(DsUpgradeOperation.INITIALIZE_SCHEMA);
        assertThat(stub.executeDsUpgrade(commandRequest(DsUpgradeOperation.OPEN_COMMAND)).getResult())
                .isEqualTo(DsUpgradeResult.COMMAND_FENCE_READY);
        doAnswer(call -> DsUpgradeReply.newBuilder().setUpgradeId("upgrade").setResult(DsUpgradeResult.REJECTED)
                .setDetail("schema admission rejected").build())
                .when(schemaMigration).execute(eq(request), any(), any(), any());

        DsUpgradeReply rejected = stub.executeDsUpgrade(request);

        assertThat(rejected.getResult()).isEqualTo(DsUpgradeResult.REJECTED);
        assertThat(rejected.getDetail()).contains("schema admission rejected");
        assertThat(stub.executeDsUpgrade(commandRequest(DsUpgradeOperation.REVOKE_COMMAND)).getResult())
                .isEqualTo(DsUpgradeResult.COMMAND_REVOKED_QUIESCENT);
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
            public <T> T withInspectionSource(DsUpgradeRequest request,
                                              java.util.function.Function<DsUpgradeRequest, T> action) throws Exception {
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
            DsUpgradeRequest request = commandRequest(DsUpgradeOperation.INITIALIZE_SCHEMA);
            assertThat(localStub.executeDsUpgrade(commandRequest(DsUpgradeOperation.OPEN_COMMAND)).getResult())
                    .isEqualTo(DsUpgradeResult.COMMAND_FENCE_READY);

            DsUpgradeReply reply = localStub.executeDsUpgrade(request);

            assertThat(reply.getResult()).isEqualTo(DsUpgradeResult.REJECTED);
            assertThat(reply.getDetail()).isEqualTo(ServiceNodeDeployment.RejectedException.class.getSimpleName());
            assertThat(localStub.executeDsUpgrade(commandRequest(DsUpgradeOperation.REVOKE_COMMAND)).getResult())
                    .isEqualTo(DsUpgradeResult.COMMAND_REVOKED_QUIESCENT);
        } finally {
            localChannel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
            localServer.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void unknownCommandRevocationAndUnenrolledMutationCannotReturnSafetyProof() {
        DsUpgradeReply reply = stub.executeDsUpgrade(commandRequest(DsUpgradeOperation.REVOKE_COMMAND));
        assertThat(reply.getResult()).isEqualTo(DsUpgradeResult.INDETERMINATE);
        assertThat(stub.executeDsUpgrade(commandRequest(DsUpgradeOperation.OPEN_COMMAND)).getResult())
                .isEqualTo(DsUpgradeResult.REJECTED);
        DsUpgradeRequest unknown = commandRequest(DsUpgradeOperation.INITIALIZE_SCHEMA).toBuilder().setCommandId("another-command").build();
        assertThat(stub.executeDsUpgrade(unknown).getResult()).isEqualTo(DsUpgradeResult.REJECTED);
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

    private static DsUpgradeRequest commandRequest(DsUpgradeOperation operation) {
        return DsUpgradeRequest.newBuilder().setOperation(operation).setClusterId(5).setServiceInstanceId(17)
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
