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

package com.datasophon.api.service.dsupgrade;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import com.datasophon.api.master.handler.service.ServiceStatusHandler;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.ClusterInfoService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.service.ClusterServiceRoleInstanceWebuisService;
import com.datasophon.api.service.FrameServiceRoleService;
import com.datasophon.api.service.FrameServiceService;
import com.datasophon.api.service.host.ClusterHostService;
import com.datasophon.api.utils.ServiceCommandUtils;
import com.datasophon.api.utils.ServiceLifecycleUtils;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.enums.ServiceRoleType;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.dao.entity.ClusterHostDO;
import com.datasophon.dao.entity.DsUpgradeAttemptEntity;
import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.grpc.api.DsNodeKind;
import com.datasophon.grpc.api.DsUpgradeOperation;
import com.datasophon.grpc.api.DsUpgradeReply;
import com.datasophon.grpc.api.DsUpgradeRequest;
import com.datasophon.grpc.api.DsUpgradeResult;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;

class DsUpgradeMixedNodeRollbackTest {

    static {
        System.setProperty("commonPropertiesLocation", java.nio.file.Path.of("..", "conf", "api.properties").toAbsolutePath().toString());
    }

    private static final Integer CLUSTER_ID = 5;
    private static final Integer SERVICE_INSTANCE_ID = 17;
    private static final String UPGRADE_ID = "upgrade-mixed-nodes";
    private static final String PACKAGE_SHA = "a".repeat(64);
    private static final String FINGERPRINT = "b".repeat(64);
    private static final String EXISTING_HOST = "old-master";
    private static final String ADDED_HOST = "added-worker";

    @Test
    void backupRestoreDispatchesExistingAndAddedNodesFromThePinnedUnionPlan() throws Exception {
        assertBackupRestoreFromPhase(DsUpgradePhase.ROLLBACK_WAIT_BACKUP_RESTORE);
    }

    @Test
    void backupRestoreResumesAfterApiRestartBeforeFirstRestoreRpc() throws Exception {
        assertBackupRestoreFromPhase(DsUpgradePhase.ROLLBACK_RESTORING_NODES);
    }

    @Test
    void backupRestoreRechecksNodesWhoseRestoreReceiptWasLost() throws Exception {
        assertBackupRestoreFromPhase(DsUpgradePhase.ROLLBACK_RESTORING_NODES, null, null, "IN_PROGRESS");
    }

    @Test
    void backupRestoreRechecksNodesWithCompletedRestoreReceipts() throws Exception {
        assertBackupRestoreFromPhase(DsUpgradePhase.ROLLBACK_RESTORING_NODES, null, null, "NODE_RESTORED");
    }

    @Test
    void backupRestoreRecoversHistoricallyHalfWrittenNodeStateBeforeAnyRestoreRpc() throws Exception {
        assertBackupRestoreFromPhase(DsUpgradePhase.ROLLBACK_RESTORING_NODES, null, null, null,
                new LegacyPrepareEvidence(List.of(prepareEvent(EXISTING_HOST, originalState(EXISTING_HOST))), null));
    }

    @Test
    void conflictingHistoricalNodeStatesBlockAllRestoreRpcs() throws Exception {
        JSONObject conflicting = JSON.parseObject(originalState(EXISTING_HOST));
        conflicting.put("originalLinkTarget", "/another/dolphinscheduler-3.4.1");
        assertBackupRestoreFromPhase(DsUpgradePhase.ROLLBACK_RESTORING_NODES, null, null, null,
                new LegacyPrepareEvidence(List.of(prepareEvent(EXISTING_HOST, originalState(EXISTING_HOST)),
                        prepareEvent(EXISTING_HOST, conflicting.toJSONString())), "历史节点回执冲突"));
    }

    @Test
    void historicalReceiptFromAnotherHostCannotUnblockAnyRestoreRpc() throws Exception {
        assertBackupRestoreFromPhase(DsUpgradePhase.ROLLBACK_RESTORING_NODES, null, null, null,
                new LegacyPrepareEvidence(List.of(prepareEvent(ADDED_HOST, originalState(ADDED_HOST))), "历史节点原状证据缺失"));
    }

    @Test
    void oldRoleAlreadyRunningAfterLostStartReceiptIsNotStartedAgain() throws Exception {
        assertBackupRestoreFromPhase(DsUpgradePhase.ROLLBACK_STARTING_OLD, "IN_PROGRESS", ExecResult.success("running"), null);
    }

