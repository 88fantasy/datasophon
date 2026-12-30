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

import com.datasophon.api.grpc.CommandDispatchStore.Attempt;
import com.datasophon.api.grpc.CommandDispatchStore.Outcome;
import com.datasophon.api.grpc.CommandDispatchStore.Pending;
import com.datasophon.api.grpc.RpcCallOutcome.LocalFailure;
import com.datasophon.api.master.recovery.CommandJournal.Reason;
import com.datasophon.api.master.recovery.CommandJournal.Step;
import com.datasophon.api.master.recovery.CommandSteps;
import com.datasophon.api.master.transport.DsCommandDispatchContext;
import com.datasophon.common.command.FileOperateCommand;
import com.datasophon.common.command.GenerateServiceConfigCommand;
import com.datasophon.common.command.InstallServiceRoleCommand;
import com.datasophon.common.command.ServiceRoleOperateCommand;
import com.datasophon.common.command.remote.CreateUnixGroupCommand;
import com.datasophon.common.command.remote.CreateUnixUserCommand;
import com.datasophon.common.command.remote.DelUnixGroupCommand;
import com.datasophon.common.command.remote.DelUnixUserCommand;
import com.datasophon.common.model.ConfigFileEntry;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.common.utils.JacksonUtils;
import com.datasophon.grpc.api.CommandReceiptReply;
import com.datasophon.grpc.api.CommandReceiptRequest;
import com.datasophon.grpc.api.ExecResultPb;
import com.datasophon.grpc.api.ExecuteCmdRequest;
import com.datasophon.grpc.api.FileOperateRequest;
import com.datasophon.grpc.api.GetLogRequest;
import com.datasophon.grpc.api.InstallInspectionReply;
import com.datasophon.grpc.api.InstallInspectionRequest;
import com.datasophon.grpc.api.PingRequest;
import com.datasophon.grpc.api.RestartInspectionReply;
import com.datasophon.grpc.api.RestartInspectionRequest;
import com.datasophon.grpc.api.ServiceRoleRequest;
import com.datasophon.grpc.api.ServiceUpgradeReply;
import com.datasophon.grpc.api.ServiceUpgradeRequest;
import com.datasophon.grpc.api.TypedRole;
import com.datasophon.grpc.api.UnixGroupRequest;
import com.datasophon.grpc.api.UnixUserRequest;
import com.datasophon.grpc.api.WorkerCommandServiceGrpc;

import org.apache.commons.lang3.StringUtils;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import cn.hutool.core.util.StrUtil;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import jakarta.annotation.PreDestroy;

/**
 * Master 端 gRPC 客户端：向目标 Worker 发送命令。
 *
 * <p>Channel 按 hostname 懒建并缓存。当 Worker 离线（注销、重注册、心跳超时）时，
 * {@link WorkerRegistry} 发布 {@link WorkerOfflineEvent}，本类通过 {@link EventListener}
 * 监听并立即关闭对应 Channel，防止连接句柄泄漏。Spring 销毁时关闭所有剩余 Channel。</p>
 */
@Component
public class WorkerCommandClient {

    private static final Logger log = LoggerFactory.getLogger(WorkerCommandClient.class);

    private final WorkerRegistry workerRegistry;
    private final CommandDispatchStore dispatchStore;
    private final ObjectMapper objectMapper;
    @Value("${datasophon.grpc.typed-role-request.enabled:false}")
    private boolean typedRoleRequestEnabled;
    @Value("${datasophon.grpc.install-timeout-seconds:900}")
    private long installTimeoutSeconds = 900;
    @Value("${datasophon.upgrade.install-timeout-seconds:900}")
    private long upgradeInstallTimeoutSeconds = 900;
    @Value("${datasophon.upgrade.migrate-schema-timeout-seconds:900}")
    private long migrateSchemaTimeoutSeconds = 900;
    @Value("${datasophon.upgrade.initialize-schema-timeout-seconds:900}")
    private long initializeSchemaTimeoutSeconds = 900;
    private final ConcurrentHashMap<String, ManagedChannel> channelCache = new ConcurrentHashMap<>();

