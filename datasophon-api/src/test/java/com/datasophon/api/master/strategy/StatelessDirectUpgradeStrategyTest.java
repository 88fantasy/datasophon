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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.master.handler.service.ServiceConfigureHandler;
import com.datasophon.api.master.handler.service.ServiceStartHandler;
import com.datasophon.api.master.handler.service.ServiceStatusHandler;
import com.datasophon.api.master.handler.service.ServiceUpgradeHandler;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.ClusterServiceRoleGroupConfigService;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.service.ClusterServiceRoleInstanceWebuisService;
import com.datasophon.api.service.upgrade.ServiceRoleStopHelper;
import com.datasophon.api.service.upgrade.ServiceUpgradeAdmissionService;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore;
import com.datasophon.api.service.upgrade.ServiceUpgradePhase;
import com.datasophon.api.service.upgrade.ServiceUpgradeService;
import com.datasophon.api.service.upgrade.UpgradeJson;
import com.datasophon.api.service.upgrade.impl.ServiceUpgradeRecoveryServiceImpl;
import com.datasophon.api.utils.ServiceCommandUtils;
import com.datasophon.api.utils.ServiceConfigUtils;
import com.datasophon.api.utils.ServiceLifecycleUtils;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.enums.ServiceRoleType;
import com.datasophon.common.model.ServiceNode;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.model.ServiceUpgradePolicy;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.grpc.api.ServiceNodeKind;
import com.datasophon.grpc.api.ServiceUpgradeOperation;
import com.datasophon.grpc.api.ServiceUpgradeReply;
import com.datasophon.grpc.api.ServiceUpgradeRequest;
import com.datasophon.grpc.api.ServiceUpgradeResult;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;

/**
 * Verifies {@link StatelessDirectUpgradeStrategy} full lifecycle (manual acceptance vs auto-acceptance)
 * and 1-step stateless rollback sorting old roles ascending by {@code sortNum}.
 */
class StatelessDirectUpgradeStrategyTest {

    static {
        System.setProperty("commonPropertiesLocation", Path.of("..", "conf", "api.properties").toAbsolutePath().toString());
    }

    private static final String UPGRADE_ID = "zk-upgrade-1";
    private static final String COMMAND_ID = "zk-cmd-1";
    private static final String SHA256 = "e".repeat(64);
    private static final String HOST = "zk-node-1";

    @Test
    void targetStartupRejectsTransientSuccessBeforeTheUpgradeCanAdvance() throws Exception {
        ServiceUpgradeAdmissionService admission = mock(ServiceUpgradeAdmissionService.class);
        ServiceUpgradeAttemptStore attempts = mock(ServiceUpgradeAttemptStore.class);
        WorkerCallAdapter workers = mock(WorkerCallAdapter.class);
        ServiceRoleExecutor executor = mock(ServiceRoleExecutor.class);
        ClusterServiceRoleGroupConfigService configs = mock(ClusterServiceRoleGroupConfigService.class);
        var attempt = attempt();
        var target = role("ZkServer", ServiceRoleType.MASTER, 1);
        target.setParentName("ZOOKEEPER");
        var arch = new com.datasophon.common.model.ArchInfo();
        arch.setPackageName("zk-3.8.4.tar.gz");
        arch.setDecompressPackageName("zk-3.8.4");
        target.setArchInfoMap(Map.of("common", arch));
        var hosts = mock(com.datasophon.api.service.host.ClusterHostService.class);
        var host = new com.datasophon.dao.entity.ClusterHostDO();
        host.setCpuArchitecture("x86_64");
        when(hosts.getClusterHostByHostname(any())).thenReturn(host);
        when(workers.startServiceRole(any(), any())).thenReturn(ExecResult.success("script returned success"));
        when(workers.serviceRoleStatus(any(), any())).thenAnswer(call -> {
            com.datasophon.common.command.ServiceRoleOperateCommand command = call.getArgument(1);
            return command.isVerifyStableHealth() ? ExecResult.error("process exited") : ExecResult.success();
        });
        try (var application = mockStatic(com.datasophon.api.load.Application.class)) {
            application.when(() -> com.datasophon.api.load.Application.getBean(WorkerCallAdapter.class)).thenReturn(workers);
            application.when(() -> com.datasophon.api.load.Application.getBean(com.datasophon.api.service.host.ClusterHostService.class)).thenReturn(hosts);
            assertThatThrownBy(() -> UpgradeStrategySupport.startTargetRoles(admission, attempts, executor, configs, attempt, List.of(target)))
                    .isInstanceOf(BusinessException.class).hasMessageContaining("目标角色操作结果不确定");
            verify(attempts).stopWithFailure(UPGRADE_ID, true, "START_TARGET_ROLE", "INDETERMINATE");
            ArgumentCaptor<com.datasophon.common.command.ServiceRoleOperateCommand> sent = ArgumentCaptor.forClass(com.datasophon.common.command.ServiceRoleOperateCommand.class);
            verify(workers).serviceRoleStatus(eq(HOST), sent.capture());
            assertThat(sent.getValue().isVerifyStableHealth()).isTrue();
        }
    }

