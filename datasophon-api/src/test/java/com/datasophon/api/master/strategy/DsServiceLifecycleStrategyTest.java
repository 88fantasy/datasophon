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

package com.datasophon.api.master.strategy;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.ClusterServiceRoleGroupConfigService;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore.ExecutionLockBusyException;
import com.datasophon.api.service.upgrade.ServiceUpgradePhase;
import com.datasophon.api.service.upgrade.ServiceUpgradeService;
import com.datasophon.api.utils.ServiceCommandUtils;
import com.datasophon.api.utils.ServiceLifecycleUtils;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.model.ServiceNode;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.grpc.api.DsUpgradeOperation;
import com.datasophon.grpc.api.DsUpgradeReply;
import com.datasophon.grpc.api.DsUpgradeRequest;
import com.datasophon.grpc.api.DsUpgradeResult;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

class DsServiceLifecycleStrategyTest {

    private static final String UPGRADE_ID = "ds-upgrade-1";
    private static final String PACKAGE_SHA = "a".repeat(64);
    private static final String FINGERPRINT = "b".repeat(64);

    @Test
    void supportsOnlyFrozenDsLifecycleCommands() {
        StatefulFullStopUpgradeStrategy strategy = new StatefulFullStopUpgradeStrategy(
                mock(ServiceUpgradeService.class), mock(WorkerCallAdapter.class), mock(ServiceRoleExecutor.class),
                mock(ClusterServiceRoleGroupConfigService.class));
        for (CommandType type : List.of(CommandType.INSTALL_SERVICE, CommandType.UPGRADE_SERVICE,
                CommandType.START_SERVICE, CommandType.STOP_SERVICE, CommandType.RESTART_SERVICE,
                CommandType.START_WITH_CONFIG, CommandType.RESTART_WITH_CONFIG)) {
            org.assertj.core.api.Assertions.assertThat(strategy.supports(node("DS", type, role("new-master",
                    "MasterServer", CommandType.INSTALL_SERVICE)))).isTrue();
        }
        org.assertj.core.api.Assertions.assertThat(strategy.supports(node("DS", CommandType.CHECK_STATUS,
                role("new-master", "MasterServer", CommandType.CHECK_STATUS)))).isFalse();
        org.assertj.core.api.Assertions.assertThat(strategy.supports(node("HIVE", CommandType.START_SERVICE,
                role("hive-master", "MasterServer", CommandType.START_SERVICE)))).isFalse();
    }

    @Test
    void rejectsRolesOutsideTheCommandInstanceBeforeExecution() {
        ServiceUpgradeService upgrades = mock(ServiceUpgradeService.class);
        ServiceRoleExecutor roleExecutor = mock(ServiceRoleExecutor.class);
        StatefulFullStopUpgradeStrategy strategy = new StatefulFullStopUpgradeStrategy(
                upgrades, mock(WorkerCallAdapter.class), roleExecutor, mock(ClusterServiceRoleGroupConfigService.class));
        ServiceRoleInfo master = role("master", "MasterServer", CommandType.START_SERVICE);
        ServiceRoleInfo foreignWorker = role("worker", "WorkerServer", CommandType.START_SERVICE);
        master.setServiceInstanceId(17);
        foreignWorker.setServiceInstanceId(18);
        ServiceNode node = node("DS", CommandType.START_SERVICE, master);
        node.setWorkerRoles(List.of(foreignWorker));
        node.setCommandId("mixed-instance-command");

        assertThatThrownBy(() -> strategy.execute(node)).isInstanceOf(BusinessException.class)
                .hasMessageContaining("同一个服务实例");
        verify(roleExecutor, never()).execute(eq(node), any(Runnable.class));
    }