    public WorkerCommandClient(WorkerRegistry workerRegistry, ObjectMapper objectMapper, CommandDispatchStore dispatchStore) {
        this.dispatchStore = dispatchStore;
        this.workerRegistry = workerRegistry;
        this.objectMapper = objectMapper;
    }

    // ─── Phase 1 API ─────────────────────────────────────────────────────────

    public ExecResult ping(String hostname) {
        return ping(hostname, 30);
    }

    public ExecResult ping(String hostname, long deadlineSeconds) {
        return callWorker(hostname, "ping", () -> getStub(hostname)
                .withDeadlineAfter(deadlineSeconds, TimeUnit.SECONDS)
                .ping(PingRequest.newBuilder().setMessage("ping").build()));
    }

    /** 执行命令列表（ExecuteCmdActor 模式），默认 90s deadline。 */
    public ExecResult executeCmd(String hostname, List<String> commands) {
        return executeCmd(hostname, commands, 90);
    }

    /** 执行命令列表，可指定 deadline（如巡检等周期性场景收紧为 30s）。 */
    public ExecResult executeCmd(String hostname, List<String> commands, long deadlineSeconds) {
        return commandResult("executeCmd", executeCmdOutcome(hostname, commands, deadlineSeconds));
    }

    public RpcCallOutcome executeCmdOutcome(String hostname, List<String> commands, long deadlineSeconds) {
        return callCommand(hostname, deadlineSeconds, () -> ExecuteCmdRequest.newBuilder().addAllCommands(commands).build());
    }

    /** 执行单行 shell 命令（RMStateActor / NMStateActor 模式）。 */
    public ExecResult executeCmdLine(String hostname, String commandLine) {
        return commandResult("executeCmdLine", executeCmdLineOutcome(hostname, commandLine));
    }

    public RpcCallOutcome executeCmdLineOutcome(String hostname, String commandLine) {
        return callCommand(hostname, 90, () -> ExecuteCmdRequest.newBuilder().setCommandLine(commandLine).build());
    }

    /** 读取 Worker 节点日志（LogActor 模式）。 */
    public ExecResult getLog(String hostname, String logFile, String baseDir) {
        return callWorker(hostname, "getLog", () -> getStub(hostname)
                .withDeadlineAfter(30, TimeUnit.SECONDS)
                .getLog(GetLogRequest.newBuilder()
                        .setLogFile(logFile)
                        .setBaseDir(baseDir)
                        .build()));
    }

    // ─── Phase 2 API ─────────────────────────────────────────────────────────

    /** 安装服务角色（对应 InstallServiceActor）。 */
    public ExecResult installServiceRole(String hostname, InstallServiceRoleCommand cmd) {
        if (cmd.getInstallTarget() != null) {
            var target = cmd.getInstallTarget();
            if (!CommandSteps.isInstallPilot() || !target.accepts(cmd) || !target.hostname().equals(hostname)) {
                throw new CommandSteps.Pending(Reason.EVIDENCE_CONFLICT);
            }
            ServiceRoleRequest request = ServiceRoleRequest.newBuilder().setServiceName(cmd.getServiceName())
                    .setServiceRoleName(cmd.getServiceRoleName()).setJsonPayload(JacksonUtils.write(cmd)).setConfigMapJson("[]").build();
            ConfigurationCommand.Target identity;
            Attempt attempt;
            try {
                identity = new ConfigurationCommand.Target(cmd.getClusterId(), target.serviceInstanceId(), cmd.getServiceName(),
                        cmd.getServiceRoleName(), hostname, cmd.getHostCommandId(), null, null, ConfigurationCommand.digest(request));
                attempt = dispatchStore.prepareInstall(identity);
            } catch (Exception failed) {
                throw new CommandSteps.Pending(Reason.NOT_SENT);
            }
            return dispatchRole(attempt, identity, request, Step.INSTALL);
        }
        return callWorker(hostname, "installServiceRole", () -> {
            String configMapJson = objectMapper.writeValueAsString(
                    ConfigFileEntry.fromMap(cmd.getCofigFileMap()));
            String jsonPayload = objectMapper.writeValueAsString(cmd);
            ServiceRoleRequest req = ServiceRoleRequest.newBuilder()
                    .setServiceName(nullToEmpty(cmd.getServiceName()))
                    .setServiceRoleName(nullToEmpty(cmd.getServiceRoleName()))
                    .setJsonPayload(jsonPayload)
                    .setConfigMapJson(configMapJson)
                    .build();
            boolean upgradeInstall = StringUtils.isNotBlank(cmd.getExpectedPackageSha256()) || StringUtils.isNotBlank(cmd.getUpgradeId());
            long timeoutSeconds = effectiveInstallTimeoutSeconds(upgradeInstall ? upgradeInstallTimeoutSeconds : installTimeoutSeconds);
            return getStub(hostname)
                    .withDeadlineAfter(timeoutSeconds, TimeUnit.SECONDS)
                    .installServiceRole(encodeRole(req));
        });
    }

