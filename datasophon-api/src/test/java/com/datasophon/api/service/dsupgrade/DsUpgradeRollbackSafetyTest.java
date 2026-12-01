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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.ClusterInfoService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.service.ClusterServiceRoleInstanceWebuisService;
import com.datasophon.api.service.FrameServiceRoleService;
import com.datasophon.api.service.FrameServiceService;
import com.datasophon.api.service.host.ClusterHostService;
import com.datasophon.api.utils.ServiceLifecycleUtils;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.enums.ServiceRoleType;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.dao.entity.DsUpgradeAttemptEntity;
import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.dao.entity.FrameServiceRoleEntity;
import com.datasophon.grpc.api.DsUpgradeOperation;
import com.datasophon.grpc.api.DsUpgradeReply;
import com.datasophon.grpc.api.DsUpgradeResult;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import com.alibaba.fastjson2.JSON;

class DsUpgradeRollbackSafetyTest {

    private static final Integer CLUSTER_ID = 5;
    private static final Integer INSTANCE_ID = 17;
    private static final String UPGRADE_ID = "upgrade-17";
    private static final String FINGERPRINT = "b".repeat(64);
    private static final String PACKAGE_SHA = "a".repeat(64);

    @Test
    void firstConfirmationStopsOnlyTargetRolesWithARecordedStartAndUsesSortedSourceMaster() throws Exception {
        String nodeState = """
                {
                  "z-old-master": {"MasterServer": {"STOP_OLD_ROLE": "DS_STOP_VERIFIED"}},
                  "a-old-master": {"MasterServer": {"STOP_OLD_ROLE": "DS_STOP_VERIFIED"}},
                  "old-worker": {"Worker": {"STOP_OLD_ROLE": "DS_STOP_VERIFIED"}},
                  "new-master": {"MasterServer": {"START_TARGET_ROLE": "IN_PROGRESS"}},
                  "started-worker": {"Worker": {"START_TARGET_ROLE": "SUCCEEDED"}},
                  "unknown-worker": {"Worker": {"START_TARGET_ROLE": "INDETERMINATE"}}
                }
                """;
        Fixture fixture = new Fixture(nodeState, List.of(
                roleIdentity("MasterServer", "new-master"),
                roleIdentity("Worker", "started-worker"),
                roleIdentity("Worker", "unknown-worker"),
                roleIdentity("Worker", "never-started")));
        List<ServiceRoleInfo> stopped = new ArrayList<>();
        fixture.returnSchemaReadback();

        try (MockedStatic<ServiceLifecycleUtils> lifecycle = mockStatic(ServiceLifecycleUtils.class)) {
            lifecycle.when(() -> ServiceLifecycleUtils.stopService(any(ServiceRoleInfo.class)))
                    .thenAnswer(invocation -> {
                        ServiceRoleInfo role = invocation.getArgument(0);
                        stopped.add(role);
                        return ExecResult.success("DS_STOP_VERIFIED");
                    });

            fixture.service.confirmRollbackStop(CLUSTER_ID, UPGRADE_ID, true, "operator");

            assertEquals(List.of("new-master", "started-worker", "unknown-worker"),
                    stopped.stream().map(ServiceRoleInfo::getHostname).toList());
            assertEquals(List.of(CommandType.STOP_SERVICE, CommandType.STOP_SERVICE, CommandType.STOP_SERVICE),
                    stopped.stream().map(ServiceRoleInfo::getCommandType).toList());
            stopped.forEach(role -> {
                assertEquals(UPGRADE_ID, role.getUpgradeId());
                assertEquals(PACKAGE_SHA, role.getExpectedPackageSha256());
            });
        }

        ArgumentCaptor<com.datasophon.grpc.api.DsUpgradeRequest> request =
                ArgumentCaptor.forClass(com.datasophon.grpc.api.DsUpgradeRequest.class);
        verify(fixture.workerCalls).executeDsUpgrade(eq("a-old-master"), request.capture(), eq(60L));
        assertEquals(DsUpgradeOperation.VERIFY_MIGRATION_QUIESCENCE, request.getValue().getOperation());
        org.junit.jupiter.api.Assertions.assertTrue(request.getValue().hasSchemaMutationDispatched());
        org.junit.jupiter.api.Assertions.assertTrue(request.getValue().getSchemaMutationDispatched());
        assertEquals("a-old-master", fixture.service.sourceMaster(fixture.attempt).getHostname());
    }

    @Test
    void firstConfirmationAfterItAlreadyPassedDoesNotStopRolesAgain() {
        Fixture fixture = new Fixture("{}", List.of());
        fixture.attempt.setPhase(DsUpgradePhase.ROLLBACK_WAIT_BACKUP_RESTORE.name());
        fixture.service.confirmRollbackStop(CLUSTER_ID, UPGRADE_ID, true, "operator");
        verify(fixture.attempts, never()).beginRollbackAfterAdmission(any());
        verify(fixture.workerCalls, never()).executeDsUpgrade(any(), any(), anyLong());
    }

