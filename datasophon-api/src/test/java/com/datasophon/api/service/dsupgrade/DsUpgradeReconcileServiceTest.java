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

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.master.handler.service.ServiceStatusHandler;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.*;
import com.datasophon.api.service.host.ClusterHostService;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.dao.entity.DsUpgradeAttemptEntity;
import com.datasophon.dao.enums.CommandState;
import com.datasophon.grpc.api.*;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class DsUpgradeReconcileServiceTest {
    @Test
    void beforeDispatchAndAlreadyReconciledNeverContactWorkers() {
        Fixture f = new Fixture(true);
        assertThat(f.reconcile().reconciled()).isTrue();
        verifyNoInteractions(f.worker);
        verify(f.store).finishReconciliation(any(), eq("operator"), any(), eq(java.util.Map.of()));
        reset(f.store);
        f.stubSnapshot(true, true);
        assertThat(f.reconcile().reconciled()).isTrue();
        verify(f.store, never()).finishReconciliation(any(), anyString(), any(), anyMap());
        verifyNoInteractions(f.worker);
    }

    @Test
    void verifiesRevocationSchemaSourceAndNodeBeforeAtomicClosureWithoutReplay() throws Exception {
        Fixture f = new Fixture(false);
        try (var statuses = mockConstruction(ServiceStatusHandler.class, (mock, context) -> when(mock.handlerRequest(any(), any())).thenReturn(ExecResult.error("DS_STOP_VERIFIED")))) {
            var result = f.reconcile();
            assertThat(result.reconciled()).isTrue();
            assertThat(result.checks()).allMatch(check -> check.verified());
            var order = inOrder(f.worker, f.store);
            order.verify(f.worker).executeDsUpgrade(eq("host"), argThat(r -> r.getOperation() == DsUpgradeOperation.REVOKE_COMMAND), eq(30L));
            order.verify(f.worker).executeDsUpgrade(eq("host"), argThat(r -> r.getOperation() == DsUpgradeOperation.VERIFY_MIGRATION_QUIESCENCE), eq(60L));
            order.verify(f.worker).executeDsUpgrade(eq("host"), argThat(r -> r.getOperation() == DsUpgradeOperation.INSPECT_NODE), eq(30L));
            order.verify(f.store).finishReconciliation(any(), eq("operator"), any(), argThat(nodes -> nodes.size() == 1 && nodes.get("host").getResult() == DsUpgradeResult.NODE_PREPARED));
            verifyNoMoreInteractions(f.worker);
            assertThat(statuses.constructed()).hasSize(1);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"revocation", "schema", "node", "source", "commit", "install", "legacy"})
    void uncertaintyRetainsCommandAndAttemptWithVisibleFailedCheck(String failure) throws Exception {
        Fixture f = new Fixture(false);
        if (failure.equals("install")) {
            f.attempt.setOperationKind("INSTALL");
        }
        if (failure.equals("legacy")) {
            when(f.store.reconciliationSnapshot(5, "upgrade", "command")).thenThrow(new BusinessException("历史命令"));
        }
        if (failure.equals("commit")) {
            doThrow(new BusinessException("证据已改变")).when(f.store).finishReconciliation(any(), anyString(), any(), anyMap());
        }
        doAnswer(call -> {
            DsUpgradeRequest r = call.getArgument(1);
            DsUpgradeReply reply = f.reply(r);
            if ((failure.equals("revocation") && r.getOperation() == DsUpgradeOperation.REVOKE_COMMAND)
                    || (failure.equals("schema") && r.getOperation() == DsUpgradeOperation.VERIFY_MIGRATION_QUIESCENCE)
                    || (failure.equals("node") && r.getOperation() == DsUpgradeOperation.INSPECT_NODE)) {
                return reply.toBuilder().setCommandId("wrong-command").build();
            }
            return reply;
        }).when(f.worker).executeDsUpgrade(anyString(), any(), anyLong());
        try (
                var statuses = mockConstruction(ServiceStatusHandler.class,
                        (mock, context) -> when(mock.handlerRequest(any(), any())).thenReturn(failure.equals("source") ? ExecResult.success() : ExecResult.error("DS_STOP_VERIFIED")))) {
            var result = f.reconcile();
            assertThat(result.reconciled()).isFalse();
            assertThat(result.checks()).anyMatch(check -> !check.verified());
            if (!failure.equals("commit")) {
                verify(f.store, never()).finishReconciliation(any(), anyString(), any(), anyMap());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"running", "stopped", "unknown"})
    void awaitingAcceptanceRequiresTargetActuallyRunning(String targetState) throws Exception {
        Fixture f = new Fixture(false);
        f.attempt.setPhase("AWAITING_ACCEPTANCE");
        f.attempt.setNodeStateJson("{\"host\":{\"_service\":{\"MIGRATE_SCHEMA\":\"SCHEMA_MIGRATED\"},\"MasterServer\":{\"START_TARGET_ROLE\":\"SUCCEEDED\"}}}");
        var count = new java.util.concurrent.atomic.AtomicInteger();
        try (var statuses = mockConstruction(ServiceStatusHandler.class, (mock, context) -> {
            boolean source = count.getAndIncrement() == 0;
            when(mock.handlerRequest(any(), any())).thenReturn(source || targetState.equals("stopped")
                    ? ExecResult.error("DS_STOP_VERIFIED")
                    : targetState.equals("running") ? ExecResult.success() : ExecResult.error("unknown"));
        })) {
            assertThat(f.reconcile().reconciled()).isEqualTo(targetState.equals("running"));
            assertThat(statuses.constructed()).hasSize(2);
            if (!targetState.equals("running")) {
                verify(f.store, never()).finishReconciliation(any(), anyString(), any(), anyMap());
            }
        }
    }

    @Test
    void requiresExplicitConfirmationAndClusterIdentityBeforeLockOrRpc() {
        Fixture f = new Fixture(true);
        assertThatThrownBy(() -> f.service.reconcileInterrupted(5, "upgrade", "command", false, "operator")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> f.service.reconcileInterrupted(6, "upgrade", "command", true, "operator")).isInstanceOf(BusinessException.class);
        verify(f.store, never()).withRollbackExecutionLock(anyInt(), any());
        verifyNoInteractions(f.worker);
    }

    @ParameterizedTest
    @ValueSource(strings = {"empty", "nonempty", "wrong-command", "missing", "bad-fingerprint", "unsupported"})
    void installAdmissionAcceptsOnlyExactDedicatedEmptyDatabaseReceipt(String state) {
        Fixture f = new Fixture(true);
        f.attempt.setOperationKind("INSTALL");
        var reply = DsUpgradeReply.newBuilder().setResult(state.equals("nonempty") ? DsUpgradeResult.REJECTED : DsUpgradeResult.SCHEMA_EMPTY)
                .setUpgradeId("upgrade").setCommandId(state.equals("wrong-command") ? "other" : "command")
                .setTargetPackageSha256("a".repeat(64)).setSchemaFingerprint(state.equals("bad-fingerprint") ? "" : "b".repeat(64)).build();
        if (state.equals("unsupported")) {
            when(f.worker.inspectDsInstall(eq("host"), any())).thenThrow(new IllegalStateException("UNIMPLEMENTED"));
        } else {
            when(f.worker.inspectDsInstall(eq("host"), any())).thenReturn(state.equals("missing") ? null : reply);
        }
        if (state.equals("empty")) {
            assertThat(f.service.inspectInstallDatabase(f.attempt, f.role, "command")).isEqualTo("b".repeat(64));
        } else {
            assertThatThrownBy(() -> f.service.inspectInstallDatabase(f.attempt, f.role, "command")).hasMessageContaining("未派发安装");
        }
        verify(f.store).recordInstallPreflight(eq("upgrade"), eq("command"), eq("host"), any());
        verify(f.worker, never()).installServiceRole(anyString(), any());
    }

    private static final class Fixture {
        final DsUpgradeAttemptStore store = mock(DsUpgradeAttemptStore.class);
        final WorkerCallAdapter worker = mock(WorkerCallAdapter.class);
        final DsUpgradeAttemptEntity attempt = new DsUpgradeAttemptEntity();
        final ServiceRoleInfo role = new ServiceRoleInfo();
        final DsUpgradeService service = spy(new DsUpgradeService(store, mock(ClusterServiceInstanceService.class),
                mock(ClusterServiceRoleInstanceService.class), mock(ClusterInfoService.class), mock(FrameServiceService.class),
                mock(FrameServiceRoleService.class), mock(ClusterHostService.class), worker, mock(ClusterServiceRoleInstanceWebuisService.class)));
        Fixture(boolean before) {
            attempt.setUpgradeId("upgrade");
            attempt.setClusterId(5);
            attempt.setServiceInstanceId(17);
            attempt.setCommandId("command");
            attempt.setOperationKind("UPGRADE");
            attempt.setPhase("MIGRATING_SCHEMA");
            attempt.setTargetPackageSha256("a".repeat(64));
            attempt.setCurrentInstallDir("ds-3.4.1");
            attempt.setSourceProgramVersion("3.4.1");
            attempt.setTargetProgramVersion("3.4.3");
            attempt.setSchemaFingerprint("b".repeat(64));
            attempt.setNodeStateJson("{\"host\":{\"_service\":{\"MIGRATE_SCHEMA\":\"IN_PROGRESS\"}}}");
            role.setName("MasterServer");
            role.setHostname("host");
            when(store.findByUpgradeId("upgrade")).thenReturn(attempt);
            when(store.withRollbackExecutionLock(eq(17), any())).thenAnswer(call -> ((java.util.function.Supplier<?>) call.getArgument(1)).get());
            stubSnapshot(before, false);
            doReturn(List.of(role)).when(service).sourceRoles(attempt);
            doReturn(List.of(role)).when(service).targetRoles(attempt);
            doReturn(role).when(service).sourceMaster(attempt);
            doReturn(DsUpgradeRequest.newBuilder().setOperation(DsUpgradeOperation.INSPECT_NODE).build()).when(service).nodeRequest(eq(attempt), eq(DsUpgradeOperation.INSPECT_NODE), eq(role));
            doReturn(true).when(service).nodeReceiptMatches(eq(attempt), eq("host"), eq(DsUpgradeOperation.PREPARE_NODE), any());
            when(worker.executeDsUpgrade(anyString(), any(), anyLong())).thenAnswer(call -> reply(call.getArgument(1)));
        }
        void stubSnapshot(boolean before, boolean already) {
            when(store.findByUpgradeId("upgrade")).thenReturn(attempt);
            when(store.withRollbackExecutionLock(eq(17), any())).thenAnswer(call -> ((java.util.function.Supplier<?>) call.getArgument(1)).get());
            when(store.reconciliationSnapshot(5, "upgrade", "command")).thenReturn(new DsUpgradeAttemptStore.ReconciliationSnapshot(attempt, "command", CommandState.RUNNING, before, already, List.of("host")));
        }
        DsUpgradeReply reply(DsUpgradeRequest request) {
            return DsUpgradeReply.newBuilder().setResult(switch (request.getOperation()) {
                case REVOKE_COMMAND -> DsUpgradeResult.COMMAND_REVOKED_QUIESCENT;
                case VERIFY_MIGRATION_QUIESCENCE -> DsUpgradeResult.MIGRATION_QUIESCENT;
                default -> DsUpgradeResult.NODE_PREPARED;
            }).setUpgradeId("upgrade").setCommandId("command").setTargetPackageSha256("a".repeat(64)).setSchemaFingerprint("b".repeat(64)).setSchemaVersion("3.4.3").build();
        }
        com.datasophon.api.dto.dsupgrade.DsUpgradeReconcileResponse reconcile() {
            return service.reconcileInterrupted(5, "upgrade", "command", true, "operator");
        }
    }
}