    private static long effectiveInstallTimeoutSeconds(long configuredSeconds) {
        return configuredSeconds > 0 ? configuredSeconds : 900;
    }

    /** Freeze the request and persist only its identity, target and digest before dispatch. */
    public ExecResult configureServiceRole(String hostname, GenerateServiceConfigCommand cmd) {
        return configureServiceRole(hostname, cmd, null);
    }

    public ExecResult resendServiceRoleConfiguration(String hostname, GenerateServiceConfigCommand cmd,
                                                     String commandId, String previousAttemptId) {
        var owner = cmd.getDsCommandIdentity();
        if ((owner != null || cmd.getUpgradeId() != null) && (owner == null || !owner.equals(DsCommandDispatchContext.current()))) {
            return ExecResult.error("Upgrade configuration resend requires its active DAG owner");
        }
        return configureServiceRole(hostname, cmd, new Attempt(commandId, previousAttemptId));
    }

    private ExecResult configureServiceRole(String hostname, GenerateServiceConfigCommand cmd, Attempt previous) {
        Pending pending;
        try {
            pending = dispatchStore.prepare(ConfigurationCommand.snapshot(objectMapper, hostname, cmd), previous);
        } catch (RuntimeException e) {
            log.warn("Configuration preparation failed ({})", e.getClass().getSimpleName());
            return CommandSteps.uncertain("Configuration was not persisted or is already pending");
        }
        return dispatchConfiguration(pending);
    }

    ExecResult dispatchConfiguration(Pending pending) {
        return dispatchRole(pending.attempt(), pending.command().target(), pending.command().request(), Step.CONFIGURE);
    }