    @Test
    void preparedAttemptCannotTriggerRollbackEvenIfThePlanHasAlreadyBeenPinned() {
        Fixture fixture = new Fixture("{}", List.of());
        fixture.attempt.setPhase(DsUpgradePhase.PREPARED.name());

        try (MockedStatic<ServiceLifecycleUtils> lifecycle = mockStatic(ServiceLifecycleUtils.class)) {
            BusinessException exception = assertThrows(BusinessException.class,
                    () -> fixture.service.confirmRollbackStop(CLUSTER_ID, UPGRADE_ID, true, "operator"));
            assertEquals("DS 升级尚未进入可回滚阶段", exception.getMessage());
            lifecycle.verifyNoInteractions();
        }
        verify(fixture.attempts, never()).beginRollbackAfterAdmission(any());
        verify(fixture.workerCalls, never()).executeDsUpgrade(any(), any(), anyLong());
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"{}", "invalid"})
    void unusablePlanRejectsRollbackBeforeChangingStateOrStoppingOldRoles(String nodePlan) {
        Fixture fixture = new Fixture("{}", List.of());
        fixture.attempt.setNodePlanJson(nodePlan);

        try (MockedStatic<ServiceLifecycleUtils> lifecycle = mockStatic(ServiceLifecycleUtils.class)) {
            BusinessException exception = assertThrows(BusinessException.class,
                    () -> fixture.service.confirmRollbackStop(CLUSTER_ID, UPGRADE_ID, true, "operator"));
            assertEquals("DS 固定节点计划缺失或无效，拒绝开始回滚", exception.getMessage());
            lifecycle.verifyNoInteractions();
        }
        verify(fixture.attempts, never()).beginRollbackAfterAdmission(any());
        verify(fixture.workerCalls, never()).executeDsUpgrade(any(), any(), anyLong());
    }

    @Test
    void partiallyFailedMigrationRequiresTheMatchingWorkerReceiptForQuiescence() {
        Fixture fixture = new Fixture("""
                {
                  "a-old-master": {"MasterServer":{"STOP_OLD_ROLE":"DS_STOP_VERIFIED"},
                    "_service":{"MIGRATE_SCHEMA":"INDETERMINATE"}},
                  "z-old-master": {"MasterServer":{"STOP_OLD_ROLE":"DS_STOP_VERIFIED"}},
                  "old-worker": {"Worker":{"STOP_OLD_ROLE":"DS_STOP_VERIFIED"}}
                }
                """, List.of());
        fixture.returnSchemaReadback();
        fixture.service.confirmRollbackStop(CLUSTER_ID, UPGRADE_ID, true, "operator");
        ArgumentCaptor<com.datasophon.grpc.api.DsUpgradeRequest> request =
                ArgumentCaptor.forClass(com.datasophon.grpc.api.DsUpgradeRequest.class);
        verify(fixture.workerCalls).executeDsUpgrade(eq("a-old-master"), request.capture(), eq(60L));
        org.junit.jupiter.api.Assertions.assertTrue(request.getValue().getSchemaMutationDispatched());
        assertEquals(PACKAGE_SHA, request.getValue().getTargetPackageSha256());
        verify(fixture.attempts).finishRollbackStop(eq(UPGRADE_ID), eq("operator"), any(),
                eq("ROLLBACK_STOP_TARGET"), eq("NO_TARGET_START_DISPATCHED"));
        ArgumentCaptor<String> history = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> receipt = ArgumentCaptor.forClass(String.class);
        verify(fixture.attempts).updateReceipts(eq(UPGRADE_ID), any(), history.capture(), receipt.capture(),
                eq("ROLLBACK_INSPECT_SCHEMA"), eq("MIGRATION_QUIESCENT"), eq(""));
        assertEquals("migration exited; schema contains partial migration markers",
                JSON.parseObject(receipt.getValue()).getString("detail"));
        assertEquals("migration exited; schema contains partial migration markers",
                JSON.parseArray(history.getValue()).getJSONObject(0).getJSONObject("receipt").getString("detail"));
    }

    @Test
    void earlyOldStopFailureIsRetriedAndProvedBeforeBackupRestoreConfirmation() throws Exception {
        String nodeState = """
                {
                  "a-old-master": {"MasterServer": {"STOP_OLD_ROLE": "DS_STOP_VERIFIED"}}
                }
                """;
        Fixture fixture = new Fixture(nodeState, List.of());
        List<ServiceRoleInfo> stopped = new ArrayList<>();
        fixture.returnSchemaReadback();

        try (MockedStatic<ServiceLifecycleUtils> lifecycle = mockStatic(ServiceLifecycleUtils.class)) {
            lifecycle.when(() -> ServiceLifecycleUtils.stopService(any(ServiceRoleInfo.class)))
                    .thenAnswer(invocation -> {
                        ServiceRoleInfo role = invocation.getArgument(0);
                        stopped.add(role);
                        return ExecResult.success("DS_STOP_VERIFIED");
                    });

            fixture.service.confirmRollbackStop(CLUSTER_ID, UPGRADE_ID, true, "operator");

            assertEquals(List.of("z-old-master", "old-worker"),
                    stopped.stream().map(ServiceRoleInfo::getHostname).toList());
            stopped.forEach(role -> {
                assertEquals(CommandType.STOP_SERVICE, role.getCommandType());
                assertNull(role.getUpgradeId());
                assertNull(role.getExpectedPackageSha256());
            });
        }

        verify(fixture.workerCalls).executeDsUpgrade(eq("a-old-master"), any(), eq(60L));
        verify(fixture.attempts).finishRollbackStop(eq(UPGRADE_ID), eq("operator"), any(),
                eq("ROLLBACK_STOP_TARGET"), eq("NO_TARGET_START_DISPATCHED"));
    }

    @Test
    void missingOldStopProofAfterMigrationMayHaveRunBlocksManualRestore() throws Exception {
        String nodeState = """
                {
                  "a-old-master": {
                    "_service": {"MIGRATE_SCHEMA": "INDETERMINATE"},
                    "MasterServer": {"STOP_OLD_ROLE": "DS_STOP_VERIFIED"}
                  },
                  "new-master": {"MasterServer": {"START_TARGET_ROLE": "INDETERMINATE"}}
                }
                """;
        Fixture fixture = new Fixture(nodeState,
                List.of(roleIdentity("MasterServer", "new-master")));
        List<ServiceRoleInfo> stopped = new ArrayList<>();

        try (MockedStatic<ServiceLifecycleUtils> lifecycle = mockStatic(ServiceLifecycleUtils.class)) {
            lifecycle.when(() -> ServiceLifecycleUtils.stopService(any(ServiceRoleInfo.class)))
                    .thenAnswer(invocation -> {
                        ServiceRoleInfo role = invocation.getArgument(0);
                        stopped.add(role);
                        return ExecResult.success("DS_STOP_VERIFIED");
                    });

            assertThrows(BusinessException.class,
                    () -> fixture.service.confirmRollbackStop(CLUSTER_ID, UPGRADE_ID, true, "operator"));

            assertEquals(List.of("new-master"), stopped.stream().map(ServiceRoleInfo::getHostname).toList());
        }

        verify(fixture.workerCalls, never()).executeDsUpgrade(any(), any(), anyLong());
        verify(fixture.attempts, never()).finishRollbackStop(any(), any(), any(), any(), any());
    }

    @Test
    void targetStopWithoutExactExitReceiptDoesNotOpenBackupRestoreGate() throws Exception {
        String nodeState = """
                {
                  "z-old-master": {"MasterServer": {"STOP_OLD_ROLE": "DS_STOP_VERIFIED"}},
                  "a-old-master": {"MasterServer": {"STOP_OLD_ROLE": "DS_STOP_VERIFIED"}},
                  "old-worker": {"Worker": {"STOP_OLD_ROLE": "DS_STOP_VERIFIED"}},
                  "new-master": {"MasterServer": {"START_TARGET_ROLE": "SUCCEEDED"}}
                }
                """;
        Fixture fixture = new Fixture(nodeState, List.of(roleIdentity("MasterServer", "new-master")));

        try (MockedStatic<ServiceLifecycleUtils> lifecycle = mockStatic(ServiceLifecycleUtils.class)) {
            lifecycle.when(() -> ServiceLifecycleUtils.stopService(any(ServiceRoleInfo.class)))
                    .thenReturn(ExecResult.success("STOP command accepted"));

            assertThrows(BusinessException.class,
                    () -> fixture.service.confirmRollbackStop(CLUSTER_ID, UPGRADE_ID, true, "operator"));
        }

        verify(fixture.workerCalls, never()).executeDsUpgrade(any(), any(), anyLong());
        verify(fixture.attempts, never()).finishRollbackStop(any(), any(), any(), any(), any());
    }

    private static String roleIdentity(String roleName, String hostname) {
        return "{\"roleName\":\"" + roleName + "\",\"hostname\":\"" + hostname + "\"}";
    }

    private static class Fixture {

        private final DsUpgradeAttemptStore attempts = mock(DsUpgradeAttemptStore.class);
        private final FrameServiceService frameServices = mock(FrameServiceService.class);
        private final FrameServiceRoleService frameServiceRoles = mock(FrameServiceRoleService.class);
        private final WorkerCallAdapter workerCalls = mock(WorkerCallAdapter.class);
        private final DsUpgradeAttemptEntity attempt;
        private final DsUpgradeService service;

        private Fixture(String nodeStateJson, List<String> targetRoles) {
            when(attempts.withRollbackExecutionLock(eq(INSTANCE_ID), any()))
                    .thenAnswer(invocation -> ((java.util.function.Supplier<?>) invocation.getArgument(1)).get());
            attempt = new DsUpgradeAttemptEntity();
            attempt.setUpgradeId(UPGRADE_ID);
            attempt.setClusterId(CLUSTER_ID);
            attempt.setServiceInstanceId(INSTANCE_ID);
            attempt.setOperationKind("UPGRADE");
            attempt.setPhase(DsUpgradePhase.INDETERMINATE.name());
            attempt.setActiveServiceInstanceId(INSTANCE_ID);
            attempt.setSourceFrameServiceId(1);
            attempt.setSourceDdlMd5("source-ddl");
            attempt.setTargetFrameServiceId(2);
            attempt.setTargetDdlMd5("target-ddl");
            attempt.setSourceProgramVersion("3.4.1");
            attempt.setSourceSchemaVersion("3.4.1");
            attempt.setTargetProgramVersion("3.4.3");
            attempt.setTargetPackageSha256(PACKAGE_SHA);
            attempt.setCurrentInstallDir("ds-3.4.1");
            attempt.setSchemaFingerprint(FINGERPRINT);
            attempt.setBackupReference("backup-17");
            attempt.setRoleSnapshotJson("{\"source\":["
                    + roleIdentity("MasterServer", "z-old-master") + ","
                    + roleIdentity("MasterServer", "a-old-master") + ","
                    + roleIdentity("Worker", "old-worker") + "],\"target\":["
                    + String.join(",", targetRoles) + "]}");
            attempt.setNodeStateJson(nodeStateJson);
            attempt.setOperationHistoryJson("[]");
            attempt.setNodePlanJson("""
                    {"a-old-master":{"nodeKind":"EXISTING","currentInstallDir":"ds-3.4.1",\
                    "targetInstallDir":"ds-3.4.3","stableLink":"ds"}}
                    """);

            FrameServiceEntity source = service(1, "3.4.1", "source-ddl");
            FrameServiceEntity target = service(2, "3.4.3", "target-ddl");
            when(frameServices.getById(1)).thenReturn(source);
            when(frameServices.getById(2)).thenReturn(target);
            List<FrameServiceRoleEntity> definitions = List.of(
                    roleDefinition("MasterServer", ServiceRoleType.MASTER),
                    roleDefinition("Worker", ServiceRoleType.WORKER));
            when(frameServiceRoles.getAllServiceRoleList(1)).thenReturn(definitions);
            when(frameServiceRoles.getAllServiceRoleList(2)).thenReturn(definitions);
            when(attempts.findByUpgradeId(UPGRADE_ID)).thenReturn(attempt);

            service = new DsUpgradeService(attempts, mock(ClusterServiceInstanceService.class),
                    mock(ClusterServiceRoleInstanceService.class), mock(ClusterInfoService.class), frameServices,
                    frameServiceRoles, mock(ClusterHostService.class), workerCalls,
                    mock(ClusterServiceRoleInstanceWebuisService.class));
        }

        private void returnSchemaReadback() {
            DsUpgradeReply reply = DsUpgradeReply.newBuilder()
                    .setUpgradeId(UPGRADE_ID)
                    .setResult(DsUpgradeResult.MIGRATION_QUIESCENT)
                    .setTargetPackageSha256(PACKAGE_SHA)
                    .setDetail("migration exited; schema contains partial migration markers")
                    .setSchemaFingerprint(FINGERPRINT)
                    .build();
            when(workerCalls.executeDsUpgrade(eq("a-old-master"), any(), eq(60L))).thenReturn(reply);
        }

        private static FrameServiceEntity service(Integer id, String version, String md5) {
            return new FrameServiceEntity()
                    .setId(id)
                    .setServiceName("DS")
                    .setFrameCode("datacluster-physical")
                    .setServiceVersion(version)
                    .setServiceJson("{\"name\":\"DS\",\"version\":\"" + version
                            + "\",\"roles\":[],\"dependencies\":[]}")
                    .setServiceJsonMd5(md5);
        }

        private static FrameServiceRoleEntity roleDefinition(String roleName, ServiceRoleType roleType) {
            ServiceRoleInfo role = new ServiceRoleInfo();
            role.setName(roleName);
            role.setRoleType(roleType);
            return new FrameServiceRoleEntity()
                    .setServiceRoleName(roleName)
                    .setServiceRoleJson(JSON.toJSONString(role));
        }
    }
}
