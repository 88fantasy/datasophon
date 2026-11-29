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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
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
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.model.ServiceNode;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.DsUpgradeAttemptEntity;

import org.junit.jupiter.api.Test;

class DsUpgradeCommandAdmissionTest {

    private static final Integer INSTANCE_ID = 17;
    private static final String UPGRADE_ID = "upgrade-17";
    private static final String STOP_COMMAND_ID = "stop-17";

    private final DsUpgradeAttemptStore attempts = mock(DsUpgradeAttemptStore.class);
    private final DsUpgradeService service = new DsUpgradeService(
            attempts,
            mock(ClusterServiceInstanceService.class),
            mock(ClusterServiceRoleInstanceService.class),
            mock(ClusterInfoService.class),
            mock(FrameServiceService.class),
            mock(FrameServiceRoleService.class),
            mock(ClusterHostService.class),
            mock(WorkerCallAdapter.class),
            mock(ClusterServiceRoleInstanceWebuisService.class));

    @Test
    void nonDsCommandAdmissionDoesNotConsultUpgradeState() {
        ClusterServiceInstanceEntity instance = instance("HIVE");

        service.assertCommandAdmission(instance, CommandType.RESTART_SERVICE, STOP_COMMAND_ID);

        verify(attempts, never()).lockServiceInstance(INSTANCE_ID);
        verify(attempts, never()).findActive(INSTANCE_ID);
    }

    @Test
    void awaitingAcceptanceStopReservesExactCommandAgainstTargetSnapshot() {
        ClusterServiceInstanceEntity instance = instance("DS");
        when(attempts.lockServiceInstance(INSTANCE_ID)).thenReturn(instance);
        when(attempts.findActive(INSTANCE_ID)).thenReturn(attempt(DsUpgradePhase.AWAITING_ACCEPTANCE,
                STOP_COMMAND_ID));
        when(attempts.hasPendingCommand(INSTANCE_ID)).thenReturn(false);

        service.assertCommandAdmission(instance, CommandType.STOP_SERVICE, STOP_COMMAND_ID);

        verify(attempts).reserveOperatorStop(UPGRADE_ID, INSTANCE_ID, STOP_COMMAND_ID);
    }

    @Test
    void stopIsRejectedDuringUnknownUpgradePhase() {
        ClusterServiceInstanceEntity instance = instance("DS");
        when(attempts.lockServiceInstance(INSTANCE_ID)).thenReturn(instance);
        when(attempts.findActive(INSTANCE_ID)).thenReturn(attempt(DsUpgradePhase.MIGRATING_SCHEMA,
                STOP_COMMAND_ID));

        assertThrows(BusinessException.class,
                () -> service.assertCommandAdmission(instance, CommandType.STOP_SERVICE, STOP_COMMAND_ID));

        verify(attempts, never()).reserveOperatorStop(UPGRADE_ID, INSTANCE_ID, STOP_COMMAND_ID);
    }

    @Test
    void dagDispatchOnlyAcceptsReservedOperatorStopCommand() {
        DsUpgradeAttemptEntity attempt = attempt(DsUpgradePhase.STOPPING_OPERATOR, STOP_COMMAND_ID);
        when(attempts.findActive(INSTANCE_ID)).thenReturn(attempt);

        assertDoesNotThrow(() -> service.assertCommandAllowed(
                INSTANCE_ID, STOP_COMMAND_ID, CommandType.STOP_SERVICE));
        assertThrows(BusinessException.class, () -> service.assertCommandAllowed(
                INSTANCE_ID, "other-stop", CommandType.STOP_SERVICE));
    }

    @Test
    void replayAdmissionDoesNotSortOrQueryUpgradeStateForOtherServices() {
        ServiceNode node = new ServiceNode();
        node.setServiceName("HIVE");
        node.setCommandId("hive-command");
        node.setCommandType(CommandType.RESTART_SERVICE);
        ServiceRoleInfo role = new ServiceRoleInfo();
        role.setServiceInstanceId(INSTANCE_ID);
        node.setMasterRoles(java.util.List.of(role));

        assertDoesNotThrow(() -> service.assertReplayAdmission(node));

        verify(attempts, never()).lockServiceInstance(INSTANCE_ID);
        verify(attempts, never()).findActive(INSTANCE_ID);
    }

    private static ClusterServiceInstanceEntity instance(String serviceName) {
        ClusterServiceInstanceEntity instance = new ClusterServiceInstanceEntity();
        instance.setId(INSTANCE_ID);
        instance.setServiceName(serviceName);
        return instance;
    }

    private static DsUpgradeAttemptEntity attempt(DsUpgradePhase phase, String stopCommandId) {
        DsUpgradeAttemptEntity attempt = new DsUpgradeAttemptEntity();
        attempt.setUpgradeId(UPGRADE_ID);
        attempt.setServiceInstanceId(INSTANCE_ID);
        attempt.setActiveServiceInstanceId(INSTANCE_ID);
        attempt.setOperationKind("UPGRADE");
        attempt.setPhase(phase.name());
        attempt.setOperatorStopCommandId(stopCommandId);
        return attempt;
    }
}