    @Test
    void executesStatelessUpgradeThroughNodePrepareInstallConfigureStartAndAutoAccept() throws Exception {
        ServiceUpgradeService upgrades = mock(ServiceUpgradeService.class);
        ServiceUpgradeAdmissionService admission = mock(ServiceUpgradeAdmissionService.class);
        ServiceUpgradeAttemptStore attempts = mock(ServiceUpgradeAttemptStore.class);
        WorkerCallAdapter workers = mock(WorkerCallAdapter.class);
        ServiceRoleExecutor executor = mock(ServiceRoleExecutor.class);
        ClusterServiceRoleGroupConfigService configs = mock(ClusterServiceRoleGroupConfigService.class);
        StatelessDirectUpgradeStrategy strategy = new StatelessDirectUpgradeStrategy(upgrades, admission, attempts, workers, executor, configs);

        ServiceUpgradeAttemptEntity attempt = attempt();
        when(admission.findByCommandId(COMMAND_ID)).thenReturn(attempt);
        when(upgrades.beginDeployment(COMMAND_ID)).thenReturn(attempt);
        doAnswer(inv -> {
            inv.getArgument(3, Runnable.class).run();
            return null;
        }).when(upgrades).executeWithInstanceLock(anyInt(), anyString(), any(), any(Runnable.class));

        ServiceRoleInfo oldRole = role("ZkServer", ServiceRoleType.MASTER, 1);
        ServiceRoleInfo targetRole = role("ZkServer", ServiceRoleType.MASTER, 1);
        when(admission.sourceRoles(attempt)).thenReturn(new ArrayList<>(List.of(oldRole)));
        ServiceUpgradePolicy autoAcceptPolicy = new ServiceUpgradePolicy();
        autoAcceptPolicy.setMode(ServiceUpgradePolicy.UpgradeMode.STATELESS_DIRECT);
        autoAcceptPolicy.setRequiresAcceptance(false);
        when(admission.resolveTargetPolicy(attempt)).thenReturn(autoAcceptPolicy);
        java.util.concurrent.atomic.AtomicBoolean accepted = new java.util.concurrent.atomic.AtomicBoolean();
        doAnswer(inv -> {
            accepted.set(true);
            return null;
        }).when(upgrades).finalizeAutoAcceptance(UPGRADE_ID, "admin");

        ServiceUpgradeRequest prepareReq = ServiceUpgradeRequest.newBuilder()
                .setOperation(ServiceUpgradeOperation.PREPARE_NODE)
                .setUpgradeId(UPGRADE_ID)
                .setNodeKind(ServiceNodeKind.EXISTING)
                .build();
        when(admission.nodeRequest(attempt, ServiceUpgradeOperation.PREPARE_NODE, targetRole)).thenReturn(prepareReq);
        when(workers.executeServiceUpgrade(eq(HOST), eq(prepareReq), anyLong()))
                .thenReturn(ServiceUpgradeReply.newBuilder()
                        .setUpgradeId(UPGRADE_ID)
                        .setResult(ServiceUpgradeResult.NODE_PREPARED)
                        .setNodeKind(ServiceNodeKind.EXISTING)
                        .setTargetPackageSha256(SHA256)
                        .setNodeStateJson("{\"nodeKind\":\"EXISTING\"}")
                        .build());
        when(attempts.nodeReceiptMatches(eq(UPGRADE_ID), eq(HOST), eq(ServiceUpgradeOperation.PREPARE_NODE), any()))
                .thenReturn(true);

        ServiceNode node = new ServiceNode();
        node.setServiceName("ZOOKEEPER");
        node.setCommandType(CommandType.UPGRADE_SERVICE);
        node.setCommandId(COMMAND_ID);
        node.setMasterRoles(List.of(targetRole));

        assertThat(strategy.supports(node)).isTrue();

        try (
                MockedStatic<ServiceLifecycleUtils> lifecycle = mockStatic(ServiceLifecycleUtils.class);
                MockedStatic<ServiceCommandUtils> commandUtils = mockStatic(ServiceCommandUtils.class);
                MockedConstruction<ServiceUpgradeHandler> installs = mockConstruction(
                        ServiceUpgradeHandler.class, (h, c) -> when(h.handlerRequest(any())).thenReturn(ExecResult.success("ok")));
                MockedConstruction<ServiceConfigureHandler> configures = mockConstruction(
                        ServiceConfigureHandler.class, (h, c) -> when(h.handlerRequest(any())).thenReturn(ExecResult.success("ok")));
                MockedConstruction<ServiceStartHandler> starts = mockConstruction(
                        ServiceStartHandler.class, (h, c) -> when(h.handlerRequest(any())).thenReturn(ExecResult.success("ok")));
                MockedConstruction<ServiceStatusHandler> statuses = mockConstruction(
                        ServiceStatusHandler.class, (h, c) -> when(h.handlerRequest(any())).thenReturn(ExecResult.success("ok")))) {
            lifecycle.when(() -> ServiceLifecycleUtils.stopService(oldRole)).thenReturn(ExecResult.success(ServiceRoleStopHelper.STOP_VERIFIED));
            commandUtils.when(() -> ServiceCommandUtils.handleCommandResult(targetRole.getHostCommandId(), true, "success"))
                    .thenAnswer(inv -> {
                        assertThat(accepted).as("台账自动验收必须先于主机命令完成").isTrue();
                        return null;
                    });

            strategy.execute(node);

            assertThat(installs.constructed()).hasSize(1);
            assertThat(configures.constructed()).hasSize(1);
            assertThat(starts.constructed()).hasSize(1);
            assertThat(statuses.constructed()).hasSize(1);
            commandUtils.verify(() -> ServiceCommandUtils.handleCommandResult(targetRole.getHostCommandId(), true, "success"));
        }

        verify(upgrades).finalizeAutoAcceptance(UPGRADE_ID, "admin");
        verify(admission, never()).nodeRequest(eq(attempt), eq(ServiceUpgradeOperation.MIGRATE_SCHEMA), any());
        verify(upgrades, never()).finish(eq(UPGRADE_ID), eq(ServiceUpgradePhase.STARTING_TARGET),
                eq(ServiceUpgradePhase.AWAITING_ACCEPTANCE), anyString(), anyString());
    }