    private ExecResult dispatchRole(Attempt attempt, ConfigurationCommand.Target target, ServiceRoleRequest snapshot, Step step) {
        String operation = switch (step) {
            case INSTALL -> "Installation";
            case CONFIGURE -> "Configuration";
            default -> step.name();
        };
        try {
            if (!dispatchStore.claim(attempt)) {
                return CommandSteps.uncertain(operation + " attempt already claimed");
            }
        } catch (RuntimeException e) {
            log.warn(operation + " claim failed for {} ({})", attempt, e.getClass().getSimpleName());
            return CommandSteps.uncertain(operation + " claim could not be confirmed");
        }

        String hostname = target.hostname();
        ServiceRoleRequest request;
        WorkerCommandServiceGrpc.WorkerCommandServiceBlockingStub stub;
        try {
            if (workerRegistry.getEndpoint(hostname).isEmpty()) {
                return finish(attempt, Outcome.NOT_SENT, ExecResult.error("Worker not registered"));
            }
            request = encodeRole(snapshot.toBuilder().setLogicalCommandId(attempt.commandId())
                    .setAttemptId(attempt.attemptId()).setPayloadDigest(target.digest()).build());
            long timeoutSeconds = step == Step.INSTALL ? effectiveInstallTimeoutSeconds(installTimeoutSeconds) : 180;
            stub = getStub(hostname).withDeadlineAfter(timeoutSeconds, TimeUnit.SECONDS);
        } catch (RuntimeException e) {
            return finish(attempt, Outcome.NOT_SENT, ExecResult.error(operation + " client setup failed"));
        }

        ExecResultPb reply;
        try {
            reply = switch (step) {
                case INSTALL -> stub.installServiceRole(request);
                case CONFIGURE -> stub.configureServiceRole(request);
                case STOP -> stub.stopServiceRole(request);
                case START -> stub.startServiceRole(request);
                default -> throw new IllegalArgumentException("Invalid dispatch step");
            };
        } catch (RuntimeException e) {
            // After entering the RPC even a deadline or INVALID_ARGUMENT cannot establish non-execution.
            Status.Code code = Status.fromThrowable(e).getCode();
            log.warn(operation + " transport failed for {} ({})", attempt, code);
            return finish(attempt, Outcome.UNKNOWN, ExecResult.error(operation + " result unknown: " + code));
        }
        // REJECTED is the only extended execution status defined for role replies. Fail closed on conflicting replies.
        if (reply.hasExecutionStatus()) {
            Outcome outcome = !reply.getExecResult() && reply.getExecutionStatus() == ExecResultPb.ExecutionStatus.REJECTED
                    ? Outcome.REJECTED
                    : Outcome.UNKNOWN;
            return finish(attempt, outcome, ExecResult.error(operation + " " + outcome));
        }
        // Older Workers only report a boolean. Never forward arbitrary Worker output to task logs.
        return reply.getExecResult()
                ? finish(attempt, Outcome.SUCCEEDED, ExecResult.success(step == Step.INSTALL ? "installed" : step == Step.CONFIGURE ? "configured" : step.name()))
                : finish(attempt, Outcome.FAILED, ExecResult.error(operation + " failed"));
    }

    private ExecResult finish(Attempt attempt, Outcome outcome, ExecResult result) {
        try {
            dispatchStore.finish(attempt, outcome);
        } catch (RuntimeException e) {
            log.warn("Command outcome could not be committed for {} ({})", attempt, e.getClass().getSimpleName());
            return CommandSteps.uncertain("Command outcome could not be confirmed");
        }
        return outcome == Outcome.UNKNOWN ? CommandSteps.uncertain(result.getExecOut()) : result;
    }

    /** Recovery needs to distinguish a deadline from an explicit UNCONFIRMED reply. */
    public CommandReceiptReply probeReceipt(String hostname, CommandReceiptRequest request) {
        return getStub(hostname).withDeadlineAfter(5, TimeUnit.SECONDS).queryCommandReceipt(request);
    }

    public RestartInspectionReply inspectRoleRestart(String hostname, RestartInspectionRequest request) {
        return getStub(hostname).withDeadlineAfter(5, TimeUnit.SECONDS).inspectRoleRestart(request);
    }

    private ExecResult restartStep(String hostname, ServiceRoleOperateCommand command, Step step) {
        var target = command.getRestartTarget();
        if (!CommandSteps.isRestartPilot() || !target.valid() || !hostname.equals(target.hostname())
                || !com.datasophon.common.command.OtelInstall.matches(command) || command.getUpgradeId() != null || command.getDsCommandIdentity() != null) {
            throw new CommandSteps.Pending(Reason.EVIDENCE_CONFLICT);
        }
        var request = buildServiceRoleRequest(command).toBuilder().setConfigMapJson("[]").build();
        Attempt attempt;
        ConfigurationCommand.Target identity;
        try {
            identity = new ConfigurationCommand.Target(command.getClusterId(), target.serviceInstanceId(), command.getServiceName(),
                    command.getServiceRoleName(), hostname, target.hostCommandId(), null, null, ConfigurationCommand.digest(request));
            attempt = dispatchStore.prepareRestart(identity, step);
        } catch (Exception failed) {
            throw new CommandSteps.Pending(Reason.NOT_SENT);
        }
        return dispatchRole(attempt, identity, request, step);
    }

    public InstallInspectionReply inspectRoleInstall(String hostname, InstallInspectionRequest request) {
        return getStub(hostname).withDeadlineAfter(5, TimeUnit.SECONDS).inspectRoleInstall(request);
    }