    @Test
    void cannotDispatchWhenAnotherExecutorOwnsTheInstanceLock() {
        ServiceUpgradeService upgrades = mock(ServiceUpgradeService.class);
        WorkerCallAdapter worker = mock(WorkerCallAdapter.class);
        ServiceRoleExecutor roleExecutor = mock(ServiceRoleExecutor.class);
        StatefulFullStopUpgradeStrategy strategy = new StatefulFullStopUpgradeStrategy(
                upgrades, worker, roleExecutor, mock(ClusterServiceRoleGroupConfigService.class));
        ServiceNode node = node("DS", CommandType.UPGRADE_SERVICE,
                role("master", "MasterServer", CommandType.UPGRADE_SERVICE));
        node.setCommandId("busy-command");
        doThrow(new ExecutionLockBusyException()).when(upgrades)
                .executeWithInstanceLock(eq(17), eq("busy-command"), eq(CommandType.UPGRADE_SERVICE), any(Runnable.class));

        assertThatThrownBy(() -> strategy.execute(node)).isInstanceOf(ExecutionLockBusyException.class);

        verify(upgrades, never()).beginDeployment(anyString());
        verify(worker, never()).executeDsUpgrade(any(), any(), anyLong());
        verify(roleExecutor, never()).execute(eq(node), any(Runnable.class));
    }

    @Test
    void upgradeAttemptMigratesEvenWhenTargetRoleInputSaysInstallAndNeverInitializes() throws Exception {
        ServiceUpgradeService upgrades = mock(ServiceUpgradeService.class);
        runInMockedInstanceLock(upgrades);
        WorkerCallAdapter workerCalls = mock(WorkerCallAdapter.class);
        ServiceRoleExecutor roleExecutor = mock(ServiceRoleExecutor.class);
        StatefulFullStopUpgradeStrategy strategy = new StatefulFullStopUpgradeStrategy(upgrades, workerCalls, roleExecutor,
                mock(ClusterServiceRoleGroupConfigService.class));
        ServiceUpgradeAttemptEntity attempt = new ServiceUpgradeAttemptEntity();
        attempt.setUpgradeId(UPGRADE_ID);
        attempt.setServiceInstanceId(17);
        attempt.setServiceName("DS");
        attempt.setUpgradeMode("STATEFUL_FULL_STOP");
        attempt.setOperationKind("UPGRADE");
        attempt.setTargetProgramVersion("3.4.3");
        attempt.setSchemaFingerprint(FINGERPRINT);
        attempt.setTargetPackageSha256(PACKAGE_SHA);
        ServiceRoleInfo oldMaster = role("old-master", "MasterServer", CommandType.STOP_SERVICE);
        ServiceRoleInfo targetMaster = role("new-master", "MasterServer", CommandType.INSTALL_SERVICE);
        ServiceNode node = node("DS", CommandType.UPGRADE_SERVICE, targetMaster);
        node.setCommandId("upgrade-command");
        DsUpgradeRequest migration = DsUpgradeRequest.newBuilder()
                .setOperation(DsUpgradeOperation.MIGRATE_SCHEMA).setUpgradeId(UPGRADE_ID).build();
        when(upgrades.beginDeployment("upgrade-command")).thenReturn(attempt);
        when(upgrades.sourceMaster(attempt)).thenReturn(oldMaster);
        when(upgrades.sourceRoles(attempt)).thenReturn(new ArrayList<>(List.of(oldMaster)));
        when(upgrades.nodeRequest(attempt, DsUpgradeOperation.MIGRATE_SCHEMA, oldMaster)).thenReturn(migration);
        when(workerCalls.executeDsUpgrade("old-master", migration, 900))
                .thenReturn(DsUpgradeReply.newBuilder().setUpgradeId(UPGRADE_ID)
                        .setResult(DsUpgradeResult.INDETERMINATE).build());

        try (
                var lifecycle = mockStatic(ServiceLifecycleUtils.class);
                var commandUtils = mockStatic(ServiceCommandUtils.class)) {
            lifecycle.when(() -> ServiceLifecycleUtils.stopService(oldMaster))
                    .thenReturn(ExecResult.success("DS_STOP_VERIFIED"));

            assertThatThrownBy(() -> strategy.execute(node))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("阻断后续阶段");
        }

        verify(upgrades).advance(UPGRADE_ID, ServiceUpgradePhase.STOPPING_OLD_ROLES,
                ServiceUpgradePhase.MIGRATING_SCHEMA, "MIGRATE_SCHEMA");
        verify(workerCalls).executeDsUpgrade("old-master", migration, 900);
        verify(upgrades, never()).nodeRequest(eq(attempt), eq(DsUpgradeOperation.INITIALIZE_SCHEMA), any());
        // 仅停旧角色前的配置预检；迁移失败后未进入安装阶段
        verify(roleExecutor, times(1)).prepareRoleInfo(any());
        verify(workerCalls, never()).executeDsUpgrade(eq("new-master"), any(DsUpgradeRequest.class), anyLong());
    }

