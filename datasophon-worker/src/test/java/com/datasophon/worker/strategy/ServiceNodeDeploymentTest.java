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
import com.datasophon.grpc.api.DsNodeKind;
import com.datasophon.grpc.api.DsUpgradeOperation;
import com.datasophon.grpc.api.DsUpgradeReply;
import com.datasophon.grpc.api.DsUpgradeRequest;
import com.datasophon.grpc.api.DsUpgradeResult;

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

    @Test
    void stopOwnershipRejectsWrongServiceAndReplacedDirectoryBeforeAction() throws Exception {
        assertThat(deployment.execute(addedRequest(DsUpgradeOperation.PREPARE_NODE)).getResult()).isEqualTo(DsUpgradeResult.NODE_PREPARED);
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
        DsUpgradeReply pristine = deployment.execute(request(DsUpgradeOperation.INSPECT_NODE));
        assertThat(pristine.getResult()).isEqualTo(DsUpgradeResult.NODE_UNTOUCHED);
        assertThat(source).isDirectory();
        assertThat(link).isSymbolicLink();
        assertThat(installRoot.resolve(".datasophon-node-deployments/upgrade-123.properties")).doesNotExist();
        DsUpgradeReply prepared = deployment.execute(request(DsUpgradeOperation.PREPARE_NODE));
        Path journal = installRoot.resolve(".datasophon-node-deployments/upgrade-123.properties");
        String evidence = Files.readString(journal);
        Path target = installRoot.resolve("apache-dolphinscheduler-3.4.3-bin");
        DsUpgradeReply reserved = deployment.execute(request(DsUpgradeOperation.INSPECT_NODE));
        assertThat(reserved.getResult()).isEqualTo(DsUpgradeResult.NODE_PREPARED);
        assertThat(reserved.getTargetInstallReserved()).isTrue();
        assertThat(reserved.getNodeStateJson()).isEqualTo(prepared.getNodeStateJson());
        Files.writeString(target.resolve("partial-install.file"), "partial");
        assertThat(deployment.execute(request(DsUpgradeOperation.INSPECT_NODE)).getTargetInstallReserved()).isFalse();
        ServiceNodeDeployment.markTargetInstalled(target, "upgrade-123", SHA256);
        Files.createSymbolicLink(link, target.getFileName());
        DsUpgradeReply readback = deployment.execute(request(DsUpgradeOperation.INSPECT_NODE));
        assertThat(readback.getResult()).isEqualTo(DsUpgradeResult.NODE_PREPARED);
        assertThat(readback.getTargetInstallReserved()).isFalse();
        assertThat(readback.getNodeStateJson()).isEqualTo(prepared.getNodeStateJson());
        assertThat(Files.readString(journal)).isEqualTo(evidence);
        assertThat(Files.readSymbolicLink(link)).isEqualTo(target.getFileName());
    }

    @Test
    void sourceStatusInspectionUsesRetainedIdentityWithoutChangingTheRequestedCommand() throws Exception {
        Path source = createOldInstall("apache-dolphinscheduler");
        Files.createSymbolicLink(installRoot.resolve("ds"), source.getFileName());
        assertThat(deployment.execute(request(DsUpgradeOperation.PREPARE_NODE)).getResult()).isEqualTo(DsUpgradeResult.NODE_PREPARED);
        ServiceRoleOperateCommand command = new ServiceRoleOperateCommand();
        command.setServiceName("DS");
        command.setClusterId(5);
        command.setDecompressPackageName("apache-dolphinscheduler");
        DsUpgradeRequest plan = request(DsUpgradeOperation.INSPECT_NODE);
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

        DsUpgradeReply prepared = deployment.execute(request(DsUpgradeOperation.PREPARE_NODE));

        assertThat(prepared.getResult()).isEqualTo(DsUpgradeResult.NODE_PREPARED);
        assertThat(prepared.getNodeKind()).isEqualTo(DsNodeKind.EXISTING);
        assertThat(NODE_STATE_MAPPER.readTree(prepared.getNodeStateJson()).get("sourceExisted").asBoolean()).isTrue();
        assertThat(NODE_STATE_MAPPER.readTree(prepared.getNodeStateJson()).get("stableLinkExisted").asBoolean()).isTrue();
        Path retained = installRoot.resolve("apache-dolphinscheduler-3.4.1");
        Path target = installRoot.resolve("apache-dolphinscheduler-3.4.3-bin");
        assertThat(source).doesNotExist();
        assertThat(Files.readString(retained.resolve("conf/dolphinscheduler_env.sh"))).isEqualTo("old-config");
        assertThat(link).doesNotExist();
        assertThat(ServiceNodeDeployment.isOwnedTarget(target, "upgrade-123", SHA256)).isTrue();
        assertThat(ServiceNodeDeployment.getTargetOwnerState(target)).isEqualTo("RESERVED");
        assertThat(new ServiceNodeDeployment(installRoot).execute(request(DsUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(DsUpgradeResult.NODE_PREPARED);
        assertThat(installRoot.resolve("apache-dolphinscheduler-3.4.1-3.4.1")).doesNotExist();

        Files.writeString(target.resolve("partial-install.file"), "partial");
        ServiceNodeDeployment.markTargetInstalled(target, "upgrade-123", SHA256);
        ServiceNodeDeployment restartedWorker = new ServiceNodeDeployment(installRoot);
        DsUpgradeReply restored = restartedWorker.execute(request(DsUpgradeOperation.RESTORE_NODE));

        assertThat(restored.getResult()).isEqualTo(DsUpgradeResult.NODE_RESTORED);
        assertThat(Files.readString(source.resolve("conf/dolphinscheduler_env.sh"))).isEqualTo("old-config");
        assertThat(Files.isSymbolicLink(link)).isTrue();
        assertThat(Files.readSymbolicLink(link)).isEqualTo(source.getFileName());
        assertThat(target).doesNotExist();
        assertThat(restartedWorker.execute(request(DsUpgradeOperation.RESTORE_NODE)).getResult())
                .isEqualTo(DsUpgradeResult.NODE_RESTORED);
    }

    @Test
    void versionedApacheBinDirectoryStaysInPlace() throws Exception {
        Path source = createOldInstall("apache-dolphinscheduler-3.4.1-bin");
        Path link = installRoot.resolve("ds");
        Files.createSymbolicLink(link, source.getFileName());

        assertThat(deployment.execute(request(DsUpgradeOperation.PREPARE_NODE)
                .toBuilder()
                .setCurrentInstallDir("apache-dolphinscheduler-3.4.1-bin")
                .build())
                .getResult())
                .isEqualTo(DsUpgradeResult.NODE_PREPARED);
        assertThat(Files.readString(source.resolve("conf/dolphinscheduler_env.sh"))).isEqualTo("old-config");
        assertThat(installRoot.resolve("apache-dolphinscheduler-3.4.1-bin-3.4.1")).doesNotExist();

        assertThat(deployment.execute(request(DsUpgradeOperation.RESTORE_NODE)
                .toBuilder()
                .setCurrentInstallDir("apache-dolphinscheduler-3.4.1-bin")
                .build())
                .getResult())
                .isEqualTo(DsUpgradeResult.NODE_RESTORED);
        assertThat(Files.readSymbolicLink(link)).isEqualTo(source.getFileName());
    }

    @Test
    void rollbackInspectionReadsOriginalConfigBeforePrepareWhileRetainedAndAfterRestore() throws Exception {
        Path source = createOldInstall("apache-dolphinscheduler");
        Files.createSymbolicLink(installRoot.resolve("ds"), source.getFileName());
        DsUpgradeRequest inspection = inspectionRequest();

        assertThat(deployment.withInspectionSource(inspection, Function.identity())).isSameAs(inspection);
        assertThat(deployment.execute(request(DsUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(DsUpgradeResult.NODE_PREPARED);

        DsUpgradeRequest relocated = new ServiceNodeDeployment(installRoot).withInspectionSource(inspection, Function.identity());
        assertThat(relocated.getCurrentInstallDir()).isEqualTo("apache-dolphinscheduler-3.4.1");
        assertThat(relocated.getExpectedSchemaFingerprint()).isEqualTo(inspection.getExpectedSchemaFingerprint());
        assertThat(Files.readString(installRoot.resolve(relocated.getCurrentInstallDir())
                .resolve("conf/dolphinscheduler_env.sh"))).isEqualTo("old-config");

        assertThat(deployment.execute(request(DsUpgradeOperation.RESTORE_NODE)).getResult())
                .isEqualTo(DsUpgradeResult.NODE_RESTORED);
        assertThat(deployment.withInspectionSource(inspection, Function.identity())).isSameAs(inspection);
    }

    @Test
    void quiescenceInspectionResolvesRetainedOriginalProgramDirectory() throws Exception {
        Path source = createOldInstall("apache-dolphinscheduler");
        Files.createSymbolicLink(installRoot.resolve("ds"), source.getFileName());
        DsUpgradeRequest inspection = inspectionRequest().toBuilder()
                .setOperation(DsUpgradeOperation.VERIFY_MIGRATION_QUIESCENCE)
                .setSchemaMutationDispatched(true)
                .build();

        assertThat(deployment.execute(request(DsUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(DsUpgradeResult.NODE_PREPARED);

        DsUpgradeRequest relocated = new ServiceNodeDeployment(installRoot).withInspectionSource(inspection, Function.identity());

        assertThat(relocated.getCurrentInstallDir()).isEqualTo("apache-dolphinscheduler-3.4.1");
        assertThat(relocated.getExpectedSchemaFingerprint()).isEqualTo(inspection.getExpectedSchemaFingerprint());
        assertThat(relocated.getSchemaMutationDispatched()).isTrue();
    }

    @Test
    void migrationRetryResolvesRetainedOriginalProgramDirectory() throws Exception {
        Path source = createOldInstall("apache-dolphinscheduler");
        Files.createSymbolicLink(installRoot.resolve("ds"), source.getFileName());
        DsUpgradeRequest migrationRequest = inspectionRequest().toBuilder()
                .setOperation(DsUpgradeOperation.MIGRATE_SCHEMA)
                .build();
        assertThat(deployment.execute(request(DsUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(DsUpgradeResult.NODE_PREPARED);

        DsUpgradeRequest relocated = deployment.withInspectionSource(migrationRequest, Function.identity());

        assertThat(relocated.getCurrentInstallDir()).isEqualTo("apache-dolphinscheduler-3.4.1");
        assertThat(relocated.getExpectedSchemaFingerprint()).isEqualTo(migrationRequest.getExpectedSchemaFingerprint());
    }

    @Test
    void rollbackInspectionRejectsMismatchedAttemptIdentityOrReplacedSource() throws Exception {
        Path source = createOldInstall("apache-dolphinscheduler");
        Files.createSymbolicLink(installRoot.resolve("ds"), source.getFileName());
        assertThat(deployment.execute(request(DsUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(DsUpgradeResult.NODE_PREPARED);
        DsUpgradeRequest inspection = inspectionRequest();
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
        assertThat(deployment.execute(request(DsUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(DsUpgradeResult.NODE_PREPARED);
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
            Future<DsUpgradeReply> restore = executor.submit(() -> {
                restoring.countDown();
                return deployment.execute(request(DsUpgradeOperation.RESTORE_NODE));
            });
            assertThat(restoring.await(5, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> restore.get(250, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);

            releaseInspection.complete(null);
            assertThat(inspection.get(5, TimeUnit.SECONDS)).isTrue();
            assertThat(restore.get(5, TimeUnit.SECONDS).getResult()).isEqualTo(DsUpgradeResult.NODE_RESTORED);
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
            DsUpgradeReply reply = deployment.execute(addedRequest(DsUpgradeOperation.PREPARE_NODE));

            assertThat(reply.getResult()).isEqualTo(DsUpgradeResult.REJECTED);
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

        DsUpgradeReply reply = deployment.execute(request(DsUpgradeOperation.PREPARE_NODE));

        assertThat(reply.getResult()).isEqualTo(DsUpgradeResult.REJECTED);
        assertThat(Files.readString(source.resolve("conf/dolphinscheduler_env.sh"))).isEqualTo("old-config");
        assertThat(Files.readSymbolicLink(link)).isEqualTo(source.getFileName());
        assertThat(Files.readString(target.resolve("keep.me"))).isEqualTo("preexisting");
        assertThat(installRoot.resolve(".datasophon-node-deployments/upgrade-123.properties")).doesNotExist();
    }

    @Test
    void addedNodePreparePersistsAndReturnsItsInitialEmptyState() throws Exception {
        DsUpgradeRequest request = addedRequest(DsUpgradeOperation.PREPARE_NODE);

        DsUpgradeReply prepared = deployment.execute(request);

        assertThat(prepared.getResult()).isEqualTo(DsUpgradeResult.NODE_PREPARED);
        assertThat(prepared.getNodeKind()).isEqualTo(DsNodeKind.ADDED);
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

        DsUpgradeReply repeated = new ServiceNodeDeployment(installRoot).execute(request);
        assertThat(repeated.getResult()).isEqualTo(DsUpgradeResult.NODE_PREPARED);
        assertThat(repeated.getNodeKind()).isEqualTo(DsNodeKind.ADDED);
        assertThat(repeated.getNodeStateJson()).isEqualTo(prepared.getNodeStateJson());
    }

    @Test
    void addedNodePartialInstallRestoreReturnsToEmptyStateAndVerifiesReplay() throws Exception {
        DsUpgradeReply prepared = deployment.execute(addedRequest(DsUpgradeOperation.PREPARE_NODE));
        Path target = installRoot.resolve("apache-dolphinscheduler-3.4.3-bin");
        Path link = installRoot.resolve("ds");
        Files.writeString(target.resolve("partial-install.file"), "partial");
        ServiceNodeDeployment.markTargetInstalled(target, "upgrade-123", SHA256);
        Files.createSymbolicLink(link, target.getFileName());

        DsUpgradeRequest restore = addedRequest(DsUpgradeOperation.RESTORE_NODE);
        DsUpgradeReply restored = deployment.execute(restore);

        assertThat(restored.getResult()).isEqualTo(DsUpgradeResult.NODE_RESTORED);
        assertThat(restored.getNodeKind()).isEqualTo(DsNodeKind.ADDED);
        assertThat(restored.getNodeStateJson()).isEqualTo(prepared.getNodeStateJson());
        assertThat(target).doesNotExist();
        assertThat(link).doesNotExist();
        assertThat(installRoot.resolve("apache-dolphinscheduler")).doesNotExist();

        DsUpgradeReply repeated = new ServiceNodeDeployment(installRoot).execute(restore);
        assertThat(repeated.getResult()).isEqualTo(DsUpgradeResult.NODE_RESTORED);
        assertThat(repeated.getNodeKind()).isEqualTo(DsNodeKind.ADDED);
        assertThat(repeated.getNodeStateJson()).isEqualTo(prepared.getNodeStateJson());
    }

    @Test
    void partiallyInstalledDsTargetCanBeStoppedButCannotBeStarted() throws Exception {
        assertThat(deployment.execute(addedRequest(DsUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(DsUpgradeResult.NODE_PREPARED);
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
        assertThat(deployment.execute(addedRequest(DsUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(DsUpgradeResult.NODE_PREPARED);

        assertThatThrownBy(() -> ServiceNodeDeployment.rejectMissingUpgradeIdForAttempt(installRoot, "DS", "", SHA256,
                "apache-dolphinscheduler-3.4.3-bin"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("缺少 upgradeId");
    }

    @Test
    void ordinaryLifecycleWithoutPinnedShaCannotUseReservedTargetButCanUseInstalledTarget() throws Exception {
        assertThat(deployment.execute(addedRequest(DsUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(DsUpgradeResult.NODE_PREPARED);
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
        DsUpgradeRequest conflicting = addedRequest(DsUpgradeOperation.PREPARE_NODE).toBuilder()
                .setStableLink("apache-dolphinscheduler-3.4.3-bin")
                .build();

        assertThat(deployment.execute(conflicting).getResult()).isEqualTo(DsUpgradeResult.REJECTED);
        assertThat(installRoot.resolve(conflicting.getTargetInstallDir())).doesNotExist();
        assertThat(installRoot.resolve(".datasophon-node-deployments/upgrade-123.properties")).doesNotExist();
    }

    @Test
    void addedNodePrepareRejectsExistingTargetOrStableLinkWithoutClaimingEither() throws Exception {
        Path targetConflictRoot = Files.createDirectory(installRoot.resolve("target-conflict"));
        Path target = Files.createDirectory(targetConflictRoot.resolve("apache-dolphinscheduler-3.4.3-bin"));
        Files.writeString(target.resolve("keep.me"), "foreign-target");
        DsUpgradeReply targetReply = new ServiceNodeDeployment(targetConflictRoot)
                .execute(addedRequest(DsUpgradeOperation.PREPARE_NODE));

        assertThat(targetReply.getResult()).isEqualTo(DsUpgradeResult.REJECTED);
        assertThat(Files.readString(target.resolve("keep.me"))).isEqualTo("foreign-target");
        assertThat(targetConflictRoot.resolve(".datasophon-node-deployments/upgrade-123.properties")).doesNotExist();

        Path linkConflictRoot = Files.createDirectory(installRoot.resolve("link-conflict"));
        Path link = linkConflictRoot.resolve("ds");
        Files.createSymbolicLink(link, Path.of("missing-target"));
        DsUpgradeReply linkReply = new ServiceNodeDeployment(linkConflictRoot)
                .execute(addedRequest(DsUpgradeOperation.PREPARE_NODE));

        assertThat(linkReply.getResult()).isEqualTo(DsUpgradeResult.REJECTED);
        assertThat(Files.isSymbolicLink(link)).isTrue();
        assertThat(Files.readSymbolicLink(link)).isEqualTo(Path.of("missing-target"));
        assertThat(linkConflictRoot.resolve(".datasophon-node-deployments/upgrade-123.properties")).doesNotExist();
    }

    @Test
    void addedRestorePreservesStableLinkOwnedByAnotherTarget() throws Exception {
        assertThat(deployment.execute(addedRequest(DsUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(DsUpgradeResult.NODE_PREPARED);
        Path target = installRoot.resolve("apache-dolphinscheduler-3.4.3-bin");
        Path link = installRoot.resolve("ds");
        Path foreignTarget = Files.createDirectory(installRoot.resolve("foreign-target"));
        Files.createSymbolicLink(link, foreignTarget.getFileName());

        DsUpgradeReply restored = deployment.execute(addedRequest(DsUpgradeOperation.RESTORE_NODE));

        assertThat(restored.getResult()).isEqualTo(DsUpgradeResult.INDETERMINATE);
        assertThat(Files.isSymbolicLink(link)).isTrue();
        assertThat(Files.readSymbolicLink(link)).isEqualTo(foreignTarget.getFileName());
        assertThat(target).exists();
        assertThat(ServiceNodeDeployment.isOwnedTarget(target, "upgrade-123", SHA256)).isTrue();
    }

    @Test
    void addedRestoreWaitsForOwnedRoleActionAndRejectsLateAction() throws Exception {
        assertThat(deployment.execute(addedRequest(DsUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(DsUpgradeResult.NODE_PREPARED);
        Path target = installRoot.resolve("apache-dolphinscheduler-3.4.3-bin");
        ServiceNodeDeployment.markTargetInstalled(target, "upgrade-123", SHA256);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch actionStarted = new CountDownLatch(1);
        CountDownLatch releaseAction = new CountDownLatch(1);
        CountDownLatch restoreStarted = new CountDownLatch(1);
        DsUpgradeRequest restoreRequest = addedRequest(DsUpgradeOperation.RESTORE_NODE);
        try {
            Future<Void> roleAction = executor.submit(() -> ServiceNodeDeployment.withUpgradeOwnership(
                    installRoot, "DS", "upgrade-123", SHA256, "apache-dolphinscheduler-3.4.3-bin", false, () -> {
                        actionStarted.countDown();
                        assertThat(releaseAction.await(5, TimeUnit.SECONDS)).isTrue();
                        return null;
                    }));
            assertThat(actionStarted.await(5, TimeUnit.SECONDS)).isTrue();

            Future<DsUpgradeReply> restore = executor.submit(() -> {
                restoreStarted.countDown();
                return deployment.execute(restoreRequest, () -> true);
            });
            assertThat(restoreStarted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(restore.isDone()).isFalse();

            releaseAction.countDown();
            roleAction.get(5, TimeUnit.SECONDS);
            assertThat(restore.get(5, TimeUnit.SECONDS).getResult()).isEqualTo(DsUpgradeResult.REJECTED);
            assertThat(target).exists();

            assertThat(deployment.execute(restoreRequest).getResult()).isEqualTo(DsUpgradeResult.NODE_RESTORED);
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
        assertThat(deployment.execute(request(DsUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(DsUpgradeResult.NODE_PREPARED);

        Path stateFile = installRoot.resolve(".datasophon-node-deployments/upgrade-123.properties");
        Properties persisted = new Properties();
        try (InputStream input = Files.newInputStream(stateFile)) {
            persisted.load(input);
        }
        persisted.remove("nodeKind");
        persisted.remove("sourceExisted");
        persisted.remove("stableLinkExisted");
        persisted.remove("nodeStateJson");
        try (OutputStream output = Files.newOutputStream(stateFile)) {
            persisted.store(output, "legacy existing-node log");
        }

        DsUpgradeReply restored = deployment.execute(request(DsUpgradeOperation.RESTORE_NODE));

        assertThat(restored.getResult()).isEqualTo(DsUpgradeResult.NODE_RESTORED);
        assertThat(restored.getNodeKind()).isEqualTo(DsNodeKind.EXISTING);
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
        DsUpgradeRequest restore = request(DsUpgradeOperation.RESTORE_NODE);
        assertThat(deployment.execute(request(DsUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(DsUpgradeResult.NODE_PREPARED);
        assertThat(deployment.execute(restore).getResult()).isEqualTo(DsUpgradeResult.NODE_RESTORED);

        Files.delete(link);
        Files.createSymbolicLink(link, Path.of("foreign-target"));

        DsUpgradeReply repeated = deployment.execute(restore);

        assertThat(repeated.getResult()).isEqualTo(DsUpgradeResult.INDETERMINATE);
        assertThat(Files.isSymbolicLink(link)).isTrue();
        assertThat(Files.readSymbolicLink(link)).isEqualTo(Path.of("foreign-target"));
    }

    @Test
    void restorePreservesTargetWhoseAttemptMarkerWasLost() throws Exception {
        Path source = createOldInstall("apache-dolphinscheduler");
        Path link = installRoot.resolve("ds");
        Files.createSymbolicLink(link, source.getFileName());
        assertThat(deployment.execute(request(DsUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(DsUpgradeResult.NODE_PREPARED);

        Path target = installRoot.resolve("apache-dolphinscheduler-3.4.3-bin");
        Files.delete(target.resolve(ServiceNodeDeployment.OWNER_MARKER));
        Files.writeString(target.resolve("unknown.file"), "do-not-delete");

        DsUpgradeReply reply = deployment.execute(request(DsUpgradeOperation.RESTORE_NODE));

        assertThat(reply.getResult()).isEqualTo(DsUpgradeResult.INDETERMINATE);
        assertThat(Files.readString(target.resolve("unknown.file"))).isEqualTo("do-not-delete");
        assertThat(installRoot.resolve("apache-dolphinscheduler-3.4.1/conf/dolphinscheduler_env.sh")).exists();
    }

    @Test
    void restoreCanFinishAfterOwnerMarkerWasRemovedDuringCleanup() throws Exception {
        Path source = createOldInstall("apache-dolphinscheduler");
        Path link = installRoot.resolve("ds");
        Files.createSymbolicLink(link, source.getFileName());
        assertThat(deployment.execute(request(DsUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(DsUpgradeResult.NODE_PREPARED);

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

        DsUpgradeReply reply = new ServiceNodeDeployment(installRoot).execute(request(DsUpgradeOperation.RESTORE_NODE));

        assertThat(reply.getResult()).isEqualTo(DsUpgradeResult.NODE_RESTORED);
        assertThat(Files.readString(source.resolve("conf/dolphinscheduler_env.sh"))).isEqualTo("old-config");
        assertThat(Files.readSymbolicLink(link)).isEqualTo(source.getFileName());
        assertThat(target).doesNotExist();
    }

    @Test
    void restoreWaitsForRoleActionAndRejectsLateAction() throws Exception {
        Path source = createOldInstall("apache-dolphinscheduler");
        Path link = installRoot.resolve("ds");
        Files.createSymbolicLink(link, source.getFileName());
        assertThat(deployment.execute(request(DsUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(DsUpgradeResult.NODE_PREPARED);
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

            Future<DsUpgradeReply> restore = executor.submit(() -> {
                restoreStarted.countDown();
                return deployment.execute(request(DsUpgradeOperation.RESTORE_NODE), () -> true);
            });
            assertThat(restoreStarted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(restore.isDone()).isFalse();

            releaseAction.countDown();
            roleAction.get(5, TimeUnit.SECONDS);
            assertThat(restore.get(5, TimeUnit.SECONDS).getResult()).isEqualTo(DsUpgradeResult.REJECTED);
            assertThat(source).doesNotExist();
            assertThat(link).doesNotExist();
            assertThat(target).exists();

            assertThat(deployment.execute(request(DsUpgradeOperation.RESTORE_NODE)).getResult())
                    .isEqualTo(DsUpgradeResult.NODE_RESTORED);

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
        assertThat(deployment.execute(request(DsUpgradeOperation.RESTORE_NODE)).getResult())
                .isEqualTo(DsUpgradeResult.REJECTED);
    }

    @Test
    void rejectsPathTraversalBeforeChangingOldInstall() throws Exception {
        Path source = createOldInstall("apache-dolphinscheduler");
        Path link = installRoot.resolve("ds");
        Files.createSymbolicLink(link, source.getFileName());

        DsUpgradeReply reply = deployment.execute(request(DsUpgradeOperation.PREPARE_NODE).toBuilder()
                .setTargetInstallDir("../outside")
                .build());

        assertThat(reply.getResult()).isEqualTo(DsUpgradeResult.REJECTED);
        assertThat(source).exists();
        assertThat(Files.readSymbolicLink(link)).isEqualTo(source.getFileName());
    }

    @Test
    void supportsGenericPhysicalServiceLifecycleAndRestoresCleanly() throws Exception {
        Path sparkSource = Files.createDirectories(installRoot.resolve("spark-3.3.1/conf")).getParent();
        Files.writeString(sparkSource.resolve("conf/spark-defaults.conf"), "spark.master yarn\n");
        Path sparkLink = installRoot.resolve("spark");
        Files.createSymbolicLink(sparkLink, sparkSource.getFileName());

        DsUpgradeRequest prepareSpark = DsUpgradeRequest.newBuilder()
                .setOperation(DsUpgradeOperation.PREPARE_NODE)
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

        DsUpgradeReply prepared = deployment.execute(prepareSpark);
        assertThat(prepared.getResult()).isEqualTo(DsUpgradeResult.NODE_PREPARED);
        assertThat(sparkLink).doesNotExist();
        assertThat(ServiceNodeDeployment.getTargetOwnerState(installRoot.resolve("spark-3.5.0"))).isEqualTo("RESERVED");

        DsUpgradeReply inspected = deployment.execute(prepareSpark.toBuilder()
                .setOperation(DsUpgradeOperation.INSPECT_NODE).build());
        assertThat(inspected.getResult()).isEqualTo(DsUpgradeResult.NODE_PREPARED);

        DsUpgradeReply restored = deployment.execute(prepareSpark.toBuilder()
                .setOperation(DsUpgradeOperation.RESTORE_NODE).build());
        assertThat(restored.getResult()).isEqualTo(DsUpgradeResult.NODE_RESTORED);
        assertThat(installRoot.resolve("spark-3.5.0")).doesNotExist();
        assertThat(Files.readSymbolicLink(sparkLink)).isEqualTo(sparkSource.getFileName());
    }

    @Test
    void nonDsOrdinaryCommandWithoutUpgradeIdOrShaCannotUseReservedTarget() throws Exception {
        Path sparkTarget = installRoot.resolve("spark-3.5.0");
        DsUpgradeRequest prepareAddedSpark = DsUpgradeRequest.newBuilder()
                .setOperation(DsUpgradeOperation.PREPARE_NODE)
                .setServiceName("SPARK")
                .setUpgradeId("spark-added-43")
                .setClusterId(7)
                .setServiceInstanceId(23)
                .setNodeKind(DsNodeKind.ADDED)
                .setTargetInstallDir("spark-3.5.0")
                .setStableLink("spark")
                .setSourceProgramVersion("3.5.0")
                .setTargetPackageSha256(SHA256)
                .build();
        assertThat(deployment.execute(prepareAddedSpark).getResult()).isEqualTo(DsUpgradeResult.NODE_PREPARED);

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
        assertThat(deployment.execute(request(DsUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(DsUpgradeResult.NODE_PREPARED);

        DsUpgradeRequest migrateWithoutFingerprint = request(DsUpgradeOperation.MIGRATE_SCHEMA);
        DsUpgradeRequest resolved = deployment.withInspectionSource(migrateWithoutFingerprint, Function.identity());
        assertThat(resolved.getCurrentInstallDir()).isEqualTo("apache-dolphinscheduler-3.4.1");

        DsUpgradeRequest wrongService = migrateWithoutFingerprint.toBuilder().setServiceName("SPARK").build();
        assertThatThrownBy(() -> deployment.withInspectionSource(wrongService, Function.identity()))
                .isInstanceOf(ServiceNodeDeployment.RejectedException.class)
                .hasMessageContaining("身份不一致");
    }

    @Test
    void addedNodeWithSameLinkAndTargetIsRejectedForAnyService() {
        DsUpgradeRequest invalidAdded = DsUpgradeRequest.newBuilder()
                .setOperation(DsUpgradeOperation.PREPARE_NODE)
                .setServiceName("SPARK")
                .setUpgradeId("spark-added-invalid")
                .setClusterId(7)
                .setServiceInstanceId(24)
                .setNodeKind(DsNodeKind.ADDED)
                .setTargetInstallDir("spark-3.5.0")
                .setStableLink("spark-3.5.0")
                .setSourceProgramVersion("3.5.0")
                .setTargetPackageSha256(SHA256)
                .build();

        DsUpgradeReply reply = deployment.execute(invalidAdded);
        assertThat(reply.getResult()).isEqualTo(DsUpgradeResult.REJECTED);
        assertThat(reply.getDetail()).contains("不同单段名称");
    }

    @Test
    void otherServiceRoleCommandsDoNotWaitForDsWriteLock() throws Exception {
        assertThat(deployment.execute(addedRequest(DsUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(DsUpgradeResult.NODE_PREPARED);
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
        assertThat(deployment.execute(request(DsUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(DsUpgradeResult.NODE_PREPARED);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ServiceRoleOperateCommand start = dsRoleCommand(CommandType.START_SERVICE);
        try {
            Future<DsUpgradeRequest> migrate = executor.submit(() -> deployment.withInspectionSource(
                    request(DsUpgradeOperation.MIGRATE_SCHEMA), resolved -> {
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

            Future<DsUpgradeReply> restore = executor.submit(() -> deployment.execute(request(DsUpgradeOperation.RESTORE_NODE)));
            assertThat(restore.isDone()).isFalse();
            Thread.sleep(250L);
            assertThat(restore.isDone()).isFalse();
            release.countDown();
            assertThat(migrate.get(5, TimeUnit.SECONDS).getOperation()).isEqualTo(DsUpgradeOperation.MIGRATE_SCHEMA);
            assertThat(restore.get(5, TimeUnit.SECONDS).getResult()).isEqualTo(DsUpgradeResult.NODE_RESTORED);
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

    private DsUpgradeRequest inspectionRequest() {
        return request(DsUpgradeOperation.INSPECT_SCHEMA).toBuilder()
                .setExpectedSchemaFingerprint("b".repeat(64))
                .build();
    }

    private DsUpgradeRequest request(DsUpgradeOperation operation) {
        return DsUpgradeRequest.newBuilder()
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

    private DsUpgradeRequest addedRequest(DsUpgradeOperation operation) {
        return request(operation).toBuilder()
                .setNodeKind(DsNodeKind.ADDED)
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
        DsUpgradeRequest prepareAddedSpark = DsUpgradeRequest.newBuilder()
                .setOperation(DsUpgradeOperation.PREPARE_NODE)
                .setServiceName("SPARK")
                .setUpgradeId("spark-added-43")
                .setClusterId(7)
                .setServiceInstanceId(23)
                .setNodeKind(DsNodeKind.ADDED)
                .setTargetInstallDir("spark-3.5.0")
                .setStableLink("spark")
                .setSourceProgramVersion("3.5.0")
                .setTargetPackageSha256(SHA256)
                .build();
        assertThat(deployment.execute(prepareAddedSpark).getResult()).isEqualTo(DsUpgradeResult.NODE_PREPARED);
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
        assertThat(deployment.execute(addedRequest(DsUpgradeOperation.PREPARE_NODE)).getResult())
                .isEqualTo(DsUpgradeResult.NODE_PREPARED);
        DsUpgradeRequest verify = addedRequest(DsUpgradeOperation.VERIFY_SCHEMA);
        String inspected = deployment.withInspectionSource(verify, DsUpgradeRequest::getTargetInstallDir);
        assertThat(inspected).isEqualTo("apache-dolphinscheduler-3.4.3-bin");

        CountDownLatch holding = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<String> holder = executor.submit(() -> deployment.withInspectionSource(
                    addedRequest(DsUpgradeOperation.INITIALIZE_SCHEMA), request -> {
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

        DsUpgradeReply reply = deployment.execute(request(DsUpgradeOperation.PREPARE_NODE));

        assertThat(reply.getResult()).isEqualTo(DsUpgradeResult.INDETERMINATE);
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
