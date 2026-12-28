package com.datasophon.worker.grpc;

import static com.datasophon.common.command.OtelInstall.DIRECTORY;
import static com.datasophon.common.command.OtelInstall.ROLE;
import static com.datasophon.common.command.OtelInstall.SERVICE;
import static com.datasophon.grpc.api.CommandReceiptReply.Status.COMPLETED;

import com.datasophon.common.command.GenerateServiceConfigCommand;
import com.datasophon.common.command.OtelInstall;
import com.datasophon.common.command.OtelRestart;
import com.datasophon.common.command.ServiceRoleOperateCommand;
import com.datasophon.common.utils.ConfigurationPayloadDigest;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.common.utils.JacksonUtils;
import com.datasophon.common.utils.Sha256Utils;
import com.datasophon.grpc.api.CommandReceiptReply;
import com.datasophon.grpc.api.CommandReceiptRequest;
import com.datasophon.grpc.api.ExecResultPb;
import com.datasophon.grpc.api.RestartInspectionReply;
import com.datasophon.grpc.api.RestartInspectionRequest;
import com.datasophon.grpc.api.ServiceRoleRequest;
import com.datasophon.worker.grpc.ConfigurationReceipts.Key;
import com.datasophon.worker.strategy.OtelRestartProbe;
import com.datasophon.worker.strategy.OtelRestartProbe.Identity;
import com.datasophon.worker.strategy.ServiceNodeDeployment;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.Callable;

/** One Collector per node. Mutations hold the exclusive service gate, inspection holds its read side.
 * Old receipt guards remain even after a newer STOP has replaced the current proof. */
final class RestartReceipts {
    private final ConfigurationReceiptFiles files;
    private final ConfigurationReceipts actions;
    private final ConfigurationReceipts configurations;
    private final ServiceNodeDeployment deployment;
    private final OtelRestartProbe probe;

    RestartReceipts(Path root, ConfigurationReceipts configurations, ServiceNodeDeployment deployment, OtelRestartProbe probe) {
        Path directory = root.resolve(".restart-receipts");
        files = new ConfigurationReceiptFiles(directory);
        actions = new ConfigurationReceipts(directory, Clock.systemUTC(), Duration.ofDays(14));
        this.configurations = configurations;
        this.deployment = deployment;
        this.probe = probe;
    }

    private record Proof(OtelRestart target, Key stop, Identity original, Key configuration, String filesDigest, Key start, Identity started) {
    }

    private record Envelope(Proof proof, String checksum) {
    }

    private void save(Proof proof) throws IOException {
        var envelope = new Envelope(proof, Sha256Utils.sha256Hex(JacksonUtils.write(proof)));
        ConfigurationReceiptFiles.publish(files.directory(false).resolve("current.proof"), JacksonUtils.write(envelope).getBytes(StandardCharsets.UTF_8));
    }

    private Proof load() throws IOException {
        Path path = files.directory(false).resolve("current.proof");
        require(ConfigurationReceiptFiles.present(path));
        var envelope = JacksonUtils.read(new String(ConfigurationReceiptFiles.read(path), StandardCharsets.UTF_8), Envelope.class);
        require(Sha256Utils.constantTimeEquals(envelope.checksum(), Sha256Utils.sha256Hex(JacksonUtils.write(envelope.proof()))));
        return envelope.proof();
    }

    private static void require(boolean valid) throws IOException {
        if (!valid) {
            throw new IOException("Restart evidence unavailable");
        }
    }

    static boolean identified(ServiceRoleRequest request, ServiceRoleOperateCommand command) {
        return command.getRestartTarget() != null || request.hasLogicalCommandId() || request.hasAttemptId() || request.hasPayloadDigest();
    }

    ExecResultPb operate(ServiceRoleRequest request, ServiceRoleOperateCommand command, boolean stop, Callable<ExecResult> action) {
        try {
            var target = command.getRestartTarget();
            require(target != null && target.valid() && stop == (target.stopId() == null) && OtelInstall.matches(command)
                    && command.getDsCommandIdentity() == null && command.getUpgradeId() == null && command.getClusterId() != null && command.getClusterId() > 0
                    && (command.getHooks() == null || command.getHooks().isEmpty()) && OtelRestart.runner(command.getStatusRunner(), "status")
                    && (stop ? OtelRestart.runner(command.getStopRunner(), "stop") : OtelRestart.runner(command.getStartRunner(), "start"))
                    && SERVICE.equals(request.getServiceName()) && ROLE.equals(request.getServiceRoleName()) && "[]".equals(request.getConfigMapJson())
                    && ConfigurationReceipts.valid(request.getLogicalCommandId(), request.getAttemptId(), request.getPayloadDigest())
                    && request.getPayloadDigest().equals(ConfigurationPayloadDigest.sha256(request.getJsonPayload(), request.getConfigMapJson())));
            var key = new Key(request.getLogicalCommandId(), request.getAttemptId(), request.getPayloadDigest(),
                    new ConfigurationReceipts.Target(command.getClusterId(), SERVICE, ROLE, DIRECTORY));
            var reply = deployment.withOrdinaryRestart(command.getExpectedPackageSha256(), () -> actions.execute(key,
                    () -> stop ? stop(key, target, action) : start(key, target, action), false).reply());
            return reply.toBuilder().setExecOut(stop ? "STOP" : "START").build();
        } catch (Exception unavailable) {
            return ConfigurationReceipts.Outcome.rejected().reply();
        }
    }

