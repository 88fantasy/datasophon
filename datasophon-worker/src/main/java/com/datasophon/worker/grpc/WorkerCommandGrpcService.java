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

import com.datasophon.common.Constants;
import com.datasophon.common.command.GenerateServiceConfigCommand;
import com.datasophon.common.command.InstallServiceRoleCommand;
import com.datasophon.common.command.OtelInstall;
import com.datasophon.common.command.ServiceRoleOperateCommand;
import com.datasophon.common.command.ServiceRoleResource;
import com.datasophon.common.enums.HookType;
import com.datasophon.common.function.ThrowableSupplier;
import com.datasophon.common.model.ConfigFileEntry;
import com.datasophon.common.model.DsCommandIdentity;
import com.datasophon.common.model.HookConfig;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.common.utils.PkgInstallPathUtils;
import com.datasophon.common.utils.PlaceholderUtils;
import com.datasophon.common.utils.ProbeOutcome;
import com.datasophon.common.utils.PropertyUtils;
import com.datasophon.common.utils.ShellUtils;
import com.datasophon.grpc.api.CommandReceiptReply;
import com.datasophon.grpc.api.CommandReceiptRequest;
import com.datasophon.grpc.api.ExecResultPb;
import com.datasophon.grpc.api.ExecResultPb.ExecutionStatus;
import com.datasophon.grpc.api.ExecResultPb.ProbeStatus;
import com.datasophon.grpc.api.ExecResultPb.ReasonCode;
import com.datasophon.grpc.api.ExecuteCmdRequest;
import com.datasophon.grpc.api.FileOperateRequest;
import com.datasophon.grpc.api.GetLogRequest;
import com.datasophon.grpc.api.InstallInspectionReply;
import com.datasophon.grpc.api.InstallInspectionRequest;
import com.datasophon.grpc.api.PingRequest;
import com.datasophon.grpc.api.RestartInspectionReply;
import com.datasophon.grpc.api.RestartInspectionRequest;
import com.datasophon.grpc.api.ServiceRecoveryStage;
import com.datasophon.grpc.api.ServiceRoleRequest;
import com.datasophon.grpc.api.ServiceUpgradeOperation;
import com.datasophon.grpc.api.ServiceUpgradeReply;
import com.datasophon.grpc.api.ServiceUpgradeRequest;
import com.datasophon.grpc.api.ServiceUpgradeResult;
import com.datasophon.grpc.api.UnixGroupRequest;
import com.datasophon.grpc.api.UnixUserRequest;
import com.datasophon.grpc.api.WorkerCommandServiceGrpc;
import com.datasophon.worker.handler.ConfigureServiceHandler;
import com.datasophon.worker.handler.InstallServiceHandler;
import com.datasophon.worker.handler.StatusProgram;
import com.datasophon.worker.hook.HookContext;
import com.datasophon.worker.hook.HookUtils;
import com.datasophon.worker.strategy.DsCommandExecutionJournal;
import com.datasophon.worker.strategy.DsSchemaMigration;
import com.datasophon.worker.strategy.OtelCollectorRoleStopVerifier;
import com.datasophon.worker.strategy.OtelRestartProbe;
import com.datasophon.worker.strategy.ServiceNodeDeployment;
import com.datasophon.worker.strategy.ServiceRoleStrategy;
import com.datasophon.worker.strategy.ServiceRoleStrategyContext;
import com.datasophon.worker.utils.ActionOutcome;
import com.datasophon.worker.utils.FileUtils;
import com.datasophon.worker.utils.TaskConstants;
import com.datasophon.worker.utils.UnixUtils;

import org.apache.commons.lang3.StringUtils;

import java.io.File;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.Charset;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import cn.hutool.core.io.FileUtil;
import cn.hutool.core.util.ServiceLoaderUtil;
import cn.hutool.core.util.StrUtil;
import io.grpc.Context;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;

/**
 * Worker 端 gRPC 服务实现（Phase 1 + Phase 2）。
 *
 * <p>Phase 1 对应三个 Pekko Actor：</p>
 * <ul>
 *   <li>{@code PingActor}      → {@link #ping}</li>
 *   <li>{@code ExecuteCmdActor / RMStateActor / NMStateActor} → {@link #executeCmd}</li>
 *   <li>{@code LogActor}       → {@link #getLog}</li>
 * </ul>
 *
 * <p>Phase 2 对应六个 Pekko Actor：</p>
 * <ul>
 *   <li>{@code InstallServiceActor}   → {@link #installServiceRole}</li>
 *   <li>{@code ConfigureServiceActor} → {@link #configureServiceRole}</li>
 *   <li>{@code StartServiceActor}     → {@link #startServiceRole}</li>
 *   <li>{@code StopServiceActor}      → {@link #stopServiceRole}</li>
 *   <li>{@code RestartServiceActor}   → {@link #restartServiceRole}</li>
 *   <li>{@code ServiceStatusActor}    → {@link #serviceRoleStatus}</li>
 * </ul>
 *
 * <p>Worker 无 Spring 容器，此类作为普通 Java 对象经 {@link WorkerAdmission} 准入后执行。</p>
 */
public class WorkerCommandGrpcService extends WorkerCommandServiceGrpc.WorkerCommandServiceImplBase {

    private static final Logger log = LoggerFactory.getLogger(WorkerCommandGrpcService.class);

