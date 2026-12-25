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

import static com.datasophon.api.service.upgrade.UpgradeTestFixtures.dsAttempt;
import static com.datasophon.api.service.upgrade.UpgradeTestFixtures.masterNode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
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
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.service.ClusterServiceRoleGroupConfigService;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore.ExecutionLockBusyException;
import com.datasophon.api.service.upgrade.ServiceUpgradePhase;
import com.datasophon.api.utils.ServiceCommandUtils;
import com.datasophon.api.utils.ServiceLifecycleUtils;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.enums.ServiceRoleType;
import com.datasophon.common.model.ServiceNode;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.dao.entity.ClusterServiceRoleGroupConfig;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.grpc.api.ServiceUpgradeOperation;
import com.datasophon.grpc.api.ServiceUpgradeReply;
import com.datasophon.grpc.api.ServiceUpgradeRequest;
import com.datasophon.grpc.api.ServiceUpgradeResult;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;

class DsServiceLifecycleStrategyTest extends UpgradeStrategyFixture {

    private static final String UPGRADE_ID = "ds-upgrade-1";
    private static final String PACKAGE_SHA = "a".repeat(64);
    private static final String FINGERPRINT = "b".repeat(64);

    private final StatefulFullStopUpgradeStrategy strategy = new StatefulFullStopUpgradeStrategy(
            upgrades, admission, attempts, workers, executor, configs);

    @Test
    void supportsBoundDeploymentsAndServicesWithUpgradeLifecycleProtection() {
        when(admission.requiresLifecycleGuard(17)).thenReturn(true);
        ServiceUpgradeAttemptEntity attempt = new ServiceUpgradeAttemptEntity();
        attempt.setUpgradeMode("STATEFUL_FULL_STOP");
        when(admission.findByCommandId(null)).thenReturn(attempt);
        for (CommandType type : List.of(CommandType.INSTALL_SERVICE, CommandType.UPGRADE_SERVICE,
                CommandType.START_SERVICE, CommandType.STOP_SERVICE, CommandType.RESTART_SERVICE,
                CommandType.START_WITH_CONFIG, CommandType.RESTART_WITH_CONFIG)) {
            assertThat(strategy.supports(node("DS", type, role("new-master",
                    "MasterServer", CommandType.INSTALL_SERVICE)))).isTrue();
        }
        assertThat(strategy.supports(node("DS", CommandType.CHECK_STATUS,
                role("new-master", "MasterServer", CommandType.CHECK_STATUS)))).isFalse();
        assertThat(strategy.supports(node("HIVE", CommandType.START_SERVICE,
                role("hive-master", "MasterServer", CommandType.START_SERVICE)))).isTrue();
        when(admission.requiresLifecycleGuard(17)).thenReturn(false);
        assertThat(strategy.supports(node("DS", CommandType.START_SERVICE,
                role("master", "MasterServer", CommandType.START_SERVICE)))).isFalse();
    }

    @Test
    void rejectsRolesOutsideTheCommandInstanceBeforeExecution() {
        ServiceRoleInfo master = role("master", "MasterServer", CommandType.START_SERVICE);
        ServiceRoleInfo foreignWorker = role("worker", "WorkerServer", CommandType.START_SERVICE);
        master.setServiceInstanceId(17);
        foreignWorker.setServiceInstanceId(18);
        ServiceNode node = node("DS", CommandType.START_SERVICE, master);
        node.setWorkerRoles(List.of(foreignWorker));
        node.setCommandId("mixed-instance-command");

        assertThatThrownBy(() -> strategy.execute(node)).isInstanceOf(BusinessException.class)
                .hasMessageContaining("同一个服务实例");
        verify(executor, never()).execute(eq(node), any(Runnable.class));
    }

    @Test
    void cannotDispatchWhenAnotherExecutorOwnsTheInstanceLock() {
        ServiceNode node = node("DS", CommandType.UPGRADE_SERVICE,
                role("master", "MasterServer", CommandType.UPGRADE_SERVICE));
        node.setCommandId("busy-command");
        doThrow(new ExecutionLockBusyException()).when(upgrades)
                .executeWithInstanceLock(eq(17), eq("busy-command"), eq(CommandType.UPGRADE_SERVICE), any(Runnable.class));

        assertThatThrownBy(() -> strategy.execute(node)).isInstanceOf(ExecutionLockBusyException.class);

        verify(upgrades, never()).beginDeployment(anyString());
        verify(workers, never()).executeServiceUpgrade(any(), any(), anyLong());
        verify(executor, never()).execute(eq(node), any(Runnable.class));
    }

