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

package com.datasophon.worker.strategy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.datasophon.common.command.ServiceRoleOperateCommand;
import com.datasophon.common.enums.CommandType;
import com.datasophon.grpc.api.ServiceNodeKind;
import com.datasophon.grpc.api.ServiceUpgradeOperation;
import com.datasophon.grpc.api.ServiceUpgradeReply;
import com.datasophon.grpc.api.ServiceUpgradeRequest;
import com.datasophon.grpc.api.ServiceUpgradeResult;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

class ServiceNodeDeploymentTest {

    private static final String SHA256 = "a".repeat(64);

    private static final ObjectMapper NODE_STATE_MAPPER = new ObjectMapper();

    @TempDir
    Path installRoot;

    private ServiceNodeDeployment deployment;

    @BeforeEach
    void setUp() throws Exception {
        deployment = new ServiceNodeDeployment(installRoot);
    }

    @AfterEach
    void clearLockGates() throws Exception {
        ServiceNodeDeployment.clearLockGatesForTest(installRoot);
    }

    @Test
    void serviceNamedGlobalUsesASeparateFileWhileHoldingTheSharedGlobalLock() throws Exception {
        for (boolean exclusive : List.of(true, false)) {
            ServiceNodeDeployment.withNodeOperationLock(installRoot, "GLOBAL", exclusive, () -> {
                assertThat(probeGlobalLock()).isEqualTo(2);
                assertThat(probeLock("operation-.GLOBAL.lock", false)).isEqualTo(2);
                return null;
            });
        }
    }

    @Test
    void rejectsDanglingStateDirectoryBeforeCreatingAnything() throws Exception {
        Path missing = installRoot.resolve("missing");
        Files.createSymbolicLink(installRoot.resolve(ServiceNodeDeployment.STATE_DIRECTORY), missing);

        assertThatThrownBy(() -> ServiceNodeDeployment.withNodeOperationLock(installRoot, "DS", true, () -> {
            throw new AssertionError("operation executed through symbolic link");
        })).isInstanceOf(ServiceNodeDeployment.RejectedException.class);
        assertThat(missing).doesNotExist();
    }

    @Test
    void globalFileLockRemainsSharedAfterOneOfTwoServiceHoldersExits() throws Exception {
        assertLocksHeldUntilLastExit("DS", "RUSTFS", true);
    }

    @Test
    void serviceFileRemainsSharedUntilLastReaderExits() throws Exception {
        assertLocksHeldUntilLastExit("ds", "DS", false);
    }