    public CommandReceiptReply queryCommandReceipt(String hostname, CommandReceiptRequest request) {
        try {
            return getStub(hostname).withDeadlineAfter(30, TimeUnit.SECONDS).queryCommandReceipt(request);
        } catch (RuntimeException e) {
            return CommandReceiptReply.newBuilder().setStatus(Status.fromThrowable(e).getCode() == Status.Code.UNIMPLEMENTED
                    ? CommandReceiptReply.Status.UNSUPPORTED
                    : CommandReceiptReply.Status.UNCONFIRMED).build();
        }
    }

    /** 启动服务角色（对应 StartServiceActor）。 */
    public ExecResult startServiceRole(String hostname, ServiceRoleOperateCommand cmd) {
        if (cmd.getRestartTarget() != null) {
            return restartStep(hostname, cmd, Step.START);
        }
        return callWorker(hostname, "startServiceRole", () -> getStub(hostname)
                .withDeadlineAfter(180, TimeUnit.SECONDS)
                .startServiceRole(encodeRole(buildServiceRoleRequest(cmd))));
    }

    /** 停止服务角色（对应 StopServiceActor）。 */
    public ExecResult stopServiceRole(String hostname, ServiceRoleOperateCommand cmd) {
        if (cmd.getRestartTarget() != null) {
            return restartStep(hostname, cmd, Step.STOP);
        }
        return callWorker(hostname, "stopServiceRole", () -> getStub(hostname)
                .withDeadlineAfter(180, TimeUnit.SECONDS)
                .stopServiceRole(encodeRole(buildServiceRoleRequest(cmd))));
    }

    /** 重启服务角色（对应 RestartServiceActor）。 */
    public ExecResult restartServiceRole(String hostname, ServiceRoleOperateCommand cmd) {
        return callWorker(hostname, "restartServiceRole", () -> getStub(hostname)
                .withDeadlineAfter(180, TimeUnit.SECONDS)
                .restartServiceRole(encodeRole(buildServiceRoleRequest(cmd))));
    }

    /** 检查服务角色状态（对应 ServiceStatusActor）。 */
    public ExecResult serviceRoleStatus(String hostname, ServiceRoleOperateCommand cmd) {
        return callWorker(hostname, "serviceRoleStatus", () -> getStub(hostname)
                .withDeadlineAfter(180, TimeUnit.SECONDS)
                .serviceRoleStatus(encodeRole(buildServiceRoleRequest(cmd))));
    }

    /** 执行 DS schema/节点升级操作；RPC 失败必须由调用方作为结果不确定处理。 */
    public ServiceUpgradeReply executeServiceUpgrade(String hostname, ServiceUpgradeRequest request, long deadlineSeconds) {
        long timeout = switch (request.getOperation()) {
            case MIGRATE_SCHEMA -> schemaDeadline(migrateSchemaTimeoutSeconds, request);
            case INITIALIZE_SCHEMA -> schemaDeadline(initializeSchemaTimeoutSeconds, request);
            default -> deadlineSeconds;
        };
        return getStub(hostname)
                .withDeadlineAfter(timeout, TimeUnit.SECONDS)
                .executeServiceUpgrade(request);
    }

    private static long schemaDeadline(long configuredSeconds, ServiceUpgradeRequest request) {
        int seconds = request.getMigrationTimeoutSeconds();
        // Leave room for setup, process-tree termination and returning the durable receipt.
        return seconds == 0 ? configuredSeconds : Math.max(configuredSeconds, seconds + 120L);
    }

    public ServiceUpgradeReply inspectServiceInstall(String hostname, GenerateServiceConfigCommand command) {
        try {
            ServiceRoleRequest request = ServiceRoleRequest.newBuilder().setServiceName(nullToEmpty(command.getServiceName()))
                    .setServiceRoleName(nullToEmpty(command.getServiceRoleName())).setJsonPayload(objectMapper.writeValueAsString(command))
                    .setConfigMapJson(objectMapper.writeValueAsString(ConfigFileEntry.fromMap(command.getCofigFileMap()))).build();
            return getStub(hostname).withDeadlineAfter(30, TimeUnit.SECONDS).inspectServiceInstall(encodeRole(request));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalArgumentException("DS install admission configuration could not be serialized");
        }
    }