    @Test
    void upgradeAttemptMigratesEvenWhenTargetRoleInputSaysInstallAndNeverInitializes() throws Exception {
        stubDeploymentChecks(upgrades, admission);
        runInMockedInstanceLock(upgrades);
        var attempt = dsAttempt(UPGRADE_ID, 17, "UPGRADE");
        attempt.setTargetProgramVersion("3.4.3");
        attempt.setSchemaFingerprint(FINGERPRINT);
        attempt.setTargetPackageSha256(PACKAGE_SHA);
        ServiceRoleInfo oldMaster = role("old-master", "MasterServer", CommandType.STOP_SERVICE);
        ServiceRoleInfo targetMaster = role("new-master", "MasterServer", CommandType.INSTALL_SERVICE);
        ServiceNode node = node("DS", CommandType.UPGRADE_SERVICE, targetMaster);
        node.setCommandId("upgrade-command");
        ServiceUpgradeRequest migration = ServiceUpgradeRequest.newBuilder()
                .setOperation(ServiceUpgradeOperation.MIGRATE_SCHEMA).setUpgradeId(UPGRADE_ID).build();
        when(upgrades.beginDeployment("upgrade-command")).thenReturn(attempt);
        when(admission.sourceMaster(attempt)).thenReturn(oldMaster);
        when(admission.sourceRoles(attempt)).thenReturn(new ArrayList<>(List.of(oldMaster)));
        when(admission.nodeRequest(attempt, ServiceUpgradeOperation.MIGRATE_SCHEMA, oldMaster)).thenReturn(migration);
        when(workers.executeServiceUpgrade("old-master", migration, 900))
                .thenReturn(ServiceUpgradeReply.newBuilder().setUpgradeId(UPGRADE_ID)
                        .setResult(ServiceUpgradeResult.INDETERMINATE).build());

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
        verify(workers).executeServiceUpgrade("old-master", migration, 900);
        verify(admission, never()).nodeRequest(eq(attempt), eq(ServiceUpgradeOperation.INITIALIZE_SCHEMA), any());
        // 仅停旧角色前的配置预检；迁移失败后未进入安装阶段
        verify(executor, times(1)).prepareRoleInfoWithoutConfig(any());
        verify(workers, never()).executeServiceUpgrade(eq("new-master"), any(ServiceUpgradeRequest.class), anyLong());
    }

    @Test
    void nonemptyDatabaseAdmissionBlocksEveryInstallAndSchemaSideEffect() {
        stubDeploymentChecks(upgrades, admission);
        runInMockedInstanceLock(upgrades);
        var attempt = dsAttempt(UPGRADE_ID, 17, "INSTALL");
        ServiceNode node = node("DS", CommandType.INSTALL_SERVICE, role("master", "MasterServer", CommandType.INSTALL_SERVICE));
        node.setCommandId("install-command");
        when(upgrades.beginDeployment("install-command")).thenReturn(attempt);
        doThrow(new BusinessException("专用空库核验失败")).when(upgrades).inspectInstallDatabase(eq(attempt), any(), eq("install-command"));
        assertThatThrownBy(() -> strategy.execute(node)).hasMessageContaining("专用空库");
        verifyNoInteractions(workers);
        verify(upgrades, never()).advance(anyString(), any(), any(), anyString());
    }

    @Test
    void ordinaryDsStartClearsUpgradeOwnershipBeforeDefaultRoleExecution() throws Exception {
        stubDeploymentChecks(upgrades, admission);
        runInMockedInstanceLock(upgrades);
        ServiceRoleInfo role = role("new-master", "MasterServer", CommandType.START_SERVICE);
        role.setUpgradeId(UPGRADE_ID);
        role.setExpectedPackageSha256(PACKAGE_SHA);
        ServiceNode node = node("DS", CommandType.START_SERVICE, role);
        node.setCommandId("start-command");

        strategy.execute(node);

        assertThat(role.getUpgradeId()).isNull();
        assertThat(role.getExpectedPackageSha256()).isNull();
        verify(executor).execute(eq(node), any(Runnable.class));
    }