    @Test
    void oldRoleKnownStoppedAfterFailedStartCanResume() throws Exception {
        assertBackupRestoreFromPhase(DsUpgradePhase.ROLLBACK_STARTING_OLD, "IN_PROGRESS", ExecResult.error("DS_STOP_VERIFIED"), null);
    }

    @Test
    void successfulPrepareWritesTheOriginalStateAndTheHistoryInOneUpdate() {
        DsUpgradeAttemptEntity attempt = attempt();
        attempt.setNodeStateJson("{}");
        DsUpgradeAttemptStore attempts = mock(DsUpgradeAttemptStore.class);
        when(attempts.findByUpgradeId(UPGRADE_ID)).thenReturn(attempt);
        DsUpgradeService service = new DsUpgradeService(attempts, mock(ClusterServiceInstanceService.class),
                mock(ClusterServiceRoleInstanceService.class), mock(ClusterInfoService.class),
                mock(FrameServiceService.class), mock(FrameServiceRoleService.class), mock(ClusterHostService.class),
                mock(WorkerCallAdapter.class), mock(ClusterServiceRoleInstanceWebuisService.class));
        DsUpgradeReply prepared = DsUpgradeReply.newBuilder().setUpgradeId(UPGRADE_ID)
                .setTargetPackageSha256(PACKAGE_SHA).setResult(DsUpgradeResult.NODE_PREPARED)
                .setNodeKind(DsNodeKind.EXISTING).setNodeStateJson(originalState(EXISTING_HOST)).build();

        service.recordOperation(UPGRADE_ID, "PREPARE_NODE", EXISTING_HOST, null, "NODE_PREPARED", prepared);

        ArgumentCaptor<String> state = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> history = ArgumentCaptor.forClass(String.class);
        org.mockito.Mockito.verify(attempts).updateReceipts(eq(UPGRADE_ID), state.capture(), history.capture(),
                anyString(), eq("PREPARE_NODE"), eq("NODE_PREPARED"), eq(""));
        JSONObject node = JSON.parseObject(state.getValue()).getJSONObject(EXISTING_HOST).getJSONObject("_service");
        assertThat(node.getString("PREPARE_NODE")).isEqualTo("NODE_PREPARED");
        assertThat(node.getJSONObject("nodeOriginalState")).isEqualTo(JSON.parseObject(originalState(EXISTING_HOST)));
        assertThat(JSON.parseArray(history.getValue()).getJSONObject(0).getString("operation")).isEqualTo("PREPARE_NODE");

        org.mockito.Mockito.clearInvocations(attempts);
        for (DsUpgradeReply invalid : List.of(
                prepared.toBuilder().setUpgradeId("another-upgrade").build(),
                prepared.toBuilder().setTargetPackageSha256("c".repeat(64)).build(),
                prepared.toBuilder().setNodeKind(DsNodeKind.ADDED).build())) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.recordOperation(
                    UPGRADE_ID, "PREPARE_NODE", EXISTING_HOST, null, "NODE_PREPARED", invalid))
                    .hasMessageContaining("固定尝试不匹配");
        }
        org.mockito.Mockito.verify(attempts, org.mockito.Mockito.never()).updateReceipts(
                anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void completedRollbackRequiresTheSavedConfirmationAndSameReferenceWithoutDispatching() {
        DsUpgradeAttemptEntity attempt = attempt();
        attempt.setPhase(DsUpgradePhase.ROLLED_BACK.name());
        DsUpgradeAttemptStore attempts = mock(DsUpgradeAttemptStore.class);
        when(attempts.findByUpgradeId(UPGRADE_ID)).thenReturn(attempt);
        when(attempts.withRollbackExecutionLock(eq(SERVICE_INSTANCE_ID), any()))
                .thenAnswer(invocation -> ((java.util.function.Supplier<?>) invocation.getArgument(1)).get());
        WorkerCallAdapter worker = mock(WorkerCallAdapter.class);
        DsUpgradeService service = new DsUpgradeService(attempts, mock(ClusterServiceInstanceService.class),
                mock(ClusterServiceRoleInstanceService.class), mock(ClusterInfoService.class),
                mock(FrameServiceService.class), mock(FrameServiceRoleService.class), mock(ClusterHostService.class),
                worker, mock(ClusterServiceRoleInstanceWebuisService.class));

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.confirmBackupRestored(
                CLUSTER_ID, UPGRADE_ID, true, "backup-17", "operator"))
                .hasMessageContaining("第二次确认缺失");
        attempt.setBackupRestoreConfirmedBy("original-operator");
        java.util.Date confirmedAt = new java.util.Date();
        attempt.setBackupRestoreConfirmedTime(confirmedAt);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.confirmBackupRestored(
                CLUSTER_ID, UPGRADE_ID, true, "another-backup", "operator"))
                .hasMessageContaining("同一备份引用");
        service.confirmBackupRestored(CLUSTER_ID, UPGRADE_ID, true, "backup-17", "operator");
        assertThat(attempt.getBackupRestoreConfirmedBy()).isEqualTo("original-operator");
        assertThat(attempt.getBackupRestoreConfirmedTime()).isEqualTo(confirmedAt);
        org.mockito.Mockito.verifyNoInteractions(worker);
    }

    @Test
    void resumedOldRoleStartupStillRejectsTheWrongRestoredSchema() {
        DsUpgradeAttemptEntity attempt = attempt();
        attempt.setPhase(DsUpgradePhase.ROLLBACK_STARTING_OLD.name());
        attempt.setBackupRestoreConfirmedBy("operator");
        attempt.setBackupRestoreConfirmedTime(new java.util.Date());
        DsUpgradeAttemptStore attempts = mock(DsUpgradeAttemptStore.class);
        when(attempts.findByUpgradeId(UPGRADE_ID)).thenReturn(attempt);
        when(attempts.withRollbackExecutionLock(eq(SERVICE_INSTANCE_ID), any()))
                .thenAnswer(invocation -> ((java.util.function.Supplier<?>) invocation.getArgument(1)).get());
        WorkerCallAdapter worker = mock(WorkerCallAdapter.class);
        when(worker.executeDsUpgrade(anyString(), any(), anyLong())).thenReturn(DsUpgradeReply.newBuilder()
                .setUpgradeId(UPGRADE_ID).setResult(DsUpgradeResult.SCHEMA_VERSION_READ)
                .setSchemaVersion("3.4.2").setSchemaFingerprint(FINGERPRINT).build());
        DsUpgradeService service = spy(new DsUpgradeService(attempts, mock(ClusterServiceInstanceService.class),
                mock(ClusterServiceRoleInstanceService.class), mock(ClusterInfoService.class),
                mock(FrameServiceService.class), mock(FrameServiceRoleService.class), mock(ClusterHostService.class),
                worker, mock(ClusterServiceRoleInstanceWebuisService.class)));
        ServiceRoleInfo master = role(EXISTING_HOST, "MasterServer", ServiceRoleType.MASTER);
        org.mockito.Mockito.doReturn(List.of(master)).when(service).sourceRoles(attempt);
        org.mockito.Mockito.doReturn(List.of()).when(service).targetRoles(attempt);
        org.mockito.Mockito.doReturn(master).when(service).sourceMaster(attempt);

        try (MockedStatic<ServiceLifecycleUtils> lifecycle = mockStatic(ServiceLifecycleUtils.class)) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.confirmBackupRestored(
                    CLUSTER_ID, UPGRADE_ID, true, "backup-17", "operator"))
                    .hasMessageContaining("旧库最终读回不匹配");
            lifecycle.verifyNoInteractions();
        }
        org.mockito.Mockito.verify(attempts).transition(eq(UPGRADE_ID), eq(DsUpgradePhase.ROLLBACK_STARTING_OLD),
                eq(DsUpgradePhase.ROLLBACK_STARTING_OLD), eq("ROLLBACK_SCHEMA_READBACK"), eq("INDETERMINATE"), anyString());
    }

    @Test
    void oldRoleUnknownAfterLostStartReceiptCannotBeStartedAgain() throws Exception {
        assertBackupRestoreFromPhase(DsUpgradePhase.ROLLBACK_STARTING_OLD, "IN_PROGRESS", ExecResult.error("unavailable"), null);
    }

    @Test
    void rollbackStartsOldRolesInAscendingSortOrder() throws Exception {
        DsUpgradeAttemptEntity attempt = attempt();
        attempt.setPhase(DsUpgradePhase.ROLLBACK_STARTING_OLD.name());
        attempt.setBackupRestoreConfirmedBy("operator");
        attempt.setBackupRestoreConfirmedTime(new java.util.Date());
        DsUpgradeAttemptStore attempts = mock(DsUpgradeAttemptStore.class);
        when(attempts.findByUpgradeId(UPGRADE_ID)).thenReturn(attempt);
        when(attempts.withRollbackExecutionLock(eq(SERVICE_INSTANCE_ID), any()))
                .thenAnswer(invocation -> ((java.util.function.Supplier<?>) invocation.getArgument(1)).get());
        WorkerCallAdapter worker = mock(WorkerCallAdapter.class);
        when(worker.executeDsUpgrade(eq(EXISTING_HOST), any(), anyLong())).thenReturn(DsUpgradeReply.newBuilder()
                .setUpgradeId(UPGRADE_ID).setResult(DsUpgradeResult.SCHEMA_VERSION_READ)
                .setSchemaVersion("3.4.1").setSchemaFingerprint(FINGERPRINT).build());
        DsUpgradeService service = spy(new DsUpgradeService(attempts, mock(ClusterServiceInstanceService.class),
                mock(ClusterServiceRoleInstanceService.class), mock(ClusterInfoService.class),
                mock(FrameServiceService.class), mock(FrameServiceRoleService.class), mock(ClusterHostService.class),
                worker, mock(ClusterServiceRoleInstanceWebuisService.class)));
        ServiceRoleInfo master = role(EXISTING_HOST, "MasterServer", ServiceRoleType.MASTER);
        master.setSortNum(10);
        ServiceRoleInfo workerRole = role("old-worker", "Worker", ServiceRoleType.WORKER);
        workerRole.setSortNum(20);
        org.mockito.Mockito.doReturn(List.of(workerRole, master)).when(service).sourceRoles(attempt);
        org.mockito.Mockito.doReturn(List.of()).when(service).targetRoles(attempt);
        org.mockito.Mockito.doReturn(master).when(service).sourceMaster(attempt);

        List<String> started = new ArrayList<>();
        try (
                MockedStatic<ServiceLifecycleUtils> lifecycle = mockStatic(ServiceLifecycleUtils.class);
                MockedStatic<ServiceCommandUtils> commandUtils = mockStatic(ServiceCommandUtils.class);
                MockedConstruction<ServiceStatusHandler> status = mockConstruction(ServiceStatusHandler.class,
                        (handler, context) -> when(handler.handlerRequest(any())).thenReturn(ExecResult.success("running")))) {
            lifecycle.when(() -> ServiceLifecycleUtils.startService(any(ServiceRoleInfo.class), eq(false)))
                    .thenAnswer(invocation -> {
                        ServiceRoleInfo role = invocation.getArgument(0);
                        started.add(role.getName());
                        return ExecResult.success("started");
                    });
            service.confirmBackupRestored(CLUSTER_ID, UPGRADE_ID, true, "backup-17", "operator");
        }
        assertThat(started).containsExactly("MasterServer", "Worker");
    }

    private void assertBackupRestoreFromPhase(DsUpgradePhase phase) throws Exception {
        assertBackupRestoreFromPhase(phase, null, null, null);
    }

    private void assertBackupRestoreFromPhase(DsUpgradePhase phase, String previousStart,
                                              ExecResult priorStatus, String previousRestore) throws Exception {
        assertBackupRestoreFromPhase(phase, previousStart, priorStatus, previousRestore, null);
    }

    private void assertBackupRestoreFromPhase(DsUpgradePhase phase, String previousStart, ExecResult priorStatus,
                                              String previousRestore, LegacyPrepareEvidence legacy) throws Exception {
        DsUpgradeAttemptEntity attempt = attempt();
        attempt.setPhase(phase.name());
        attempt.setBackupRestoreConfirmedBy("operator");
        attempt.setBackupRestoreConfirmedTime(new java.util.Date());
        JSONObject initialNodes = JSON.parseObject(attempt.getNodeStateJson());
        if (previousStart != null) {
            initialNodes.getJSONObject(EXISTING_HOST).put("MasterServer", new JSONObject(Map.of("ROLLBACK_START_OLD", previousStart)));
        }
        if (previousRestore != null) {
            initialNodes.getJSONObject(EXISTING_HOST).getJSONObject("_service").put("RESTORE_NODE", previousRestore);
        }
        if (legacy != null) {
            initialNodes.getJSONObject(EXISTING_HOST).getJSONObject("_service").remove("nodeOriginalState");
            attempt.setOperationHistoryJson(JSON.toJSONString(legacy.events()));
        }
        attempt.setNodeStateJson(initialNodes.toJSONString());
        DsUpgradeAttemptStore attempts = mock(DsUpgradeAttemptStore.class);
        when(attempts.withRollbackExecutionLock(eq(SERVICE_INSTANCE_ID), any()))
                .thenAnswer(invocation -> ((java.util.function.Supplier<?>) invocation.getArgument(1)).get());
        org.mockito.Mockito.doAnswer(invocation -> {
            ((Runnable) invocation.getArgument(0)).run();
            return null;
        }).when(attempts).rollbackMetadata(any());
        FrameServiceService frameServices = mock(FrameServiceService.class);
        ClusterHostService hosts = mock(ClusterHostService.class);
        ClusterServiceRoleInstanceService roleInstances = mock(ClusterServiceRoleInstanceService.class);
        WorkerCallAdapter workerCalls = mock(WorkerCallAdapter.class);
        when(attempts.findByUpgradeId(UPGRADE_ID)).thenReturn(attempt);
        org.mockito.Mockito.doAnswer(invocation -> {
            attempt.setNodeStateJson(invocation.getArgument(1));
            attempt.setOperationHistoryJson(invocation.getArgument(2));
            return null;
        }).when(attempts).updateReceipts(anyString(), anyString(), anyString(), any(), any(), any(), any());
        org.mockito.Mockito.doAnswer(invocation -> {
            attempt.setPhase(DsUpgradePhase.ROLLBACK_RESTORING_NODES.name());
            return null;
        }).when(attempts).beginBackupRestore(eq(UPGRADE_ID), anyString(), any());
        org.mockito.Mockito.doAnswer(invocation -> {
            attempt.setPhase(((DsUpgradePhase) invocation.getArgument(2)).name());
            return null;
        }).when(attempts).transition(eq(UPGRADE_ID), any(), any(), anyString(), anyString(), anyString());
        org.mockito.Mockito.doAnswer(invocation -> {
            attempt.setPhase(DsUpgradePhase.ROLLED_BACK.name());
            return null;
        }).when(attempts).finishRollback(UPGRADE_ID);
        when(roleInstances.getOneServiceRole("Worker", ADDED_HOST, CLUSTER_ID)).thenReturn(null);
        when(frameServices.getById(1)).thenReturn(frameService(1, "3.4.1", "source-ddl"));
        when(frameServices.getById(2)).thenReturn(frameService(2, "3.4.3", "target-ddl"));
        ClusterHostDO existingHost = new ClusterHostDO();
        existingHost.setHostname(EXISTING_HOST);
        existingHost.setCpuArchitecture("amd64");
        when(hosts.getClusterHostByHostname(EXISTING_HOST)).thenReturn(existingHost);
        ClusterHostDO addedHost = new ClusterHostDO();
        addedHost.setHostname(ADDED_HOST);
        addedHost.setCpuArchitecture("amd64");
        when(hosts.getClusterHostByHostname(ADDED_HOST)).thenReturn(addedHost);

        DsUpgradeService upgrades = spy(new DsUpgradeService(attempts,
                mock(ClusterServiceInstanceService.class), roleInstances, mock(ClusterInfoService.class),
                frameServices, mock(FrameServiceRoleService.class), hosts, workerCalls,
                mock(ClusterServiceRoleInstanceWebuisService.class)));
        ServiceRoleInfo sourceMaster = role(EXISTING_HOST, "MasterServer", ServiceRoleType.MASTER);
        ServiceRoleInfo targetMaster = role(EXISTING_HOST, "MasterServer", ServiceRoleType.MASTER);
        ServiceRoleInfo targetWorker = role(ADDED_HOST, "Worker", ServiceRoleType.WORKER);
        List<ServiceRoleInfo> sources = List.of(sourceMaster);
        List<ServiceRoleInfo> targets = List.of(targetMaster, targetWorker);
        doNothing().when(upgrades).restoreSourceMetadata(attempt, sources);
        org.mockito.Mockito.doReturn(sources).when(upgrades).sourceRoles(attempt);
        org.mockito.Mockito.doReturn(targets).when(upgrades).targetRoles(attempt);
        org.mockito.Mockito.doReturn(sourceMaster).when(upgrades).sourceMaster(attempt);
        when(workerCalls.executeDsUpgrade(anyString(), any(DsUpgradeRequest.class), anyLong()))
                .thenAnswer(invocation -> {
                    String hostname = invocation.getArgument(0);
                    DsUpgradeRequest request = invocation.getArgument(1);
                    if (request.getOperation() == DsUpgradeOperation.RESTORE_NODE) {
                        if (legacy != null) {
                            assertRecoveredOriginalState(attempt);
                        }
                        DsNodeKind kind = request.getNodeKind();
                        return DsUpgradeReply.newBuilder().setUpgradeId(UPGRADE_ID)
                                .setResult(DsUpgradeResult.NODE_RESTORED)
                                .setTargetPackageSha256(PACKAGE_SHA).setNodeKind(kind)
                                .setNodeStateJson(originalState(hostname)).build();
                    }
                    return DsUpgradeReply.newBuilder().setUpgradeId(UPGRADE_ID)
                            .setResult(DsUpgradeResult.SCHEMA_VERSION_READ)
                            .setSchemaVersion("3.4.1").setSchemaFingerprint(FINGERPRINT).build();
                });

        java.util.concurrent.atomic.AtomicInteger statusReads = new java.util.concurrent.atomic.AtomicInteger();
        try (
                MockedStatic<ServiceLifecycleUtils> lifecycle = mockStatic(ServiceLifecycleUtils.class);
                MockedStatic<ServiceCommandUtils> commandUtils = mockStatic(ServiceCommandUtils.class);
                MockedConstruction<ServiceStatusHandler> statusHandlers = mockConstruction(ServiceStatusHandler.class,
                        (handler, context) -> when(handler.handlerRequest(any()))
                                .thenReturn(previousStart != null && statusReads.getAndIncrement() == 0
                                        ? priorStatus
                                        : ExecResult.success("running")))) {
            lifecycle.when(() -> ServiceLifecycleUtils.startService(sourceMaster, false))
                    .thenReturn(ExecResult.success("started"));

            if (legacy != null && legacy.rejection() != null) {
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> upgrades.confirmBackupRestored(
                        CLUSTER_ID, UPGRADE_ID, true, "backup-17", "operator"))
                        .hasMessageContaining(legacy.rejection());
                org.mockito.Mockito.verifyNoInteractions(workerCalls);
                lifecycle.verifyNoInteractions();
                assertThat(attempt.getPhase()).isEqualTo(DsUpgradePhase.ROLLBACK_RESTORING_NODES.name());
                JSONObject master = JSON.parseObject(attempt.getNodeStateJson()).getJSONObject(EXISTING_HOST)
                        .getJSONObject("_service");
                assertThat(master.getJSONObject("nodeOriginalState")).isNull();
                return;
            }
            if (previousStart != null && !priorStatus.isSuccess() && !"DS_STOP_VERIFIED".equals(priorStatus.getExecOut())) {
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> upgrades.confirmBackupRestored(
                        CLUSTER_ID, UPGRADE_ID, true, "backup-17", "operator"))
                        .hasMessageContaining("角色状态未知");
                lifecycle.verify(() -> ServiceLifecycleUtils.startService(any(), org.mockito.ArgumentMatchers.anyBoolean()),
                        org.mockito.Mockito.never());
                assertThat(attempt.getPhase()).isEqualTo(DsUpgradePhase.ROLLBACK_STARTING_OLD.name());
                return;
            }
            upgrades.confirmBackupRestored(CLUSTER_ID, UPGRADE_ID, true, "backup-17", "operator");
            assertThat(attempt.getPhase()).isEqualTo(DsUpgradePhase.ROLLED_BACK.name());

            if (previousStart != null && priorStatus.isSuccess()) {
                lifecycle.verify(() -> ServiceLifecycleUtils.startService(any(), org.mockito.ArgumentMatchers.anyBoolean()),
                        org.mockito.Mockito.never());
            }
            assertThat(statusHandlers.constructed()).hasSize(previousStart != null && !priorStatus.isSuccess() ? 2 : 1);
        }

        ArgumentCaptor<String> hostnames = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<DsUpgradeRequest> requests = ArgumentCaptor.forClass(DsUpgradeRequest.class);
        org.mockito.Mockito.verify(workerCalls, org.mockito.Mockito.times(phase == DsUpgradePhase.ROLLBACK_STARTING_OLD ? 1 : 3))
                .executeDsUpgrade(hostnames.capture(), requests.capture(), eq(60L));
        List<Integer> restoreIndexes = java.util.stream.IntStream.range(0, requests.getAllValues().size())
                .filter(index -> requests.getAllValues().get(index).getOperation() == DsUpgradeOperation.RESTORE_NODE)
                .boxed().toList();
        if (phase == DsUpgradePhase.ROLLBACK_STARTING_OLD) {
            assertThat(restoreIndexes).isEmpty();
            return;
        }
        assertThat(restoreIndexes).containsExactly(0, 1);
        assertThat(hostnames.getAllValues().subList(0, 2)).containsExactly(ADDED_HOST, EXISTING_HOST);
        assertThat(requests.getAllValues().subList(0, 2)).extracting(DsUpgradeRequest::getNodeKind)
                .containsExactly(DsNodeKind.ADDED, DsNodeKind.EXISTING);
        assertThat(requests.getAllValues().get(0).getCurrentInstallDir()).isEmpty();
        assertThat(requests.getAllValues().get(1).getCurrentInstallDir()).isEqualTo("dolphinscheduler-3.4.1");
    }

    private static void assertRecoveredOriginalState(DsUpgradeAttemptEntity attempt) {
        JSONObject master = JSON.parseObject(attempt.getNodeStateJson()).getJSONObject(EXISTING_HOST)
                .getJSONObject("_service");
        assertThat(master.getJSONObject("nodeOriginalState")).isEqualTo(JSON.parseObject(originalState(EXISTING_HOST)));
        assertThat(JSON.parseArray(attempt.getOperationHistoryJson()).stream().map(JSONObject.class::cast)
                .filter(event -> "RECOVER_NODE_ORIGINAL_STATE".equals(event.getString("operation"))).toList())
                .singleElement().satisfies(event -> {
                    assertThat(event.getString("hostname")).isEqualTo(EXISTING_HOST);
                    assertThat(event.getString("result")).isEqualTo("NODE_PREPARED");
                    assertThat(event.getDate("recordedAt")).isNotNull();
                    assertThat(event.getJSONObject("receipt").getString("upgradeId")).isEqualTo(UPGRADE_ID);
                });
    }

    private static JSONObject prepareEvent(String hostname, String state) {
        JSONObject receipt = new JSONObject(Map.of(
                "upgradeId", UPGRADE_ID,
                "targetPackageSha256", PACKAGE_SHA,
                "nodeKind", EXISTING_HOST.equals(hostname) ? "EXISTING" : "ADDED",
                "nodeStateJson", state));
        return new JSONObject(Map.of(
                "operation", "PREPARE_NODE",
                "hostname", hostname,
                "result", "NODE_PREPARED",
                "receipt", receipt));
    }

    private record LegacyPrepareEvidence(List<JSONObject> events, String rejection) {
    }

    private static DsUpgradeAttemptEntity attempt() {
        JSONObject existingState = new JSONObject(Map.of(
                "nodeKind", "EXISTING",
                "currentInstallDir", "dolphinscheduler-3.4.1",
                "targetInstallDir", "dolphinscheduler-3.4.3",
                "stableLink", "ds",
                "targetWasAbsent", true,
                "sourceExisted", true,
                "stableLinkExisted", true,
                "originalLinkTarget", "/opt/dolphinscheduler-3.4.1"));
        JSONObject addedState = new JSONObject(Map.of(
                "nodeKind", "ADDED",
                "currentInstallDir", "",
                "targetInstallDir", "dolphinscheduler-3.4.3",
                "stableLink", "ds",
                "targetWasAbsent", true,
                "sourceExisted", false,
                "stableLinkExisted", false,
                "originalLinkTarget", ""));
        JSONObject plan = new JSONObject();
        plan.put(EXISTING_HOST, new JSONObject(Map.of(
                "nodeKind", "EXISTING",
                "currentInstallDir", "dolphinscheduler-3.4.1",
                "targetInstallDir", "dolphinscheduler-3.4.3",
                "stableLink", "ds")));
        plan.put(ADDED_HOST, new JSONObject(Map.of(
                "nodeKind", "ADDED",
                "targetInstallDir", "dolphinscheduler-3.4.3",
                "stableLink", "ds")));
        JSONObject nodes = new JSONObject();
        nodes.put(EXISTING_HOST, nodeState(existingState));
        nodes.put(ADDED_HOST, nodeState(addedState));

        DsUpgradeAttemptEntity attempt = new DsUpgradeAttemptEntity();
        attempt.setUpgradeId(UPGRADE_ID);
        attempt.setClusterId(CLUSTER_ID);
        attempt.setServiceInstanceId(SERVICE_INSTANCE_ID);
        attempt.setOperationKind("UPGRADE");
        attempt.setPhase(DsUpgradePhase.ROLLBACK_WAIT_BACKUP_RESTORE.name());
        attempt.setSourceFrameServiceId(1);
        attempt.setSourceDdlMd5("source-ddl");
        attempt.setTargetFrameServiceId(2);
        attempt.setTargetDdlMd5("target-ddl");
        attempt.setSourceProgramVersion("3.4.1");
        attempt.setCurrentInstallDir("dolphinscheduler-3.4.1");
        attempt.setSourceSchemaVersion("3.4.1");
        attempt.setTargetProgramVersion("3.4.3");
        attempt.setTargetPackageSha256(PACKAGE_SHA);
        attempt.setSchemaFingerprint(FINGERPRINT);
        attempt.setBackupReference("backup-17");
        attempt.setNodePlanJson(JSON.toJSONString(plan));
        attempt.setNodeStateJson(JSON.toJSONString(nodes));
        attempt.setOperationHistoryJson("[]");
        attempt.setRoleSnapshotJson("{\"source\":[{\"roleName\":\"MasterServer\",\"hostname\":\""
                + EXISTING_HOST + "\"}],\"target\":[{\"roleName\":\"MasterServer\",\"hostname\":\""
                + EXISTING_HOST + "\"},{\"roleName\":\"Worker\",\"hostname\":\"" + ADDED_HOST + "\"}]}");
        return attempt;
    }

    private static JSONObject nodeState(JSONObject originalState) {
        JSONObject service = new JSONObject();
        service.put("PREPARE_NODE", "NODE_PREPARED");
        service.put("nodeOriginalState", originalState);
        JSONObject node = new JSONObject();
        node.put("_service", service);
        return node;
    }

    private static String originalState(String hostname) {
        if (EXISTING_HOST.equals(hostname)) {
            return "{\"nodeKind\":\"EXISTING\",\"currentInstallDir\":\"dolphinscheduler-3.4.1\","
                    + "\"targetInstallDir\":\"dolphinscheduler-3.4.3\",\"stableLink\":\"ds\","
                    + "\"targetWasAbsent\":true,\"sourceExisted\":true,\"stableLinkExisted\":true,"
                    + "\"originalLinkTarget\":\"/opt/dolphinscheduler-3.4.1\"}";
        }
        return "{\"nodeKind\":\"ADDED\",\"currentInstallDir\":\"\","
                + "\"targetInstallDir\":\"dolphinscheduler-3.4.3\",\"stableLink\":\"ds\","
                + "\"targetWasAbsent\":true,\"sourceExisted\":false,\"stableLinkExisted\":false,"
                + "\"originalLinkTarget\":\"\"}";
    }

    private static ServiceRoleInfo role(String hostname, String name, ServiceRoleType type) {
        ServiceRoleInfo role = new ServiceRoleInfo();
        role.setName(name);
        role.setParentName("DS");
        role.setHostname(hostname);
        role.setClusterId(CLUSTER_ID);
        role.setServiceInstanceId(SERVICE_INSTANCE_ID);
        role.setRoleType(type);
        role.setCommandType(CommandType.START_SERVICE);
        return role;
    }

    private static FrameServiceEntity frameService(Integer id, String version, String md5) {
        return new FrameServiceEntity().setId(id).setServiceName("DS").setFrameCode("datacluster-physical")
                .setServiceVersion(version).setServiceJsonMd5(md5)
                .setServiceJson("{\"name\":\"DS\",\"version\":\"" + version
                        + "\",\"roles\":[],\"dependencies\":[],\"schemaUpgrade\":{"
                        + "\"minimumSourceVersion\":\"3.4.0\",\"packageSha256\":\"" + PACKAGE_SHA + "\"}}")
                .setArch("{\"amd64\":{\"packageName\":\"ds-" + version + ".tar.gz\","
                        + "\"decompressPackageName\":\"dolphinscheduler-" + version + "\"}}");
    }
}