    private final DsSchemaMigration dsSchemaMigration;
    private final DsCommandExecutionJournal commandJournal;
    private final ConfigurationReceipts configurationReceipts;
    private final RestartReceipts restartReceipts;
    private final InstallReceipts installReceipts;
    private final ServiceNodeDeployment serviceNodeDeployment;
    private final OtelCollectorRoleStopVerifier otelCollectorRoleStopVerifier;
    private final long stableHealthIntervalMillis;
    private static final ServiceRoleStrategy DEFAULT_ROLE_STRATEGY = new ServiceRoleStrategy() {
    };
    private final ThreadPoolExecutor schemaMutationExecutor = new ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), Thread.ofPlatform().daemon().name("schema-mutation-", 0).factory());

    public void shutdown() {
        schemaMutationExecutor.shutdown();
        try {
            if (!schemaMutationExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                schemaMutationExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            schemaMutationExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /** 用于反序列化 ServiceRoleRequest.json_payload 的 ObjectMapper（Worker 无 Spring 容器）。 */
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .configure(SerializationFeature.FAIL_ON_EMPTY_BEANS, false);

    public WorkerCommandGrpcService() {
        this(new DsSchemaMigration());
    }

    WorkerCommandGrpcService(DsSchemaMigration dsSchemaMigration) {
        this(dsSchemaMigration, new DsCommandExecutionJournal(Path.of(Constants.INSTALL_PATH, ".ds-command-executions")));
    }

    WorkerCommandGrpcService(DsSchemaMigration dsSchemaMigration, DsCommandExecutionJournal commandJournal) {
        this(dsSchemaMigration, commandJournal, new ServiceNodeDeployment());
    }

    WorkerCommandGrpcService(DsSchemaMigration dsSchemaMigration, DsCommandExecutionJournal commandJournal,
                             ServiceNodeDeployment serviceNodeDeployment) {
        this(dsSchemaMigration, commandJournal, serviceNodeDeployment, new OtelCollectorRoleStopVerifier());
    }

    WorkerCommandGrpcService(DsSchemaMigration dsSchemaMigration, DsCommandExecutionJournal commandJournal,
                             ServiceNodeDeployment serviceNodeDeployment, OtelCollectorRoleStopVerifier otelCollectorRoleStopVerifier) {
        this(dsSchemaMigration, commandJournal, serviceNodeDeployment, otelCollectorRoleStopVerifier, 1000L);
    }

    WorkerCommandGrpcService(DsSchemaMigration dsSchemaMigration, DsCommandExecutionJournal commandJournal,
                             ServiceNodeDeployment serviceNodeDeployment, OtelCollectorRoleStopVerifier otelCollectorRoleStopVerifier,
                             long stableHealthIntervalMillis) {
        this(dsSchemaMigration, commandJournal, serviceNodeDeployment, otelCollectorRoleStopVerifier, stableHealthIntervalMillis, new ConfigurationReceipts());
    }

    WorkerCommandGrpcService(DsSchemaMigration dsSchemaMigration, DsCommandExecutionJournal commandJournal,
                             ServiceNodeDeployment serviceNodeDeployment, OtelCollectorRoleStopVerifier otelCollectorRoleStopVerifier,
                             long stableHealthIntervalMillis, ConfigurationReceipts configurationReceipts) {
        this.configurationReceipts = configurationReceipts;
        this.restartReceipts = new RestartReceipts(Path.of(Constants.INSTALL_PATH), configurationReceipts, serviceNodeDeployment,
                new OtelRestartProbe(Path.of(Constants.INSTALL_PATH), Path.of("/proc")));
        this.installReceipts = new InstallReceipts(Path.of(Constants.INSTALL_PATH), configurationReceipts, serviceNodeDeployment);
        this.dsSchemaMigration = dsSchemaMigration;
        this.commandJournal = commandJournal;
        this.serviceNodeDeployment = serviceNodeDeployment;
        this.otelCollectorRoleStopVerifier = otelCollectorRoleStopVerifier;
        this.stableHealthIntervalMillis = stableHealthIntervalMillis;
    }

    // ─── Phase 1: Ping ────────────────────────────────────────────────────────

    @Override
    public void ping(PingRequest request, StreamObserver<ExecResultPb> responseObserver) {
        responseObserver.onNext(ExecResultPb.newBuilder()
                .setExecResult(true)
                .setExecOut("pong")
                .build());
        responseObserver.onCompleted();
    }

    // ─── Phase 1: ExecuteCmd ─────────────────────────────────────────────────

    @Override
    public void executeCmd(ExecuteCmdRequest request, StreamObserver<ExecResultPb> responseObserver) {
        responseObserver.onNext(executeCommand(request));
        responseObserver.onCompleted();
    }

    private static ExecResultPb executeCommand(ExecuteCmdRequest request) {
        // 兼容旧请求的 command_line 优先级。单行 shell 命令没有探测契约。
        if (!request.getCommandLine().isEmpty()) {
            return commandReply(ShellUtils.execShellWithOutcome(request.getCommandLine()), false);
        }
        List<String> command = request.getCommandsList();
        if (command.isEmpty() || command.getFirst().isBlank() || command.stream().anyMatch(arg -> arg.indexOf('\0') >= 0)) {
            return ExecResultPb.newBuilder().setExecOut("Invalid command")
                    .setExecutionStatus(ExecutionStatus.REJECTED).setReasonCode(ReasonCode.INVALID_COMMAND)
                    .setProbeStatus(ProbeStatus.PROBE_UNKNOWN).build();
        }
        Path root = Path.of(Constants.INSTALL_PATH);
        boolean trusted = StatusProgram.trustedOtelStatus(root, command);
        ShellUtils.Outcome outcome = ShellUtils.execWithOutcome(Constants.INSTALL_PATH, command, 60L);
        return commandReply(outcome, trusted && StatusProgram.trustedOtelStatus(root, command));
    }

    private static ExecResultPb commandReply(ShellUtils.Outcome outcome, boolean trusted) {
        ExecResultPb.Builder reply = toProto(outcome.result()).toBuilder().setProbeStatus(ProbeStatus.PROBE_UNKNOWN);
        switch (outcome.status()) {
            case START_FAILED -> reply.setExecutionStatus(ExecutionStatus.START_FAILED).setReasonCode(ReasonCode.PROCESS_START_FAILED);
            case TIMED_OUT -> reply.setExecutionStatus(ExecutionStatus.TIMED_OUT).setReasonCode(ReasonCode.PROCESS_TIMEOUT);
            case UNKNOWN -> reply.setExecutionStatus(ExecutionStatus.EXECUTION_UNKNOWN).setReasonCode(ReasonCode.EXECUTION_ERROR);
            case EXITED -> {
                reply.setExecutionStatus(ExecutionStatus.EXITED).setExitCode(outcome.exitCode());
                if (trusted) {
                    reply.setReasonCode(ReasonCode.OTELCOLLECTOR_0_157_0_STATUS);
                    reply.setProbeStatus(switch (ProbeOutcome.fromOtelStatusExit(outcome.exitCode())) {
                        case RUNNING -> ProbeStatus.RUNNING;
                        case STOPPED -> ProbeStatus.STOPPED;
                        case UNKNOWN -> ProbeStatus.PROBE_UNKNOWN;
                    });
                } else {
                    reply.setReasonCode(ReasonCode.NO_CONTRACT);
                }
            }
        }
        return reply.build();
    }

    // ─── Phase 1: GetLog ─────────────────────────────────────────────────────

    @Override
    public void getLog(GetLogRequest request, StreamObserver<ExecResultPb> responseObserver) {
        Map<String, String> paramMap = new HashMap<>();
        try {
            paramMap.put("${host}", InetAddress.getLocalHost().getHostName());
        } catch (UnknownHostException e) {
            paramMap.put("${host}", "unknown");
        }
        String logFileName = PlaceholderUtils.replacePlaceholders(
                request.getLogFile(), paramMap, Constants.REGEX_VARIABLE);
        log.info("gRPC getLog: {}", logFileName);

        String logStr = "can not find log file";
        try {
            if (logFileName.startsWith(StrUtil.SLASH) && FileUtil.exist(logFileName)) {
                logStr = FileUtils.readLastRows(logFileName, Charset.defaultCharset(),
                        PropertyUtils.getInt("rows"));
            } else {
                String path = request.getBaseDir() + Constants.SLASH + Constants.SLASH + logFileName;
                if (new File(path).exists()) {
                    logStr = FileUtils.readLastRows(path, Charset.defaultCharset(),
                            PropertyUtils.getInt("rows"));
                }
            }
        } catch (java.io.IOException e) {
            log.error("gRPC getLog failed to read file: {}", logFileName, e);
            logStr = "read log failed: " + e.getMessage();
        }
        responseObserver.onNext(ExecResultPb.newBuilder()
                .setExecResult(true)
                .setExecOut(logStr)
                .build());
        responseObserver.onCompleted();
    }

    // ─── Phase 2: InstallServiceRole ─────────────────────────────────────────

    @Override
    public void installServiceRole(ServiceRoleRequest req, StreamObserver<ExecResultPb> obs) {
        ExecResult result;
        try {
            InstallServiceRoleCommand cmd = MAPPER.readValue(req.getJsonPayload(), InstallServiceRoleCommand.class);
            rejectRecoveryMethod(cmd.getDsCommandIdentity());
            var key = InstallReceipts.identify(req, cmd);
            if (!req.getConfigMapJson().isEmpty()) {
                List<ConfigFileEntry> entries = MAPPER.readValue(
                        req.getConfigMapJson(), new TypeReference<List<ConfigFileEntry>>() {
                        });
                cmd.setCofigFileMap(ConfigFileEntry.toMap(entries));
            }
            Logger taskLog = LoggerFactory.getLogger(
                    TaskConstants.createLoggerName(cmd.getServiceName(), cmd.getServiceRoleName(), WorkerCommandGrpcService.class));
            taskLog.info("开始安装服务:{} {}", cmd.getServiceName(), cmd.getServiceRoleName());

            // 防御性拷贝，注入 frameCode 供 DownloadStrategy 等 hook 使用，不污染共享变量 map
            Map<String, String> hookVars = new HashMap<>(
                    cmd.getVariables() == null ? Collections.emptyMap() : cmd.getVariables());
            hookVars.put("${__frameCode__}", cmd.getFrameCode());
            hookVars.put("${__metaPath__}", Objects.toString(cmd.getMetaPath(), ""));

            cmd.setNormalPkgDir(PkgInstallPathUtils.getInstallHomeName(cmd));
            result = ServiceNodeDeployment.withUpgradeOwnership(cmd,
                    cancellableInstallAction(cmd, () -> {
                        if (key != null) {
                            InstallServiceHandler handler = getInstallHandler(cmd);
                            return ActionOutcome.uncertain(installReceipts.execute(key, cmd, handler,
                                    () -> installWithHooks(cmd, taskLog, hookVars, handler)));
                        }
                        ActionOutcome outcome = installWithHooks(cmd, taskLog, hookVars, null);
                        ExecResult installed = outcome.result();
                        if (installed != null && installed.getExecResult()
                                && cmd.getUpgradeId() != null && !cmd.getUpgradeId().isBlank()) {
                            ServiceNodeDeployment.markTargetInstalled(
                                    Path.of(Constants.INSTALL_PATH, cmd.getNormalPkgDir()),
                                    cmd.getUpgradeId(), cmd.getExpectedPackageSha256());
                        }
                        return outcome;
                    }));
            taskLog.info("安装 {} {}, 信息: {}", cmd.getPackageName(),
                    result.getExecResult() ? "成功" : "失败", result.getExecOut());
            log.info("gRPC installServiceRole {} {} {}", cmd.getServiceName(), cmd.getServiceRoleName(),
                    result.getExecResult() ? "success" : "failed");
        } catch (Exception e) {
            log.error("gRPC installServiceRole failed: {}", e.getMessage(), e);
            result = ExecResult.error("安装服务失败: " + e.getMessage());
        }
        obs.onNext(toProto(result));
        obs.onCompleted();
    }

    // ─── Phase 2: ConfigureServiceRole ───────────────────────────────────────

    @Override
    public void inspectRoleRestart(RestartInspectionRequest request, StreamObserver<RestartInspectionReply> observer) {
        observer.onNext(restartReceipts.inspect(request));
        observer.onCompleted();
    }

    @Override
    public void inspectRoleInstall(InstallInspectionRequest request, StreamObserver<InstallInspectionReply> observer) {
        observer.onNext(installReceipts.inspect(request));
        observer.onCompleted();
    }

    @Override
    public void queryCommandReceipt(CommandReceiptRequest request, StreamObserver<CommandReceiptReply> observer) {
        observer.onNext(configurationReceipts.query(request));
        observer.onCompleted();
    }

    @Override
    public void configureServiceRole(ServiceRoleRequest req, StreamObserver<ExecResultPb> obs) {
        GenerateServiceConfigCommand cmd;
        ConfigurationReceipts.Key key;
        try {
            cmd = MAPPER.readValue(req.getJsonPayload(), GenerateServiceConfigCommand.class);
            key = ConfigurationReceipts.identify(req, cmd);
            rejectRecoveryMethod(cmd.getDsCommandIdentity());
            if (!req.getConfigMapJson().isEmpty()) {
                List<ConfigFileEntry> entries = MAPPER.readValue(
                        req.getConfigMapJson(), new TypeReference<List<ConfigFileEntry>>() {
                        });
                cmd.setCofigFileMap(ConfigFileEntry.toMap(entries));
            }
        } catch (Exception e) {
            log.warn("Configuration rejected before execution ({})", e.getClass().getSimpleName());
            obs.onNext(ExecResultPb.newBuilder().setExecutionStatus(ExecResultPb.ExecutionStatus.REJECTED)
                    .setExecOut("Invalid configuration request").build());
            obs.onCompleted();
            return;
        }
        ExecResultPb reply;
        try {
            Callable<ExecResult> configure = () -> {
                ExecResult result = configure(cmd);
                if (key != null && result.isSuccess() && cmd.getInstallCommandId() != null && cmd.getDsCommandIdentity() == null
                        && cmd.getUpgradeId() == null && cmd.getExpectedPackageSha256() != null && OtelInstall.matches(cmd)) {
                    installReceipts.recordConfiguration(key, cmd.getInstallCommandId());
                }
                return result;
            };
            if (cmd.getRestartTarget() != null) {
                configurationReceipts.sweepIfDue();
                reply = restartReceipts.configure(key, cmd, configure);
            } else if (key == null) {
                reply = toProto(ServiceNodeDeployment.withUpgradeOwnership(cmd,
                        cancellableUpgradeAction(cmd.getUpgradeId(), cmd.getServiceName(), cmd.getClusterId(), cmd.getDsCommandIdentity(), configure)));
            } else {
                configurationReceipts.sweepIfDue();
                // Even a cached reply must pass the current node ownership and upgrade fence.
                reply = ServiceNodeDeployment.withUpgradeOwnership(cmd,
                        cancellableUpgradeAction(cmd.getUpgradeId(), cmd.getServiceName(), cmd.getClusterId(), cmd.getDsCommandIdentity(),
                                () -> configurationReceipts.execute(key, configure), ConfigurationReceipts.Outcome::rejected,
                                ConfigurationReceipts.Outcome::exitConfirmed))
                        .reply();
            }
        } catch (Exception e) {
            log.error("gRPC configureServiceRole failed ({})", e.getClass().getSimpleName());
            if (key == null) {
                reply = toProto(ExecResult.error("配置服务失败: " + e.getMessage()));
            } else if (e instanceof DsCommandExecutionJournal.RejectedException || e instanceof ServiceNodeDeployment.RejectedException
                    || e instanceof IllegalArgumentException) {
                reply = ConfigurationReceipts.Outcome.rejected().reply();
            } else {
                reply = ConfigurationReceipts.Outcome.uncertain("UNCONFIRMED", false).reply();
            }
        }
        obs.onNext(reply);
        obs.onCompleted();
    }

    ExecResult configure(GenerateServiceConfigCommand cmd) throws Exception {
        log.info("gRPC configureServiceRole: {} {}", cmd.getServiceName(), cmd.getServiceRoleName());
        return new ConfigureServiceHandler(cmd.getServiceName(), cmd.getServiceRoleName()).configure(cmd, cmd);
    }

    // ─── Phase 2: StartServiceRole ───────────────────────────────────────────

    @Override
    public void startServiceRole(ServiceRoleRequest req, StreamObserver<ExecResultPb> obs) {
        ExecResult result;
        try {
            ServiceRoleOperateCommand cmd = MAPPER.readValue(req.getJsonPayload(), ServiceRoleOperateCommand.class);
            rejectMissingRoleIdentity(cmd);
            if (RestartReceipts.identified(req, cmd)) {
                obs.onNext(restartReceipts.operate(req, cmd, false, () -> roleStrategy(cmd).handler(cmd)));
                obs.onCompleted();
                return;
            }
            log.info("gRPC startServiceRole: {} {}", cmd.getServiceName(), cmd.getServiceRoleName());
            Map<String, String> startHookVars = new HashMap<>(
                    cmd.getVariables() == null ? Collections.emptyMap() : cmd.getVariables());
            result = commandJournal.isRecoveryIdentity(cmd.getDsCommandIdentity()) ? recoveryStart(cmd)
                    : ServiceNodeDeployment.withUpgradeOwnership(cmd,
                            cancellableUpgradeAction(cmd.getUpgradeId(), cmd.getServiceName(), cmd.getClusterId(), cmd.getDsCommandIdentity(), () -> invokeFunctions(
                                    () -> invokeHook(cmd.getHooks(), HookType.PRE_START, cmd, startHookVars),
                                    () -> roleStrategy(cmd).handler(cmd),
                                    () -> invokeHook(cmd.getHooks(), HookType.POST_START, cmd, startHookVars))));
            log.info("gRPC startServiceRole {} {} {}", cmd.getServiceName(), cmd.getServiceRoleName(),
                    result.getExecResult() ? "success" : "failed");
        } catch (Exception e) {
            log.error("gRPC startServiceRole failed: {}", e.getMessage(), e);
            result = ExecResult.error("启动服务失败: " + e.getMessage());
        }
        obs.onNext(toProto(result));
        obs.onCompleted();
    }

    // ─── Phase 2: StopServiceRole ────────────────────────────────────────────

    @Override
    public void stopServiceRole(ServiceRoleRequest req, StreamObserver<ExecResultPb> obs) {
        ExecResult result;
        try {
            ServiceRoleOperateCommand cmd = MAPPER.readValue(req.getJsonPayload(), ServiceRoleOperateCommand.class);
            rejectMissingRoleIdentity(cmd);
            if (RestartReceipts.identified(req, cmd)) {
                obs.onNext(restartReceipts.operate(req, cmd, true, () -> roleStrategy(cmd).stop(cmd)));
                obs.onCompleted();
                return;
            }
            if (ServiceNodeDeployment.isReservedUpgradeTarget(Path.of(Constants.INSTALL_PATH), cmd)
                    && (!HookUtils.getMatchedHooks(cmd.getHooks(), HookType.PRE_STOP).isEmpty()
                            || !HookUtils.getMatchedHooks(cmd.getHooks(), HookType.POST_STOP).isEmpty())) {
                throw new DsCommandExecutionJournal.RejectedException("Reserved target stop forbids hooks");
            }
            log.info("gRPC stopServiceRole: {} {}", cmd.getServiceName(), cmd.getServiceRoleName());
            Map<String, String> stopHookVars = new HashMap<>(
                    cmd.getVariables() == null ? Collections.emptyMap() : cmd.getVariables());
            ExecResult[] stopOutcome = new ExecResult[1];
            result = commandJournal.isRecoveryIdentity(cmd.getDsCommandIdentity()) ? recoveryStop(cmd)
                    : ServiceNodeDeployment.withUpgradeStopOwnership(cmd,
                            cancellableUpgradeAction(cmd.getUpgradeId(), cmd.getServiceName(), cmd.getClusterId(), cmd.getDsCommandIdentity(), () -> invokeFunctions(
                                    () -> invokeHook(cmd.getHooks(), HookType.PRE_STOP, cmd, stopHookVars),
                                    () -> {
                                        ExecResult outcome = roleStrategy(cmd).stop(cmd);
                                        stopOutcome[0] = outcome;
                                        return outcome;
                                    },
                                    () -> invokeHook(cmd.getHooks(), HookType.POST_STOP, cmd, stopHookVars))));
            // POST_STOP can veto the stop, but cannot supply or replace its proof.
            if (result.isSuccess() && stopOutcome[0] != null) {
                result = stopOutcome[0];
            }
            log.info("gRPC stopServiceRole {} {} {}", cmd.getServiceName(), cmd.getServiceRoleName(),
                    result.getExecResult() ? "success" : "failed");
        } catch (Exception e) {
            log.error("gRPC stopServiceRole failed: {}", e.getMessage(), e);
            result = ExecResult.error("停止服务失败: " + e.getMessage());
        }
        obs.onNext(toProto(result));
        obs.onCompleted();
    }

    // ─── Phase 2: RestartServiceRole ─────────────────────────────────────────

    @Override
    public void restartServiceRole(ServiceRoleRequest req, StreamObserver<ExecResultPb> obs) {
        ExecResult result;
        try {
            ServiceRoleOperateCommand cmd = MAPPER.readValue(req.getJsonPayload(), ServiceRoleOperateCommand.class);
            rejectRecoveryMethod(cmd.getDsCommandIdentity());
            log.info("gRPC restartServiceRole: {} {}", cmd.getServiceName(), cmd.getServiceRoleName());
            result = ServiceNodeDeployment.withUpgradeOwnership(cmd, cancellableUpgradeAction(cmd.getUpgradeId(), cmd.getServiceName(), cmd.getClusterId(), cmd.getDsCommandIdentity(),
                    () -> roleStrategy(cmd).restart(cmd)));
            log.info("gRPC restartServiceRole {} {} {}", cmd.getServiceName(), cmd.getServiceRoleName(),
                    result.getExecResult() ? "success" : "failed");
        } catch (Exception e) {
            log.error("gRPC restartServiceRole failed: {}", e.getMessage(), e);
            result = ExecResult.error("重启服务失败: " + e.getMessage());
        }
        obs.onNext(toProto(result));
        obs.onCompleted();
    }

    private static ServiceRoleStrategy roleStrategy(ServiceRoleOperateCommand cmd) {
        ServiceRoleStrategy strategy = ServiceRoleStrategyContext.getServiceRoleHandler(cmd.getServiceRoleName());
        return Objects.nonNull(strategy) ? strategy : DEFAULT_ROLE_STRATEGY;
    }

    // ─── Phase 2: ServiceRoleStatus ──────────────────────────────────────────

    @Override
    public void serviceRoleStatus(ServiceRoleRequest req, StreamObserver<ExecResultPb> obs) {
        ExecResult result;
        try {
            ServiceRoleOperateCommand cmd = MAPPER.readValue(req.getJsonPayload(), ServiceRoleOperateCommand.class);
            if (commandJournal.isRecoveryIdentity(cmd.getDsCommandIdentity())) {
                var grant = commandJournal.recoveryGrant(cmd.getDsCommandIdentity());
                verifyRecoveryRoleScope(cmd, grant);
            }
            log.info("gRPC serviceRoleStatus: {} {}", cmd.getServiceName(), cmd.getServiceRoleName());
            result = serviceNodeDeployment.withSourceRoleInspection(cmd, () -> {
                if (Context.current().isCancelled()) {
                    return ExecResult.error("Role status inspection was cancelled");
                }
                ServiceRoleStrategy strategy = roleStrategy(cmd);
                ExecResult initial = strategy.status(cmd);
                return initial == null || !initial.isSuccess() || !cmd.isVerifyStableHealth()
                        ? initial
                        : confirmStableHealth(strategy, cmd, initial);
            });
            if (result == null) {
                result = ExecResult.error("Role status inspection returned no result");
            }
            boolean interrupted = cmd.isVerifyStableHealth() && Thread.currentThread().isInterrupted();
            log.info("gRPC serviceRoleStatus {} {} {}", cmd.getServiceName(), cmd.getServiceRoleName(),
                    result.getExecResult() ? "running" : "stopped");
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        } catch (Exception e) {
            log.error("gRPC serviceRoleStatus failed: {}", e.getMessage(), e);
            result = ExecResult.error("检查服务状态失败: " + e.getMessage());
        }
        obs.onNext(toProto(result));
        obs.onCompleted();
    }

    private ExecResult confirmStableHealth(ServiceRoleStrategy strategy, ServiceRoleOperateCommand command, ExecResult initial) {
        long nextProbe = System.nanoTime();
        for (int check = 0; check < 3; check++) {
            if (Context.current().isCancelled() || Thread.currentThread().isInterrupted()) {
                return ExecResult.error("Role stability check was cancelled");
            }
            nextProbe += TimeUnit.MILLISECONDS.toNanos(stableHealthIntervalMillis);
            try {
                long remaining;
                while ((remaining = nextProbe - System.nanoTime()) > 0) {
                    TimeUnit.NANOSECONDS.sleep(remaining);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return ExecResult.error("Role stability check was interrupted");
            }
            if (Context.current().isCancelled() || Thread.currentThread().isInterrupted()) {
                return ExecResult.error("Role stability check was cancelled");
            }
            ExecResult probe = strategy.statusOnce(command);
            if (probe == null || !probe.isSuccess()) {
                return ExecResult.error("Role did not remain healthy during stability check");
            }
        }
        return Context.current().isCancelled() || Thread.currentThread().isInterrupted()
                ? ExecResult.error("Role stability check was cancelled")
                : initial;
    }

    @Override
    public void inspectServiceInstall(ServiceRoleRequest request, StreamObserver<ServiceUpgradeReply> observer) {
        ServiceUpgradeReply result;
        String upgradeId = "";
        String commandId = "";
        try {
            GenerateServiceConfigCommand command = MAPPER.readValue(request.getJsonPayload(), GenerateServiceConfigCommand.class);
            rejectRecoveryMethod(command.getDsCommandIdentity());
            var identity = command.getDsCommandIdentity();
            if (identity == null || !"DS".equalsIgnoreCase(command.getServiceName()) || !Objects.equals(command.getClusterId(), identity.clusterId())) {
                throw new IllegalArgumentException("Invalid DS admission identity");
            }
            upgradeId = identity.upgradeId();
            commandId = identity.commandId();
            List<ConfigFileEntry> entries = MAPPER.readValue(request.getConfigMapJson(), new TypeReference<List<ConfigFileEntry>>() {
            });
            command.setCofigFileMap(ConfigFileEntry.toMap(entries));
            Context context = Context.current();
            result = commandJournal.execute(identity,
                    () -> dsSchemaMigration.inspectEmptyInstall(command, log, context::isCancelled), value -> value != null);
        } catch (Exception e) {
            result = ServiceUpgradeReply.newBuilder().setResult(ServiceUpgradeResult.INDETERMINATE)
                    .setDetail("DS install admission is unconfirmed; no install action was performed").build();
        }
        observer.onNext(result.toBuilder().setUpgradeId(upgradeId).setCommandId(commandId).build());
        observer.onCompleted();
    }

    @Override
    public void executeServiceUpgrade(ServiceUpgradeRequest request, StreamObserver<ServiceUpgradeReply> obs) {
        Context context = Context.current();
        if (request.getOperation() == ServiceUpgradeOperation.MIGRATE_SCHEMA
                || request.getOperation() == ServiceUpgradeOperation.INITIALIZE_SCHEMA) {
            try {
                schemaMutationExecutor.execute(context.wrap(() -> {
                    if (context.isCancelled() || (context.getDeadline() != null && context.getDeadline().isExpired())) {
                        obs.onError(Status.CANCELLED.asRuntimeException());
                        return;
                    }
                    replyToServiceUpgrade(request, obs, context);
                }));
            } catch (RejectedExecutionException e) {
                obs.onNext(ServiceUpgradeReply.newBuilder().setUpgradeId(request.getUpgradeId()).setCommandId(request.getCommandId())
                        .setTargetPackageSha256(request.getTargetPackageSha256())
                        .setResult(ServiceUpgradeResult.REJECTED).setDetail("Worker schema mutation executor is busy").build());
                obs.onCompleted();
            }
            return;
        }
        replyToServiceUpgrade(request, obs, context);
    }

    private void replyToServiceUpgrade(ServiceUpgradeRequest request, StreamObserver<ServiceUpgradeReply> obs, Context context) {
        ServiceUpgradeReply reply;
        try {
            if (request.getOperation() == ServiceUpgradeOperation.OPEN_COMMAND) {
                commandJournal.open(commandIdentity(request));
                reply = ServiceUpgradeReply.newBuilder().setUpgradeId(request.getUpgradeId())
                        .setTargetPackageSha256(request.getTargetPackageSha256())
                        .setResult(ServiceUpgradeResult.COMMAND_FENCE_READY).setDetail("Durable command fence protocol v1 is ready").build();
            } else if (request.getOperation() == ServiceUpgradeOperation.OPEN_RECOVERY || request.getOperation() == ServiceUpgradeOperation.ADVANCE_RECOVERY) {
                var spec = DsCommandExecutionJournal.RecoveryGrantSpec.from(request);
                if (request.getOperation() == ServiceUpgradeOperation.OPEN_RECOVERY && request.getRecoveryStage() != ServiceRecoveryStage.RECOVERY_STOP) {
                    throw new DsCommandExecutionJournal.RejectedException("OPEN_RECOVERY requires RECOVERY_STOP");
                }
                var grant = request.getOperation() == ServiceUpgradeOperation.OPEN_RECOVERY
                        ? commandJournal.openRecovery(commandIdentity(request), spec)
                        : commandJournal.advanceRecovery(commandIdentity(request), spec, request.getRecoveryStage());
                reply = ServiceUpgradeReply.newBuilder().setUpgradeId(request.getUpgradeId()).setTargetPackageSha256(spec.targetPackageSha256())
                        .setOriginalCommandId(spec.originalCommandId()).setRecoveryStage(grant.stage()).setResult(ServiceUpgradeResult.RECOVERY_FENCE_READY).build();
            } else if (request.getOperation() == ServiceUpgradeOperation.CLOSE_RECOVERY) {
                boolean closed = commandJournal.closeRecovery(commandIdentity(request), request.getOriginalCommandId());
                reply = ServiceUpgradeReply.newBuilder().setUpgradeId(request.getUpgradeId()).setTargetPackageSha256(request.getTargetPackageSha256())
                        .setOriginalCommandId(request.getOriginalCommandId()).setRecoveryStage(closed ? ServiceRecoveryStage.RECOVERY_STAGE_CLOSED : request.getRecoveryStage())
                        .setResult(closed ? ServiceUpgradeResult.RECOVERY_CLOSED : ServiceUpgradeResult.INDETERMINATE).build();
            } else if (request.getOperation() == ServiceUpgradeOperation.REVOKE_COMMAND) {
                boolean exited = commandJournal.revokeAndVerify(commandIdentity(request));
                reply = ServiceUpgradeReply.newBuilder().setUpgradeId(request.getUpgradeId())
                        .setTargetPackageSha256(request.getTargetPackageSha256())
                        .setResult(exited ? ServiceUpgradeResult.COMMAND_REVOKED_QUIESCENT : ServiceUpgradeResult.INDETERMINATE)
                        .setDetail(exited ? "Command revoked; admitted RPC chains exited" : "Command revoked; RPC-chain exit is unproven")
                        .build();
            } else if (isDsMutation(request.getOperation()) && request.getCommandId().isBlank()
                    && (request.getOperation() == ServiceUpgradeOperation.RESTORE_NODE || serviceNodeDeployment.hasStateForUpgrade(request.getUpgradeId())
                            || commandJournal.hasAnyJournalForUpgrade(request.getUpgradeId()))) {
                throw new DsCommandExecutionJournal.RejectedException("Mutation requires a command identity");
            } else if (!request.getCommandId().isBlank() && commandJournal.isRecoveryIdentity(commandIdentity(request))) {
                if (request.getOperation() != ServiceUpgradeOperation.RESTORE_NODE && request.getOperation() != ServiceUpgradeOperation.INSPECT_NODE
                        && request.getOperation() != ServiceUpgradeOperation.INSPECT_SCHEMA && request.getOperation() != ServiceUpgradeOperation.VERIFY_SCHEMA
                        && request.getOperation() != ServiceUpgradeOperation.VERIFY_MIGRATION_QUIESCENCE) {
                    throw new DsCommandExecutionJournal.RejectedException("Operation forbidden for recovery identity");
                }
                if (request.getOperation() == ServiceUpgradeOperation.RESTORE_NODE) {
                    reply = commandJournal.executeRecovery(commandIdentity(request), grant -> {
                        verifyRecoveryNode(request, grant);
                        requireRecovery(grant.stage() == ServiceRecoveryStage.RECOVERY_RESTORE_AND_START);
                    }, () -> executeDsOperation(request, context, () -> {
                    }),
                            value -> value != null && (value.getResult() == ServiceUpgradeResult.NODE_RESTORED || value.getResult() == ServiceUpgradeResult.REJECTED));
                } else {
                    verifyRecoveryNode(request, commandJournal.recoveryGrant(commandIdentity(request)));
                    reply = executeDsOperation(request, context, () -> {
                    });
                }
            } else if (!request.getCommandId().isBlank() && isDsMutation(request.getOperation())) {
                AtomicBoolean failedMigrationExited = new AtomicBoolean();
                reply = commandJournal.execute(commandIdentity(request), () -> {
                    try {
                        return executeDsOperation(request, context, () -> failedMigrationExited.set(true));
                    } catch (ServiceNodeDeployment.RejectedException | DsCommandExecutionJournal.RejectedException e) {
                        return ServiceUpgradeReply.newBuilder().setUpgradeId(request.getUpgradeId())
                                .setTargetPackageSha256(request.getTargetPackageSha256())
                                .setResult(ServiceUpgradeResult.REJECTED)
                                .setDetail(StringUtils.defaultString(e.getMessage(), e.getClass().getSimpleName())).build();
                    }
                }, result -> result != null && switch (result.getResult()) {
                    case SCHEMA_INITIALIZED, SCHEMA_MIGRATED, NODE_PREPARED, NODE_RESTORED, REJECTED -> true;
                    case INDETERMINATE -> failedMigrationExited.get();
                    default -> false;
                });
            } else {
                reply = executeDsOperation(request, context, () -> {
                });
            }
        } catch (ServiceNodeDeployment.RejectedException | DsCommandExecutionJournal.RejectedException | IllegalArgumentException e) {
            reply = ServiceUpgradeReply.newBuilder().setUpgradeId(request.getUpgradeId())
                    .setTargetPackageSha256(request.getTargetPackageSha256())
                    .setResult(ServiceUpgradeResult.REJECTED)
                    .setDetail(StringUtils.defaultString(e.getMessage(), e.getClass().getSimpleName())).build();
        } catch (Exception e) {
            log.error("DolphinScheduler upgrade RPC failed ({})", e.getClass().getSimpleName());
            reply = ServiceUpgradeReply.newBuilder()
                    .setUpgradeId(request == null ? "" : request.getUpgradeId())
                    .setResult(ServiceUpgradeResult.INDETERMINATE)
                    .setDetail("DolphinScheduler upgrade operation result is uncertain")
                    .build();
        }
        obs.onNext(reply.toBuilder().setCommandId(request.getCommandId()).build());
        obs.onCompleted();
    }

    private static DsCommandIdentity commandIdentity(ServiceUpgradeRequest request) {
        return new DsCommandIdentity(request.getClusterId(), request.getServiceInstanceId(),
                request.getUpgradeId(), request.getCommandId());
    }

    private static boolean isDsMutation(ServiceUpgradeOperation operation) {
        return operation == ServiceUpgradeOperation.MIGRATE_SCHEMA || operation == ServiceUpgradeOperation.INITIALIZE_SCHEMA
                || operation == ServiceUpgradeOperation.PREPARE_NODE || operation == ServiceUpgradeOperation.RESTORE_NODE;
    }

    private ServiceUpgradeReply executeDsOperation(ServiceUpgradeRequest request, Context context,
                                                   Runnable onFailedMigrationExit) throws Exception {
        return switch (request.getOperation()) {
            case PREPARE_NODE, RESTORE_NODE, INSPECT_NODE -> serviceNodeDeployment.execute(request, log, context::isCancelled);
            case INITIALIZE_SCHEMA, MIGRATE_SCHEMA -> serviceNodeDeployment.withInspectionSource(request,
                    resolved -> dsSchemaMigration.execute(resolved, log, context::isCancelled, onFailedMigrationExit));
            case INSPECT_SCHEMA, VERIFY_SCHEMA, VERIFY_MIGRATION_QUIESCENCE -> serviceNodeDeployment.withInspectionSource(request,
                    resolved -> dsSchemaMigration.execute(resolved, log, context::isCancelled));
            default -> dsSchemaMigration.execute(request, log, context::isCancelled);
        };
    }

    // ─── Phase 3: UnixGroup ───────────────────────────────────────────────────

    @Override
    public void createUnixGroup(UnixGroupRequest req, StreamObserver<ExecResultPb> obs) {
        try {
            log.info("gRPC createUnixGroup: {}", req.getGroupName());
            ExecResult result = UnixUtils.createUnixGroup(req.getGroupName());
            log.info("gRPC createUnixGroup {} {}", req.getGroupName(),
                    result.getExecResult() ? "success" : "failed");
            obs.onNext(toProto(result));
            obs.onCompleted();
        } catch (Exception e) {
            log.error("gRPC createUnixGroup failed: {}", e.getMessage(), e);
            obs.onNext(toProto(ExecResult.error("createUnixGroup failed: " + e.getMessage())));
            obs.onCompleted();
        }
    }

    @Override
    public void deleteUnixGroup(UnixGroupRequest req, StreamObserver<ExecResultPb> obs) {
        try {
            log.info("gRPC deleteUnixGroup: {}", req.getGroupName());
            ExecResult result = UnixUtils.delUnixGroup(req.getGroupName());
            log.info("gRPC deleteUnixGroup {} {}", req.getGroupName(),
                    result.getExecResult() ? "success" : "failed");
            obs.onNext(toProto(result));
            obs.onCompleted();
        } catch (Exception e) {
            log.error("gRPC deleteUnixGroup failed: {}", e.getMessage(), e);
            obs.onNext(toProto(ExecResult.error("deleteUnixGroup failed: " + e.getMessage())));
            obs.onCompleted();
        }
    }

    // ─── Phase 3: UnixUser ────────────────────────────────────────────────────

    @Override
    public void createUnixUser(UnixUserRequest req, StreamObserver<ExecResultPb> obs) {
        try {
            log.info("gRPC createUnixUser: {}", req.getUsername());
            ExecResult result = UnixUtils.createUnixUser(
                    req.getUsername(), req.getMainGroup(), req.getOtherGroups());
            log.info("gRPC createUnixUser {} {}", req.getUsername(),
                    result.getExecResult() ? "success" : "failed");
            obs.onNext(toProto(result));
            obs.onCompleted();
        } catch (Exception e) {
            log.error("gRPC createUnixUser failed: {}", e.getMessage(), e);
            obs.onNext(toProto(ExecResult.error("createUnixUser failed: " + e.getMessage())));
            obs.onCompleted();
        }
    }

    @Override
    public void deleteUnixUser(UnixUserRequest req, StreamObserver<ExecResultPb> obs) {
        try {
            log.info("gRPC deleteUnixUser: {}", req.getUsername());
            ExecResult result = UnixUtils.delUnixUser(req.getUsername());
            log.info("gRPC deleteUnixUser {} {}", req.getUsername(),
                    result.getExecResult() ? "success" : "failed");
            obs.onNext(toProto(result));
            obs.onCompleted();
        } catch (Exception e) {
            log.error("gRPC deleteUnixUser failed: {}", e.getMessage(), e);
            obs.onNext(toProto(ExecResult.error("deleteUnixUser failed: " + e.getMessage())));
            obs.onCompleted();
        }
    }

    // ─── Phase 3: FileOperate ─────────────────────────────────────────────────

    @Override
    public void operateFile(FileOperateRequest req, StreamObserver<ExecResultPb> obs) {
        ExecResult execResult = new ExecResult();
        try {
            log.info("gRPC operateFile: {}", req.getPath());
            TreeSet<String> lines = new TreeSet<>(req.getLinesList());
            if (!lines.isEmpty()) {
                File file = FileUtil.writeLines(lines, req.getPath(), Charset.defaultCharset());
                execResult.setExecResult(file.exists());
            } else {
                FileUtil.writeUtf8String(req.getContent(), req.getPath());
                execResult.setExecResult(true);
            }
        } catch (Exception e) {
            log.error("gRPC operateFile failed: {}", e.getMessage(), e);
            execResult = ExecResult.error("operateFile failed: " + e.getMessage());
        }
        obs.onNext(toProto(execResult));
        obs.onCompleted();
    }

    // ─── private helpers ──────────────────────────────────────────────────────

    private void rejectRecoveryMethod(DsCommandIdentity identity) throws Exception {
        if (commandJournal.isRecoveryIdentity(identity)) {
            throw new DsCommandExecutionJournal.RejectedException("RPC method forbidden for recovery identity");
        }
    }

    private void rejectMissingRoleIdentity(ServiceRoleOperateCommand command) throws Exception {
        if (StrUtil.isNotBlank(command.getUpgradeId()) && command.getDsCommandIdentity() == null
                && (serviceNodeDeployment.hasStateForUpgrade(command.getUpgradeId()) || commandJournal.hasAnyJournalForUpgrade(command.getUpgradeId()))) {
            throw new DsCommandExecutionJournal.RejectedException("Upgrade role request requires a command identity");
        }
    }

    private static void requireRecovery(boolean allowed) throws DsCommandExecutionJournal.RejectedException {
        if (!allowed) {
            throw new DsCommandExecutionJournal.RejectedException("RPC is outside the recovery grant scope or stage");
        }
    }

    private static void verifyRecoveryNode(ServiceUpgradeRequest request, DsCommandExecutionJournal.RecoveryGrant grant) throws Exception {
        var spec = grant.spec();
        requireRecovery(request.getServiceName().equals(spec.serviceName()) && request.getTargetPackageSha256().equals(spec.targetPackageSha256())
                && request.getNodeKind() == spec.nodeKind() && request.getCurrentInstallDir().equals(spec.currentInstallDir())
                && request.getTargetInstallDir().equals(spec.targetInstallDir()) && request.getStableLink().equals(spec.stableLink()));
    }

    private static void verifyRecoveryRoleScope(ServiceRoleOperateCommand command, DsCommandExecutionJournal.RecoveryGrant grant) throws Exception {
        var spec = grant.spec();
        requireRecovery(command.getServiceName().equals(spec.serviceName()) && Objects.equals(command.getClusterId(), grant.identity().clusterId()));
        boolean target = grant.identity().upgradeId().equals(command.getUpgradeId())
                && spec.targetPackageSha256().equals(command.getExpectedPackageSha256())
                && spec.targetInstallDir().equals(command.getDecompressPackageName()) && spec.pinnedTargetRoles().contains(command.getServiceRoleName());
        boolean source = StrUtil.isBlank(command.getUpgradeId()) && StrUtil.isBlank(command.getExpectedPackageSha256())
                && spec.currentInstallDir().equals(command.getDecompressPackageName()) && spec.pinnedSourceRoles().contains(command.getServiceRoleName());
        requireRecovery(target || source);
    }

    private ExecResult recoveryStart(ServiceRoleOperateCommand command) throws Exception {
        var grant = commandJournal.recoveryGrant(command.getDsCommandIdentity());
        return serviceNodeDeployment.withRestoredRecoverySource(grant, () -> commandJournal.executeRecovery(command.getDsCommandIdentity(), actual -> {
            verifyRecoveryRoleScope(command, actual);
            requireRecovery(actual.stage() == ServiceRecoveryStage.RECOVERY_RESTORE_AND_START
                    && command.getCommandType() == com.datasophon.common.enums.CommandType.START_SERVICE
                    && StrUtil.isBlank(command.getUpgradeId()) && StrUtil.isBlank(command.getExpectedPackageSha256())
                    && actual.spec().pinnedSourceRoles().contains(command.getServiceRoleName())
                    && (command.getHooks() == null || command.getHooks().isEmpty()));
        }, () -> roleStrategy(command).handler(command), value -> value != null && value.isSuccess()));
    }

    private static void verifyRecoveryStop(ServiceRoleOperateCommand command, DsCommandExecutionJournal.RecoveryGrant grant) throws Exception {
        var spec = grant.spec();
        requireRecovery(grant.stage() == ServiceRecoveryStage.RECOVERY_STOP && command.getServiceName().equals(spec.serviceName())
                && Objects.equals(command.getClusterId(), grant.identity().clusterId()));
        requireRecovery(command.getHooks() == null || command.getHooks().isEmpty());
        boolean target = grant.identity().upgradeId().equals(command.getUpgradeId())
                && spec.targetPackageSha256().equals(command.getExpectedPackageSha256())
                && spec.targetInstallDir().equals(command.getDecompressPackageName()) && spec.pinnedTargetRoles().contains(command.getServiceRoleName());
        boolean source = StrUtil.isBlank(command.getUpgradeId()) && StrUtil.isBlank(command.getExpectedPackageSha256())
                && spec.currentInstallDir().equals(command.getDecompressPackageName()) && spec.pinnedSourceRoles().contains(command.getServiceRoleName());
        requireRecovery(target || source);
    }

    private ExecResult recoveryStop(ServiceRoleOperateCommand command) throws Exception {
        var grant = commandJournal.recoveryGrant(command.getDsCommandIdentity());
        DsCommandExecutionJournal.RecoveryGrant[] verifiedGrant = new DsCommandExecutionJournal.RecoveryGrant[1];
        Callable<ExecResult> action = () -> commandJournal.executeRecovery(command.getDsCommandIdentity(),
                actual -> {
                    verifyRecoveryStop(command, actual);
                    verifiedGrant[0] = actual;
                }, () -> {
                    if (StrUtil.isNotBlank(command.getUpgradeId()) && OtelCollectorRoleStopVerifier.supports(command)
                            && serviceNodeDeployment.isReservedUpgradeTarget(command)) {
                        return otelCollectorRoleStopVerifier.verifyReservedStop(command, verifiedGrant[0],
                                () -> roleStrategy(command).stop(command), log);
                    }
                    return roleStrategy(command).stop(command);
                }, value -> value != null && value.isSuccess());
        return StrUtil.isBlank(command.getUpgradeId())
                ? serviceNodeDeployment.withUnpreparedRecoverySource(grant, action)
                : serviceNodeDeployment.withRecoveryUpgradeStopOwnership(command, OtelCollectorRoleStopVerifier.supports(command), action);
    }

    private Callable<ExecResult> cancellableUpgradeAction(String upgradeId, String serviceName, Integer clusterId,
                                                          DsCommandIdentity identity, Callable<ExecResult> action) {
        return cancellableUpgradeAction(upgradeId, serviceName, clusterId, identity, action,
                () -> ExecResult.error("升级角色请求在获取节点锁后已取消"), result -> result != null && result.isSuccess());
    }

    private <T> Callable<T> cancellableUpgradeAction(String upgradeId, String serviceName, Integer clusterId,
                                                     DsCommandIdentity identity, Callable<T> action,
                                                     Supplier<T> cancelled, Predicate<T> exitConfirmed) {
        if (StrUtil.isBlank(upgradeId) && !"DS".equalsIgnoreCase(serviceName) && identity == null) {
            return action;
        }
        Context context = Context.current();
        return () -> {
            if (context.isCancelled()) {
                return cancelled.get();
            }
            if (identity == null) {
                return action.call();
            }
            if (StrUtil.isBlank(serviceName) || !Objects.equals(clusterId, identity.clusterId())
                    || (StrUtil.isNotBlank(upgradeId) && StrUtil.isNotBlank(identity.upgradeId())
                            && !upgradeId.equals(identity.upgradeId()))) {
                throw new IllegalArgumentException("Command fence identity does not match the role request");
            }
            return commandJournal.execute(identity, action, exitConfirmed);
        };
    }

    private Callable<ExecResult> cancellableInstallAction(InstallServiceRoleCommand command, Callable<ActionOutcome> action) {
        Context context = Context.current();
        return () -> {
            if (context.isCancelled()) {
                return ExecResult.error("升级安装请求已取消");
            }
            var identity = command.getDsCommandIdentity();
            if (identity == null) {
                return action.call().result();
            }
            if (StrUtil.isBlank(command.getServiceName()) || !Objects.equals(command.getClusterId(), identity.clusterId())
                    || (StrUtil.isNotBlank(command.getUpgradeId()) && !command.getUpgradeId().equals(identity.upgradeId()))) {
                throw new IllegalArgumentException("Command fence identity does not match the role request");
            }
            return commandJournal.execute(identity, action,
                    value -> value != null && value.result() != null && (value.result().isSuccess() || value.exitConfirmed())).result();
        };
    }

    private static ActionOutcome installWithHooks(InstallServiceRoleCommand command, Logger taskLog, Map<String, String> variables,
                                                  InstallServiceHandler selected) throws Exception {
        taskLog.info("开始安装软件包{}", command.getPackageName());
        ActionOutcome pre = invokeInstallHooks(command, HookType.PRE_INSTALL, variables);
        if (!pre.result().isSuccess()) {
            return pre;
        }
        InstallServiceHandler handler = selected == null ? getInstallHandler(command) : selected;
        ActionOutcome installed = handler.installWithOutcome(command);
        if (!installed.result().isSuccess()) {
            return new ActionOutcome(installed.result(), pre.exitConfirmed() && installed.exitConfirmed());
        }
        boolean safePrefix = pre.exitConfirmed() && installed.exitConfirmed() && handler.getClass() == InstallServiceHandler.class;
        ExecResult link;
        try {
            link = handler.createLink(command);
        } catch (Exception e) {
            return new ActionOutcome(ExecResult.error(e.getMessage()), safePrefix);
        }
        if (!link.isSuccess()) {
            return new ActionOutcome(link, safePrefix);
        }
        ActionOutcome post = invokeInstallHooks(command, HookType.POST_INSTALL, variables);
        return new ActionOutcome(post.result(), safePrefix && post.exitConfirmed());
    }

    private static ActionOutcome invokeInstallHooks(InstallServiceRoleCommand command, HookType type, Map<String, String> variables) {
        if (command.getHooks() == null || command.getHooks().isEmpty()) {
            return ActionOutcome.confirmedExit(ExecResult.success());
        }
        boolean safePrefix = true;
        try {
            for (HookConfig hook : HookUtils.getMatchedHooks(command.getHooks(), type)) {
                HookContext context = HookUtils.createContext(hook, command, variables);
                if (HookUtils.isHookEnable(hook.getCondition(), context.getAllInfoAsMap())) {
                    ActionOutcome outcome = HookUtils.invokeHookWithOutcome(hook, context);
                    safePrefix = safePrefix && outcome.exitConfirmed();
                    if (!outcome.result().isSuccess()) {
                        return new ActionOutcome(outcome.result(), safePrefix);
                    }
                }
            }
            return new ActionOutcome(ExecResult.success(), safePrefix);
        } catch (Exception e) {
            return ActionOutcome.uncertain(ExecResult.error(e.getMessage()));
        }
    }

    private static InstallServiceHandler getInstallHandler(InstallServiceRoleCommand command) {
        List<InstallServiceHandler> handlers = ServiceLoaderUtil.loadList(InstallServiceHandler.class);
        handlers.sort(Comparator.comparing(InstallServiceHandler::getOrder));
        for (InstallServiceHandler handler : handlers) {
            handler.init(command);
            if (handler.match(command)) {
                return handler;
            }
        }
        // 兜底
        InstallServiceHandler fallback = new InstallServiceHandler();
        fallback.init(command);
        return fallback;
    }

    @SafeVarargs
    private static ExecResult invokeFunctions(ThrowableSupplier<ExecResult>... actions) throws Exception {
        ExecResult result = ExecResult.error("no task called");
        for (ThrowableSupplier<ExecResult> supplier : actions) {
            result = supplier.get();
            if (!result.isSuccess()) {
                return result;
            }
        }
        return result;
    }

    private static ExecResult invokeHook(List<HookConfig> hooks, HookType type,
                                         ServiceRoleResource resource, Map<String, String> globalVariables) {
        if (hooks == null || hooks.isEmpty()) {
            return ExecResult.success();
        }
        ExecResult result = ExecResult.success();
        List<HookConfig> hookList = HookUtils.getMatchedHooks(hooks, type);
        int i = -1;
        try {
            for (i = 0; i < hookList.size(); i++) {
                HookConfig hook = hookList.get(i);
                HookContext ctx = HookUtils.createContext(hook, resource, globalVariables);
                if (HookUtils.isHookEnable(hook.getCondition(), ctx.getAllInfoAsMap())) {
                    log.info("{}.{} invoke {} hook, index:{}, action:{}", resource.getServiceName(),
                            resource.getServiceRoleName(), type, i, hook.getAction());
                    result = HookUtils.invokeHook(hook, ctx);
                    if (!result.isSuccess()) {
                        break;
                    }
                }
            }
        } catch (Exception ex) {
            log.error("invoke {} hook(index:{}) fail", type, i, ex);
            result = ExecResult.error(ex.getMessage());
        }
        return result;
    }

    private static ExecResultPb toProto(ExecResult r) {
        return ExecResultPb.newBuilder()
                .setExecResult(r.getExecResult())
                .setExecOut(r.getExecOut() != null ? r.getExecOut() : "")
                .setExecErrOut(r.getExecErrOut() != null ? r.getExecErrOut() : "")
                .build();
    }
}