    @Test
    void reservedOperatorStopPreservesOwnershipAndClosesReservationAfterDefaultExecution() throws Exception {
        stubDeploymentChecks(upgrades, admission);
        runInMockedInstanceLock(upgrades);
        ServiceRoleInfo role = role("new-master", "MasterServer", CommandType.STOP_SERVICE);
        role.setServiceInstanceId(17);
        role.setUpgradeId(UPGRADE_ID);
        role.setExpectedPackageSha256(PACKAGE_SHA);
        ServiceNode node = node("DS", CommandType.STOP_SERVICE, role);
        node.setCommandId("reserved-stop");
        when(admission.operatorStopAttempt(17, "reserved-stop")).thenReturn(new ServiceUpgradeAttemptEntity());

        try (var commandUtils = mockStatic(ServiceCommandUtils.class)) {
            strategy.execute(node);
        }

        assertThat(role.getUpgradeId()).isEqualTo(UPGRADE_ID);
        assertThat(role.getExpectedPackageSha256()).isEqualTo(PACKAGE_SHA);
        verify(executor).execute(eq(node), any(Runnable.class), eq(true));
        verify(admission).finishOperatorStop(17, "reserved-stop");
    }

    @ParameterizedTest(name = "operator stop succeeds = {0}")
    @ValueSource(booleans = {true, false})
    void operatorStopPersistsTheOutcomeBeforeCompletingTheHostCommand(boolean success) throws Exception {
        stubDeploymentChecks(upgrades, admission);
        runInMockedInstanceLock(upgrades);
        ServiceRoleExecutor stopExecutor = org.mockito.Mockito.spy(new ServiceRoleExecutor(
                mock(com.datasophon.api.service.cmd.ClusterServiceCommandHostCommandService.class),
                mock(com.datasophon.api.service.ClusterServiceRoleInstanceService.class),
                mock(ClusterServiceRoleGroupConfigService.class)));
        org.mockito.Mockito.doNothing().when(stopExecutor).prepareRoleInfo(any());
        var stopStrategy = new StatefulFullStopUpgradeStrategy(upgrades, admission, attempts, workers, stopExecutor, configs);
        ServiceRoleInfo role = role("master", "MasterServer", CommandType.STOP_SERVICE);
        role.setRoleType(ServiceRoleType.MASTER);
        role.setHostCommandId("stop-host-command");
        role.setUpgradeId(UPGRADE_ID);
        ServiceNode node = node("DS", CommandType.STOP_SERVICE, role);
        node.setCommandId("reserved-stop");
        ServiceUpgradeAttemptEntity attempt = new ServiceUpgradeAttemptEntity();
        attempt.setUpgradeId(UPGRADE_ID);
        attempt.setCommandId("original-upgrade");
        attempt.setPhase(ServiceUpgradePhase.STOPPING_OPERATOR.name());
        when(admission.findByCommandId("original-upgrade")).thenReturn(attempt);
        when(admission.operatorStopAttempt(17, "reserved-stop")).thenReturn(attempt);
        java.util.concurrent.atomic.AtomicBoolean fenceReady = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();
        doAnswer(inv -> {
            fenceReady.set(true);
            return null;
        }).when(admission).openCommandFence(attempt, "reserved-stop");
        doAnswer(inv -> {
            closed.set(true);
            return null;
        }).when(admission).finishOperatorStop(17, "reserved-stop");
        doAnswer(inv -> {
            closed.set(true);
            return null;
        }).when(attempts)
                .stopWithFailure(eq(UPGRADE_ID), eq(true), eq("DEPLOYMENT"), anyString());
        try (
                var lifecycle = mockStatic(ServiceLifecycleUtils.class);
                var commandUtils = mockStatic(ServiceCommandUtils.class)) {
            lifecycle.when(() -> ServiceLifecycleUtils.stopService(role)).thenAnswer(inv -> {
                assertThat(fenceReady).as("停止角色前必须完成围栏握手").isTrue();
                return success ? ExecResult.success("DS_STOP_VERIFIED") : ExecResult.error("stop outcome unknown");
            });
            commandUtils.when(() -> ServiceCommandUtils.handleCommandResult("stop-host-command", true, "success"))
                    .thenAnswer(inv -> {
                        assertThat(closed).as("停止台账必须先于主机命令完成").isTrue();
                        return null;
                    });
            if (success) {
                stopStrategy.execute(node);
                commandUtils.verify(() -> ServiceCommandUtils.handleCommandResult("stop-host-command", true, "success"));
            } else {
                assertThatThrownBy(() -> stopStrategy.execute(node)).isInstanceOf(BusinessException.class)
                        .hasMessageContaining("待验收停止失败");
                assertThat(closed).isTrue();
                commandUtils.verify(() -> ServiceCommandUtils.handleCommandResult(any(), any(), anyString()), never());
                verify(admission, never()).finishOperatorStop(anyInt(), anyString());
            }
        }
    }