    @Test
    void statelessOneStepRollbackRestoresNodesAndStartsOldRolesAscendingBySortNum() throws Exception {
        ServiceUpgradeAttemptStore store = mock(ServiceUpgradeAttemptStore.class);
        ServiceUpgradeAdmissionService admission = mock(ServiceUpgradeAdmissionService.class);
        WorkerCallAdapter workers = mock(WorkerCallAdapter.class);
        ClusterServiceRoleInstanceService roleInstances = mock(ClusterServiceRoleInstanceService.class);
        ClusterServiceRoleInstanceWebuisService roleWebuis = mock(ClusterServiceRoleInstanceWebuisService.class);
        ServiceRoleExecutor roleExecutor = mock(ServiceRoleExecutor.class);
        ServiceUpgradeRecoveryServiceImpl recovery = new ServiceUpgradeRecoveryServiceImpl(
                store, admission, workers, roleInstances, roleWebuis, roleExecutor);

        ServiceUpgradeAttemptEntity attempt = attempt();
        attempt.setPhase(ServiceUpgradePhase.FAILED.name());
        attempt.setNodeStateJson(UpgradeJson.toJson(Map.of(HOST, Map.of("_service", Map.of("PREPARE_NODE", "NODE_PREPARED")))));
        attempt.setNodePlanJson(UpgradeJson.toJson(Map.of(HOST, Map.of(
                "nodeKind", "EXISTING",
                "currentInstallDir", "zk-3.6.3",
                "targetInstallDir", "zk-3.8.4",
                "stableLink", "zookeeper"))));

        attempt.setOperationHistoryJson(UpgradeJson.toJson(List.of(Map.of("operation", "COMMAND_FENCE_V1_READY",
                "protocolVersion", 1, "upgradeId", UPGRADE_ID, "commandId", COMMAND_ID,
                "clusterId", 1, "serviceInstanceId", 33, "hosts", List.of(HOST)),
                Map.of("operation", "INSTALL_TARGET_ROLE", "hostname", HOST))));
        when(store.ensureRecoveryCommandId(UPGRADE_ID)).thenReturn("recovery-command");
        when(admission.requireAttempt(UPGRADE_ID)).thenReturn(attempt);
        when(store.withExecutionLock(eq(33), any())).thenAnswer(inv -> inv.getArgument(1, Supplier.class).get());
        doAnswer(inv -> {
            attempt.setPhase(ServiceUpgradePhase.ROLLBACK_STOPPING_TARGET.name());
            return null;
        }).when(store).beginRollbackAfterAdmission(eq(UPGRADE_ID), any());
        doAnswer(inv -> {
            assertThat(attempt.getPhase()).isEqualTo(inv.getArgument(1, ServiceUpgradePhase.class).name());
            attempt.setPhase(inv.getArgument(2, ServiceUpgradePhase.class).name());
            return null;
        }).when(store).transition(eq(UPGRADE_ID), any(), any(), anyString(), anyString(), anyString());

        ServiceRoleInfo slowWorker = role("WorkerB", ServiceRoleType.WORKER, 20);
        ServiceRoleInfo fastMaster = role("MasterA", ServiceRoleType.MASTER, 10);
        // Supply roles intentionally out of order (sortNum 20 first, then 10) to verify ascending sort.
        when(admission.sourceRoles(attempt)).thenReturn(List.of(slowWorker, fastMaster));
        when(admission.targetRoles(attempt)).thenReturn(List.of(fastMaster, slowWorker));

        ServiceUpgradeRequest restoreReq = ServiceUpgradeRequest.newBuilder()
                .setOperation(ServiceUpgradeOperation.RESTORE_NODE)
                .setUpgradeId(UPGRADE_ID).setCommandId("recovery-command")
                .setNodeKind(ServiceNodeKind.EXISTING)
                .build();
        when(admission.nodeRequest(eq(attempt), eq(ServiceUpgradeOperation.RESTORE_NODE), any())).thenReturn(restoreReq);
        when(workers.executeServiceUpgrade(eq(HOST), eq(restoreReq), anyLong()))
                .thenReturn(ServiceUpgradeReply.newBuilder()
                        .setUpgradeId(UPGRADE_ID)
                        .setResult(ServiceUpgradeResult.NODE_RESTORED)
                        .build());
        when(store.nodeReceiptMatches(eq(UPGRADE_ID), eq(HOST), eq(ServiceUpgradeOperation.RESTORE_NODE), any()))
                .thenReturn(true);

        when(workers.executeServiceUpgrade(eq(HOST), org.mockito.ArgumentMatchers.argThat(r -> r != null
                && r.getOperation() != ServiceUpgradeOperation.RESTORE_NODE), anyLong())).thenAnswer(inv -> {
                    ServiceUpgradeRequest r = inv.getArgument(1);
                    return ServiceUpgradeReply.newBuilder().setUpgradeId(r.getUpgradeId()).setCommandId(r.getCommandId())
                            .setOriginalCommandId(r.getOriginalCommandId()).setTargetPackageSha256(r.getTargetPackageSha256())
                            .setRecoveryStage(r.getRecoveryStage()).setResult(switch (r.getOperation()) {
                                case REVOKE_COMMAND -> ServiceUpgradeResult.COMMAND_REVOKED_QUIESCENT;
                                case CLOSE_RECOVERY -> ServiceUpgradeResult.RECOVERY_CLOSED;
                                default -> ServiceUpgradeResult.RECOVERY_FENCE_READY;
                            }).build();
                });
        List<String> startedOrder = new ArrayList<>();
        AtomicInteger statusCalls = new AtomicInteger();
        try (
                MockedStatic<ServiceLifecycleUtils> lifecycle = mockStatic(ServiceLifecycleUtils.class);
                MockedStatic<ServiceCommandUtils> commandUtils = mockStatic(ServiceCommandUtils.class);
                MockedStatic<ServiceConfigUtils> configUtils = mockStatic(ServiceConfigUtils.class);
                MockedConstruction<ServiceStartHandler> starts = mockConstruction(
                        ServiceStartHandler.class, (h, c) -> when(h.handlerRequest(any())).thenAnswer(inv -> {
                            startedOrder.add(inv.getArgument(0, ServiceRoleInfo.class).getName());
                            return ExecResult.success("started");
                        }));
                MockedConstruction<ServiceStatusHandler> statuses = mockConstruction(
                        ServiceStatusHandler.class, (h, c) -> {
                            when(h.handlerRequest(any(), any(com.datasophon.common.model.DsCommandIdentity.class)))
                                    .thenReturn(ExecResult.error(ServiceRoleStopHelper.STOP_VERIFIED));
                            when(h.handlerRequest(any())).thenAnswer(inv -> statusCalls.incrementAndGet() % 2 == 1
                                    ? ExecResult.error(ServiceRoleStopHelper.STOP_VERIFIED)
                                    : ExecResult.success("ok"));
                        })) {
            lifecycle.when(() -> ServiceLifecycleUtils.stopService(any())).thenReturn(ExecResult.success(ServiceRoleStopHelper.STOP_VERIFIED));

            recovery.rollbackStateless(1, UPGRADE_ID, true, "admin");
        }

        // Verify reverse-sorted stop happened, then ascending-sorted start (MasterA (10) -> WorkerB (20)).
        assertThat(startedOrder).containsExactly("MasterA", "WorkerB");
        verify(store).finishRollback(UPGRADE_ID);
        ArgumentCaptor<String> ops = ArgumentCaptor.forClass(String.class);
        verify(store, org.mockito.Mockito.atLeastOnce()).recordOperation(
                eq(UPGRADE_ID), ops.capture(), eq(HOST), isNull(), anyString(), any());
        assertThat(ops.getAllValues()).contains("RESTORE_NODE");
    }

