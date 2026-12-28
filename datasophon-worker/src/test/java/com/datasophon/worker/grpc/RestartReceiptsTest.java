package com.datasophon.worker.grpc;

import static com.datasophon.common.command.OtelInstall.DIRECTORY;
import static com.datasophon.common.command.OtelInstall.LINK;
import static com.datasophon.common.command.OtelInstall.PACKAGE;
import static com.datasophon.common.command.OtelInstall.ROLE;
import static com.datasophon.common.command.OtelInstall.SERVICE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.datasophon.common.command.GenerateServiceConfigCommand;
import com.datasophon.common.command.OtelRestart;
import com.datasophon.common.command.ServiceRoleOperateCommand;
import com.datasophon.common.utils.ConfigurationPayloadDigest;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.common.utils.JacksonUtils;
import com.datasophon.grpc.api.CommandReceiptReply;
import com.datasophon.grpc.api.CommandReceiptRequest;
import com.datasophon.grpc.api.ExecResultPb;
import com.datasophon.grpc.api.RestartInspectionRequest;
import com.datasophon.grpc.api.ServiceRoleRequest;
import com.datasophon.grpc.api.TypedRole;
import com.datasophon.worker.strategy.OtelRestartProbe;
import com.datasophon.worker.strategy.ServiceNodeDeployment;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;

class RestartReceiptsTest {
    private static final String PID = "2000000001";
    private final List<String> effects = new ArrayList<>();
    private final OtelRestart plan = new OtelRestart(4, "node", "host-subtask", "a".repeat(64), false, null);
    private Path root;
    private Path home;
    private Path proc;
    private Path process;
    private Path pidFile;
    private OtelRestartProbe probe;
    private ServiceNodeDeployment deployment;
    private RestartReceipts receipts;
    private HttpServer metrics;
    private volatile String sample = "otelcol_process_uptime{service=\"collector\"} 3.5\n";