    // ─── Phase 3 API ─────────────────────────────────────────────────────────

    /** 创建 Unix 组（对应 UnixGroupActor create）。 */
    public ExecResult createUnixGroup(String hostname, CreateUnixGroupCommand cmd) {
        return callWorker(hostname, "createUnixGroup", () -> getStub(hostname)
                .withDeadlineAfter(180, TimeUnit.SECONDS)
                .createUnixGroup(UnixGroupRequest.newBuilder()
                        .setGroupName(nullToEmpty(cmd.getGroupName()))
                        .build()));
    }

    /** 删除 Unix 组（对应 UnixGroupActor delete）。 */
    public ExecResult deleteUnixGroup(String hostname, DelUnixGroupCommand cmd) {
        return callWorker(hostname, "deleteUnixGroup", () -> getStub(hostname)
                .withDeadlineAfter(180, TimeUnit.SECONDS)
                .deleteUnixGroup(UnixGroupRequest.newBuilder()
                        .setGroupName(nullToEmpty(cmd.getGroupName()))
                        .build()));
    }

    /** 创建 Unix 用户（对应 UnixUserActor create）。 */
    public ExecResult createUnixUser(String hostname, CreateUnixUserCommand cmd) {
        return callWorker(hostname, "createUnixUser", () -> getStub(hostname)
                .withDeadlineAfter(180, TimeUnit.SECONDS)
                .createUnixUser(UnixUserRequest.newBuilder()
                        .setUsername(nullToEmpty(cmd.getUsername()))
                        .setMainGroup(nullToEmpty(cmd.getMainGroup()))
                        .setOtherGroups(nullToEmpty(cmd.getOtherGroups()))
                        .build()));
    }

    /** 删除 Unix 用户（对应 UnixUserActor delete）。 */
    public ExecResult deleteUnixUser(String hostname, DelUnixUserCommand cmd) {
        return callWorker(hostname, "deleteUnixUser", () -> getStub(hostname)
                .withDeadlineAfter(180, TimeUnit.SECONDS)
                .deleteUnixUser(UnixUserRequest.newBuilder()
                        .setUsername(nullToEmpty(cmd.getUsername()))
                        .build()));
    }

    /** 文件写入操作（对应 FileOperateActor）。 */
    public ExecResult operateFile(String hostname, FileOperateCommand cmd) {
        return callWorker(hostname, "operateFile", () -> {
            FileOperateRequest.Builder reqBuilder = FileOperateRequest.newBuilder()
                    .setPath(nullToEmpty(cmd.getPath()))
                    .setContent(nullToEmpty(cmd.getContent()));
            if (cmd.getLines() != null) {
                reqBuilder.addAllLines(cmd.getLines());
            }
            return getStub(hostname)
                    .withDeadlineAfter(180, TimeUnit.SECONDS)
                    .operateFile(reqBuilder.build());
        });
    }

    // ─── lifecycle ────────────────────────────────────────────────────────────

