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
import static com.datasophon.grpc.api.CommandReceiptReply.Status.UNCONFIRMED;
import static com.datasophon.grpc.api.ExecResultPb.ExecutionStatus.EXECUTION_UNKNOWN;
import static com.datasophon.grpc.api.ExecResultPb.ExecutionStatus.REJECTED;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.datasophon.common.Constants;
import com.datasophon.common.command.GenerateServiceConfigCommand;
import com.datasophon.common.model.DsCommandIdentity;
import com.datasophon.common.utils.ConfigurationPayloadDigest;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.grpc.api.CommandReceiptReply;
import com.datasophon.grpc.api.CommandReceiptRequest;
import com.datasophon.grpc.api.ExecResultPb;
import com.datasophon.grpc.api.ServiceRoleRequest;
import com.datasophon.worker.strategy.DsCommandExecutionJournal;
import com.datasophon.worker.strategy.DsSchemaMigration;
import com.datasophon.worker.strategy.OtelCollectorRoleStopVerifier;
import com.datasophon.worker.strategy.ServiceNodeDeployment;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.grpc.stub.StreamObserver;

class ConfigurationReceiptTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Clock NOW = Clock.fixed(Instant.parse("2026-12-01T00:00:00Z"), ZoneOffset.UTC);
    private static final Duration RETENTION = Duration.ofDays(14);
    private static final Path SAMPLES = Path.of("../datasophon-api/src/test/resources/command-receipt-samples.json");
    private static final String PAYLOAD = """
            {"clusterId":5,"serviceName":"FIXTURE","serviceRoleName":"FixtureRole","decompressPackageName":"fixture"}
            """;

    static {
        System.setProperty("commonPropertiesLocation", ConfigurationReceiptTest.class.getResource("/common-test.properties").getPath());
    }

    private static final List<Path> CREATED_NODE_LOCKS = new ArrayList<>();

    @BeforeAll
    static void trackNodeLocks() {
        Path nodes = Path.of(Constants.INSTALL_PATH, ".datasophon-node-deployments");
        for (Path path : List.of(nodes.resolve("operation-FIXTURE.lock"), nodes.resolve("operation-GLOBAL.lock"), nodes)) {
            if (Files.notExists(path)) {
                CREATED_NODE_LOCKS.add(path);
            }
        }
    }

    @AfterAll
    static void removeNewNodeLocks() throws IOException {
        for (Path path : CREATED_NODE_LOCKS) {
            if (Files.isDirectory(path)) {
                try (var entries = Files.list(path)) {
                    if (entries.findAny().isPresent()) {
                        continue;
                    }
                }
            }
            Files.deleteIfExists(path);
        }
    }

    @TempDir
    Path root;
    private Path dir;
    private Path count;
    private DsCommandExecutionJournal upgrades;
    private ServiceRoleRequest request;
    private final String marker = uuid();

    @BeforeEach
    void prepare() throws Exception {
        dir = root.resolve("receipts");
        count = root.resolve("count");
        upgrades = new DsCommandExecutionJournal(root.resolve("upgrade"));
        request = identified(PAYLOAD, """
                [{"generators":{"filename":"config.yaml"},"configs":[{"name":"password","value":"%s"}]}]
                """.formatted(marker));
    }

    private static String uuid() {
        return UUID.randomUUID().toString();
    }

    private static ServiceRoleRequest identified(String payload, String files) throws IOException {
        return ServiceRoleRequest.newBuilder().setServiceName("FIXTURE").setServiceRoleName("FixtureRole")
                .setJsonPayload(payload).setConfigMapJson(files).setLogicalCommandId(uuid()).setAttemptId(uuid())
                .setPayloadDigest(ConfigurationPayloadDigest.sha256(payload, files)).build();
    }

    private static CommandReceiptRequest query(ServiceRoleRequest command) {
        return CommandReceiptRequest.newBuilder().setLogicalCommandId(command.getLogicalCommandId())
                .setAttemptId(command.getAttemptId()).setPayloadDigest(command.getPayloadDigest()).build();
    }

    private WorkerCommandGrpcService worker(Callable<ExecResult> action) {
        return new WorkerCommandGrpcService(new DsSchemaMigration(), upgrades, new ServiceNodeDeployment(), new OtelCollectorRoleStopVerifier(),
                0, new ConfigurationReceipts(dir, NOW, RETENTION)) {
            @Override
            ExecResult configure(GenerateServiceConfigCommand cmd) throws Exception {
                return action.call();
            }
        };
    }

    private ExecResult launch() throws Exception {
        count(count);
        return ExecResult.success(marker);
    }

    private static void count(Path file) throws Exception {
        Process process = new ProcessBuilder("sh", "-c", "echo $$ >> \"$1\"", "counter", file.toString()).start();
        try {
            assertThat(process.waitFor(5, SECONDS)).isTrue();
            assertThat(process.exitValue()).isZero();
        } finally {
            process.destroyForcibly();
        }
    }

    private static class Reply<T> implements StreamObserver<T> {
        T result;

        @Override
        public void onNext(T message) {
            result = message;
        }

        @Override
        public void onError(Throwable failure) {
            throw new AssertionError(failure);
        }

        @Override
        public void onCompleted() {
            assertThat(result).isNotNull();
        }
    }

    private static ExecResultPb send(WorkerCommandGrpcService worker, ServiceRoleRequest command) {
        var response = new Reply<ExecResultPb>();
        worker.configureServiceRole(command, response);
        return response.result;
    }

    private static CommandReceiptReply lookup(WorkerCommandGrpcService worker, ServiceRoleRequest command) {
        var response = new Reply<CommandReceiptReply>();
        worker.queryCommandReceipt(query(command), response);
        return response.result;
    }

    @Test
    void ao06WireSamplesMatchAndLegacyBypassesTheStore() throws Exception {
        var data = JSON.readTree(SAMPLES.toFile());
        var legacy = ServiceRoleRequest.parseFrom(data.get("legacy").binaryValue());
        var tagged = ServiceRoleRequest.parseFrom(data.get("identified").binaryValue());
        assertThat(tagged.toBuilder().clearLogicalCommandId().clearAttemptId().clearPayloadDigest().build()).isEqualTo(legacy);
        assertThat(query(tagged)).isEqualTo(CommandReceiptRequest.parseFrom(data.get("query").binaryValue()));
        for (var status : List.of(NOT_FOUND, RUNNING, COMPLETED, UNCONFIRMED, CommandReceiptReply.Status.UNSUPPORTED)) {
            var response = CommandReceiptReply.parseFrom(data.get("replies").get(status.name()).binaryValue());
            assertThat(response.getStatus()).isEqualTo(status);
            assertThat(response.hasSucceeded()).isEqualTo(status == COMPLETED);
        }
        var service = worker(this::launch);
        assertThat(lookup(service, tagged).getStatus()).isEqualTo(NOT_FOUND);
        assertThat(send(service, legacy).getExecResult()).isTrue();
        assertThat(send(service, legacy).getExecResult()).isTrue();
        assertThat(dir).doesNotExist();
        assertThat(send(service, tagged).getExecResult()).isTrue();
        assertThat(send(service, tagged).getExecResult()).isTrue();
        assertThat(lookup(service, tagged).toByteArray()).isEqualTo(data.at("/replies/COMPLETED").binaryValue());
        assertThat(Files.readAllLines(count)).hasSize(3);
    }

    @Test
    void concurrentCopiesAnotherJvmAndExplicitResendExecuteOnce() throws Exception {
        var running = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var owner = worker(() -> {
            launch();
            running.countDown();
            assertThat(release.await(20, SECONDS)).isTrue();
            return ExecResult.success(marker);
        });
        var other = worker(this::launch);
        try (var pool = Executors.newFixedThreadPool(10)) {
            var first = pool.submit(() -> send(owner, request));
            try {
                assertThat(running.await(5, SECONDS)).isTrue();
                List<Future<ExecResultPb>> copies = new ArrayList<>();
                for (int i = 0; i < 9; i++) {
                    copies.add(pool.submit(() -> send(other, request)));
                }
                for (var copy : copies) {
                    ExecResultPb reply = copy.get(5, SECONDS);
                    assertThat(reply.getExecutionStatus()).isEqualTo(EXECUTION_UNKNOWN);
                    assertThat(reply.getExecOut()).isEqualTo("RUNNING");
                }
                assertThat(lookup(other, request).getStatus()).isEqualTo(RUNNING);
                checkChild(RUNNING);
            } finally {
                release.countDown();
            }
            assertThat(first.get(5, SECONDS).getExecResult()).isTrue();
        }
        checkChild(COMPLETED);
        var restarted = worker(this::launch);
        var next = request.toBuilder().setAttemptId(uuid()).build();
        assertThat(lookup(restarted, next).getStatus()).isEqualTo(UNCONFIRMED);
        assertThat(send(restarted, next)).isEqualTo(send(restarted, request));
        assertThat(lookup(worker(this::launch), next).getSucceeded()).isTrue();
        assertThat(lookup(restarted, request).getSucceeded()).isTrue();
        assertThat(Files.readAllLines(count)).hasSize(1);
    }

    private void checkChild(CommandReceiptReply.Status expected) throws Exception {
        Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), Child.class.getName(), dir.toString(), count.toString(),
                request.getLogicalCommandId(), request.getAttemptId(), request.getPayloadDigest(), expected.name())
                .redirectErrorStream(true).redirectOutput(root.resolve("probe.log").toFile()).start();
        try {
            assertThat(child.waitFor(10, SECONDS)).isTrue();
            assertThat(child.exitValue()).withFailMessage(Files.readString(root.resolve("probe.log"))).isZero();
        } finally {
            child.destroyForcibly();
        }
    }

    public static class Child {
        public static void main(String[] args) {
            var store = new ConfigurationReceipts(Path.of(args[0]), NOW, RETENTION);
            var q = CommandReceiptRequest.newBuilder().setLogicalCommandId(args[2]).setAttemptId(args[3]).setPayloadDigest(args[4]).build();
            assertThat(store.query(q).getStatus().name()).isEqualTo(args[5]);
            var key = new ConfigurationReceipts.Key(args[2], args[3], args[4], new ConfigurationReceipts.Target(5, "FIXTURE", "FixtureRole", "fixture"));
            var reply = store.execute(key, () -> {
                count(Path.of(args[1]));
                return ExecResult.success();
            }).reply();
            assertThat(reply.getExecResult()).isEqualTo(args[5].equals("COMPLETED"));
            assertThat(reply.hasExecutionStatus()).isEqualTo(!reply.getExecResult());
        }
    }

    @Test
    void malformedOrPartialIdentitiesNeverFallThroughToLegacy() {
        var service = worker(this::launch);
        for (var invalid : List.of(request.toBuilder().clearAttemptId(), request.toBuilder().clearPayloadDigest(),
                request.toBuilder().clearLogicalCommandId(), request.toBuilder().setLogicalCommandId("../escape"),
                request.toBuilder().setAttemptId(""), request.toBuilder().setAttemptId("../escape"),
                request.toBuilder().setPayloadDigest("A".repeat(64)), request.toBuilder().setPayloadDigest("0".repeat(64)),
                request.toBuilder().setConfigMapJson("[]"), request.toBuilder().setServiceRoleName("Another"))) {
            var result = send(service, invalid.build());
            assertThat(result.getExecutionStatus()).isEqualTo(REJECTED);
            assertThat(result.getExecOut()).doesNotContain(marker);
        }
        assertThat(lookup(service, request.toBuilder().setLogicalCommandId("../escape").build()).getStatus()).isEqualTo(UNCONFIRMED);
        assertThat(count).doesNotExist();
        assertThat(dir).doesNotExist();
    }

    @Test
    void conflictsPreserveTheFirstResultAndIndependentCommandsRun() throws Exception {
        var service = worker(this::launch);
        assertThat(send(service, request).getExecResult()).isTrue();
        var previous = Files.readString(details());
        var changedTarget = identified(PAYLOAD.replace("fixture", "other"), request.getConfigMapJson())
                .toBuilder().setLogicalCommandId(request.getLogicalCommandId()).build();
        var changedValue = identified(PAYLOAD, "[]").toBuilder().setLogicalCommandId(request.getLogicalCommandId())
                .setAttemptId(request.getAttemptId()).build();
        for (var conflict : List.of(changedTarget, changedValue)) {
            assertThat(send(service, conflict).getExecutionStatus()).isEqualTo(REJECTED);
            assertThat(lookup(service, conflict).getStatus()).isEqualTo(UNCONFIRMED);
        }
        assertThat(Files.readString(details())).isEqualTo(previous);
        assertThat(Files.readAllLines(count)).hasSize(1);
        assertThat(send(service, request.toBuilder().setLogicalCommandId(uuid()).build()).getExecResult()).isTrue();
        assertThat(Files.readAllLines(count)).hasSize(2);
    }

    private Path details() {
        return dir.resolve(request.getLogicalCommandId() + ".json");
    }

    @Test
    void failedRegistrationDoesNotExecuteOrCreateAReceipt() throws Exception {
        Files.createFile(dir);
        var service = worker(this::launch);
        assertThat(send(service, request).getExecutionStatus()).isEqualTo(REJECTED);
        assertThat(lookup(service, request).getStatus()).isEqualTo(UNCONFIRMED);
        Files.delete(dir);
        assertThat(lookup(worker(this::launch), request).getStatus()).isEqualTo(NOT_FOUND);
        assertThat(count).doesNotExist();
    }

    @Test
    void admissionWindowIsWaitingAndAnIdleTombstoneIsUnconfirmed() throws Exception {
        var service = worker(this::launch);
        Path guard = new ConfigurationReceiptFiles(dir).directory(true).resolve(request.getLogicalCommandId() + ".lock");
        try (var lease = ConfigurationReceiptFiles.acquire(guard, true)) {
            assertThat(lease).isNotNull();
            assertThat(send(service, request).getExecOut()).isEqualTo("WAITING");
            assertThat(lookup(service, request).getStatus()).isEqualTo(UNCONFIRMED);
        }
        assertThat(send(service, request).getExecOut()).isEqualTo("UNCONFIRMED");
        assertThat(count).doesNotExist();
    }

    @Test
    void lostReceiptWriteLeavesTheOriginalPendingRecordUnconfirmed() throws Exception {
        Path unavailable = root.resolve("unavailable");
        var service = worker(() -> {
            launch();
            Files.move(dir, unavailable);
            return ExecResult.success();
        });
        assertThat(send(service, request).getExecutionStatus()).isEqualTo(EXECUTION_UNKNOWN);
        Files.move(unavailable, dir);
        assertThat(Files.readString(details())).contains("RUNNING");
        var restarted = worker(this::launch);
        assertThat(lookup(restarted, request).getStatus()).isEqualTo(UNCONFIRMED);
        assertThat(send(restarted, request).getExecutionStatus()).isEqualTo(EXECUTION_UNKNOWN);
        checkChild(UNCONFIRMED);
        assertThat(Files.readAllLines(count)).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void completionSurvivesAReplyInterruptedBeforeDelivery(boolean success) throws Exception {
        var service = worker(() -> {
            launch();
            return success ? ExecResult.success(marker) : ExecResult.error(marker);
        });
        assertThatThrownBy(() -> service.configureServiceRole(request, new Reply<>() {
            @Override
            public void onNext(ExecResultPb reply) {
                assertThat(reply.getExecOut()).doesNotContain(marker);
                throw new IllegalStateException("reply interrupted");
            }
        })).hasMessage("reply interrupted");
        var restarted = worker(this::launch);
        var receipt = lookup(restarted, request);
        assertThat(receipt.getStatus()).isEqualTo(COMPLETED);
        assertThat(receipt.hasSucceeded()).isTrue();
        assertThat(receipt.getSucceeded()).isEqualTo(success);
        var duplicate = send(restarted, request);
        assertThat(duplicate.hasExecutionStatus()).isFalse();
        assertThat(duplicate.getExecResult()).isEqualTo(success);
        assertThat(Files.readAllLines(count)).hasSize(1);
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(dir))).isEqualTo("rwx------");
        try (var contents = Files.list(dir)) {
            var files = contents.toList();
            assertThat(files).hasSize(2);
            for (var file : files) {
                assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file))).isEqualTo("rw-------");
                assertThat(Files.readString(file)).doesNotContain(marker, "password", "config.yaml", "execOut");
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"truncated", "changed", "missing", "symlink"})
    void incompleteEvidenceCanNeitherSucceedNorAuthorizeAnotherAction(String damage) throws Exception {
        assertThat(send(worker(this::launch), request).getExecResult()).isTrue();
        Path file = details();
        var original = Files.readString(file);
        switch (damage) {
            case "truncated" -> Files.writeString(file, original.substring(0, original.length() / 2));
            case "changed" -> Files.writeString(file, original.replace("true", "false"));
            case "missing" -> Files.delete(file);
            case "symlink" -> {
                Path copy = Files.move(file, root.resolve("copy"));
                Files.createSymbolicLink(file, copy);
            }
            default -> throw new AssertionError(damage);
        }
        var restarted = worker(this::launch);
        assertThat(lookup(restarted, request).getStatus()).isEqualTo(UNCONFIRMED);
        assertThat(send(restarted, request).getExecResult()).isFalse();
        assertThat(Files.readAllLines(count)).hasSize(1);
    }

    @Test
    void expiryRemovesOnlyCompletedDetailsAndNeverAllowsReplay() throws Exception {
        var completed = worker(this::launch);
        assertThat(send(completed, request).getExecResult()).isTrue();
        var uncertain = identified(PAYLOAD, "[]");
        var interrupted = worker(() -> {
            launch();
            throw new IOException(marker);
        });
        assertThat(send(interrupted, uncertain).getExecutionStatus()).isEqualTo(EXECUTION_UNKNOWN);
        var pending = identified(PAYLOAD, "[]");
        var active = worker(() -> {
            launch();
            new ConfigurationReceipts(dir, Clock.offset(NOW, RETENTION.minusSeconds(1)), RETENTION).cleanup();
            assertThat(details()).exists();
            new ConfigurationReceipts(dir, Clock.offset(NOW, RETENTION.plusSeconds(1)), RETENTION).cleanup();
            assertThat(details()).doesNotExist();
            assertThat(lookup(completed, pending).getStatus()).isEqualTo(RUNNING);
            assertThat(lookup(completed, uncertain).getStatus()).isEqualTo(UNCONFIRMED);
            assertThat(dir.resolve(uncertain.getLogicalCommandId() + ".json")).isRegularFile();
            return ExecResult.success();
        });
        assertThat(send(active, pending).getExecResult()).isTrue();
        assertThat(lookup(completed, pending).getSucceeded()).isTrue();
        var restarted = worker(this::launch);
        assertThat(lookup(restarted, request).getStatus()).isEqualTo(UNCONFIRMED);
        assertThat(send(restarted, request).getExecutionStatus()).isEqualTo(EXECUTION_UNKNOWN);
        assertThat(send(restarted, uncertain).getExecutionStatus()).isEqualTo(EXECUTION_UNKNOWN);
        assertThat(Files.readAllLines(count)).hasSize(3);
    }

    @Test
    void reservedAndSymlinkedRootsCannotHostOrdinaryReceipts() throws Exception {
        var reserved = root.resolve(".ds-command-executions");
        dir = reserved;
        assertThat(send(worker(this::launch), request).getExecutionStatus()).isEqualTo(REJECTED);
        assertThat(reserved).doesNotExist();
        Files.createDirectory(reserved);
        dir = Files.createSymbolicLink(root.resolve("alias"), reserved);
        assertThat(send(worker(this::launch), request).getExecutionStatus()).isEqualTo(REJECTED);
        assertThat(lookup(worker(this::launch), request).getStatus()).isEqualTo(UNCONFIRMED);
        assertThat(reserved).isEmptyDirectory();
        assertThat(count).doesNotExist();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void receiptWriteFailureDoesNotReplaceUpgradeExitEvidence(boolean handlerSucceeded) throws Exception {
        var owner = new DsCommandIdentity(5, 17, "upgrade", "command");
        upgrades.open(owner);
        var tagged = owned(owner);
        var service = worker(() -> {
            launch();
            Files.move(dir, root.resolve("unavailable"));
            return handlerSucceeded ? ExecResult.success() : ExecResult.error(marker);
        });
        assertThat(send(service, tagged).getExecutionStatus()).isEqualTo(EXECUTION_UNKNOWN);
        assertThat(upgrades.revokeAndVerify(owner)).isEqualTo(handlerSucceeded);
        assertThat(Files.readAllLines(count)).hasSize(1);
    }

    private static ServiceRoleRequest owned(DsCommandIdentity owner) throws IOException {
        var payload = JSON.readValue(PAYLOAD, GenerateServiceConfigCommand.class);
        payload.setDsCommandIdentity(owner);
        return identified(JSON.writeValueAsString(payload), "[]");
    }

    @Test
    void revocationStillRejectsCachedSuccessAndReceiptDoesNotGrantExecution() throws Exception {
        var owner = new DsCommandIdentity(5, 17, "upgrade", "command");
        var tagged = owned(owner);
        var service = worker(this::launch);
        assertThat(send(service, tagged).getExecutionStatus()).isEqualTo(REJECTED);
        assertThat(dir).doesNotExist();
        upgrades.open(owner);
        assertThat(send(service, tagged).getExecResult()).isTrue();
        assertThat(upgrades.revokeAndVerify(owner)).isTrue();
        assertThat(send(service, tagged).getExecutionStatus()).isEqualTo(REJECTED);
        assertThat(lookup(service, tagged).getSucceeded()).isTrue();
        assertThat(Files.readAllLines(count)).hasSize(1);
    }
}