    private void assertLocksHeldUntilLastExit(String firstService, String secondService, boolean exclusive) throws Exception {
        CountDownLatch entered = new CountDownLatch(2);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch releaseSecond = new CountDownLatch(1);
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<?> first = executor.submit(() -> holdServiceLock(firstService, exclusive, entered, releaseFirst));
            Future<?> second = executor.submit(() -> holdServiceLock(secondService, exclusive, entered, releaseSecond));
            try {
                assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
                releaseFirst.countDown();
                first.get(10, TimeUnit.SECONDS);
                assertThat(probeGlobalLock()).isEqualTo(2);
                if (!exclusive) {
                    assertThat(probeLock("operation-DS.lock", false)).isEqualTo(2);
                    assertThat(probeLock("operation-DS.lock", true)).isZero();
                    assertThat(probeLock("operation-RUSTFS.lock", false)).isZero();
                }
            } finally {
                releaseFirst.countDown();
                releaseSecond.countDown();
            }
            second.get(10, TimeUnit.SECONDS);
        }
        assertThat(probeGlobalLock()).isZero();
        assertThat(probeLock("operation-DS.lock", false)).isZero();
    }

    @Test
    void serviceAndGlobalFileLocksExcludeEachOtherAcrossProcesses() throws Exception {
        Path ready = installRoot.resolve("child-ready");
        Process child = startLockProcess("operation-GLOBAL.lock", ready.toString(), false);
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!Files.exists(ready) && child.isAlive() && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertThat(ready).exists();
            assertThatThrownBy(() -> ServiceNodeDeployment.withNodeOperationLock(installRoot, "DS", true, () -> "entered"))
                    .isInstanceOf(ServiceNodeDeployment.RejectedException.class);
        } finally {
            child.destroyForcibly();
            assertThat(child.waitFor(10, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(ServiceNodeDeployment.withNodeOperationLock(installRoot, "DS", true, this::probeGlobalLock)).isEqualTo(2);
    }

    private Void holdServiceLock(String service, boolean exclusive, CountDownLatch entered, CountDownLatch release) throws Exception {
        return ServiceNodeDeployment.withNodeOperationLock(installRoot, service, exclusive, () -> {
            entered.countDown();
            assertThat(release.await(15, TimeUnit.SECONDS)).isTrue();
            return null;
        });
    }

    private int probeGlobalLock() throws Exception {
        return probeLock("operation-GLOBAL.lock", false);
    }

    private int probeLock(String name, boolean shared) throws Exception {
        Process child = startLockProcess(name, "-", shared);
        try {
            assertThat(child.waitFor(10, TimeUnit.SECONDS)).isTrue();
            return child.exitValue();
        } finally {
            child.destroyForcibly();
        }
    }

    @Test
    void ordinaryInspectionRespectsExternalGlobalWriter() throws Exception {
        assertExternalWriterBlocksInspection("operation-GLOBAL.lock");
    }

    @Test
    void ordinaryInspectionRespectsExternalServiceWriter() throws Exception {
        assertExternalWriterBlocksInspection("operation-DS.lock");
    }

    private void assertExternalWriterBlocksInspection(String name) throws Exception {
        Path ready = installRoot.resolve("writer-ready");
        Process child = startLockProcess(name, ready.toString(), false);
        var command = dsRoleCommand(CommandType.CHECK_STATUS);
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!Files.exists(ready) && child.isAlive() && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertThat(ready).exists();
            assertThatThrownBy(() -> deployment.withSourceRoleInspection(command, () -> {
                throw new AssertionError("inspection entered through " + name);
            })).isInstanceOf(ServiceNodeDeployment.RejectedException.class).hasMessageContaining("正在执行");
            assertThat(child.isAlive()).isTrue();
        } finally {
            child.destroyForcibly();
            assertThat(child.waitFor(10, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(deployment.withSourceRoleInspection(command, () -> "entered")).isEqualTo("entered");
    }

    private Process startLockProcess(String name, String ready, boolean shared) throws Exception {
        Path directory = Files.createDirectories(installRoot.resolve(ServiceNodeDeployment.STATE_DIRECTORY));
        return new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), GlobalLockProbe.class.getName(),
                directory.resolve(name).toString(), ready, Boolean.toString(shared))
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
    }

    public static class GlobalLockProbe {

        public static void main(String[] args) throws Exception {
            try (
                    var channel = FileChannel.open(Path.of(args[0]), StandardOpenOption.CREATE,
                            StandardOpenOption.READ, StandardOpenOption.WRITE);
                    var lock = channel.tryLock(0, Long.MAX_VALUE, args.length > 2 && Boolean.parseBoolean(args[2]))) {
                if (lock == null) {
                    System.exit(2);
                }
                if (!"-".equals(args[1])) {
                    Files.createFile(Path.of(args[1]));
                    System.in.read();
                }
            }
        }
    }

    @Test
    void stopOwnershipRejectsWrongServiceAndReplacedDirectoryBeforeAction() throws Exception {
        assertThat(deployment.execute(addedRequest(ServiceUpgradeOperation.PREPARE_NODE)).getResult()).isEqualTo(ServiceUpgradeResult.NODE_PREPARED);
        Path target = installRoot.resolve("apache-dolphinscheduler-3.4.3-bin");
        Path marker = target.resolve(ServiceNodeDeployment.OWNER_MARKER);
        String original = Files.readString(marker);
        ServiceRoleOperateCommand command = dsRoleCommand(CommandType.STOP_SERVICE);
        command.setServiceRoleName("AlertServer");
        command.setUpgradeId("upgrade-123");
        command.setExpectedPackageSha256(SHA256);
        command.setDecompressPackageName(target.getFileName().toString());
        Files.writeString(marker, original.replace("serviceName=DS", "serviceName=FOREIGN"));
        assertThatThrownBy(() -> ServiceNodeDeployment.withUpgradeStopOwnership(installRoot, command, () -> {
            Files.writeString(installRoot.resolve("unexpected-stop"), "ran");
            return true;
        })).isInstanceOf(Exception.class);
        assertThat(installRoot.resolve("unexpected-stop")).doesNotExist();
        Files.writeString(marker, original);
        Files.move(target, installRoot.resolve("original-inode"));
        Files.createDirectory(target);
        Files.writeString(marker, original);
        assertThatThrownBy(() -> ServiceNodeDeployment.withUpgradeStopOwnership(installRoot, command, () -> {
            Files.writeString(installRoot.resolve("unexpected-stop"), "ran");
            return true;
        })).isInstanceOf(Exception.class);
        assertThat(installRoot.resolve("unexpected-stop")).doesNotExist();
    }

    @Test
    void inspectionReadsPristineAndPreparedOriginalsWithoutReplayingTransitions() throws Exception {
        Path source = createOldInstall("apache-dolphinscheduler");
        Path link = installRoot.resolve("ds");
        Files.createSymbolicLink(link, source.getFileName());
        ServiceUpgradeReply pristine = deployment.execute(request(ServiceUpgradeOperation.INSPECT_NODE));
        assertThat(pristine.getResult()).isEqualTo(ServiceUpgradeResult.NODE_UNTOUCHED);
        assertThat(source).isDirectory();
        assertThat(link).isSymbolicLink();
        assertThat(installRoot.resolve(".datasophon-node-deployments/upgrade-123.properties")).doesNotExist();
        ServiceUpgradeReply prepared = deployment.execute(request(ServiceUpgradeOperation.PREPARE_NODE));
        Path journal = installRoot.resolve(".datasophon-node-deployments/upgrade-123.properties");
        String evidence = Files.readString(journal);
        Path target = installRoot.resolve("apache-dolphinscheduler-3.4.3-bin");
        ServiceUpgradeReply reserved = deployment.execute(request(ServiceUpgradeOperation.INSPECT_NODE));
        assertThat(reserved.getResult()).isEqualTo(ServiceUpgradeResult.NODE_PREPARED);
        assertThat(reserved.getTargetInstallReserved()).isTrue();
        assertThat(reserved.getNodeStateJson()).isEqualTo(prepared.getNodeStateJson());
        Files.writeString(target.resolve("partial-install.file"), "partial");
        assertThat(deployment.execute(request(ServiceUpgradeOperation.INSPECT_NODE)).getTargetInstallReserved()).isFalse();
        ServiceNodeDeployment.markTargetInstalled(target, "upgrade-123", SHA256);
        Files.createSymbolicLink(link, target.getFileName());
        ServiceUpgradeReply readback = deployment.execute(request(ServiceUpgradeOperation.INSPECT_NODE));
        assertThat(readback.getResult()).isEqualTo(ServiceUpgradeResult.NODE_PREPARED);
        assertThat(readback.getTargetInstallReserved()).isFalse();
        assertThat(readback.getNodeStateJson()).isEqualTo(prepared.getNodeStateJson());
        assertThat(Files.readString(journal)).isEqualTo(evidence);
        assertThat(Files.readSymbolicLink(link)).isEqualTo(target.getFileName());
    }

    @Test
    void sourceStatusInspectionUsesRetainedIdentityWithoutChangingTheRequestedCommand() throws Exception {
        Path source = createOldInstall("apache-dolphinscheduler");
        Files.createSymbolicLink(installRoot.resolve("ds"), source.getFileName());
        assertThat(deployment.execute(request(ServiceUpgradeOperation.PREPARE_NODE)).getResult()).isEqualTo(ServiceUpgradeResult.NODE_PREPARED);
        ServiceRoleOperateCommand command = new ServiceRoleOperateCommand();
        command.setServiceName("DS");
        command.setClusterId(5);
        command.setDecompressPackageName("apache-dolphinscheduler");
        ServiceUpgradeRequest plan = request(ServiceUpgradeOperation.INSPECT_NODE);
        command.setClusterId(plan.getClusterId());
        command.setDsCommandIdentity(new com.datasophon.common.model.DsCommandIdentity(plan.getClusterId(), plan.getServiceInstanceId(), "upgrade-123", "command"));
        assertThat(deployment.withSourceRoleInspection(command, command::getDecompressPackageName)).isEqualTo("apache-dolphinscheduler-3.4.1");
        assertThat(command.getDecompressPackageName()).isEqualTo("apache-dolphinscheduler");
    }

    @Test
    void prepareRetainsUnversionedOldProgramAndRestoreRemovesOnlyOwnedPartialTarget() throws Exception {
        Path source = createOldInstall("apache-dolphinscheduler");
        Path link = installRoot.resolve("ds");
        Files.createSymbolicLink(link, source.getFileName());

        ServiceUpgradeReply prepared = deployment.execute(request(ServiceUpgradeOperation.PREPARE_NODE));

        assertThat(prepared.getResult()).isEqualTo(ServiceUpgradeResult.NODE_PREPARED);
        assertThat(prepared.getNodeKind()).isEqualTo(ServiceNodeKind.EXISTING);
        assertThat(NODE_STATE_MAPPER.readTree(prepared.getNodeStateJson()).get("sourceExisted").asBoolean()).isTrue();
        assertThat(NODE_STATE_MAPPER.readTree(prepared.getNodeStateJson()).get("stableLinkExisted").asBoolean()).isTrue();
        Path retained = installRoot.resolve("apache-dolphinscheduler-3.4.1");
        Path target = installRoot.resolve("apache-dolphinscheduler-3.4.3-bin");
        assertThat(source).doesNotExist();
        assertThat(Files.readString(retained.resolve("conf/dolphinscheduler_env.sh"))).isEqualTo("old-config");
        assertThat(link).doesNotExist();
        assertThat(ServiceNodeDeployment.isOwnedTarget(target, "upgrade-123", SHA256)).isTrue();
        assertThat(ServiceNodeDeployment.getTargetOwnerState(target)).isEqualTo("RESERVED");
        assertThat(new ServiceNodeDeployment(installRoot).execute(request(ServiceUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(ServiceUpgradeResult.NODE_PREPARED);
        assertThat(installRoot.resolve("apache-dolphinscheduler-3.4.1-3.4.1")).doesNotExist();

        Files.writeString(target.resolve("partial-install.file"), "partial");
        ServiceNodeDeployment.markTargetInstalled(target, "upgrade-123", SHA256);
        ServiceNodeDeployment restartedWorker = new ServiceNodeDeployment(installRoot);
        ServiceUpgradeReply restored = restartedWorker.execute(request(ServiceUpgradeOperation.RESTORE_NODE));

        assertThat(restored.getResult()).isEqualTo(ServiceUpgradeResult.NODE_RESTORED);
        assertThat(Files.readString(source.resolve("conf/dolphinscheduler_env.sh"))).isEqualTo("old-config");
        assertThat(Files.isSymbolicLink(link)).isTrue();
        assertThat(Files.readSymbolicLink(link)).isEqualTo(source.getFileName());
        assertThat(target).doesNotExist();
        assertThat(restartedWorker.execute(request(ServiceUpgradeOperation.RESTORE_NODE)).getResult())
                .isEqualTo(ServiceUpgradeResult.NODE_RESTORED);
    }

    @Test
    void versionedApacheBinDirectoryStaysInPlace() throws Exception {
        Path source = createOldInstall("apache-dolphinscheduler-3.4.1-bin");
        Path link = installRoot.resolve("ds");
        Files.createSymbolicLink(link, source.getFileName());

        assertThat(deployment.execute(request(ServiceUpgradeOperation.PREPARE_NODE)
                .toBuilder()
                .setCurrentInstallDir("apache-dolphinscheduler-3.4.1-bin")
                .build())
                .getResult())
                .isEqualTo(ServiceUpgradeResult.NODE_PREPARED);
        assertThat(Files.readString(source.resolve("conf/dolphinscheduler_env.sh"))).isEqualTo("old-config");
        assertThat(installRoot.resolve("apache-dolphinscheduler-3.4.1-bin-3.4.1")).doesNotExist();

        assertThat(deployment.execute(request(ServiceUpgradeOperation.RESTORE_NODE)
                .toBuilder()
                .setCurrentInstallDir("apache-dolphinscheduler-3.4.1-bin")
                .build())
                .getResult())
                .isEqualTo(ServiceUpgradeResult.NODE_RESTORED);
        assertThat(Files.readSymbolicLink(link)).isEqualTo(source.getFileName());
    }

    @Test
    void rollbackInspectionReadsOriginalConfigBeforePrepareWhileRetainedAndAfterRestore() throws Exception {
        Path source = createOldInstall("apache-dolphinscheduler");
        Files.createSymbolicLink(installRoot.resolve("ds"), source.getFileName());
        ServiceUpgradeRequest inspection = inspectionRequest();

        assertThat(deployment.withInspectionSource(inspection, Function.identity())).isSameAs(inspection);
        assertThat(deployment.execute(request(ServiceUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(ServiceUpgradeResult.NODE_PREPARED);

        ServiceUpgradeRequest relocated = new ServiceNodeDeployment(installRoot).withInspectionSource(inspection, Function.identity());
        assertThat(relocated.getCurrentInstallDir()).isEqualTo("apache-dolphinscheduler-3.4.1");
        assertThat(relocated.getExpectedSchemaFingerprint()).isEqualTo(inspection.getExpectedSchemaFingerprint());
        assertThat(Files.readString(installRoot.resolve(relocated.getCurrentInstallDir())
                .resolve("conf/dolphinscheduler_env.sh"))).isEqualTo("old-config");

        assertThat(deployment.execute(request(ServiceUpgradeOperation.RESTORE_NODE)).getResult())
                .isEqualTo(ServiceUpgradeResult.NODE_RESTORED);
        assertThat(deployment.withInspectionSource(inspection, Function.identity())).isSameAs(inspection);
    }

    @Test
    void quiescenceInspectionResolvesRetainedOriginalProgramDirectory() throws Exception {
        Path source = createOldInstall("apache-dolphinscheduler");
        Files.createSymbolicLink(installRoot.resolve("ds"), source.getFileName());
        ServiceUpgradeRequest inspection = inspectionRequest().toBuilder()
                .setOperation(ServiceUpgradeOperation.VERIFY_MIGRATION_QUIESCENCE)
                .setSchemaMutationDispatched(true)
                .build();

        assertThat(deployment.execute(request(ServiceUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(ServiceUpgradeResult.NODE_PREPARED);

        ServiceUpgradeRequest relocated = new ServiceNodeDeployment(installRoot).withInspectionSource(inspection, Function.identity());

        assertThat(relocated.getCurrentInstallDir()).isEqualTo("apache-dolphinscheduler-3.4.1");
        assertThat(relocated.getExpectedSchemaFingerprint()).isEqualTo(inspection.getExpectedSchemaFingerprint());
        assertThat(relocated.getSchemaMutationDispatched()).isTrue();
    }

    @Test
    void migrationRetryResolvesRetainedOriginalProgramDirectory() throws Exception {
        Path source = createOldInstall("apache-dolphinscheduler");
        Files.createSymbolicLink(installRoot.resolve("ds"), source.getFileName());
        ServiceUpgradeRequest migrationRequest = inspectionRequest().toBuilder()
                .setOperation(ServiceUpgradeOperation.MIGRATE_SCHEMA)
                .build();
        assertThat(deployment.execute(request(ServiceUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(ServiceUpgradeResult.NODE_PREPARED);

        ServiceUpgradeRequest relocated = deployment.withInspectionSource(migrationRequest, Function.identity());

        assertThat(relocated.getCurrentInstallDir()).isEqualTo("apache-dolphinscheduler-3.4.1");
        assertThat(relocated.getExpectedSchemaFingerprint()).isEqualTo(migrationRequest.getExpectedSchemaFingerprint());
    }

    @Test
    void rollbackInspectionRejectsMismatchedAttemptIdentityOrReplacedSource() throws Exception {
        Path source = createOldInstall("apache-dolphinscheduler");
        Files.createSymbolicLink(installRoot.resolve("ds"), source.getFileName());
        assertThat(deployment.execute(request(ServiceUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(ServiceUpgradeResult.NODE_PREPARED);
        ServiceUpgradeRequest inspection = inspectionRequest();
        assertThatThrownBy(() -> deployment.withInspectionSource(inspection.toBuilder().setServiceInstanceId(9).build(), Function.identity()))
                .isInstanceOf(ServiceNodeDeployment.RejectedException.class)
                .hasMessageContaining("日志身份不一致");
        assertThatThrownBy(() -> deployment.withInspectionSource(inspection.toBuilder().setTargetPackageSha256("c".repeat(64)).build(),
                Function.identity()))
                .isInstanceOf(ServiceNodeDeployment.RejectedException.class)
                .hasMessageContaining("日志身份不一致");

        Files.move(installRoot.resolve("apache-dolphinscheduler-3.4.1"), installRoot.resolve("retained-original"));
        createOldInstall("apache-dolphinscheduler-3.4.1");
        assertThatThrownBy(() -> deployment.withInspectionSource(inspection, Function.identity()))
                .isInstanceOf(ServiceNodeDeployment.RejectedException.class)
                .hasMessageContaining("目录身份与 PREPARE 日志不一致");
    }

    @Test
    void restoreWaitsUntilInspectionFinishesReadingRetainedProgramDirectory() throws Exception {
        Path source = createOldInstall("apache-dolphinscheduler");
        Files.createSymbolicLink(installRoot.resolve("ds"), source.getFileName());
        assertThat(deployment.execute(request(ServiceUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(ServiceUpgradeResult.NODE_PREPARED);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch restoring = new CountDownLatch(1);
        CompletableFuture<Void> releaseInspection = new CompletableFuture<>();
        try {
            Future<Boolean> inspection = executor.submit(() -> deployment.withInspectionSource(inspectionRequest(), resolved -> {
                reading.countDown();
                releaseInspection.join();
                return Files.isRegularFile(installRoot.resolve(resolved.getCurrentInstallDir())
                        .resolve("conf/dolphinscheduler_env.sh"));
            }));
            assertThat(reading.await(5, TimeUnit.SECONDS)).isTrue();
            Future<ServiceUpgradeReply> restore = executor.submit(() -> {
                restoring.countDown();
                return deployment.execute(request(ServiceUpgradeOperation.RESTORE_NODE));
            });
            assertThat(restoring.await(5, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> restore.get(250, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);

            releaseInspection.complete(null);
            assertThat(inspection.get(5, TimeUnit.SECONDS)).isTrue();
            assertThat(restore.get(5, TimeUnit.SECONDS).getResult()).isEqualTo(ServiceUpgradeResult.NODE_RESTORED);
            assertThat(source.resolve("conf/dolphinscheduler_env.sh")).exists();
        } finally {
            releaseInspection.complete(null);
            executor.shutdownNow();
        }
    }

    @Test
    void nodeOperationRejectsBusyFileLockBeforeCreatingTarget() throws Exception {
        Path lockDirectory = Files.createDirectory(installRoot.resolve(".datasophon-node-deployments"));
        try (
                var channel = FileChannel.open(lockDirectory.resolve("operation-DS.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                var ignored = channel.lock()) {
            ServiceUpgradeReply reply = deployment.execute(addedRequest(ServiceUpgradeOperation.PREPARE_NODE));

            assertThat(reply.getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
            assertThat(reply.getDetail()).contains("正在执行");
            assertThat(installRoot.resolve("apache-dolphinscheduler-3.4.3-bin")).doesNotExist();
        }
    }

    @Test
    void existingTargetWithoutAttemptMarkerIsRejectedWithoutTouchingOldInstall() throws Exception {
        Path source = createOldInstall("apache-dolphinscheduler");
        Path link = installRoot.resolve("ds");
        Files.createSymbolicLink(link, source.getFileName());
        Path target = Files.createDirectory(installRoot.resolve("apache-dolphinscheduler-3.4.3-bin"));
        Files.writeString(target.resolve("keep.me"), "preexisting");

        ServiceUpgradeReply reply = deployment.execute(request(ServiceUpgradeOperation.PREPARE_NODE));

        assertThat(reply.getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
        assertThat(Files.readString(source.resolve("conf/dolphinscheduler_env.sh"))).isEqualTo("old-config");
        assertThat(Files.readSymbolicLink(link)).isEqualTo(source.getFileName());
        assertThat(Files.readString(target.resolve("keep.me"))).isEqualTo("preexisting");
        assertThat(installRoot.resolve(".datasophon-node-deployments/upgrade-123.properties")).doesNotExist();
    }

    @Test
    void addedNodePreparePersistsAndReturnsItsInitialEmptyState() throws Exception {
        ServiceUpgradeRequest request = addedRequest(ServiceUpgradeOperation.PREPARE_NODE);

        ServiceUpgradeReply prepared = deployment.execute(request);

        assertThat(prepared.getResult()).isEqualTo(ServiceUpgradeResult.NODE_PREPARED);
        assertThat(prepared.getNodeKind()).isEqualTo(ServiceNodeKind.ADDED);
        JsonNode state = NODE_STATE_MAPPER.readTree(prepared.getNodeStateJson());
        assertThat(state.get("nodeKind").asText()).isEqualTo("ADDED");
        assertThat(state.get("currentInstallDir").asText()).isEmpty();
        assertThat(state.get("targetInstallDir").asText()).isEqualTo("apache-dolphinscheduler-3.4.3-bin");
        assertThat(state.get("stableLink").asText()).isEqualTo("ds");
        assertThat(state.get("sourceExisted").asBoolean()).isFalse();
        assertThat(state.get("stableLinkExisted").asBoolean()).isFalse();
        assertThat(state.get("originalLinkTarget").asText()).isEmpty();
        assertThat(state.get("targetWasAbsent").asBoolean()).isTrue();

        Path stateFile = installRoot.resolve(".datasophon-node-deployments/upgrade-123.properties");
        Properties persisted = new Properties();
        try (InputStream input = Files.newInputStream(stateFile)) {
            persisted.load(input);
        }
        assertThat(persisted.getProperty("nodeKind")).isEqualTo("ADDED");
        assertThat(persisted.getProperty("nodeStateJson")).isEqualTo(prepared.getNodeStateJson());
        assertThat(persisted.getProperty("sourceExisted")).isEqualTo("false");
        assertThat(persisted.getProperty("stableLinkExisted")).isEqualTo("false");
        assertThat(ServiceNodeDeployment.getTargetOwnerState(installRoot.resolve("apache-dolphinscheduler-3.4.3-bin")))
                .isEqualTo("RESERVED");

        ServiceUpgradeReply repeated = new ServiceNodeDeployment(installRoot).execute(request);
        assertThat(repeated.getResult()).isEqualTo(ServiceUpgradeResult.NODE_PREPARED);
        assertThat(repeated.getNodeKind()).isEqualTo(ServiceNodeKind.ADDED);
        assertThat(repeated.getNodeStateJson()).isEqualTo(prepared.getNodeStateJson());
    }

    @Test
    void addedNodePartialInstallRestoreReturnsToEmptyStateAndVerifiesReplay() throws Exception {
        ServiceUpgradeReply prepared = deployment.execute(addedRequest(ServiceUpgradeOperation.PREPARE_NODE));
        Path target = installRoot.resolve("apache-dolphinscheduler-3.4.3-bin");
        Path link = installRoot.resolve("ds");
        Files.writeString(target.resolve("partial-install.file"), "partial");
        ServiceNodeDeployment.markTargetInstalled(target, "upgrade-123", SHA256);
        Files.createSymbolicLink(link, target.getFileName());

        ServiceUpgradeRequest restore = addedRequest(ServiceUpgradeOperation.RESTORE_NODE);
        ServiceUpgradeReply restored = deployment.execute(restore);

        assertThat(restored.getResult()).isEqualTo(ServiceUpgradeResult.NODE_RESTORED);
        assertThat(restored.getNodeKind()).isEqualTo(ServiceNodeKind.ADDED);
        assertThat(restored.getNodeStateJson()).isEqualTo(prepared.getNodeStateJson());
        assertThat(target).doesNotExist();
        assertThat(link).doesNotExist();
        assertThat(installRoot.resolve("apache-dolphinscheduler")).doesNotExist();

        ServiceUpgradeReply repeated = new ServiceNodeDeployment(installRoot).execute(restore);
        assertThat(repeated.getResult()).isEqualTo(ServiceUpgradeResult.NODE_RESTORED);
        assertThat(repeated.getNodeKind()).isEqualTo(ServiceNodeKind.ADDED);
        assertThat(repeated.getNodeStateJson()).isEqualTo(prepared.getNodeStateJson());
    }

    @Test
    void partiallyInstalledDsTargetCanBeStoppedButCannotBeStarted() throws Exception {
        assertThat(deployment.execute(addedRequest(ServiceUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(ServiceUpgradeResult.NODE_PREPARED);
        Path target = installRoot.resolve("apache-dolphinscheduler-3.4.3-bin");
        Files.writeString(target.resolve("partial-install.file"), "partial");
        Files.createSymbolicLink(installRoot.resolve("ds"), target.getFileName());
        ServiceRoleOperateCommand command = dsRoleCommand(CommandType.STOP_SERVICE);
        command.setServiceRoleName("AlertServer");
        command.setUpgradeId("upgrade-123");
        command.setExpectedPackageSha256(SHA256);
        command.setDecompressPackageName(target.getFileName().toString());

        assertThat(ServiceNodeDeployment.withUpgradeStopOwnership(installRoot, command, () -> {
            Files.writeString(target.resolve("stop-invoked"), "stop");
            return Files.readString(target.resolve("partial-install.file"));
        })).isEqualTo("partial");
        assertThat(Files.readString(target.resolve("stop-invoked"))).isEqualTo("stop");
        assertThat(deployment.withSourceRoleInspection(command,
                () -> Files.readString(target.resolve("partial-install.file")))).isEqualTo("partial");
        assertThat(ServiceNodeDeployment.getTargetOwnerState(target)).isEqualTo("RESERVED");
        command.setCommandType(CommandType.START_SERVICE);
        assertThatThrownBy(() -> ServiceNodeDeployment.withUpgradeOwnership(installRoot, command, () -> {
            Files.writeString(target.resolve("unexpected-start"), "start");
            return null;
        })).isInstanceOf(IllegalStateException.class).hasMessageContaining("拒绝角色操作");
        assertThat(target.resolve("unexpected-start")).doesNotExist();
        command.setExpectedPackageSha256("c".repeat(64));
        assertThatThrownBy(() -> ServiceNodeDeployment.withUpgradeStopOwnership(installRoot, command, () -> null))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("不属于当前升级尝试");
        assertThatThrownBy(() -> deployment.withSourceRoleInspection(command, () -> null))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("不属于当前升级尝试");
    }

    @Test
    void freshInstallWithPinnedShaAndNoOwnerDoesNotNeedUpgradeId() throws Exception {
        ServiceNodeDeployment.rejectMissingUpgradeIdForAttempt(installRoot, "DS", "", SHA256,
                "apache-dolphinscheduler-3.4.3-bin");
    }

    @Test
    void missingUpgradeIdWithPinnedShaIsRejectedForOwnedTarget() throws Exception {
        assertThat(deployment.execute(addedRequest(ServiceUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(ServiceUpgradeResult.NODE_PREPARED);

        assertThatThrownBy(() -> ServiceNodeDeployment.rejectMissingUpgradeIdForAttempt(installRoot, "DS", "", SHA256,
                "apache-dolphinscheduler-3.4.3-bin"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("缺少 upgradeId");
    }

    @Test
    void ordinaryLifecycleWithoutPinnedShaCannotUseReservedTargetButCanUseInstalledTarget() throws Exception {
        assertThat(deployment.execute(addedRequest(ServiceUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(ServiceUpgradeResult.NODE_PREPARED);
        ServiceRoleOperateCommand command = dsRoleCommand(CommandType.START_SERVICE);
        command.setDecompressPackageName("apache-dolphinscheduler-3.4.3-bin");

        assertThatThrownBy(() -> ServiceNodeDeployment.withUpgradeOwnership(installRoot, command, () -> {
            Files.writeString(installRoot.resolve("unexpected-start"), "must not run");
            return null;
        })).isInstanceOf(IllegalStateException.class).hasMessageContaining("缺少 upgradeId");
        assertThat(installRoot.resolve("unexpected-start")).doesNotExist();

        Path target = installRoot.resolve(command.getDecompressPackageName());
        ServiceNodeDeployment.markTargetInstalled(target, "upgrade-123", SHA256);
        assertThat(ServiceNodeDeployment.withUpgradeOwnership(installRoot, command, () -> "started"))
                .isEqualTo("started");
    }

    @Test
    void addedNodeCannotReserveTheStableLinkAsItsTargetDirectory() {
        ServiceUpgradeRequest conflicting = addedRequest(ServiceUpgradeOperation.PREPARE_NODE).toBuilder()
                .setStableLink("apache-dolphinscheduler-3.4.3-bin")
                .build();

        assertThat(deployment.execute(conflicting).getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
        assertThat(installRoot.resolve(conflicting.getTargetInstallDir())).doesNotExist();
        assertThat(installRoot.resolve(".datasophon-node-deployments/upgrade-123.properties")).doesNotExist();
    }

    @Test
    void addedNodePrepareRejectsExistingTargetOrStableLinkWithoutClaimingEither() throws Exception {
        Path targetConflictRoot = Files.createDirectory(installRoot.resolve("target-conflict"));
        Path target = Files.createDirectory(targetConflictRoot.resolve("apache-dolphinscheduler-3.4.3-bin"));
        Files.writeString(target.resolve("keep.me"), "foreign-target");
        ServiceUpgradeReply targetReply = new ServiceNodeDeployment(targetConflictRoot)
                .execute(addedRequest(ServiceUpgradeOperation.PREPARE_NODE));

        assertThat(targetReply.getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
        assertThat(Files.readString(target.resolve("keep.me"))).isEqualTo("foreign-target");
        assertThat(targetConflictRoot.resolve(".datasophon-node-deployments/upgrade-123.properties")).doesNotExist();

        Path linkConflictRoot = Files.createDirectory(installRoot.resolve("link-conflict"));
        Path link = linkConflictRoot.resolve("ds");
        Files.createSymbolicLink(link, Path.of("missing-target"));
        ServiceUpgradeReply linkReply = new ServiceNodeDeployment(linkConflictRoot)
                .execute(addedRequest(ServiceUpgradeOperation.PREPARE_NODE));

        assertThat(linkReply.getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
        assertThat(Files.isSymbolicLink(link)).isTrue();
        assertThat(Files.readSymbolicLink(link)).isEqualTo(Path.of("missing-target"));
        assertThat(linkConflictRoot.resolve(".datasophon-node-deployments/upgrade-123.properties")).doesNotExist();
    }

    @Test
    void addedRestorePreservesStableLinkOwnedByAnotherTarget() throws Exception {
        assertThat(deployment.execute(addedRequest(ServiceUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(ServiceUpgradeResult.NODE_PREPARED);
        Path target = installRoot.resolve("apache-dolphinscheduler-3.4.3-bin");
        Path link = installRoot.resolve("ds");
        Path foreignTarget = Files.createDirectory(installRoot.resolve("foreign-target"));
        Files.createSymbolicLink(link, foreignTarget.getFileName());

        ServiceUpgradeReply restored = deployment.execute(addedRequest(ServiceUpgradeOperation.RESTORE_NODE));

        assertThat(restored.getResult()).isEqualTo(ServiceUpgradeResult.INDETERMINATE);
        assertThat(Files.isSymbolicLink(link)).isTrue();
        assertThat(Files.readSymbolicLink(link)).isEqualTo(foreignTarget.getFileName());
        assertThat(target).exists();
        assertThat(ServiceNodeDeployment.isOwnedTarget(target, "upgrade-123", SHA256)).isTrue();
    }

    @Test
    void addedRestoreWaitsForOwnedRoleActionAndRejectsLateAction() throws Exception {
        assertThat(deployment.execute(addedRequest(ServiceUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(ServiceUpgradeResult.NODE_PREPARED);
        Path target = installRoot.resolve("apache-dolphinscheduler-3.4.3-bin");
        ServiceNodeDeployment.markTargetInstalled(target, "upgrade-123", SHA256);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch actionStarted = new CountDownLatch(1);
        CountDownLatch releaseAction = new CountDownLatch(1);
        CountDownLatch restoreStarted = new CountDownLatch(1);
        ServiceUpgradeRequest restoreRequest = addedRequest(ServiceUpgradeOperation.RESTORE_NODE);
        try {
            Future<Void> roleAction = executor.submit(() -> ServiceNodeDeployment.withUpgradeOwnership(
                    installRoot, "DS", "upgrade-123", SHA256, "apache-dolphinscheduler-3.4.3-bin", false, () -> {
                        actionStarted.countDown();
                        assertThat(releaseAction.await(5, TimeUnit.SECONDS)).isTrue();
                        return null;
                    }));
            assertThat(actionStarted.await(5, TimeUnit.SECONDS)).isTrue();

            Future<ServiceUpgradeReply> restore = executor.submit(() -> {
                restoreStarted.countDown();
                return deployment.execute(restoreRequest, () -> true);
            });
            assertThat(restoreStarted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(restore.isDone()).isFalse();

            releaseAction.countDown();
            roleAction.get(5, TimeUnit.SECONDS);
            assertThat(restore.get(5, TimeUnit.SECONDS).getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
            assertThat(target).exists();

            assertThat(deployment.execute(restoreRequest).getResult()).isEqualTo(ServiceUpgradeResult.NODE_RESTORED);
            assertThatThrownBy(() -> ServiceNodeDeployment.withUpgradeOwnership(
                    installRoot, "DS", "upgrade-123", SHA256, "apache-dolphinscheduler-3.4.3-bin", false, () -> true))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("不属于当前升级尝试");
        } finally {
            releaseAction.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void ordinaryDsStartAndStatusShareTheServiceReadLock() throws Exception {
        AtomicReference<String> roleState = new AtomicReference<>("STOP");
        ServiceRoleOperateCommand startCommand = dsRoleCommand(CommandType.START_SERVICE);
        ServiceRoleOperateCommand statusCommand = dsRoleCommand(CommandType.CHECK_STATUS);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch startEntered = new CountDownLatch(1);
        CountDownLatch releaseStart = new CountDownLatch(1);
        CountDownLatch statusRead = new CountDownLatch(1);
        try {
            Future<Void> start = executor.submit(() -> ServiceNodeDeployment.withUpgradeOwnership(
                    installRoot, startCommand, () -> {
                        startEntered.countDown();
                        assertThat(releaseStart.await(5, TimeUnit.SECONDS)).isTrue();
                        roleState.set("RUNNING");
                        return null;
                    }));
            assertThat(startEntered.await(5, TimeUnit.SECONDS)).isTrue();

            Future<String> status = executor.submit(
                    () -> ServiceNodeDeployment.withUpgradeOwnership(installRoot, statusCommand, () -> {
                        statusRead.countDown();
                        return roleState.get();
                    }));

            assertThat(statusRead.await(500, TimeUnit.MILLISECONDS)).isTrue();
            assertThat(status.get(1, TimeUnit.SECONDS)).isEqualTo("STOP");
            releaseStart.countDown();
            start.get(5, TimeUnit.SECONDS);
        } finally {
            releaseStart.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void legacyExistingLogWithoutNodeKindIsReadAsExistingButNeverAdded() throws Exception {
        Path source = createOldInstall("apache-dolphinscheduler");
        Files.createSymbolicLink(installRoot.resolve("ds"), source.getFileName());
        assertThat(deployment.execute(request(ServiceUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(ServiceUpgradeResult.NODE_PREPARED);

        Path stateFile = installRoot.resolve(".datasophon-node-deployments/upgrade-123.properties");
        Properties persisted = new Properties();
        try (InputStream input = Files.newInputStream(stateFile)) {
            persisted.load(input);
        }
        persisted.remove("serviceName");
        persisted.remove("nodeKind");
        persisted.remove("sourceExisted");
        persisted.remove("stableLinkExisted");
        persisted.remove("nodeStateJson");
        try (OutputStream output = Files.newOutputStream(stateFile)) {
            persisted.store(output, "legacy existing-node log");
        }

        ServiceUpgradeReply restored = deployment.execute(request(ServiceUpgradeOperation.RESTORE_NODE));

        assertThat(restored.getResult()).isEqualTo(ServiceUpgradeResult.NODE_RESTORED);
        assertThat(restored.getNodeKind()).isEqualTo(ServiceNodeKind.EXISTING);
        JsonNode state = NODE_STATE_MAPPER.readTree(restored.getNodeStateJson());
        assertThat(state.get("nodeKind").asText()).isEqualTo("EXISTING");
        assertThat(state.get("sourceExisted").asBoolean()).isTrue();
        assertThat(state.get("stableLinkExisted").asBoolean()).isTrue();
    }

    @Test
    void repeatedExistingRestoreRejectsDriftFromPersistedOriginalLink() throws Exception {
        Path source = createOldInstall("apache-dolphinscheduler");
        Path link = installRoot.resolve("ds");
        Files.createSymbolicLink(link, source.getFileName());
        ServiceUpgradeRequest restore = request(ServiceUpgradeOperation.RESTORE_NODE);
        assertThat(deployment.execute(request(ServiceUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(ServiceUpgradeResult.NODE_PREPARED);
        assertThat(deployment.execute(restore).getResult()).isEqualTo(ServiceUpgradeResult.NODE_RESTORED);

        Files.delete(link);
        Files.createSymbolicLink(link, Path.of("foreign-target"));

        ServiceUpgradeReply repeated = deployment.execute(restore);

        assertThat(repeated.getResult()).isEqualTo(ServiceUpgradeResult.INDETERMINATE);
        assertThat(Files.isSymbolicLink(link)).isTrue();
        assertThat(Files.readSymbolicLink(link)).isEqualTo(Path.of("foreign-target"));
    }

    @Test
    void restorePreservesTargetWhoseAttemptMarkerWasLost() throws Exception {
        Path source = createOldInstall("apache-dolphinscheduler");
        Path link = installRoot.resolve("ds");
        Files.createSymbolicLink(link, source.getFileName());
        assertThat(deployment.execute(request(ServiceUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(ServiceUpgradeResult.NODE_PREPARED);

        Path target = installRoot.resolve("apache-dolphinscheduler-3.4.3-bin");
        Files.delete(target.resolve(ServiceNodeDeployment.OWNER_MARKER));
        Files.writeString(target.resolve("unknown.file"), "do-not-delete");

        ServiceUpgradeReply reply = deployment.execute(request(ServiceUpgradeOperation.RESTORE_NODE));

        assertThat(reply.getResult()).isEqualTo(ServiceUpgradeResult.INDETERMINATE);
        assertThat(Files.readString(target.resolve("unknown.file"))).isEqualTo("do-not-delete");
        assertThat(installRoot.resolve("apache-dolphinscheduler-3.4.1/conf/dolphinscheduler_env.sh")).exists();
    }

    @Test
    void restoreCanFinishAfterOwnerMarkerWasRemovedDuringCleanup() throws Exception {
        Path source = createOldInstall("apache-dolphinscheduler");
        Path link = installRoot.resolve("ds");
        Files.createSymbolicLink(link, source.getFileName());
        assertThat(deployment.execute(request(ServiceUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(ServiceUpgradeResult.NODE_PREPARED);

        Path target = installRoot.resolve("apache-dolphinscheduler-3.4.3-bin");
        Path marker = target.resolve(ServiceNodeDeployment.OWNER_MARKER);
        Files.delete(marker);
        Path stateFile = installRoot.resolve(".datasophon-node-deployments/upgrade-123.properties");
        Properties state = new Properties();
        try (InputStream input = Files.newInputStream(stateFile)) {
            state.load(input);
        }
        state.setProperty("phase", "RESTORING");
        try (OutputStream output = Files.newOutputStream(stateFile)) {
            state.store(output, "simulated interruption after owner marker removal");
        }

        ServiceUpgradeReply reply = new ServiceNodeDeployment(installRoot).execute(request(ServiceUpgradeOperation.RESTORE_NODE));

        assertThat(reply.getResult()).isEqualTo(ServiceUpgradeResult.NODE_RESTORED);
        assertThat(Files.readString(source.resolve("conf/dolphinscheduler_env.sh"))).isEqualTo("old-config");
        assertThat(Files.readSymbolicLink(link)).isEqualTo(source.getFileName());
        assertThat(target).doesNotExist();
    }

    @Test
    void restoreWaitsForRoleActionAndRejectsLateAction() throws Exception {
        Path source = createOldInstall("apache-dolphinscheduler");
        Path link = installRoot.resolve("ds");
        Files.createSymbolicLink(link, source.getFileName());
        assertThat(deployment.execute(request(ServiceUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(ServiceUpgradeResult.NODE_PREPARED);
        Path target = installRoot.resolve("apache-dolphinscheduler-3.4.3-bin");
        ServiceNodeDeployment.markTargetInstalled(target, "upgrade-123", SHA256);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch actionStarted = new CountDownLatch(1);
        CountDownLatch releaseAction = new CountDownLatch(1);
        CountDownLatch restoreStarted = new CountDownLatch(1);
        try {
            Future<Void> roleAction = executor.submit(() -> ServiceNodeDeployment.withUpgradeOwnership(
                    installRoot, "DS", "upgrade-123", SHA256, "apache-dolphinscheduler-3.4.3-bin", false, () -> {
                        actionStarted.countDown();
                        assertThat(releaseAction.await(5, TimeUnit.SECONDS)).isTrue();
                        return null;
                    }));
            assertThat(actionStarted.await(5, TimeUnit.SECONDS)).isTrue();

            Future<ServiceUpgradeReply> restore = executor.submit(() -> {
                restoreStarted.countDown();
                return deployment.execute(request(ServiceUpgradeOperation.RESTORE_NODE), () -> true);
            });
            assertThat(restoreStarted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(restore.isDone()).isFalse();

            releaseAction.countDown();
            roleAction.get(5, TimeUnit.SECONDS);
            assertThat(restore.get(5, TimeUnit.SECONDS).getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
            assertThat(source).doesNotExist();
            assertThat(link).doesNotExist();
            assertThat(target).exists();

            assertThat(deployment.execute(request(ServiceUpgradeOperation.RESTORE_NODE)).getResult())
                    .isEqualTo(ServiceUpgradeResult.NODE_RESTORED);

            assertThatThrownBy(() -> ServiceNodeDeployment.withUpgradeOwnership(
                    installRoot, "DS", "upgrade-123", SHA256, "apache-dolphinscheduler-3.4.3-bin", false, () -> true))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("不属于当前升级尝试");
        } finally {
            releaseAction.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void restoreWithoutPrepareLogIsRejected() {
        assertThat(deployment.execute(request(ServiceUpgradeOperation.RESTORE_NODE)).getResult())
                .isEqualTo(ServiceUpgradeResult.REJECTED);
    }

    @Test
    void rejectsPathTraversalBeforeChangingOldInstall() throws Exception {
        Path source = createOldInstall("apache-dolphinscheduler");
        Path link = installRoot.resolve("ds");
        Files.createSymbolicLink(link, source.getFileName());

        ServiceUpgradeReply reply = deployment.execute(request(ServiceUpgradeOperation.PREPARE_NODE).toBuilder()
                .setTargetInstallDir("../outside")
                .build());

        assertThat(reply.getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
        assertThat(source).exists();
        assertThat(Files.readSymbolicLink(link)).isEqualTo(source.getFileName());
    }

    @Test
    void supportsGenericPhysicalServiceLifecycleAndRestoresCleanly() throws Exception {
        Path sparkSource = Files.createDirectories(installRoot.resolve("spark-3.3.1/conf")).getParent();
        Files.writeString(sparkSource.resolve("conf/spark-defaults.conf"), "spark.master yarn\n");
        Path sparkLink = installRoot.resolve("spark");
        Files.createSymbolicLink(sparkLink, sparkSource.getFileName());

        ServiceUpgradeRequest prepareSpark = ServiceUpgradeRequest.newBuilder()
                .setOperation(ServiceUpgradeOperation.PREPARE_NODE)
                .setServiceName("SPARK")
                .setUpgradeId("spark-upgrade-42")
                .setClusterId(7)
                .setServiceInstanceId(22)
                .setCurrentInstallDir("spark-3.3.1")
                .setTargetInstallDir("spark-3.5.0")
                .setStableLink("spark")
                .setSourceProgramVersion("3.3.1")
                .setTargetPackageSha256(SHA256)
                .build();

        ServiceUpgradeReply prepared = deployment.execute(prepareSpark);
        assertThat(prepared.getResult()).isEqualTo(ServiceUpgradeResult.NODE_PREPARED);
        assertThat(sparkLink).doesNotExist();
        assertThat(ServiceNodeDeployment.getTargetOwnerState(installRoot.resolve("spark-3.5.0"))).isEqualTo("RESERVED");

        ServiceUpgradeReply inspected = deployment.execute(prepareSpark.toBuilder()
                .setOperation(ServiceUpgradeOperation.INSPECT_NODE).build());
        assertThat(inspected.getResult()).isEqualTo(ServiceUpgradeResult.NODE_PREPARED);

        ServiceUpgradeReply restored = deployment.execute(prepareSpark.toBuilder()
                .setOperation(ServiceUpgradeOperation.RESTORE_NODE).build());
        assertThat(restored.getResult()).isEqualTo(ServiceUpgradeResult.NODE_RESTORED);
        assertThat(installRoot.resolve("spark-3.5.0")).doesNotExist();
        assertThat(Files.readSymbolicLink(sparkLink)).isEqualTo(sparkSource.getFileName());
    }

    @Test
    void nonDsOrdinaryCommandWithoutUpgradeIdOrShaCannotUseReservedTarget() throws Exception {
        Path sparkTarget = installRoot.resolve("spark-3.5.0");
        ServiceUpgradeRequest prepareAddedSpark = ServiceUpgradeRequest.newBuilder()
                .setOperation(ServiceUpgradeOperation.PREPARE_NODE)
                .setServiceName("SPARK")
                .setUpgradeId("spark-added-43")
                .setClusterId(7)
                .setServiceInstanceId(23)
                .setNodeKind(ServiceNodeKind.ADDED)
                .setTargetInstallDir("spark-3.5.0")
                .setStableLink("spark")
                .setSourceProgramVersion("3.5.0")
                .setTargetPackageSha256(SHA256)
                .build();
        assertThat(deployment.execute(prepareAddedSpark).getResult()).isEqualTo(ServiceUpgradeResult.NODE_PREPARED);

        ServiceRoleOperateCommand ordinaryCommand = new ServiceRoleOperateCommand();
        ordinaryCommand.setServiceName("SPARK");
        ordinaryCommand.setServiceRoleName("SparkThriftServer");
        ordinaryCommand.setCommandType(CommandType.START_SERVICE);
        ordinaryCommand.setDecompressPackageName("spark-3.5.0");

        assertThatThrownBy(() -> ServiceNodeDeployment.withUpgradeOwnership(installRoot, ordinaryCommand, () -> "ran"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("缺少 upgradeId");

        ServiceNodeDeployment.markTargetInstalled(sparkTarget, "spark-added-43", SHA256);
        assertThat(ServiceNodeDeployment.withUpgradeOwnership(installRoot, ordinaryCommand, () -> "started"))
                .isEqualTo("started");
    }

    @Test
    void migrateSchemaResolvesInspectionSourceWithoutFingerprintAndRejectsIdentityDrift() throws Exception {
        Path source = createOldInstall("apache-dolphinscheduler");
        Files.createSymbolicLink(installRoot.resolve("ds"), source.getFileName());
        assertThat(deployment.execute(request(ServiceUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(ServiceUpgradeResult.NODE_PREPARED);

        ServiceUpgradeRequest migrateWithoutFingerprint = request(ServiceUpgradeOperation.MIGRATE_SCHEMA);
        ServiceUpgradeRequest resolved = deployment.withInspectionSource(migrateWithoutFingerprint, Function.identity());
        assertThat(resolved.getCurrentInstallDir()).isEqualTo("apache-dolphinscheduler-3.4.1");

        ServiceUpgradeRequest wrongService = migrateWithoutFingerprint.toBuilder().setServiceName("SPARK").build();
        assertThatThrownBy(() -> deployment.withInspectionSource(wrongService, Function.identity()))
                .isInstanceOf(ServiceNodeDeployment.RejectedException.class)
                .hasMessageContaining("身份不一致");
    }

    @Test
    void addedNodeWithSameLinkAndTargetIsRejectedForAnyService() {
        ServiceUpgradeRequest invalidAdded = ServiceUpgradeRequest.newBuilder()
                .setOperation(ServiceUpgradeOperation.PREPARE_NODE)
                .setServiceName("SPARK")
                .setUpgradeId("spark-added-invalid")
                .setClusterId(7)
                .setServiceInstanceId(24)
                .setNodeKind(ServiceNodeKind.ADDED)
                .setTargetInstallDir("spark-3.5.0")
                .setStableLink("spark-3.5.0")
                .setSourceProgramVersion("3.5.0")
                .setTargetPackageSha256(SHA256)
                .build();

        ServiceUpgradeReply reply = deployment.execute(invalidAdded);
        assertThat(reply.getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
        assertThat(reply.getDetail()).contains("不同单段名称");
    }

    @Test
    void otherServiceRoleCommandsDoNotWaitForDsWriteLock() throws Exception {
        assertThat(deployment.execute(addedRequest(ServiceUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(ServiceUpgradeResult.NODE_PREPARED);
        ServiceNodeDeployment.markTargetInstalled(installRoot.resolve("apache-dolphinscheduler-3.4.3-bin"), "upgrade-123", SHA256);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            Future<Void> writer = executor.submit(() -> ServiceNodeDeployment.withUpgradeOwnership(
                    installRoot, "DS", "upgrade-123", SHA256, "apache-dolphinscheduler-3.4.3-bin", false, () -> {
                        held.countDown();
                        assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
                        return null;
                    }));
            assertThat(held.await(5, TimeUnit.SECONDS)).isTrue();
            ServiceRoleOperateCommand install = otelCommand(CommandType.INSTALL_SERVICE);
            ServiceRoleOperateCommand status = otelCommand(CommandType.CHECK_STATUS);
            long started = System.nanoTime();
            assertThat(ServiceNodeDeployment.withUpgradeOwnership(installRoot, install, () -> "installed")).isEqualTo("installed");
            assertThat(ServiceNodeDeployment.withUpgradeOwnership(installRoot, status, () -> "running")).isEqualTo("running");
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isLessThan(500L);
            release.countDown();
            writer.get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void sameServiceStatusChecksRunInParallel() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(3);
        CountDownLatch entered = new CountDownLatch(3);
        CountDownLatch release = new CountDownLatch(1);
        try {
            List<Future<String>> checks = new ArrayList<>();
            for (String role : List.of("MasterServer", "WorkerServer", "ApiServer")) {
                ServiceRoleOperateCommand status = dsRoleCommand(CommandType.CHECK_STATUS);
                status.setServiceRoleName(role);
                checks.add(executor.submit(() -> ServiceNodeDeployment.withUpgradeOwnership(installRoot, status, () -> {
                    entered.countDown();
                    assertThat(entered.await(500, TimeUnit.MILLISECONDS)).isTrue();
                    assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
                    return role;
                })));
            }
            assertThat(entered.await(500, TimeUnit.MILLISECONDS)).isTrue();
            release.countDown();
            for (Future<String> check : checks) {
                assertThat(check.get(5, TimeUnit.SECONDS)).isNotBlank();
            }
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void sameServiceWriteLockStillRejectsStartAndRestore() throws Exception {
        Path source = createOldInstall("apache-dolphinscheduler");
        Files.createSymbolicLink(installRoot.resolve("ds"), source.getFileName());
        assertThat(deployment.execute(request(ServiceUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(ServiceUpgradeResult.NODE_PREPARED);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ServiceRoleOperateCommand start = dsRoleCommand(CommandType.START_SERVICE);
        try {
            Future<ServiceUpgradeRequest> migrate = executor.submit(() -> deployment.withInspectionSource(
                    request(ServiceUpgradeOperation.MIGRATE_SCHEMA), resolved -> {
                        held.countDown();
                        try {
                            if (!release.await(20, TimeUnit.SECONDS)) {
                                throw new IllegalStateException("write lock holder was not released");
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(e);
                        }
                        return resolved;
                    }));
            assertThat(held.await(5, TimeUnit.SECONDS)).isTrue();
            long started = System.nanoTime();
            assertThatThrownBy(() -> ServiceNodeDeployment.withUpgradeOwnership(installRoot, start, () -> "started"))
                    .isInstanceOf(ServiceNodeDeployment.RejectedException.class)
                    .hasMessageContaining("正在执行");
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            assertThat(elapsed).isGreaterThan(4_000L).isLessThan(7_000L);

            Future<ServiceUpgradeReply> restore = executor.submit(() -> deployment.execute(request(ServiceUpgradeOperation.RESTORE_NODE)));
            assertThat(restore.isDone()).isFalse();
            Thread.sleep(250L);
            assertThat(restore.isDone()).isFalse();
            release.countDown();
            assertThat(migrate.get(5, TimeUnit.SECONDS).getOperation()).isEqualTo(ServiceUpgradeOperation.MIGRATE_SCHEMA);
            assertThat(restore.get(5, TimeUnit.SECONDS).getResult()).isEqualTo(ServiceUpgradeResult.NODE_RESTORED);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void blankServiceNameStillExcludesEveryNamedService() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ServiceRoleOperateCommand unnamed = new ServiceRoleOperateCommand();
        unnamed.setDecompressPackageName("global-target");
        try {
            Future<Void> holder = executor.submit(() -> ServiceNodeDeployment.withUpgradeOwnership(installRoot, unnamed, () -> {
                held.countDown();
                assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
                return null;
            }));
            assertThat(held.await(5, TimeUnit.SECONDS)).isTrue();
            Future<String> blocked = executor.submit(() -> ServiceNodeDeployment.withUpgradeOwnership(
                    installRoot, otelCommand(CommandType.CHECK_STATUS), () -> "seen"));
            Thread.sleep(250L);
            assertThat(blocked.isDone()).isFalse();
            release.countDown();
            holder.get(5, TimeUnit.SECONDS);
            assertThat(blocked.get(5, TimeUnit.SECONDS)).isEqualTo("seen");
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void nestedReadToWriteLockFailsBeforeTheFiveSecondWait() {
        ServiceRoleOperateCommand status = dsRoleCommand(CommandType.CHECK_STATUS);
        long started = System.nanoTime();
        assertThatThrownBy(() -> ServiceNodeDeployment.withUpgradeOwnership(installRoot, status,
                () -> ServiceNodeDeployment.withUpgradeOwnership(installRoot, "DS", "upgrade-123", SHA256,
                        "apache-dolphinscheduler-3.4.3-bin", false, () -> true)))
                .isInstanceOf(ServiceNodeDeployment.RejectedException.class)
                .hasMessageContaining("嵌套");
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isLessThan(100L);
    }

    private Path createOldInstall(String name) throws Exception {
        Path source = Files.createDirectories(installRoot.resolve(name).resolve("conf"));
        Files.writeString(source.resolve("dolphinscheduler_env.sh"), "old-config");
        return source.getParent();
    }

    private ServiceUpgradeRequest inspectionRequest() {
        return request(ServiceUpgradeOperation.INSPECT_SCHEMA).toBuilder()
                .setExpectedSchemaFingerprint("b".repeat(64))
                .build();
    }

    private ServiceUpgradeRequest request(ServiceUpgradeOperation operation) {
        return ServiceUpgradeRequest.newBuilder()
                .setOperation(operation)
                .setUpgradeId("upgrade-123")
                .setClusterId(7)
                .setServiceInstanceId(11)
                .setCurrentInstallDir("apache-dolphinscheduler")
                .setTargetInstallDir("apache-dolphinscheduler-3.4.3-bin")
                .setStableLink("ds")
                .setSourceProgramVersion("3.4.1")
                .setTargetPackageSha256(SHA256)
                .build();
    }

    private ServiceUpgradeRequest addedRequest(ServiceUpgradeOperation operation) {
        return request(operation).toBuilder()
                .setNodeKind(ServiceNodeKind.ADDED)
                .setCurrentInstallDir("")
                .build();
    }

    private static ServiceRoleOperateCommand dsRoleCommand(CommandType commandType) {
        ServiceRoleOperateCommand command = new ServiceRoleOperateCommand();
        command.setServiceName("DS");
        command.setCommandType(commandType);
        return command;
    }

    @Test
    void nonDsOrdinaryCommandWaitsBehindAnExclusiveUpgradeLock() throws Exception {
        Path sparkTarget = installRoot.resolve("spark-3.5.0");
        ServiceUpgradeRequest prepareAddedSpark = ServiceUpgradeRequest.newBuilder()
                .setOperation(ServiceUpgradeOperation.PREPARE_NODE)
                .setServiceName("SPARK")
                .setUpgradeId("spark-added-43")
                .setClusterId(7)
                .setServiceInstanceId(23)
                .setNodeKind(ServiceNodeKind.ADDED)
                .setTargetInstallDir("spark-3.5.0")
                .setStableLink("spark")
                .setSourceProgramVersion("3.5.0")
                .setTargetPackageSha256(SHA256)
                .build();
        assertThat(deployment.execute(prepareAddedSpark).getResult()).isEqualTo(ServiceUpgradeResult.NODE_PREPARED);
        ServiceNodeDeployment.markTargetInstalled(sparkTarget, "spark-added-43", SHA256);

        CountDownLatch holding = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<String> holder = executor.submit(() -> ServiceNodeDeployment.withUpgradeOwnership(
                    installRoot, "SPARK", "spark-added-43", SHA256, "spark-3.5.0", true, () -> {
                        holding.countDown();
                        assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
                        return "held";
                    }));
            assertThat(holding.await(5, TimeUnit.SECONDS)).isTrue();
            ServiceRoleOperateCommand ordinary = new ServiceRoleOperateCommand();
            ordinary.setServiceName("SPARK");
            ordinary.setServiceRoleName("SparkThriftServer");
            ordinary.setCommandType(CommandType.START_SERVICE);
            ordinary.setDecompressPackageName("spark-3.5.0");
            assertThatThrownBy(() -> ServiceNodeDeployment.withUpgradeOwnership(installRoot, ordinary, () -> "ran"))
                    .isInstanceOf(ServiceNodeDeployment.RejectedException.class)
                    .hasMessageContaining("正在执行");
            release.countDown();
            assertThat(holder.get(5, TimeUnit.SECONDS)).isEqualTo("held");
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void verifySchemaOnAddedNodeKeepsTheTargetDirectoryAndStillTakesTheLock() throws Exception {
        assertThat(deployment.execute(addedRequest(ServiceUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(ServiceUpgradeResult.NODE_PREPARED);
        ServiceUpgradeRequest verify = addedRequest(ServiceUpgradeOperation.VERIFY_SCHEMA);
        String inspected = deployment.withInspectionSource(verify, ServiceUpgradeRequest::getTargetInstallDir);
        assertThat(inspected).isEqualTo("apache-dolphinscheduler-3.4.3-bin");

        CountDownLatch holding = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<String> holder = executor.submit(() -> deployment.withInspectionSource(
                    addedRequest(ServiceUpgradeOperation.INITIALIZE_SCHEMA), request -> {
                        holding.countDown();
                        try {
                            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(e);
                        }
                        return "held";
                    }));
            assertThat(holding.await(5, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> deployment.withInspectionSource(verify, request -> "ran"))
                    .isInstanceOf(ServiceNodeDeployment.RejectedException.class)
                    .hasMessageContaining("正在执行");
            release.countDown();
            assertThat(holder.get(5, TimeUnit.SECONDS)).isEqualTo("held");
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void symbolicStateFileIsNotFollowed() throws Exception {
        Path journal = installRoot.resolve(".datasophon-node-deployments");
        Files.createDirectories(journal);
        Path real = journal.resolve("real.properties");
        Files.writeString(real, "upgradeId=upgrade-123\nclusterId=not-a-number\n");
        Files.createSymbolicLink(journal.resolve("upgrade-123.properties"), real.getFileName());

        ServiceUpgradeReply reply = deployment.execute(request(ServiceUpgradeOperation.PREPARE_NODE));

        assertThat(reply.getResult()).isEqualTo(ServiceUpgradeResult.INDETERMINATE);
        assertThat(reply.getDetail()).contains("符号链接");
        assertThat(Files.readString(real)).contains("not-a-number");
    }

    private static ServiceRoleOperateCommand otelCommand(CommandType commandType) {
        ServiceRoleOperateCommand command = new ServiceRoleOperateCommand();
        command.setServiceName("OTELCOLLECTOR");
        command.setServiceRoleName("OtelCollector");
        command.setCommandType(commandType);
        command.setDecompressPackageName("otelcol-contrib_0.157.0");
        return command;
    }
}