    /**
     * 监听 Worker 离线事件（注销、重注册、心跳超时），立即关闭并移除对应 Channel。
     * 这是 H1（Channel 泄漏）的核心修复：Channel 生命周期与 WorkerEndpoint 保持同步。
     */
    @EventListener
    public void onWorkerOffline(WorkerOfflineEvent event) {
        ManagedChannel channel = channelCache.remove(event.getHostname());
        if (channel != null) {
            channel.shutdown();
            try {
                if (!channel.awaitTermination(3, TimeUnit.SECONDS)) {
                    channel.shutdownNow();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                channel.shutdownNow();
            }
            log.info("gRPC channel closed for offline worker: {}", event.getHostname());
        }
    }

    @PreDestroy
    public void destroy() {
        channelCache.forEach((hostname, channel) -> {
            channel.shutdown();
            try {
                if (!channel.awaitTermination(3, TimeUnit.SECONDS)) {
                    channel.shutdownNow();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                channel.shutdownNow();
            }
        });
        channelCache.clear();
        log.info("WorkerCommandClient: all channels closed");
    }

    // ─── private helpers ─────────────────────────────────────────────────────

    private RpcCallOutcome callCommand(String hostname, long deadlineSeconds, Supplier<ExecuteCmdRequest> build) {
        ExecuteCmdRequest request;
        try {
            request = build.get();
            List<String> argv = request.getCommandLine().isEmpty() ? request.getCommandsList() : List.of(request.getCommandLine());
            if (StrUtil.isBlank(hostname) || deadlineSeconds <= 0 || argv.isEmpty() || argv.getFirst().isBlank()
                    || argv.stream().anyMatch(arg -> arg.indexOf('\0') >= 0 || !StandardCharsets.UTF_8.newEncoder().canEncode(arg))) {
                return RpcCallOutcome.notSent(LocalFailure.INVALID_REQUEST);
            }
        } catch (RuntimeException e) {
            return RpcCallOutcome.notSent(LocalFailure.INVALID_REQUEST);
        }

        WorkerCommandServiceGrpc.WorkerCommandServiceBlockingStub stub;
        try {
            // 缓存中的 channel 不能证明 Worker 仍在注册表内。
            if (workerRegistry.getEndpoint(hostname).isEmpty()) {
                return RpcCallOutcome.notSent(LocalFailure.WORKER_NOT_REGISTERED);
            }
            stub = getStub(hostname).withDeadlineAfter(deadlineSeconds, TimeUnit.SECONDS);
        } catch (RuntimeException e) {
            return RpcCallOutcome.notSent(LocalFailure.CLIENT_SETUP_FAILED);
        }

        ExecResultPb reply;
        try {
            reply = stub.executeCmd(request);
        } catch (RuntimeException e) {
            // 已进入 RPC，即使收到 INVALID_ARGUMENT 等状态，也不能据此断言 Worker 未接单。
            Status.Code code = Status.fromThrowable(e).getCode();
            log.warn("gRPC executeCmd to {} failed: {}", hostname, code);
            return RpcCallOutcome.transportFailure(code);
        }
        return RpcCallOutcome.received(request, reply);
    }

    private static ExecResult commandResult(String method, RpcCallOutcome outcome) {
        if (outcome.response() != null) {
            return toExecResult(outcome.response());
        }
        return ExecResult.error("gRPC " + method + " failed: " +
                (outcome.localFailure() != null ? outcome.localFailure() : outcome.transportCode()));
    }

    /**
     * 统一的 gRPC 调用包装器，消除各方法中的重复 try-catch。
     *
     * <ul>
     *   <li>{@link StatusRuntimeException} / {@link IllegalStateException} → warn 级日志（预期错误）</li>
     *   <li>其他 {@link Exception}（如 JSON 序列化失败）→ error 级日志（非预期）</li>
     * </ul>
     */
    private ExecResult callWorker(String hostname, String method, WorkerCall<ExecResultPb> call) {
        try {
            return toExecResult(call.call());
        } catch (StatusRuntimeException e) {
            log.warn("gRPC {} to {} failed: {}", method, hostname, e.getStatus().getCode());
            return CommandSteps.uncertain("gRPC " + method + " failed: " + e.getStatus());
        } catch (IllegalStateException e) {
            log.warn("gRPC {} to {} failed: {}", method, hostname, e.getClass().getSimpleName());
            return CommandSteps.uncertain("gRPC " + method + " failed: " + e.getMessage());
        } catch (Exception e) {
            log.error("gRPC {} to {} failed: {}", method, hostname, e.getClass().getSimpleName());
            return CommandSteps.uncertain("gRPC " + method + " failed: " + e.getMessage());
        }
    }

    /** 供 callWorker 使用的 checked-exception 版 Supplier。 */
    @FunctionalInterface
    private interface WorkerCall<T> {
        T call() throws Exception;
    }

    // Project the frozen payload, never a mutable command. Older Workers ignore field 8.
    ServiceRoleRequest encodeRole(ServiceRoleRequest snapshot) {
        if (!typedRoleRequestEnabled) {
            return snapshot.hasTypedRole() ? snapshot.toBuilder().clearTypedRole().build() : snapshot;
        }
        try {
            var payload = objectMapper.readTree(snapshot.getJsonPayload());
            var typed = TypedRole.newBuilder();
            for (var field : TypedRole.getDescriptor().getFields()) {
                var value = payload.get(field.getJsonName());
                if (value == null || value.isNull()) {
                    continue;
                }
                Object scalar = switch (field.getJavaType()) {
                    case STRING -> value.textValue();
                    case BOOLEAN -> value.isBoolean() ? value.booleanValue() : null;
                    case INT -> value.isIntegralNumber() && value.canConvertToInt() ? value.intValue() : null;
                    case LONG -> value.isIntegralNumber() && value.canConvertToLong() ? value.longValue() : null;
                    default -> null;
                };
                if (scalar == null) {
                    throw new IllegalArgumentException("Invalid role field " + field.getName());
                }
                typed.setField(field, scalar);
            }
            return snapshot.toBuilder().setTypedRole(typed).build();
        } catch (JsonProcessingException invalid) {
            throw new IllegalArgumentException("Cannot encode role request");
        }
    }

    /** 将 ServiceRoleOperateCommand 序列化为 ServiceRoleRequest proto。 */
    private ServiceRoleRequest buildServiceRoleRequest(ServiceRoleOperateCommand cmd) {
        try {
            String jsonPayload = objectMapper.writeValueAsString(cmd);
            return ServiceRoleRequest.newBuilder()
                    .setServiceName(nullToEmpty(cmd.getServiceName()))
                    .setServiceRoleName(nullToEmpty(cmd.getServiceRoleName()))
                    .setJsonPayload(jsonPayload)
                    .build();
        } catch (Exception e) {
            throw new RuntimeException("Failed to serialize ServiceRoleOperateCommand", e);
        }
    }

    private static String nullToEmpty(String s) {
        return s != null ? s : "";
    }

    /**
     * 构建到指定 Worker 的 gRPC Channel。
     * 测试子类可重写此方法注入 in-process channel，无需真实 TCP 连接。
     */
    protected ManagedChannel buildChannel(String hostname, int port) {
        return ManagedChannelBuilder.forAddress(hostname, port)
                .usePlaintext()
                .build();
    }

    private WorkerCommandServiceGrpc.WorkerCommandServiceBlockingStub getStub(String hostname) {
        // address 求值在 lambda 内部，确保每次建立 Channel 时读取注册表中最新的端点信息，
        // 避免 Worker IP 变更时用旧地址建立新连接的竞态窗口。
        // compute 而非 computeIfAbsent：缓存命中时校验 Channel 状态，已 shutdown
        // 的失效 Channel（离线事件丢失等场景）原子地重建，避免复用死连接。
        ManagedChannel channel = channelCache.compute(hostname, (h, cached) -> {
            if (cached != null && !cached.isShutdown() && !cached.isTerminated()) {
                return cached;
            }
            WorkerEndpoint ep = workerRegistry.getEndpoint(h)
                    .orElseThrow(() -> new IllegalStateException(
                            "Worker not registered in gRPC registry: " + h));
            // ip 优先：Worker 上报的可达 IP（k8s hostNetwork 场景集群外可达）。
            // ip 为空时回落 hostname（裸机兼容模式、旧版 Worker 或 Master 重启预热窗口）。
            String address = StrUtil.isNotBlank(ep.getIp()) ? ep.getIp() : ep.getHostname();
            return buildChannel(address, ep.getGrpcPort());
        });
        return WorkerCommandServiceGrpc.newBlockingStub(channel);
    }

    private static ExecResult toExecResult(ExecResultPb pb) {
        ExecResult result = new ExecResult();
        result.setExecResult(pb.getExecResult());
        result.setExecOut(pb.getExecOut());
        result.setExecErrOut(pb.getExecErrOut());
        return result;
    }
}