    @Test
    void nonemptyDatabaseAdmissionBlocksEveryInstallAndSchemaSideEffect() {
        ServiceUpgradeService upgrades = mock(ServiceUpgradeService.class);
        runInMockedInstanceLock(upgrades);
        WorkerCallAdapter worker = mock(WorkerCallAdapter.class);
        ServiceRoleExecutor roles = mock(ServiceRoleExecutor.class);
        StatefulFullStopUpgradeStrategy strategy = new StatefulFullStopUpgradeStrategy(upgrades, worker, roles,
                mock(ClusterServiceRoleGroupConfigService.class));
        ServiceUpgradeAttemptEntity attempt = new ServiceUpgradeAttemptEntity();
        attempt.setUpgradeId(UPGRADE_ID);
        attempt.setServiceInstanceId(17);
        attempt.setServiceName("DS");
        attempt.setUpgradeMode("STATEFUL_FULL_STOP");
        attempt.setOperationKind("INSTALL");
        ServiceNode node = node("DS", CommandType.INSTALL_SERVICE, role("master", "MasterServer", CommandType.INSTALL_SERVICE));
        node.setCommandId("install-command");
        when(upgrades.beginDeployment("install-command")).thenReturn(attempt);
        doThrow(new BusinessException("专用空库核验失败")).when(upgrades).inspectInstallDatabase(eq(attempt), any(), eq("install-command"));
        assertThatThrownBy(() -> strategy.execute(node)).hasMessageContaining("专用空库");
        org.mockito.Mockito.verifyNoInteractions(worker);
        verify(upgrades, never()).advance(anyString(), any(), any(), anyString());
    }

    @Test
    void ordinaryDsStartClearsUpgradeOwnershipBeforeDefaultRoleExecution() throws Exception {
        ServiceUpgradeService upgrades = mock(ServiceUpgradeService.class);
        runInMockedInstanceLock(upgrades);
        ServiceRoleExecutor roleExecutor = mock(ServiceRoleExecutor.class);
        StatefulFullStopUpgradeStrategy strategy = new StatefulFullStopUpgradeStrategy(
                upgrades, mock(WorkerCallAdapter.class), roleExecutor, mock(ClusterServiceRoleGroupConfigService.class));
        ServiceRoleInfo role = role("new-master", "MasterServer", CommandType.START_SERVICE);
        role.setUpgradeId(UPGRADE_ID);
        role.setExpectedPackageSha256(PACKAGE_SHA);
        ServiceNode node = node("DS", CommandType.START_SERVICE, role);
        node.setCommandId("start-command");

        strategy.execute(node);

        org.assertj.core.api.Assertions.assertThat(role.getUpgradeId()).isNull();
        org.assertj.core.api.Assertions.assertThat(role.getExpectedPackageSha256()).isNull();
        verify(roleExecutor).execute(eq(node), any(Runnable.class));
    }