    private ExecResult stop(Key key, OtelRestart target, Callable<ExecResult> action) throws Exception {
        Identity original = probe.snapshot();
        save(new Proof(target, key, original, null, probe.configuration(), null, null));
        require(original.equals(probe.snapshot()));
        ExecResult result = action.call();
        require(result.isSuccess() && probe.stopped(original));
        return result;
    }

    private Proof stopped(Key key, OtelRestart target) throws IOException {
        Proof proof = load();
        require(proof.target().afterStop(proof.stop().commandId()).equals(target) && key.target().equals(proof.stop().target())
                && succeeded(actions.query(identity(proof.stop()))) && proof.start() == null && probe.stopped(proof.original()));
        return proof;
    }

    ExecResultPb configure(Key key, GenerateServiceConfigCommand command, Callable<ExecResult> action) throws Exception {
        var target = command.getRestartTarget();
        require(key != null && target.valid() && target.configure() && OtelInstall.matches(command)
                && command.getInstallCommandId() == null && command.getDsCommandIdentity() == null && command.getUpgradeId() == null);
        return deployment.withOrdinaryRestart(command.getExpectedPackageSha256(), () -> configurations.execute(key, () -> {
            var proof = stopped(key, target);
            require(proof.configuration() == null);
            // Claim before calling the handler. A crash cannot make another ID eligible for the same suffix.
            save(new Proof(proof.target(), proof.stop(), proof.original(), key, null, null, null));
            ExecResult result = action.call();
            if (result.isSuccess()) {
                save(new Proof(proof.target(), proof.stop(), proof.original(), key, probe.configuration(), null, null));
            }
            return result;
        }, false).reply());
    }

    private ExecResult start(Key key, OtelRestart target, Callable<ExecResult> action) throws Exception {
        Proof proof = stopped(key, target);
        require(target.configure() == (proof.configuration() != null) && (!target.configure() || succeeded(configurations.query(identity(proof.configuration()))))
                && proof.filesDigest().equals(probe.configuration()));
        save(new Proof(proof.target(), proof.stop(), proof.original(), proof.configuration(), proof.filesDigest(), key, null));
        ExecResult result = action.call();
        require(result.isSuccess());
        Identity started = probe.snapshot();
        require(proof.filesDigest().equals(probe.configuration()) && probe.exited(proof.original()) && started.boot().equals(proof.original().boot())
                && started.ticks() > proof.original().ticks() && started.owner().equals(proof.original().owner()));
        save(new Proof(proof.target(), proof.stop(), proof.original(), proof.configuration(), proof.filesDigest(), key, started));
        return result;
    }

    private static CommandReceiptRequest identity(Key key) {
        return CommandReceiptRequest.newBuilder().setLogicalCommandId(key.commandId()).setAttemptId(key.attemptId()).setPayloadDigest(key.digest()).build();
    }

    private static boolean succeeded(CommandReceiptReply receipt) {
        return receipt.getStatus() == COMPLETED && receipt.hasSucceeded() && receipt.getSucceeded();
    }

    RestartInspectionReply inspect(RestartInspectionRequest request) {
        var reply = RestartInspectionReply.newBuilder().setIdentity(request).setSupported(true);
        if (request.getPreflight()) {
            return reply.setSupported(probe.supported()).build();
        }
        try {
            return deployment.inspectOrdinaryInstall(SERVICE, DIRECTORY, null, () -> {
                var stop = actions.query(request.getStop());
                reply.setStop(stop);
                if (!succeeded(stop)) {
                    return reply.build();
                }
                var proof = load();
                require(identity(proof.stop()).equals(request.getStop()) && proof.target().planDigest().equals(request.getPlanDigest())
                        && request.hasConfiguration() == (proof.configuration() != null) && request.hasStart() == (proof.start() != null));
                if (request.hasConfiguration()) {
                    require(identity(proof.configuration()).equals(request.getConfiguration()));
                    reply.setConfiguration(configurations.query(request.getConfiguration()));
                }
                reply.setOriginal(proof.original().message()).setOriginalExited(probe.exited(proof.original()));
                if (request.hasStart()) {
                    require(identity(proof.start()).equals(request.getStart()));
                    reply.setStart(actions.query(request.getStart())).setStarted(proof.started().message());
                    Identity current = probe.snapshot();
                    reply.setCurrent(current.message()).setReady(current.equals(proof.started()) && probe.ready(current));
                } else {
                    require(probe.stopped(proof.original()));
                }
                return reply.setConfigurationMatches(proof.filesDigest().equals(probe.configuration())).build();
            });
        } catch (Exception unavailable) {
            return RestartInspectionReply.getDefaultInstance();
        }
    }
}