    @BeforeEach
    void setup(@TempDir Path temp) throws Exception {
        root = temp.toRealPath();
        home = Files.createDirectory(root.resolve(DIRECTORY));
        Files.createSymbolicLink(root.resolve(LINK), home);
        proc = Files.createDirectory(root.resolve("proc"));
        process = proc.resolve(PID);
        Files.writeString(Files.createDirectories(proc.resolve("sys/kernel/random")).resolve("boot_id"), UUID.randomUUID().toString());
        pidFile = Files.createDirectory(home.resolve("pid")).resolve("otelcol.pid");
        assertThat(Files.writeString(home.resolve("otelcol-contrib"), "binary").toFile().setExecutable(true)).isTrue();
        metrics = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        metrics.createContext("/metrics", exchange -> {
            try (exchange) {
                byte[] body = sample.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        metrics.start();
        Path config = Files.createDirectory(home.resolve("config"));
        Files.writeString(config.resolve("otelcol.env"), "MODE=old");
        Files.writeString(config.resolve("otelcol.yaml"), """
                service:
                  telemetry:
                    metrics:
                      readers:
                        - pull:
                            exporter:
                              prometheus:
                                port: %d
                """.formatted(metrics.getAddress().getPort()));
        running(100);
        probe = new OtelRestartProbe(root, proc);
        var ctor = ServiceNodeDeployment.class.getDeclaredConstructor(Path.class);
        ctor.setAccessible(true);
        deployment = ctor.newInstance(root);
        reopen();
    }

    @AfterEach
    void close() {
        if (metrics != null) {
            metrics.stop(0);
        }
    }

    private void reopen() {
        receipts = new RestartReceipts(root, new ConfigurationReceipts(root.resolve(".configuration-receipts"), Clock.systemUTC(), Duration.ofDays(5)),
                deployment, probe);
    }

    private void running(long ticks) throws IOException {
        Files.writeString(pidFile, PID);
        Files.createDirectory(process);
        Files.createSymbolicLink(process.resolve("exe"), home.resolve("otelcol-contrib"));
        Files.writeString(process.resolve("cmdline"), home + "/otelcol-contrib\0--config=" + home + "/config/otelcol.yaml\0");
        Files.writeString(process.resolve("stat"), PID + " (otelcol) S 1 1 " + "0 ".repeat(16) + ticks);
        Files.writeString(Files.createDirectory(process.resolve("net")).resolve("tcp"),
                "1: 00000000:%04X 00000000:0000 0A 0 0 0 0 0 9876\n".formatted(metrics.getAddress().getPort()));
        Files.createSymbolicLink(Files.createDirectory(process.resolve("fd")).resolve("7"), Path.of("socket:[9876]"));
    }

    private ServiceRoleOperateCommand command(OtelRestart target) {
        var cmd = new ServiceRoleOperateCommand();
        cmd.setClusterId(5);
        cmd.setServiceName(SERVICE);
        cmd.setServiceRoleName(ROLE);
        cmd.setPackageName(PACKAGE);
        cmd.setDecompressPackageName(DIRECTORY);
        cmd.setStatusRunner(runner("status"));
        cmd.setStartRunner(runner("start"));
        cmd.setStopRunner(runner("stop"));
        cmd.setRestartTarget(target);
        return cmd;
    }

    private static com.datasophon.common.model.ServiceRoleRunner runner(String action) {
        var runner = new com.datasophon.common.model.ServiceRoleRunner();
        runner.setProgram("control.sh");
        runner.setArgs(List.of(action));
        return runner;
    }

    private static ServiceRoleRequest request(Object command) throws IOException {
        String json = JacksonUtils.write(command);
        return ServiceRoleRequest.newBuilder().setServiceName(SERVICE).setServiceRoleName(ROLE).setJsonPayload(json).setConfigMapJson("[]")
                .setPayloadDigest(ConfigurationPayloadDigest.sha256(json, "[]"))
                .setLogicalCommandId(UUID.randomUUID().toString()).setAttemptId(UUID.randomUUID().toString()).build();
    }

    private static CommandReceiptRequest identity(ServiceRoleRequest request) {
        return CommandReceiptRequest.newBuilder().setLogicalCommandId(request.getLogicalCommandId()).setAttemptId(request.getAttemptId())
                .setPayloadDigest(request.getPayloadDigest()).build();
    }

    private ExecResult stop() throws IOException {
        assertThat(Files.readString(root.resolve(".restart-receipts/current.proof"))).contains(PID, "boot", "ticks", "owner");
        effects.add("stop");
        Files.move(process, proc.resolve("old-" + effects.size()));
        Files.delete(pidFile);
        return ExecResult.success();
    }

    @Test
    void typedAndLegacyStopShareTheSameDurableReceipt() throws Exception {
        var stop = command(plan);
        var original = request(stop);
        var extensions = (ObjectNode) JacksonUtils.getInstance().readTree(original.getJsonPayload());
        var typed = TypedRole.newBuilder().setServiceName(SERVICE).setServiceRoleName(ROLE).setPackageName(PACKAGE)
                .setDecompressPackageName(DIRECTORY).setClusterId(5).setSlave(false).setCheckStatus(true)
                .setEnableRangerPlugin(false).setEnableKerberos(false).setVerifyStableHealth(false);
        var dual = original.toBuilder().setTypedRole(typed).build();
        for (var field : typed.getAllFields().keySet()) {
            extensions.remove(field.getJsonName());
        }
        var migrated = dual.toBuilder().setJsonPayload(extensions.toString()).build();
        for (var wire : List.of(migrated, dual, original)) {
            var decoded = RoleRequest.decode(wire, ServiceRoleOperateCommand.class);
            assertThat(receipts.operate(decoded.wire(), decoded.command(), true, this::stop).getExecResult()).isTrue();
            reopen();
        }
        assertThat(effects).containsExactly("stop");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void durableReceiptsAndSamePidRequireFullNewIdentityAndOwnedMetrics(boolean configure) throws Exception {
        var target = new OtelRestart(4, "node", "host-subtask", plan.planDigest(), configure, null);
        var stop = command(target);
        var stopRequest = request(stop);
        assertThat(receipts.operate(stopRequest, stop, true, this::stop).getExecResult()).isTrue();
        var inspect = RestartInspectionRequest.newBuilder().setStop(identity(stopRequest)).setPlanDigest(plan.planDigest());
        reopen();
        assertThat(receipts.inspect(inspect.build()).getOriginalExited()).isTrue();
        assertThat(receipts.operate(stopRequest, stop, true, this::stop).getExecResult()).isTrue();
        var after = target.afterStop(stopRequest.getLogicalCommandId());
        if (configure) {
            var config = new GenerateServiceConfigCommand();
            config.setClusterId(5);
            config.setPackageName(PACKAGE);
            config.setServiceName(SERVICE);
            config.setServiceRoleName(ROLE);
            config.setDecompressPackageName(DIRECTORY);
            config.setRestartTarget(after);
            var wire = request(config);
            var key = ConfigurationReceipts.identify(wire, config);
            assertThat(receipts.configure(key, config, () -> {
                effects.add("configure");
                Files.writeString(home.resolve("config/otelcol.env"), "MODE=updated");
                return ExecResult.success();
            }).getExecResult()).isTrue();
            inspect.setConfiguration(identity(wire));
            reopen();
            assertThat(receipts.inspect(inspect.build()).getConfiguration().getSucceeded()).isTrue();
        }
        var start = command(after);
        var startRequest = request(start);
        assertThat(receipts.operate(startRequest, start, false, () -> {
            effects.add("start");
            running(250);
            return ExecResult.success();
        }).getExecResult()).isTrue();
        inspect.setStart(identity(startRequest));
        reopen();
        assertThat(receipts.operate(startRequest, start, false, () -> {
            effects.add("second start");
            return ExecResult.success();
        }).getExecResult()).isTrue();
        var reply = receipts.inspect(inspect.build());
        assertThat(reply.getStart().getStatus()).isEqualTo(CommandReceiptReply.Status.COMPLETED);
        assertThat(reply.getConfigurationMatches()).isTrue();
        assertThat(reply.getOriginal().getPid()).isEqualTo(reply.getCurrent().getPid());
        assertThat(reply.getOriginal().getStartTicks()).isEqualTo(100);
        assertThat(reply.getCurrent().getStartTicks()).isEqualTo(250);
        assertThat(reply.getCurrent()).isEqualTo(reply.getStarted());
        assertThat(reply.getReady()).isTrue();
        assertThat(receipts.inspect(inspect.build())).isEqualTo(reply);
        Files.writeString(home.resolve("config/otelcol.env"), "MODE=changed");
        assertThat(receipts.inspect(inspect.build()).getConfigurationMatches()).isFalse();
        Files.writeString(process.resolve("stat"), PID + " (otelcol) S 1 1 " + "0 ".repeat(16) + "350");
        assertThat(receipts.inspect(inspect.build()).getReady()).isFalse();
        assertThat(effects).containsExactlyElementsOf(configure ? List.of("stop", "configure", "start") : List.of("stop", "start"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"tick", "cmdline", "boot", "exe", "pid"})
    void noStopWhenOriginalCannotBeIdentified(String missing) throws Exception {
        switch (missing) {
            case "tick" -> Files.writeString(process.resolve("stat"), PID + " (otelcol) S 1 1");
            case "cmdline" -> Files.writeString(process.resolve("cmdline"), home + "/otelcol-contrib\0--config=/foreign\0");
            case "boot" -> Files.delete(proc.resolve("sys/kernel/random/boot_id"));
            case "exe" -> Files.delete(process.resolve("exe"));
            default -> Files.delete(pidFile);
        }
        var stop = command(plan);
        var wire = request(stop);
        assertThatThrownBy(probe::snapshot).isInstanceOf(IOException.class);
        assertThat(receipts.operate(wire, stop, true, this::stop).getExecutionStatus()).isEqualTo(ExecResultPb.ExecutionStatus.EXECUTION_UNKNOWN);
        reopen();
        assertThat(receipts.operate(wire, stop, true, this::stop).getExecResult()).isFalse();
        assertThat(effects).isEmpty();
    }

    @Test
    void staleOrForeignMetricsCannotProveReadiness() throws Exception {
        var processIdentity = probe.snapshot();
        assertThat(probe.ready(processIdentity)).isTrue();
        sample = "otelcol_process_uptime NaN\n";
        assertThat(probe.ready(processIdentity)).isFalse();
        sample = "unrelated_metric 42\n";
        assertThat(probe.ready(processIdentity)).isFalse();
        sample = "otelcol_process_uptime 123\n";
        Files.delete(process.resolve("fd/7"));
        assertThat(probe.ready(processIdentity)).isFalse();
    }

    @Test
    void uncertainStartCannotBeReplayedByChangingItsLogicalId() throws Exception {
        var stop = command(plan);
        var original = request(stop);
        assertThat(receipts.operate(original, stop, true, this::stop).getExecResult()).isTrue();
        var start = command(plan.afterStop(original.getLogicalCommandId()));
        assertThat(receipts.operate(request(start), start, false, () -> {
            effects.add("start");
            throw new IOException("lost result");
        }).getExecResult()).isFalse();
        reopen();
        assertThat(receipts.operate(request(start), start, false, () -> {
            effects.add("duplicate");
            return ExecResult.success();
        }).getExecResult()).isFalse();
        assertThat(effects).containsExactly("stop", "start");
    }

    @Test
    void configuredFilesMustStillMatchBeforeAndAfterStart() throws Exception {
        var stop = command(plan);
        var original = request(stop);
        assertThat(receipts.operate(original, stop, true, this::stop).getExecResult()).isTrue();
        var start = command(plan.afterStop(original.getLogicalCommandId()));
        var yaml = home.resolve("config/otelcol.yaml");
        String content = Files.readString(yaml);
        Files.writeString(yaml, "changed");
        assertThat(receipts.operate(request(start), start, false, () -> {
            effects.add("stale");
            return ExecResult.success();
        }).getExecResult()).isFalse();
        Files.writeString(yaml, content);
        assertThat(receipts.operate(request(start), start, false, () -> {
            running(300);
            effects.add("start");
            Files.writeString(yaml, "changed during launch");
            return ExecResult.success();
        }).getExecResult()).isFalse();
        assertThat(effects).containsExactly("stop", "start");
    }

    @Test
    void oldProcessStillAliveAndUpgradeOwnershipNeverConfirmAnOrdinaryStop() throws Exception {
        var cmd = command(plan);
        var request = request(cmd);
        assertThat(receipts.operate(request, cmd, true, ExecResult::success).getExecResult()).isFalse();
        var inspected = receipts.inspect(RestartInspectionRequest.newBuilder().setStop(identity(request)).setPlanDigest(plan.planDigest()).build());
        assertThat(inspected.hasOriginalExited()).isFalse();
        assertThat(inspected.getStop().getSucceeded()).isFalse();
        cmd.setUpgradeId("upgrade");
        assertThat(receipts.operate(request(cmd), cmd, true, this::stop).getExecutionStatus()).isEqualTo(ExecResultPb.ExecutionStatus.REJECTED);
        assertThat(effects).isEmpty();
    }
}