    @Test
    void targetConfigFailureIsRecordedBeforeOldRolesAreStopped() {
        ServiceUpgradeService upgrades = mock(ServiceUpgradeService.class);
        ServiceUpgradeAdmissionService admission = mock(ServiceUpgradeAdmissionService.class);
        ServiceUpgradeAttemptStore attempts = mock(ServiceUpgradeAttemptStore.class);
        ServiceRoleExecutor executor = mock(ServiceRoleExecutor.class);
        StatelessDirectUpgradeStrategy strategy = new StatelessDirectUpgradeStrategy(
                upgrades, admission, attempts, mock(WorkerCallAdapter.class), executor, mock(ClusterServiceRoleGroupConfigService.class));

        ServiceUpgradeAttemptEntity attempt = attempt();
        when(admission.findByCommandId(COMMAND_ID)).thenReturn(attempt);
        when(upgrades.beginDeployment(COMMAND_ID)).thenReturn(attempt);
        doAnswer(inv -> {
            inv.getArgument(3, Runnable.class).run();
            return null;
        }).when(upgrades).executeWithInstanceLock(anyInt(), anyString(), any(), any(Runnable.class));
        when(admission.targetConfigFileMap(eq(attempt), any()))
                .thenThrow(new BusinessException("目标配置缺少同集群已保存的服务配置"));

        ServiceNode node = new ServiceNode();
        node.setServiceName("ZOOKEEPER");
        node.setCommandType(CommandType.UPGRADE_SERVICE);
        node.setCommandId(COMMAND_ID);
        node.setMasterRoles(List.of(role("ZkServer", ServiceRoleType.MASTER, 1)));

        try (MockedStatic<ServiceLifecycleUtils> lifecycle = mockStatic(ServiceLifecycleUtils.class)) {
            assertThatThrownBy(() -> strategy.execute(node)).isInstanceOf(BusinessException.class);
            lifecycle.verifyNoInteractions();
        }

        verify(admission).restoreTargetRoleGroupCache(attempt);
        verify(attempts, never()).closeRejectedPreflight(any(), any(), anyString(), anyString());
        verify(attempts).retainBeforeDispatchFailure(eq(UPGRADE_ID), eq(COMMAND_ID), anyString());
        verify(admission, never()).openCommandFence(any(), anyString());
        verify(upgrades, never()).advance(UPGRADE_ID, ServiceUpgradePhase.PREPARED,
                ServiceUpgradePhase.STOPPING_OLD_ROLES, "STOP_OLD_ROLES");
        verify(admission, never()).sourceRoles(any());
    }

