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

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.ClusterInfoService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.service.ClusterServiceRoleInstanceWebuisService;
import com.datasophon.api.service.FrameServiceRoleService;
import com.datasophon.api.service.FrameServiceService;
import com.datasophon.api.service.host.ClusterHostService;
import com.datasophon.dao.entity.DsUpgradeAttemptEntity;
import com.datasophon.grpc.api.DsUpgradeOperation;
import com.datasophon.grpc.api.DsUpgradeReply;
import com.datasophon.grpc.api.DsUpgradeResult;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class DsCommandFenceAdmissionTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void enrollsAllFixedSourceAndTargetHostsBeforePersistingTheProof(boolean operatorStop) {
        Fixture f = new Fixture();
        if (operatorStop) {
            f.attempt.setCommandId("deployment-command");
            f.attempt.setOperatorStopCommandId("command");
            f.attempt.setPhase("STOPPING_OPERATOR");
        }
        f.service.openCommandFence(f.attempt, "command");
        var order = inOrder(f.store, f.worker);
        order.verify(f.store).requireCommandFenceEnrollment("upgrade", "command");
        order.verify(f.worker).executeDsUpgrade(eq("removed-source"), argThat(request -> request.getOperation() == DsUpgradeOperation.OPEN_COMMAND
                && request.getCommandId().equals("command") && request.getUpgradeId().equals("upgrade")
                && request.getClusterId() == 5 && request.getServiceInstanceId() == 17), eq(30L));
        order.verify(f.worker).executeDsUpgrade(eq("target-node"), any(), eq(30L));
        order.verify(f.store).pinCommandFenceReady("upgrade", "command", f.attempt.getNodePlanJson(), List.of("removed-source", "target-node"));
        verify(f.store, times(4)).assertExecutionLockHeld(17);
    }

    @ParameterizedTest
    @ValueSource(strings = {"old-worker", "wrong-command", "wrong-attempt", "wrong-sha", "missing"})
    void rejectsAnyUnsupportedOrMismatchingWorkerBeforePersistingDispatchPermission(String problem) {
        Fixture f = new Fixture();
        DsUpgradeReply.Builder reply = f.ready().toBuilder();
        switch (problem) {
            case "old-worker" -> reply.setResult(DsUpgradeResult.REJECTED);
            case "wrong-command" -> reply.setCommandId("other");
            case "wrong-attempt" -> reply.setUpgradeId("other");
            case "wrong-sha" -> reply.setTargetPackageSha256("b".repeat(64));
            default -> {
            }
        }
        when(f.worker.executeDsUpgrade(eq("target-node"), any(), anyLong())).thenReturn(problem.equals("missing") ? null : reply.build());
        assertThatThrownBy(() -> f.service.openCommandFence(f.attempt, "command"))
                .isInstanceOf(BusinessException.class).hasMessageContaining("target-node");
        verify(f.store, never()).pinCommandFenceReady(anyString(), anyString(), anyString(), anyList());
        verify(f.worker, never()).stopServiceRole(anyString(), any());
    }

    @Test
    void missingPlanAndLegacyEnrollmentDoNotCallWorkers() {
        Fixture f = new Fixture();
        f.attempt.setNodePlanJson("{}");
        assertThatThrownBy(() -> f.service.openCommandFence(f.attempt, "command")).hasMessageContaining("节点计划");
        verifyNoInteractions(f.worker);
        when(f.store.requireCommandFenceEnrollment("upgrade", "command")).thenThrow(new BusinessException("历史命令无登记"));
        assertThatThrownBy(() -> f.service.openCommandFence(f.attempt, "command")).hasMessageContaining("历史命令");
        verifyNoInteractions(f.worker);
    }

    private static final class Fixture {
        final DsUpgradeAttemptStore store = mock(DsUpgradeAttemptStore.class);
        final WorkerCallAdapter worker = mock(WorkerCallAdapter.class);
        final DsUpgradeAttemptEntity attempt = new DsUpgradeAttemptEntity();
        final DsUpgradeService service = new DsUpgradeService(store, mock(ClusterServiceInstanceService.class),
                mock(ClusterServiceRoleInstanceService.class), mock(ClusterInfoService.class), mock(FrameServiceService.class),
                mock(FrameServiceRoleService.class), mock(ClusterHostService.class), worker, mock(ClusterServiceRoleInstanceWebuisService.class));
        Fixture() {
            attempt.setUpgradeId("upgrade");
            attempt.setClusterId(5);
            attempt.setServiceInstanceId(17);
            attempt.setCommandId("command");
            attempt.setPhase("PREPARED");
            attempt.setTargetPackageSha256("a".repeat(64));
            attempt.setNodePlanJson("{\"target-node\":{},\"removed-source\":{}}");
            when(store.requireCommandFenceEnrollment("upgrade", "command")).thenReturn(attempt);
            when(worker.executeDsUpgrade(anyString(), any(), anyLong())).thenReturn(ready());
        }
        DsUpgradeReply ready() {
            return DsUpgradeReply.newBuilder().setResult(DsUpgradeResult.COMMAND_FENCE_READY).setUpgradeId("upgrade")
                    .setCommandId("command").setTargetPackageSha256("a".repeat(64)).build();
        }
    }
}
