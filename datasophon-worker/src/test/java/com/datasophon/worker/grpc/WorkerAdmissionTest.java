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

import static com.datasophon.grpc.api.CommandReceiptReply.Status.COMPLETED;
import static com.datasophon.grpc.api.CommandReceiptReply.Status.NOT_FOUND;
import static com.datasophon.grpc.api.CommandReceiptReply.Status.RUNNING;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.datasophon.common.Constants;
import com.datasophon.common.utils.ConfigurationPayloadDigest;
import com.datasophon.grpc.api.CommandReceiptReply;
import com.datasophon.grpc.api.CommandReceiptRequest;
import com.datasophon.grpc.api.ExecResultPb;
import com.datasophon.grpc.api.ExecuteCmdRequest;
import com.datasophon.grpc.api.FileOperateRequest;
import com.datasophon.grpc.api.PingRequest;
import com.datasophon.grpc.api.RestartInspectionReply;
import com.datasophon.grpc.api.RestartInspectionRequest;
import com.datasophon.grpc.api.ServiceRoleRequest;
import com.datasophon.grpc.api.ServiceUpgradeOperation;
import com.datasophon.grpc.api.ServiceUpgradeRequest;
import com.datasophon.grpc.api.ServiceUpgradeResult;
import com.datasophon.grpc.api.WorkerCommandServiceGrpc;
import com.datasophon.grpc.api.WorkerCommandServiceGrpc.WorkerCommandServiceFutureStub;
import com.datasophon.worker.strategy.DsCommandExecutionJournal;
import com.datasophon.worker.strategy.DsSchemaMigration;
import com.datasophon.worker.strategy.OtelCollectorRoleStopVerifier;
import com.datasophon.worker.strategy.ServiceNodeDeployment;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;

/** Real TCP, receipt files and processes. The temporary package supplies only the two RangerAdmin scripts. */
class WorkerAdmissionTest {

    static {
        System.setProperty("commonPropertiesLocation", WorkerAdmissionTest.class.getResource("/common-test.properties").getPath());
    }

    private final List<Path> created = new ArrayList<>();
    private Path home;
    private WorkerAdmission admission;
    private WorkerGrpcServer server;
    private ManagedChannel channel;
    private WorkerCommandServiceFutureStub stub;
    private volatile String restartInspectionThread;

    @BeforeEach
    void installScripts() throws IOException {
        Path install = Path.of(Constants.INSTALL_PATH);
        Path locks = install.resolve(".datasophon-node-deployments");
        for (Path file : List.of(locks.resolve("operation-FIXTURE.lock"), locks.resolve("operation-GLOBAL.lock"), locks, install)) {
            if (Files.notExists(file)) {
                created.add(file);
            }
        }
        home = Files.createTempDirectory(Files.createDirectories(install), "ao10-");
        script("setup.sh", """
                echo $$ >> "${1:-config}.pids"
                i=0
                until test -f release; do
                  i=$((i+1))
                  test "$i" -lt 750 || exit 1
                  sleep 0.02
                done
                """);
        script("set_globals.sh", "echo $$ >> globals.pids\n");
    }

    private void script(String name, String text) throws IOException {
        Path file = Files.writeString(home.resolve(name), "#!/bin/sh\n" + text);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwx------"));
    }