    @Test
    void unsupportedWorkerProtocolIsRejectedAndUnexpectedFailureAfterStopIsIndeterminate() throws Exception {
        for (boolean unsupported : List.of(true, false)) {
            ServiceUpgradeService upgrades = mock(ServiceUpgradeService.class);
            ServiceUpgradeAdmissionService admission = mock(ServiceUpgradeAdmissionService.class);
            ServiceUpgradeAttemptStore attempts = mock(ServiceUpgradeAttemptStore.class);
            DsServiceLifecycleStrategyTest.runInMockedInstanceLock(upgrades, admission);
            WorkerCallAdapter workers = mock(WorkerCallAdapter.class);
            ServiceUpgradeAttemptEntity attempt = attempt();
            when(upgrades.beginDeployment(COMMAND_ID)).thenReturn(attempt);
            when(admission.findByCommandId(COMMAND_ID)).thenReturn(attempt);
            ServiceRoleInfo oldRole = role("ZkServer", ServiceRoleType.MASTER, 1);
            ServiceRoleInfo targetRole = role("ZkServer", ServiceRoleType.MASTER, 1);
            when(admission.sourceRoles(attempt)).thenReturn(new ArrayList<>(List.of(oldRole)));
            if (unsupported) {
                when(admission.nodeRequest(attempt, ServiceUpgradeOperation.PREPARE_NODE, targetRole))
                        .thenReturn(ServiceUpgradeRequest.getDefaultInstance());
                when(workers.executeServiceUpgrade(eq(HOST), any(), anyLong()))
                        .thenThrow(io.grpc.Status.UNIMPLEMENTED.asRuntimeException());
                doAnswer(inv -> {
                    attempt.setPhase(ServiceUpgradePhase.FAILED.name());
                    return null;
                })
                        .when(attempts).stopWithFailure(UPGRADE_ID, false, "PREPARE_NODE", "UNIMPLEMENTED");
            } else {
                org.mockito.Mockito.doThrow(new IllegalStateException("transition write failed")).when(upgrades)
                        .advance(UPGRADE_ID, ServiceUpgradePhase.STOPPING_OLD_ROLES, ServiceUpgradePhase.PREPARING_NODES, "PREPARE_NODES");
            }
            ServiceNode node = new ServiceNode();
            node.setServiceName("ZOOKEEPER");
            node.setCommandType(CommandType.UPGRADE_SERVICE);
            node.setCommandId(COMMAND_ID);
            node.setMasterRoles(List.of(targetRole));
            StatelessDirectUpgradeStrategy strategy = new StatelessDirectUpgradeStrategy(upgrades, admission, attempts, workers,
                    mock(ServiceRoleExecutor.class), mock(ClusterServiceRoleGroupConfigService.class));
            try (
                    var lifecycle = mockStatic(ServiceLifecycleUtils.class);
                    var commands = mockStatic(ServiceCommandUtils.class)) {
                lifecycle.when(() -> ServiceLifecycleUtils.stopService(oldRole)).thenReturn(ExecResult.success(ServiceRoleStopHelper.STOP_VERIFIED));
                assertThatThrownBy(() -> strategy.execute(node)).hasMessageContaining(unsupported ? "请先升级 Worker" : "transition write failed");
                commands.verify(() -> ServiceCommandUtils.handleCommandResult(any(), eq(true), anyString()), never());
            }
            verify(attempts).stopWithFailure(UPGRADE_ID, !unsupported,
                    unsupported ? "PREPARE_NODE" : "DEPLOYMENT", unsupported ? "UNIMPLEMENTED" : "transition write failed");
            if (unsupported) {
                verify(attempts, never()).stopWithFailure(eq(UPGRADE_ID), eq(true), anyString(), anyString());
            }
        }
    }