    private static ServiceNode node(String serviceName, CommandType commandType, ServiceRoleInfo role) {
        return masterNode(serviceName, commandType, null, role);
    }

    @Test
    void targetConfigPreflightUsesEachPinnedRoleGroupWithoutGeneratingOldConfig() {
        stubDeploymentChecks(upgrades, admission);
        runInMockedInstanceLock(upgrades);
        ServiceUpgradeAttemptEntity attempt = new ServiceUpgradeAttemptEntity();
        attempt.setUpgradeId(UPGRADE_ID);
        attempt.setServiceInstanceId(17);
        attempt.setServiceName("GENERIC");
        attempt.setOperationKind("UPGRADE");
        attempt.setRoleSnapshotJson("""
                {"source":[{"roleGroupId":11,"roleName":"MasterServer","hostname":"master"},
                           {"roleGroupId":12,"roleName":"WorkerServer","hostname":"worker"}],"target":[]}
                """);
        ClusterServiceRoleGroupConfig masterConfig = new ClusterServiceRoleGroupConfig();
        ClusterServiceRoleGroupConfig workerConfig = new ClusterServiceRoleGroupConfig();
        masterConfig.setRoleGroupId(11);
        workerConfig.setRoleGroupId(12);
        when(configs.getConfigByRoleGroupId(11)).thenReturn(masterConfig);
        when(configs.getConfigByRoleGroupId(12)).thenReturn(workerConfig);
        when(upgrades.beginDeployment("groups")).thenReturn(attempt);
        doThrow(new BusinessException("围栏检查终止测试")).when(admission).openCommandFence(attempt, "groups");
        ServiceNode node = node("GENERIC", CommandType.UPGRADE_SERVICE, role("master", "MasterServer", CommandType.UPGRADE_SERVICE));
        node.setWorkerRoles(List.of(role("worker", "WorkerServer", CommandType.UPGRADE_SERVICE)));
        node.setCommandId("groups");
        assertThatThrownBy(() -> strategy.execute(node)).hasMessageContaining("围栏检查");
        verify(admission).targetConfigFileMap(attempt, masterConfig);
        verify(admission).targetConfigFileMap(attempt, workerConfig);
        verify(executor, never()).prepareRoleInfo(any());
        verify(admission, never()).sourceRoles(any());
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
        stubDeploymentChecks(upgrades, admission);
        runInMockedInstanceLock(upgrades);
        var attempt = dsAttempt(UPGRADE_ID, 17, "UPGRADE");
        when(upgrades.beginDeployment("command")).thenReturn(attempt);
        doThrow(new BusinessException("Worker 不支持撤销协议")).when(admission).openCommandFence(attempt, "command");
        ServiceRoleInfo role = new ServiceRoleInfo();
        role.setName("MasterServer");
        role.setServiceInstanceId(17);
        var node = masterNode("DS", CommandType.UPGRADE_SERVICE, "command", role);
        assertThatThrownBy(() -> strategy.execute(node)).hasMessageContaining("不支持撤销协议");
        verify(upgrades, never()).verifySourceBeforeMutation(any());
        verify(upgrades, never()).advance(anyString(), any(), any(), anyString());
        verify(executor).prepareRoleInfoWithoutConfig(role);
        verifyNoMoreInteractions(executor);
        verifyNoInteractions(workers);
    }

    @Test
    void installFenceFailureBeforeReadyKeepsTheOriginalErrorAndDoesNotFailTheAttempt() {
        stubDeploymentChecks(upgrades, admission);
        runInMockedInstanceLock(upgrades);
        var attempt = dsAttempt(UPGRADE_ID, 17, "INSTALL");
        attempt.setPhase(ServiceUpgradePhase.PREPARED.name());
        attempt.setCommandId("install-command");
        when(upgrades.beginDeployment("install-command")).thenReturn(attempt);
        when(admission.findByCommandId("install-command")).thenReturn(attempt);
        doThrow(new StatusRuntimeException(Status.UNIMPLEMENTED.withDescription("upgrade worker required")))
                .when(admission).openCommandFence(attempt, "install-command");
        ServiceNode node = node("DS", CommandType.INSTALL_SERVICE,
                role("master", "MasterServer", CommandType.INSTALL_SERVICE));
        node.setCommandId("install-command");

        assertThatThrownBy(() -> strategy.execute(node)).hasMessageContaining("UNIMPLEMENTED");

        verify(attempts, never()).stopWithFailure(anyString(), anyBoolean(), anyString(), anyString());
        verify(upgrades, never()).advance(anyString(), any(), any(), anyString());
    }
}