    private void start(int threads, int capacity) throws Exception {
        var worker = new WorkerCommandGrpcService(new DsSchemaMigration(), new DsCommandExecutionJournal(home.resolve("journal")),
                new ServiceNodeDeployment(), new OtelCollectorRoleStopVerifier(), 0,
                new ConfigurationReceipts(home.resolve("receipts"), Clock.systemUTC(), Duration.ofDays(14))) {
            @Override
            public void inspectRoleRestart(RestartInspectionRequest request, StreamObserver<RestartInspectionReply> observer) {
                restartInspectionThread = Thread.currentThread().getName();
                super.inspectRoleRestart(request, observer);
            }
        };
        admission = new WorkerAdmission(worker, threads, capacity);
        server = new WorkerGrpcServer(NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0)), admission);
        server.start();
        channel = ManagedChannelBuilder.forAddress("127.0.0.1", server.port()).usePlaintext().build();
        stub = WorkerCommandServiceGrpc.newFutureStub(channel);
        assertThat(shortCall().ping(PingRequest.getDefaultInstance()).get(3, SECONDS).getExecOut()).isEqualTo("pong");
    }

    private void stop() throws Exception {
        if (channel != null) {
            channel.shutdownNow().awaitTermination(5, SECONDS);
        }
        if (server != null) {
            server.stop();
        }
    }

    @AfterEach
    void cleanUp() throws Exception {
        if (home != null) {
            release();
        }
        stop();
        if (home != null) {
            try (var paths = Files.walk(home)) {
                for (Path file : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(file);
                }
            }
        }
        for (Path path : created) {
            if (Files.isDirectory(path)) {
                try (var children = Files.list(path)) {
                    if (children.findAny().isPresent()) {
                        continue;
                    }
                }
            }
            Files.deleteIfExists(path);
        }
    }

    private ServiceRoleRequest configuration() throws IOException {
        String payload = """
                {"clusterId":5,"serviceName":"FIXTURE","serviceRoleName":"RangerAdmin","decompressPackageName":"%s"}
                """.formatted(home.getFileName());
        return ServiceRoleRequest.newBuilder().setLogicalCommandId(UUID.randomUUID().toString()).setAttemptId(UUID.randomUUID().toString())
                .setServiceName("FIXTURE").setServiceRoleName("RangerAdmin").setJsonPayload(payload).setConfigMapJson("[]")
                .setPayloadDigest(ConfigurationPayloadDigest.sha256(payload, "[]")).build();
    }

    private ExecuteCmdRequest scriptCall(String name) {
        return ExecuteCmdRequest.newBuilder().addAllCommands(List.of("sh", "-c", "cd \"$1\" && exec ./setup.sh \"$2\"",
                "fixture", home.toString(), name)).build();
    }

    private WorkerCommandServiceFutureStub shortCall() {
        return stub.withDeadlineAfter(2, SECONDS);
    }

    private Future<CommandReceiptReply> query(ServiceRoleRequest request) {
        return shortCall().queryCommandReceipt(CommandReceiptRequest.newBuilder().setLogicalCommandId(request.getLogicalCommandId())
                .setAttemptId(request.getAttemptId()).setPayloadDigest(request.getPayloadDigest()).build());
    }

    private void release() throws IOException {
        Files.writeString(home.resolve("release"), "done");
    }

    private void await(BooleanSupplier ready) throws InterruptedException {
        long until = System.nanoTime() + SECONDS.toNanos(5);
        while (!ready.getAsBoolean() && System.nanoTime() < until) {
            Thread.sleep(5);
        }
        assertThat(ready.getAsBoolean()).as("command admission %s", admission.snapshot()).isTrue();
    }

    private static void rejected(ExecResultPb result) {
        assertThat(result.getExecutionStatus()).isEqualTo(ExecResultPb.ExecutionStatus.REJECTED);
        assertThat(result.getReasonCode()).isEqualTo(ExecResultPb.ReasonCode.WORKER_OVERLOADED);
        assertThat(result.getProbeStatus()).isEqualTo(ExecResultPb.ProbeStatus.PROBE_UNKNOWN);
        assertThat(result.getExecOut()).isEqualTo("WORKER_OVERLOADED");
        assertThat(result.getExecResult() || result.hasExitCode()).isFalse();
    }

    private static void deadline(Future<?> call) {
        assertThatThrownBy(() -> call.get(5, SECONDS)).hasCauseInstanceOf(StatusRuntimeException.class)
                .satisfies(e -> assertThat(Status.fromThrowable(e).getCode()).isEqualTo(Status.Code.DEADLINE_EXCEEDED));
    }

    @Test
    void admissionOverridesEveryImplementedRpc() throws NoSuchMethodException {
        for (var rpc : WorkerCommandServiceGrpc.AsyncService.class.getMethods()) {
            var handler = WorkerCommandGrpcService.class.getMethod(rpc.getName(), rpc.getParameterTypes());
            if (handler.getDeclaringClass() == WorkerCommandGrpcService.class) {
                var admitted = WorkerAdmission.class.getMethod(rpc.getName(), rpc.getParameterTypes());
                assertThat(admitted.getDeclaringClass()).as("Admission override for %s", rpc.getName()).isEqualTo(WorkerAdmission.class);
            }
        }
    }

    @Test
    void restartPreflightUsesReceiptPoolWhenCommandsAreSaturated() throws Exception {
        start(1, 1);
        var slow = stub.executeCmd(scriptCall("slow"));
        await(() -> Files.exists(home.resolve("slow.pids")));
        var queued = stub.executeCmd(scriptCall("queued"));
        await(() -> admission.snapshot().queued() == 1);
        rejected(shortCall().executeCmd(scriptCall("overload")).get(3, SECONDS));
        var saturated = admission.snapshot();

        var request = RestartInspectionRequest.newBuilder().setPreflight(true).build();
        var reply = shortCall().inspectRoleRestart(request).get(3, SECONDS);
        assertThat(reply.hasIdentity()).isTrue();
        assertThat(reply.getIdentity()).isEqualTo(request);
        assertThat(restartInspectionThread).startsWith("worker-receipt-");
        assertThat(admission.snapshot()).isEqualTo(saturated);

        release();
        assertThat(slow.get(5, SECONDS).getExecResult()).isTrue();
        assertThat(queued.get(5, SECONDS).getExecResult()).isTrue();
        assertThat(admission.snapshot().inFlight()).isZero();
    }

    @Test
    void queuedDeadlineCancellationAndOverloadNeverStartOrRegister() throws Exception {
        start(1, 1);
        var running = configuration();
        var active = stub.withDeadlineAfter(3, SECONDS).configureServiceRole(running);
        await(() -> Files.exists(home.resolve("config.pids")));
        var expiring = configuration();
        var expired = stub.withDeadlineAfter(600, TimeUnit.MILLISECONDS).configureServiceRole(expiring);
        await(() -> admission.snapshot().queued() == 1);
        var refused = configuration();
        rejected(shortCall().configureServiceRole(refused).get(3, SECONDS));
        rejected(shortCall().executeCmd(scriptCall("overload")).get(3, SECONDS));
        deadline(expired);
        await(() -> admission.snapshot().expiredBeforeStart() == 1);
        var cancelled = stub.executeCmd(scriptCall("cancelled"));
        await(() -> admission.snapshot().queued() == 1);
        assertThat(cancelled.cancel(true)).isTrue();
        await(() -> admission.snapshot().expiredBeforeStart() == 2);
        deadline(active);
        assertThat(admission.snapshot().running()).isOne();
        assertThat(query(running).get(3, SECONDS).getStatus()).isEqualTo(RUNNING);
        release();
        await(() -> admission.snapshot().inFlight() == 0);
        assertThat(query(running).get(3, SECONDS).getStatus()).isEqualTo(COMPLETED);
        for (var request : List.of(refused, expiring)) {
            assertThat(query(request).get(3, SECONDS).getStatus()).isEqualTo(NOT_FOUND);
            for (String suffix : List.of(".json", ".lock")) {
                assertThat(home.resolve("receipts").resolve(request.getLogicalCommandId() + suffix)).doesNotExist();
            }
        }
        assertThat(home.resolve("overload.pids")).doesNotExist();
        assertThat(home.resolve("cancelled.pids")).doesNotExist();
        assertThat(Files.readAllLines(home.resolve("config.pids"))).hasSize(1);
        assertThat(Files.readAllLines(home.resolve("globals.pids"))).hasSize(1);
        assertThat(admission.snapshot()).isEqualTo(new WorkerCommandPool.Snapshot(3, 2, 2, 0, 1, 0, 0, 1, 1));
    }

    @Test
    void threeSaturatedRoundsKeepReceiptsResponsiveAndDrain() throws Exception {
        start(2, 3);
        var previous = configuration();
        release();
        assertThat(stub.configureServiceRole(previous).get(5, SECONDS).getExecResult()).isTrue();
        long[] heap = new long[3];
        for (int round = 0; round < heap.length; round++) {
            Files.delete(home.resolve("release"));
            Files.delete(home.resolve("config.pids"));
            var request = configuration();
            var writing = stub.configureServiceRole(request);
            await(() -> Files.exists(home.resolve("config.pids")));
            var slow = stub.executeCmd(scriptCall("slow"));
            await(() -> admission.snapshot().running() == 2);
            var queued = new ArrayList<Future<ExecResultPb>>();
            for (int i = 0; i < 3; i++) {
                queued.add(stub.executeCmd(scriptCall("queued")));
            }
            await(() -> admission.snapshot().queued() == 3);
            var burst = new ArrayList<Future<ExecResultPb>>();
            for (int i = 0; i < 31; i++) {
                burst.add(shortCall().executeCmd(scriptCall("overload")));
            }
            var file = home.resolve("refused.txt");
            burst.add(shortCall().operateFile(FileOperateRequest.newBuilder().setPath(file.toString()).setContent("unexpected").build()));
            var running = query(request);
            var done = query(previous);
            var ping = shortCall().ping(PingRequest.getDefaultInstance());
            for (var reply : burst) {
                rejected(reply.get(3, SECONDS));
            }
            assertThat(running.get(3, SECONDS).getStatus()).isEqualTo(RUNNING);
            var completed = done.get(3, SECONDS);
            assertThat(completed.getStatus()).isEqualTo(COMPLETED);
            assertThat(completed.getSucceeded()).isTrue();
            assertThat(ping.get(3, SECONDS).getExecOut()).isEqualTo("pong");
            assertThat(admission.snapshot().inFlight()).isEqualTo(5);
            release();
            assertThat(writing.get(5, SECONDS).getExecResult()).isTrue();
            assertThat(slow.get(5, SECONDS).getExecResult()).isTrue();
            for (var call : queued) {
                assertThat(call.get(5, SECONDS).getExecResult()).isTrue();
            }
            long count = 1 + (round + 1) * 5L;
            assertThat(admission.snapshot()).isEqualTo(new WorkerCommandPool.Snapshot(count, 32L * (round + 1), 0, count, 0, 0, 0, 2, 3));
            assertThat(file).doesNotExist();
            assertThat(home.resolve("overload.pids")).doesNotExist();
            assertThat(Files.readAllLines(home.resolve("queued.pids"))).hasSize(3 * (round + 1));
            previous = request;
            System.gc();
            heap[round] = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
        }
        assertThat(query(previous).get(3, SECONDS).getSucceeded()).isTrue();
        assertThat(heap[2] - heap[0]).as("post-drain heap bytes %s", heap).isLessThan(16L * 1024 * 1024);
    }

    @Test
    void saturatedWritesCannotStarveRevocationOrEnterRoleHandlers() throws Exception {
        start(1, 1);
        var open = ServiceUpgradeRequest.newBuilder().setOperation(ServiceUpgradeOperation.OPEN_COMMAND)
                .setClusterId(5).setServiceInstanceId(17).setUpgradeId("upgrade").setCommandId("command").setTargetPackageSha256("a".repeat(64)).build();
        assertThat(shortCall().executeServiceUpgrade(open).get(3, SECONDS).getResult()).isEqualTo(ServiceUpgradeResult.COMMAND_FENCE_READY);
        var slow = stub.executeCmd(scriptCall("slow"));
        await(() -> Files.exists(home.resolve("slow.pids")));
        var queued = stub.executeCmd(scriptCall("queued"));
        await(() -> admission.snapshot().queued() == 1);
        var role = ServiceRoleRequest.getDefaultInstance();
        rejected(shortCall().installServiceRole(role).get(3, SECONDS));
        rejected(shortCall().startServiceRole(role).get(3, SECONDS));
        rejected(shortCall().stopServiceRole(role).get(3, SECONDS));
        rejected(shortCall().restartServiceRole(role).get(3, SECONDS));
        var rejected = shortCall().executeServiceUpgrade(open).get(3, SECONDS);
        assertThat(rejected.getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
        assertThat(rejected.getCommandId()).isEqualTo(open.getCommandId());
        assertThat(rejected.getDetail()).isEqualTo("WORKER_OVERLOADED");
        var revoke = open.toBuilder().setOperation(ServiceUpgradeOperation.REVOKE_COMMAND).build();
        assertThat(shortCall().executeServiceUpgrade(revoke).get(3, SECONDS).getResult()).isEqualTo(ServiceUpgradeResult.COMMAND_REVOKED_QUIESCENT);
        release();
        assertThat(slow.get(5, SECONDS).getExecResult()).isTrue();
        assertThat(queued.get(5, SECONDS).getExecResult()).isTrue();
        assertThat(admission.snapshot()).isEqualTo(new WorkerCommandPool.Snapshot(3, 5, 0, 3, 0, 0, 0, 1, 1));
    }

    @Test
    void gracefulStopLetsADisconnectedWriteFinishItsReceipt() throws Exception {
        start(1, 1);
        var request = configuration();
        var write = stub.configureServiceRole(request);
        await(() -> Files.exists(home.resolve("config.pids")));
        assertThat(write.cancel(true)).isTrue();
        assertThat(channel.shutdown().awaitTermination(5, SECONDS)).isTrue();
        try (var releaser = java.util.concurrent.Executors.newSingleThreadScheduledExecutor()) {
            var released = releaser.schedule(() -> {
                release();
                return true;
            }, 100, TimeUnit.MILLISECONDS);
            server.stop();
            assertThat(released.get(5, SECONDS)).isTrue();
        }
        assertThat(admission.snapshot()).isEqualTo(new WorkerCommandPool.Snapshot(1, 0, 0, 0, 1, 0, 0, 1, 0));
        start(1, 1);
        var recovered = query(request).get(3, SECONDS);
        assertThat(recovered.getStatus()).isEqualTo(COMPLETED);
        assertThat(recovered.getSucceeded()).isTrue();
        assertThat(Files.readAllLines(home.resolve("config.pids"))).hasSize(1);
    }

    @Test
    void stopNewWorkDrainAndRestoreCapacity() throws Exception {
        for (int threads : List.of(2, 1, 2)) {
            start(threads, 0);
            Files.deleteIfExists(home.resolve("release"));
            var work = new ArrayList<Future<ExecResultPb>>();
            for (int i = 0; i < threads; i++) {
                work.add(stub.executeCmd(scriptCall("restore")));
            }
            await(() -> admission.snapshot().running() == threads);
            rejected(shortCall().executeCmd(scriptCall("overload")).get(3, SECONDS));
            release();
            for (var call : work) {
                assertThat(call.get(5, SECONDS).getExecResult()).isTrue();
            }
            assertThat(admission.snapshot()).isEqualTo(new WorkerCommandPool.Snapshot(threads, 1, 0, threads, 0, 0, 0, threads, 0));
            stop();
        }
        assertThat(Files.readAllLines(home.resolve("restore.pids"))).hasSize(5);
        assertThat(home.resolve("overload.pids")).doesNotExist();
    }
}