    @Test
    void configRenderFailureAfterStoppingOldRolesKeepsTheAttemptIndeterminate() throws Exception {
        ServiceUpgradeService upgrades = mock(ServiceUpgradeService.class);
        ServiceUpgradeAdmissionService admission = mock(ServiceUpgradeAdmissionService.class);
        ServiceUpgradeAttemptStore attempts = mock(ServiceUpgradeAttemptStore.class);
        DsServiceLifecycleStrategyTest.runInMockedInstanceLock(upgrades, admission);
        WorkerCallAdapter workers = mock(WorkerCallAdapter.class);
        ServiceUpgradeAttemptEntity attempt = attempt();
        when(upgrades.beginDeployment(COMMAND_ID)).thenReturn(attempt);
        when(admission.findByCommandId(COMMAND_ID)).thenReturn(attempt);
        when(admission.targetConfigFileMap(eq(attempt), any())).thenReturn(Map.of())
                .thenThrow(new BusinessException("target render failed"));
        doAnswer(inv -> {
            attempt.setPhase(ServiceUpgradePhase.INDETERMINATE.name());
            return null;
        }).when(attempts)
                .stopWithFailure(UPGRADE_ID, true, "INSTALL_TARGET_ROLE", "target render failed");
        ServiceRoleInfo oldRole = role("ZkServer", ServiceRoleType.MASTER, 1);
        ServiceRoleInfo targetRole = role("ZkServer", ServiceRoleType.MASTER, 1);
        when(admission.sourceRoles(attempt)).thenReturn(new ArrayList<>(List.of(oldRole)));
        when(admission.nodeRequest(attempt, ServiceUpgradeOperation.PREPARE_NODE, targetRole)).thenReturn(ServiceUpgradeRequest.getDefaultInstance());
        when(workers.executeServiceUpgrade(eq(HOST), any(), anyLong())).thenReturn(ServiceUpgradeReply.newBuilder()
                .setUpgradeId(UPGRADE_ID).setTargetPackageSha256(SHA256).setResult(ServiceUpgradeResult.NODE_PREPARED).build());
        when(attempts.nodeReceiptMatches(eq(UPGRADE_ID), eq(HOST), eq(ServiceUpgradeOperation.PREPARE_NODE), any())).thenReturn(true);
        ServiceNode node = new ServiceNode();
        node.setServiceName("ZOOKEEPER");
        node.setCommandId(COMMAND_ID);
        node.setCommandType(CommandType.UPGRADE_SERVICE);
        node.setMasterRoles(List.of(targetRole));
        StatelessDirectUpgradeStrategy strategy = new StatelessDirectUpgradeStrategy(upgrades, admission, attempts, workers,
                mock(ServiceRoleExecutor.class), mock(ClusterServiceRoleGroupConfigService.class));
        try (
                var lifecycle = mockStatic(ServiceLifecycleUtils.class);
                var commands = mockStatic(ServiceCommandUtils.class)) {
            lifecycle.when(() -> ServiceLifecycleUtils.stopService(oldRole)).thenReturn(ExecResult.success(ServiceRoleStopHelper.STOP_VERIFIED));
            assertThatThrownBy(() -> strategy.execute(node)).hasMessageContaining("目标角色配置准备失败");
            lifecycle.verify(() -> ServiceLifecycleUtils.stopService(oldRole));
            commands.verify(() -> ServiceCommandUtils.handleCommandResult(any(), eq(true), anyString()), never());
        }
        verify(attempts).stopWithFailure(UPGRADE_ID, true, "INSTALL_TARGET_ROLE", "target render failed");
        assertThat(attempt.getPhase()).isEqualTo(ServiceUpgradePhase.INDETERMINATE.name());
    }

    private static ServiceUpgradeAttemptEntity attempt() {
        ServiceUpgradeAttemptEntity attempt = new ServiceUpgradeAttemptEntity();
        attempt.setUpgradeId(UPGRADE_ID);
        attempt.setClusterId(1);
        attempt.setServiceInstanceId(33);
        attempt.setActiveServiceInstanceId(33);
        attempt.setServiceName("ZOOKEEPER");
        attempt.setUpgradeMode("STATELESS_DIRECT");
        attempt.setOperationKind("UPGRADE");
        attempt.setPhase(ServiceUpgradePhase.PREPARED.name());
        attempt.setCommandId(COMMAND_ID);
        attempt.setTargetPackageSha256(SHA256);
        attempt.setPreparedBy("admin");
        return attempt;
    }

    private static ServiceRoleInfo role(String name, ServiceRoleType type, int sortNum) {
        ServiceRoleInfo role = new ServiceRoleInfo();
        role.setName(name);
        role.setParentName("ZOOKEEPER");
        role.setClusterId(1);
        role.setServiceInstanceId(33);
        role.setHostname(HOST);
        role.setRoleType(type);
        role.setSortNum(sortNum);
        return role;
    }
}