    @Test
    void reservedOperatorStopPreservesOwnershipAndClosesReservationAfterDefaultExecution() throws Exception {
        ServiceUpgradeService upgrades = mock(ServiceUpgradeService.class);
        runInMockedInstanceLock(upgrades);
        ServiceRoleExecutor roleExecutor = mock(ServiceRoleExecutor.class);
        StatefulFullStopUpgradeStrategy strategy = new StatefulFullStopUpgradeStrategy(
                upgrades, mock(WorkerCallAdapter.class), roleExecutor, mock(ClusterServiceRoleGroupConfigService.class));
        ServiceRoleInfo role = role("new-master", "MasterServer", CommandType.STOP_SERVICE);
        role.setServiceInstanceId(17);
        role.setUpgradeId(UPGRADE_ID);
        role.setExpectedPackageSha256(PACKAGE_SHA);
        ServiceNode node = node("DS", CommandType.STOP_SERVICE, role);
        node.setCommandId("reserved-stop");
        when(upgrades.operatorStopAttempt(17, "reserved-stop")).thenReturn(new ServiceUpgradeAttemptEntity());

        strategy.execute(node);

        org.assertj.core.api.Assertions.assertThat(role.getUpgradeId()).isEqualTo(UPGRADE_ID);
        org.assertj.core.api.Assertions.assertThat(role.getExpectedPackageSha256()).isEqualTo(PACKAGE_SHA);
        verify(roleExecutor).execute(eq(node), any(Runnable.class));
        verify(upgrades).finishOperatorStop(17, "reserved-stop");
    }

    private static ServiceNode node(String serviceName, CommandType commandType, ServiceRoleInfo role) {
        ServiceNode node = new ServiceNode();
        node.setServiceName(serviceName);
        node.setCommandType(commandType);
        node.setMasterRoles(List.of(role));
        return node;
    }

    private static ServiceRoleInfo role(String hostname, String name, CommandType commandType) {
        ServiceRoleInfo role = new ServiceRoleInfo();
        role.setHostname(hostname);
        role.setName(name);
        role.setServiceInstanceId(17);
        role.setCommandType(commandType);
        return role;
    }

    @Test
    void capabilityFailurePreventsEveryDeploymentSideEffect() {
        ServiceUpgradeService upgrades = mock(ServiceUpgradeService.class);
        runInMockedInstanceLock(upgrades);
        ServiceUpgradeAttemptEntity attempt = new ServiceUpgradeAttemptEntity();
        attempt.setUpgradeId(UPGRADE_ID);
        attempt.setServiceInstanceId(17);
        attempt.setServiceName("DS");
        attempt.setUpgradeMode("STATEFUL_FULL_STOP");
        attempt.setOperationKind("UPGRADE");
        when(upgrades.beginDeployment("command")).thenReturn(attempt);
        doThrow(new BusinessException("Worker 不支持撤销协议")).when(upgrades).openCommandFence(attempt, "command");
        WorkerCallAdapter worker = mock(WorkerCallAdapter.class);
        ServiceRoleExecutor executor = mock(ServiceRoleExecutor.class);
        StatefulFullStopUpgradeStrategy strategy = new StatefulFullStopUpgradeStrategy(
                upgrades, worker, executor, mock(ClusterServiceRoleGroupConfigService.class));
        ServiceRoleInfo role = new ServiceRoleInfo();
        role.setName("MasterServer");
        role.setServiceInstanceId(17);
        ServiceNode node = new ServiceNode();
        node.setServiceName("DS");
        node.setCommandId("command");
        node.setCommandType(CommandType.UPGRADE_SERVICE);
        node.setMasterRoles(List.of(role));
        assertThatThrownBy(() -> strategy.execute(node)).hasMessageContaining("不支持撤销协议");
        verify(upgrades, never()).verifySourceBeforeMutation(any());
        verify(upgrades, never()).advance(anyString(), any(), any(), anyString());
        verify(executor).prepareRoleInfo(role);
        org.mockito.Mockito.verifyNoMoreInteractions(executor);
        org.mockito.Mockito.verifyNoInteractions(worker);
    }

    static void runInMockedInstanceLock(ServiceUpgradeService upgrades) {
        org.mockito.Mockito.doReturn("b".repeat(64)).when(upgrades).inspectInstallDatabase(
                any(ServiceUpgradeAttemptEntity.class), any(ServiceRoleInfo.class), anyString());
        org.mockito.Mockito.doNothing().when(upgrades).openCommandFence(
                any(ServiceUpgradeAttemptEntity.class), anyString());
        doAnswer(invocation -> {
            invocation.getArgument(3, Runnable.class).run();
            return null;
        }).when(upgrades).executeWithInstanceLock(anyInt(), anyString(), any(CommandType.class), any(Runnable.class));
    }
}
