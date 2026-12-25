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

package com.datasophon.api.service.upgrade;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.datasophon.api.dto.upgrade.ServiceUpgradePrepareRequest;
import com.datasophon.api.dto.upgrade.ServiceUpgradeReconcileResponse;
import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.master.DAGExecutor;
import com.datasophon.api.master.handler.service.ServiceStartHandler;
import com.datasophon.api.master.handler.service.ServiceStatusHandler;
import com.datasophon.api.master.strategy.ServiceRoleExecutor;
import com.datasophon.api.master.strategy.StatefulFullStopUpgradeStrategy;
import com.datasophon.api.master.strategy.StatelessDirectUpgradeStrategy;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.ClusterInfoService;
import com.datasophon.api.service.ClusterServiceInstanceRoleGroupService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.ClusterServiceRoleGroupConfigService;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.service.ClusterServiceRoleInstanceWebuisService;
import com.datasophon.api.service.FrameServiceRoleService;
import com.datasophon.api.service.FrameServiceService;
import com.datasophon.api.service.cmd.ClusterServiceCommandHostCommandService;
import com.datasophon.api.service.cmd.ClusterServiceCommandHostService;
import com.datasophon.api.service.cmd.ClusterServiceCommandService;
import com.datasophon.api.service.dag.DAGService;
import com.datasophon.api.service.host.ClusterHostService;
import com.datasophon.api.service.upgrade.impl.DsMigrationAdapter;
import com.datasophon.api.service.upgrade.impl.ServiceUpgradeAdmissionServiceImpl;
import com.datasophon.api.service.upgrade.impl.ServiceUpgradeAttemptStoreImpl;
import com.datasophon.api.service.upgrade.impl.ServiceUpgradeRecoveryServiceImpl;
import com.datasophon.api.service.upgrade.impl.ServiceUpgradeServiceImpl;
import com.datasophon.api.utils.ServiceCommandUtils;
import com.datasophon.api.utils.ServiceConfigUtils;
import com.datasophon.api.utils.ServiceLifecycleUtils;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.enums.ServiceRoleType;
import com.datasophon.common.model.DsCommandIdentity;
import com.datasophon.common.model.Generators;
import com.datasophon.common.model.ServiceConfig;
import com.datasophon.common.model.ServiceNode;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.model.ServiceUpgradePolicy;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.dao.entity.ClusterInfoEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceRoleGroup;
import com.datasophon.dao.entity.ClusterServiceRoleGroupConfig;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.dao.entity.FrameServiceRoleEntity;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.dao.entity.cmd.ClusterServiceCommandEntity;
import com.datasophon.dao.enums.ClusterArchType;
import com.datasophon.dao.enums.ClusterState;
import com.datasophon.dao.enums.CommandState;
import com.datasophon.dao.enums.NeedRestart;
import com.datasophon.dao.enums.RoleType;
import com.datasophon.dao.enums.ServiceState;
import com.datasophon.dao.mapper.ClusterInfoMapper;
import com.datasophon.dao.mapper.ClusterServiceInstanceMapper;
import com.datasophon.dao.mapper.ClusterServiceInstanceRoleGroupMapper;
import com.datasophon.dao.mapper.ClusterServiceRoleGroupConfigMapper;
import com.datasophon.dao.mapper.ClusterServiceRoleInstanceMapper;
import com.datasophon.dao.mapper.FrameServiceMapper;
import com.datasophon.dao.mapper.ServiceUpgradeAttemptMapper;
import com.datasophon.dao.mapper.cmd.ClusterServiceCommandHostCommandMapper;
import com.datasophon.dao.mapper.cmd.ClusterServiceCommandHostMapper;
import com.datasophon.dao.mapper.cmd.ClusterServiceCommandMapper;
import com.datasophon.grpc.api.ServiceNodeKind;
import com.datasophon.grpc.api.ServiceUpgradeOperation;
import com.datasophon.grpc.api.ServiceUpgradeReply;
import com.datasophon.grpc.api.ServiceUpgradeRequest;
import com.datasophon.grpc.api.ServiceUpgradeResult;

import org.apache.ibatis.jdbc.ScriptRunner;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;

/**
 * Verifies recovery, concurrency,
 * and optimistic CAS invariants directly against H2 {@code t_ddh_service_upgrade_attempt}.
 */
class ServiceUpgradeRecoveryAndConcurrencyTest {

    static {
        System.setProperty("commonPropertiesLocation", Path.of("..", "conf", "api.properties").toAbsolutePath().toString());
    }

    private static final int CLUSTER_ID = 5;
    private static final int INSTANCE_ID = 17;
    private static final int SOURCE_FRAME_ID = 10;
    private static final int TARGET_FRAME_ID = 20;
    private static final String SHA256 = "a".repeat(64);

    @Test
    void acceptanceWithRequiredSchemaRejectsMissingObservationWithoutWriting() throws Exception {
        for (String observed : java.util.Arrays.asList(null, " ", "3.6.3")) {
            try (Fixture f = new Fixture()) {
                var attempt = f.attempt("missing-schema", "UPGRADE", ServiceUpgradePhase.AWAITING_ACCEPTANCE, "cmd", "{}");
                attempt.setObservedSchemaVersion(observed);
                f.mapper.insert(attempt);

                assertThatThrownBy(() -> f.store.withExecutionLock(INSTANCE_ID, () -> {
                    f.store.finalizeAcceptance("missing-schema", "operator", new Date(), true);
                    return null;
                }))
                        .isInstanceOf(BusinessException.class).hasMessageContaining("Schema");
                assertThat(f.instanceMapper.selectById(INSTANCE_ID).getFrameServiceId()).isEqualTo(SOURCE_FRAME_ID);
                assertThat(f.store.findByUpgradeId("missing-schema").getPhase()).isEqualTo("AWAITING_ACCEPTANCE");
            }
        }
    }

    @Test
    void preparedStatefulUpgradeWithoutMigrationCompletesAcceptance() throws Exception {
        try (Fixture f = new Fixture()) {
            var prepared = ServiceUpgradeAdmissionAndConfigPreviewTest.prepareStatefulWithoutMigration();
            // Attach the admitted row to the definitions seeded by the persistence fixture.
            prepared.setSourceFrameServiceId(SOURCE_FRAME_ID);
            prepared.setSourceDdlMd5("source-ddl");
            prepared.setTargetFrameServiceId(TARGET_FRAME_ID);
            prepared.setTargetDdlMd5("target-ddl");
            prepared.setActiveServiceInstanceId(INSTANCE_ID);
            prepared.setPhase(ServiceUpgradePhase.AWAITING_ACCEPTANCE.name());
            prepared.setLockVersion(0);
            prepared.setCreateTime(prepared.getPreparedTime());
            prepared.setUpdateTime(prepared.getPreparedTime());
            f.mapper.insert(prepared);
            var policy = new ServiceUpgradePolicy();
            policy.setMode(ServiceUpgradePolicy.UpgradeMode.STATEFUL_FULL_STOP);
            when(f.admission.resolveTargetPolicy(any())).thenReturn(policy);

            var accepted = f.recovery.accept(CLUSTER_ID, prepared.getUpgradeId(), true, "operator");

            assertThat(accepted.getPhase()).isEqualTo("SUCCEEDED");
            assertThat(accepted.getObservedSchemaVersion()).isNull();
            assertThat(f.instanceMapper.selectById(INSTANCE_ID).getFrameServiceId()).isEqualTo(TARGET_FRAME_ID);
        }
    }

    @Test
    void acceptanceWithoutSchemaMigrationIgnoresHistoricalPreparedVersion() throws Exception {
        for (String observed : java.util.Arrays.asList(null, "3.6.3")) {
            try (Fixture f = new Fixture()) {
                var attempt = f.attempt("no-schema", "UPGRADE", ServiceUpgradePhase.AWAITING_ACCEPTANCE, "cmd", "{}");
                attempt.setObservedSchemaVersion(observed);
                f.mapper.insert(attempt);

                f.store.withExecutionLock(INSTANCE_ID, () -> {
                    f.store.finalizeAcceptance("no-schema", "operator", new Date(), false);
                    return null;
                });

                assertThat(f.instanceMapper.selectById(INSTANCE_ID).getFrameServiceId()).isEqualTo(TARGET_FRAME_ID);
                assertThat(f.store.findByUpgradeId("no-schema").getPhase()).isEqualTo("SUCCEEDED");
            }
        }
    }

    @Test
    void autoAcceptanceRequiresAnOperatorButAllowsTheRunningDeploymentCommand() throws Exception {
        try (Fixture f = new Fixture(true)) {
            var attempt = f.attempt("auto", "UPGRADE", ServiceUpgradePhase.STARTING_TARGET, "cmd", "{}");
            attempt.setMergedConfigJson(UpgradeJson.toJson(Map.of("newFlag", "auto-enabled")));
            f.mapper.insert(attempt);
            f.insertCommand("cmd", CommandType.UPGRADE_SERVICE, CommandState.RUNNING);
            var tx = new TransactionTemplate(new DataSourceTransactionManager(f.db));
            Date acceptedAt = new Date(1700000000123L);
            f.store.withExecutionLock(INSTANCE_ID, () -> {
                assertThatThrownBy(() -> f.store.finalizeAutoAcceptance("auto", " ", acceptedAt))
                        .isInstanceOf(BusinessException.class).hasMessageContaining("可自动验收");
                assertThatThrownBy(() -> f.store.finalizeAcceptance("auto", "operator", acceptedAt, false))
                        .isInstanceOf(BusinessException.class).hasMessageContaining("待验收状态");
                tx.executeWithoutResult(status -> f.store.finalizeAutoAcceptance("auto", "operator", acceptedAt));
                return null;
            });

            var accepted = f.store.findByUpgradeId("auto");
            assertThat(accepted.getPhase()).isEqualTo("SUCCEEDED");
            assertThat(accepted.getActiveServiceInstanceId()).isNull();
            assertThat(accepted.getAcceptedBy()).isEqualTo("operator");
            assertThat(accepted.getAcceptedTime()).isEqualTo(acceptedAt);
            assertThat(accepted.getUpdateTime()).isEqualTo(acceptedAt);
            assertThat(accepted.getLockVersion()).isEqualTo(1);
            assertThat(accepted.getLastOperation()).isEqualTo("AUTO_ACCEPTANCE");
            assertThat(accepted.getLastResult()).isEqualTo("SUCCEEDED");
            assertThat(accepted.getOperationHistoryJson()).isEqualTo(attempt.getOperationHistoryJson());
            assertThat(f.instanceMapper.selectById(INSTANCE_ID).getFrameServiceId()).isEqualTo(TARGET_FRAME_ID);
            assertThat(f.commandMapper.selectById("cmd").getCommandState()).isEqualTo(CommandState.RUNNING);
            assertThat(f.roleGroupConfigMapper.selectList(null)).filteredOn(c -> c.getConfigVersion() == 2)
                    .singleElement().satisfies(c -> assertThat(c.getConfigJson()).contains("live-tick", "auto-enabled"));
        }
    }

    @Test
    void stableRollbackRetainsOccupancyUntilSourcesAreHealthyAndClosesIdempotently() throws Exception {
        try (
                Fixture f = new Fixture();
                var application = mockStatic(com.datasophon.api.load.Application.class);
                var configs = mockStatic(ServiceConfigUtils.class);
                var commands = mockStatic(ServiceCommandUtils.class)) {
            String id = "upg-stable-health";
            var attempt = recoveryAttempt(f, id, ServiceUpgradePhase.ROLLBACK_RESTORING_NODES, "node-a", "node-b");
            attempt.setRecoveryCommandId("cmd-recovery");
            f.mapper.insert(attempt);
            f.insertCommand("cmd-original", CommandType.UPGRADE_SERVICE, CommandState.FAILED);
            var sources = List.of(healthRole("node-a"), healthRole("node-b"));
            stubUntouchedRestore(f, id, sources);
            var hosts = mock(ClusterHostService.class);
            var host = new com.datasophon.dao.entity.ClusterHostDO();
            host.setCpuArchitecture("x86_64");
            when(hosts.getClusterHostByHostname(any())).thenReturn(host);
            application.when(() -> com.datasophon.api.load.Application.getBean(ClusterHostService.class)).thenReturn(hosts);
            application.when(() -> com.datasophon.api.load.Application.getBean(WorkerCallAdapter.class)).thenReturn(f.workers);
            Set<String> running = new java.util.HashSet<>();
            AtomicBoolean healthy = new AtomicBoolean();
            List<Boolean> flags = new ArrayList<>();
            List<ServiceUpgradeOperation> operations = new ArrayList<>();
            when(f.workers.startServiceRole(any(), any())).thenAnswer(call -> {
                running.add(call.getArgument(0));
                return ExecResult.success("script returned success");
            });
            when(f.workers.serviceRoleStatus(any(), any())).thenAnswer(call -> {
                com.datasophon.common.command.ServiceRoleOperateCommand command = call.getArgument(1);
                flags.add(command.isVerifyStableHealth());
                return running.contains(call.getArgument(0)) && (!command.isVerifyStableHealth() || healthy.get())
                        ? ExecResult.success()
                        : ExecResult.error("process did not remain alive");
            });
            AtomicBoolean loseClose = new AtomicBoolean(true);
            doAnswer(call -> {
                ServiceUpgradeRequest request = call.getArgument(1);
                operations.add(request.getOperation());
                if (request.getOperation() == ServiceUpgradeOperation.CLOSE_RECOVERY) {
                    assertThat(healthy).isTrue();
                    assertThat(f.store.findActive(INSTANCE_ID).getPhase()).isEqualTo("ROLLBACK_STARTING_OLD");
                    if ("node-b".equals(call.getArgument(0)) && loseClose.getAndSet(false)) {
                        throw io.grpc.Status.DEADLINE_EXCEEDED.asRuntimeException();
                    }
                }
                return isRecoveryControl(request) ? recoveryProtocolReply(request) : recoveryReply(request, ServiceUpgradeResult.NODE_UNTOUCHED);
            }).when(f.workers).executeServiceUpgrade(any(), any(), anyLong());

            assertThatThrownBy(() -> f.recovery.confirmBackupRestored(CLUSTER_ID, id, true, "backup-17", "admin"))
                    .isInstanceOf(BusinessException.class).hasMessageContaining("回滚启动旧版角色失败");
            assertThat(f.store.findActive(INSTANCE_ID).getPhase()).isEqualTo("ROLLBACK_STARTING_OLD");
            assertThat(operations).doesNotContain(ServiceUpgradeOperation.CLOSE_RECOVERY);
            assertThat(flags).isNotEmpty().containsOnly(true);

            healthy.set(true);
            assertThatThrownBy(() -> f.recovery.confirmBackupRestored(CLUSTER_ID, id, true, "backup-17", "admin"))
                    .isInstanceOf(BusinessException.class);
            assertThat(f.store.findActive(INSTANCE_ID).getPhase()).isEqualTo("ROLLBACK_STARTING_OLD");
            operations.clear();
            flags.clear();
            assertThat(f.recovery.confirmBackupRestored(CLUSTER_ID, id, true, "backup-17", "admin").getPhase()).isEqualTo("ROLLED_BACK");
            assertThat(f.store.findActive(INSTANCE_ID)).isNull();
            assertThat(flags).hasSize(2).containsOnly(true);
            assertThat(operations).containsExactly(ServiceUpgradeOperation.CLOSE_RECOVERY, ServiceUpgradeOperation.CLOSE_RECOVERY);
        }
    }

    private static ServiceRoleInfo healthRole(String hostname) {
        ServiceRoleInfo role = rollbackRole("Collector", hostname, 1);
        role.setParentName("ZOOKEEPER");
        role.setServiceInstanceId(INSTANCE_ID);
        var arch = new com.datasophon.common.model.ArchInfo();
        arch.setPackageName("zk-3.6.3.tar.gz");
        arch.setDecompressPackageName("zk-3.6.3");
        role.setArchInfoMap(Map.of("common", arch));
        return role;
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void acceptanceSeparatesStoppedSourcesFromStableHealthyTargets(boolean sourceRunning) throws Exception {
        try (Fixture f = new Fixture(true); var application = mockStatic(com.datasophon.api.load.Application.class)) {
            String id = "accept-stable-health";
            f.mapper.insert(f.attempt(id, "UPGRADE", ServiceUpgradePhase.AWAITING_ACCEPTANCE, "cmd-accept", nodePlan("node-a")));
            var role = healthRole("node-a");
            when(f.admission.sourceRoles(any())).thenReturn(sourceRunning ? List.of(role) : List.of());
            when(f.admission.targetRoles(any())).thenReturn(sourceRunning ? List.of() : List.of(role));
            var hosts = mock(ClusterHostService.class);
            var host = new com.datasophon.dao.entity.ClusterHostDO();
            host.setCpuArchitecture("x86_64");
            when(hosts.getClusterHostByHostname(any())).thenReturn(host);
            application.when(() -> com.datasophon.api.load.Application.getBean(ClusterHostService.class)).thenReturn(hosts);
            application.when(() -> com.datasophon.api.load.Application.getBean(WorkerCallAdapter.class)).thenReturn(f.workers);
            List<Boolean> flags = new ArrayList<>();
            when(f.workers.serviceRoleStatus(any(), any())).thenAnswer(call -> {
                com.datasophon.common.command.ServiceRoleOperateCommand command = call.getArgument(1);
                flags.add(command.isVerifyStableHealth());
                return command.isVerifyStableHealth() ? ExecResult.error("did not remain healthy") : ExecResult.success("instantaneously running");
            });
            assertThatThrownBy(() -> f.recovery.accept(CLUSTER_ID, id, true, "admin"))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining(sourceRunning ? "旧版本角色仍在运行" : "目标版本角色未健康运行");
            assertThat(flags).containsExactly(!sourceRunning);
            assertThat(f.store.findActive(INSTANCE_ID).getPhase()).isEqualTo("AWAITING_ACCEPTANCE");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void preparedSourceStopRejectsRunningOrUnreachableWorker(boolean unavailable) throws Exception {
        try (Fixture f = new Fixture(); var application = mockStatic(com.datasophon.api.load.Application.class)) {
            String id = "prepared-stop-single-status";
            var attempt = recoveryAttempt(f, id, ServiceUpgradePhase.FAILED, "node-a");
            Map<String, Object> original = Map.of("nodeKind", "EXISTING", "currentInstallDir", "zk-3.6.3",
                    "targetInstallDir", "zk-3.8.4", "stableLink", "zookeeper", "sourceExisted", true,
                    "stableLinkExisted", true, "originalLinkTarget", "zk-3.6.3", "targetWasAbsent", true);
            attempt.setNodeStateJson(UpgradeJson.toJson(Map.of("node-a", Map.of("_service",
                    Map.of("PREPARE_NODE", "NODE_PREPARED", "nodeOriginalState", original)))));
            f.mapper.insert(attempt);
            f.insertCommand("cmd-original", CommandType.UPGRADE_SERVICE, CommandState.FAILED);
            when(f.admission.sourceRoles(any())).thenReturn(List.of(healthRole("node-a")));
            when(f.admission.targetRoles(any())).thenReturn(List.of());
            stubRecoveryNodeRequests(f);
            when(f.workers.executeServiceUpgrade(any(), any(), anyLong())).thenAnswer(call -> {
                ServiceUpgradeRequest request = call.getArgument(1);
                return isRecoveryControl(request) ? recoveryProtocolReply(request)
                        : recoveryReply(request, ServiceUpgradeResult.NODE_PREPARED).toBuilder()
                                .setNodeKind(ServiceNodeKind.EXISTING).setNodeStateJson(UpgradeJson.toJson(original)).build();
            });
            var hosts = mock(ClusterHostService.class);
            var host = new com.datasophon.dao.entity.ClusterHostDO();
            host.setCpuArchitecture("x86_64");
            when(hosts.getClusterHostByHostname(any())).thenReturn(host);
            application.when(() -> com.datasophon.api.load.Application.getBean(ClusterHostService.class)).thenReturn(hosts);
            application.when(() -> com.datasophon.api.load.Application.getBean(WorkerCallAdapter.class)).thenReturn(f.workers);
            List<Boolean> flags = new ArrayList<>();
            when(f.workers.serviceRoleStatus(any(), any())).thenAnswer(call -> {
                com.datasophon.common.command.ServiceRoleOperateCommand command = call.getArgument(1);
                flags.add(command.isVerifyStableHealth());
                return unavailable || command.isVerifyStableHealth() ? ExecResult.error("worker unavailable") : ExecResult.success("still running");
            });
            assertThatThrownBy(() -> f.recovery.confirmRollbackStop(CLUSTER_ID, id, true, "admin"))
                    .isInstanceOf(BusinessException.class).hasMessageContaining("旧版本角色仍在运行");
            assertThat(flags).containsExactly(false);
            assertThat(f.store.findActive(INSTANCE_ID)).isNotNull();
            verify(f.workers, never()).executeServiceUpgrade(any(), org.mockito.ArgumentMatchers.argThat(request -> request.getOperation() == ServiceUpgradeOperation.ADVANCE_RECOVERY), anyLong());
        }
    }

    @Test
    void statelessRollbackPersistsTheFullRecoveryProtocolWithoutSchemaMigration() throws Exception {
        AtomicBoolean running = new AtomicBoolean(false);
        try (
                Fixture f = new Fixture();
                var lifecycle = mockStatic(ServiceLifecycleUtils.class);
                var configs = mockStatic(ServiceConfigUtils.class);
                var commands = mockStatic(ServiceCommandUtils.class);
                var statuses = mockConstruction(ServiceStatusHandler.class,
                        (handler, context) -> when(handler.handlerRequest(any(ServiceRoleInfo.class)))
                                .thenAnswer(inv -> running.get() ? ExecResult.success() : ExecResult.error(ServiceRoleStopHelper.STOP_VERIFIED)));
                var starts = mockConstruction(ServiceStartHandler.class, (handler, context) -> when(handler.handlerRequest(any(ServiceRoleInfo.class))).thenAnswer(inv -> {
                    var role = (ServiceRoleInfo) inv.getArgument(0);
                    assertThat(role.getCommandType()).isEqualTo(CommandType.START_SERVICE);
                    assertThat(role.getUpgradeId()).isNull();
                    assertThat(role.getExpectedPackageSha256()).isNull();
                    assertThat(com.datasophon.api.master.transport.DsCommandDispatchContext.currentForWorker().commandId())
                            .isNotEqualTo("cmd-original");
                    running.set(true);
                    return ExecResult.success();
                }))) {
            String id = "upg-stateless-full-recovery";
            renameService(f, "OTELCOLLECTOR");
            var attempt = recoveryAttempt(f, id, ServiceUpgradePhase.FAILED, "node-1");
            attempt.setServiceName("OTELCOLLECTOR");
            attempt.setUpgradeMode("STATELESS_DIRECT");
            f.mapper.insert(attempt);
            f.insertCommand("cmd-original", CommandType.UPGRADE_SERVICE, CommandState.FAILED);
            renameCommand(f, "cmd-original", "OTELCOLLECTOR");
            var role = rollbackRole("OtelCollector", "node-1", 1);
            when(f.admission.sourceRoles(any())).thenReturn(List.of(role));
            when(f.admission.targetRoles(any())).thenReturn(List.of());
            stubRecoveryNodeRequests(f);
            List<ServiceUpgradeOperation> operations = new ArrayList<>();
            when(f.workers.executeServiceUpgrade(any(), any(), anyLong())).thenAnswer(inv -> {
                ServiceUpgradeRequest r = inv.getArgument(1);
                operations.add(r.getOperation());
                if (r.getOperation() == ServiceUpgradeOperation.CLOSE_RECOVERY) {
                    assertThat(running).isTrue();
                    assertThat(f.store.findActive(INSTANCE_ID).getPhase()).isEqualTo("ROLLBACK_STARTING_OLD");
                }
                if (!isRecoveryControl(r)) {
                    assertThat(r.getOperation()).isEqualTo(ServiceUpgradeOperation.INSPECT_NODE);
                }
                return isRecoveryControl(r) ? recoveryProtocolReply(r) : recoveryReply(r, ServiceUpgradeResult.NODE_UNTOUCHED);
            });
            lifecycle.when(() -> ServiceLifecycleUtils.stopService(any())).thenAnswer(inv -> {
                assertThat(com.datasophon.api.master.transport.DsCommandDispatchContext.currentForWorker().commandId())
                        .isEqualTo(f.store.findActive(INSTANCE_ID).getRecoveryCommandId());
                return ExecResult.success(ServiceRoleStopHelper.STOP_VERIFIED);
            });
            assertThat(f.recovery.rollbackStateless(CLUSTER_ID, id, true, "admin").getPhase()).isEqualTo("ROLLED_BACK");
            assertThat(f.store.findActive(INSTANCE_ID)).isNull();
            assertThat(f.store.findByUpgradeId(id).getRecoveryCommandId()).isNotBlank().isNotEqualTo("cmd-original");
            assertThat(f.commandMapper.selectById("cmd-original").getCommandState()).isEqualTo(CommandState.FAILED);
            assertThat(operations).contains(ServiceUpgradeOperation.OPEN_RECOVERY, ServiceUpgradeOperation.ADVANCE_RECOVERY, ServiceUpgradeOperation.CLOSE_RECOVERY);
            assertThat(operations.getLast()).isEqualTo(ServiceUpgradeOperation.CLOSE_RECOVERY);
            assertThat(starts.constructed()).hasSize(1);
            verify(f.admission, never()).resolveMigrationAdapter(any(), any());
        }
    }

    @Test
    void partialGrantRetryUsesSameIdentityAndCanonicalDigestWithNoRpcInsideStoreTransactions() throws Exception {
        try (Fixture f = new Fixture(true)) {
            var proxy = new org.springframework.aop.framework.ProxyFactory(f.store);
            proxy.addAdvice(new org.springframework.transaction.interceptor.TransactionInterceptor(
                    new DataSourceTransactionManager(f.db), new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource()));
            var recovery = new ServiceUpgradeRecoveryServiceImpl((ServiceUpgradeAttemptStore) proxy.getProxy(), f.admission, f.workers,
                    mock(ClusterServiceRoleInstanceService.class), mock(ClusterServiceRoleInstanceWebuisService.class), mock(ServiceRoleExecutor.class));
            String id = "upg-grant-partial";
            var attempt = recoveryAttempt(f, id, ServiceUpgradePhase.FAILED, "node-b", "node-a");
            var entry = new java.util.LinkedHashMap<String, Object>();
            entry.put("nodeKind", "EXISTING");
            entry.put("currentInstallDir", "zk-3.6.3");
            entry.put("targetInstallDir", "zk-3.8.4");
            entry.put("stableLink", "zookeeper");
            entry.put("sourceRoleNames", List.of("Z", "A"));
            entry.put("targetRoleNames", List.of("C", "B"));
            var plan = new java.util.LinkedHashMap<String, Object>();
            plan.put("node-b", entry);
            plan.put("node-a", entry);
            attempt.setNodePlanJson(UpgradeJson.toJson(plan));
            f.mapper.insert(attempt);
            f.insertCommand("cmd-original", CommandType.UPGRADE_SERVICE, CommandState.FAILED);
            var sources = new ArrayList<ServiceRoleInfo>();
            var targets = new ArrayList<ServiceRoleInfo>();
            for (String host : List.of("node-b", "node-a")) {
                for (String name : List.of("Z", "A")) {
                    var role = rollbackRole(name, host, 1);
                    role.setRoleType(ServiceRoleType.CLIENT);
                    sources.add(role);
                }
                for (String name : List.of("C", "B")) {
                    targets.add(rollbackRole(name, host, 1));
                }
            }
            when(f.admission.sourceRoles(any())).thenReturn(sources);
            when(f.admission.targetRoles(any())).thenReturn(targets);
            stubRecoveryNodeRequests(f);
            AtomicBoolean unavailable = new AtomicBoolean(true);
            List<ServiceUpgradeRequest> opened = new ArrayList<>();
            when(f.workers.executeServiceUpgrade(any(), any(), anyLong())).thenAnswer(inv -> {
                assertThat(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                ServiceUpgradeRequest r = inv.getArgument(1);
                if (r.getOperation() == ServiceUpgradeOperation.OPEN_RECOVERY) {
                    opened.add(r);
                    if ("node-b".equals(inv.getArgument(0)) && unavailable.getAndSet(false)) {
                        throw io.grpc.Status.UNIMPLEMENTED.asRuntimeException();
                    }
                }
                return isRecoveryControl(r) ? recoveryProtocolReply(r) : recoveryReply(r, ServiceUpgradeResult.NODE_UNTOUCHED);
            });
            assertThatThrownBy(() -> recovery.confirmRollbackStop(CLUSTER_ID, id, true, "admin")).isInstanceOf(BusinessException.class);
            var allocated = f.store.findByUpgradeId(id).getRecoveryCommandId();
            entry.put("sourceRoleNames", List.of("A", "Z"));
            entry.put("targetRoleNames", List.of("B", "C"));
            var reordered = new java.util.TreeMap<>(plan);
            f.mapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<ServiceUpgradeAttemptEntity>()
                    .eq(ServiceUpgradeAttemptEntity::getUpgradeId, id).set(ServiceUpgradeAttemptEntity::getNodePlanJson, UpgradeJson.toJson(reordered)));
            assertThat(recovery.confirmRollbackStop(CLUSTER_ID, id, true, "admin").getPhase()).isEqualTo("ROLLBACK_WAIT_BACKUP_RESTORE");
            assertThat(opened).hasSize(4).allSatisfy(r -> {
                assertThat(r.getCommandId()).isEqualTo(allocated);
                assertThat(r.getNodePlanDigest()).isEqualTo("36c28292208294d7787530abfe4c6e95223e36dfe25b22e1f120a933e369b81b");
                assertThat(r.getPinnedSourceRolesList()).containsExactly("A", "Z");
                assertThat(r.getPinnedTargetRolesList()).containsExactly("B", "C");
            });
            assertThat(f.store.findByUpgradeId(id).getOperationHistoryJson()).containsOnlyOnce("RECOVERY_COMMAND_ALLOCATED");
        }
    }

    @Test
    void rollbackInspectionRecognizesPhysicallyRestoredNodeWithoutStoppingItsTarget() throws Exception {
        try (
                Fixture f = new Fixture();
                var lifecycle = mockStatic(ServiceLifecycleUtils.class);
                var commands = mockStatic(ServiceCommandUtils.class);
                var statuses = mockConstruction(ServiceStatusHandler.class, (handler, context) -> when(handler.handlerRequest(any(ServiceRoleInfo.class), any(DsCommandIdentity.class)))
                        .thenReturn(ExecResult.error(ServiceRoleStopHelper.STOP_VERIFIED)))) {
            String id = "upg-already-restored";
            var attempt = recoveryAttempt(f, id, ServiceUpgradePhase.FAILED, "node-1");
            Map<String, Object> original = Map.of("nodeKind", "EXISTING", "currentInstallDir", "zk-3.6.3",
                    "targetInstallDir", "zk-3.8.4", "stableLink", "zookeeper", "sourceExisted", true,
                    "stableLinkExisted", true, "originalLinkTarget", "zk-3.6.3", "targetWasAbsent", true);
            attempt.setNodeStateJson(UpgradeJson.toJson(Map.of("node-1", Map.of("_service", Map.of("PREPARE_NODE", "NODE_PREPARED", "nodeOriginalState", original)))));
            f.mapper.insert(attempt);
            f.insertCommand("cmd-original", CommandType.UPGRADE_SERVICE, CommandState.FAILED);
            var role = rollbackRole("Collector", "node-1", 1);
            when(f.admission.sourceRoles(any())).thenReturn(List.of(role));
            when(f.admission.targetRoles(any())).thenReturn(List.of(role));
            stubRecoveryNodeRequests(f);
            when(f.workers.executeServiceUpgrade(any(), any(), anyLong())).thenAnswer(inv -> {
                ServiceUpgradeRequest r = inv.getArgument(1);
                return isRecoveryControl(r) ? recoveryProtocolReply(r)
                        : recoveryReply(r, ServiceUpgradeResult.NODE_RESTORED).toBuilder()
                                .setNodeKind(ServiceNodeKind.EXISTING).setNodeStateJson(UpgradeJson.toJson(original)).build();
            });
            assertThat(f.recovery.confirmRollbackStop(CLUSTER_ID, id, true, "admin").getPhase()).isEqualTo("ROLLBACK_WAIT_BACKUP_RESTORE");
            lifecycle.verifyNoInteractions();
            assertThat(f.store.findByUpgradeId(id).getNodeStateJson()).contains("NODE_RESTORED");
        }
    }

    @Test
    void recoveryNeverAllocatesBeforeOriginalExitProofAndRejectsUntrustedGrantReplies() throws Exception {
        for (String invalid : List.of("LEGACY_ACTIVE", "WRONG_REVOKE_COMMAND", "MISSING_HOST_PROOF", "PLAN_HOST_DRIFT",
                "UNIMPLEMENTED", "WRONG_UPGRADE", "WRONG_RECOVERY", "WRONG_ORIGINAL", "WRONG_SHA", "WRONG_STAGE")) {
            try (Fixture f = new Fixture(); var lifecycle = mockStatic(ServiceLifecycleUtils.class)) {
                var attempt = recoveryAttempt(f, "upg-negative", ServiceUpgradePhase.FAILED, "node-1");
                if (invalid.equals("MISSING_HOST_PROOF")) {
                    attempt.setOperationHistoryJson("[]");
                }
                if (invalid.equals("PLAN_HOST_DRIFT")) {
                    attempt.setNodePlanJson(nodePlan("other-host"));
                }
                f.mapper.insert(attempt);
                f.insertCommand("cmd-original", CommandType.UPGRADE_SERVICE, CommandState.FAILED);
                when(f.admission.sourceRoles(any())).thenReturn(List.of(rollbackRole("Collector", "node-1", 1)));
                when(f.admission.targetRoles(any())).thenReturn(List.of());
                when(f.workers.executeServiceUpgrade(any(), any(), anyLong())).thenAnswer(inv -> {
                    ServiceUpgradeRequest r = inv.getArgument(1);
                    if (r.getOperation() == ServiceUpgradeOperation.REVOKE_COMMAND) {
                        var reply = recoveryProtocolReply(r).toBuilder();
                        if (invalid.equals("LEGACY_ACTIVE")) {
                            reply.setResult(ServiceUpgradeResult.INDETERMINATE);
                        }
                        if (invalid.equals("WRONG_REVOKE_COMMAND")) {
                            reply.setCommandId("wrong");
                        }
                        return reply.build();
                    }
                    assertThat(r.getOperation()).isEqualTo(ServiceUpgradeOperation.OPEN_RECOVERY);
                    if (invalid.equals("UNIMPLEMENTED")) {
                        throw io.grpc.Status.UNIMPLEMENTED.asRuntimeException();
                    }
                    var reply = recoveryProtocolReply(r).toBuilder();
                    switch (invalid) {
                        case "WRONG_UPGRADE" -> reply.setUpgradeId("wrong");
                        case "WRONG_RECOVERY" -> reply.setCommandId("wrong");
                        case "WRONG_ORIGINAL" -> reply.setOriginalCommandId("wrong");
                        case "WRONG_SHA" -> reply.setTargetPackageSha256("b".repeat(64));
                        case "WRONG_STAGE" -> reply.setRecoveryStage(com.datasophon.grpc.api.ServiceRecoveryStage.RECOVERY_RESTORE_AND_START);
                        default -> throw new AssertionError(invalid);
                    }
                    return reply.build();
                });
                assertThatThrownBy(() -> f.recovery.confirmRollbackStop(CLUSTER_ID, attempt.getUpgradeId(), true, "admin"))
                        .isInstanceOf(BusinessException.class);
                var retained = f.store.findActive(INSTANCE_ID);
                assertThat(retained).isNotNull();
                assertThat(retained.getPhase()).isEqualTo("FAILED");
                if (List.of("LEGACY_ACTIVE", "WRONG_REVOKE_COMMAND", "MISSING_HOST_PROOF", "PLAN_HOST_DRIFT").contains(invalid)) {
                    assertThat(retained.getRecoveryCommandId()).isNull();
                }
                lifecycle.verifyNoInteractions();
                verify(f.workers, never()).executeServiceUpgrade(any(), org.mockito.ArgumentMatchers.argThat(r -> r.getOperation() == ServiceUpgradeOperation.OPEN_COMMAND), anyLong());
            }
        }
    }

    @Test
    void rejectedNodeRestoreKeepsStageAndReplaysAnUnrecordedPhysicalRestore() throws Exception {
        try (
                Fixture f = new Fixture();
                var configs = mockStatic(ServiceConfigUtils.class);
                var commands = mockStatic(ServiceCommandUtils.class);
                var statuses = mockConstruction(ServiceStatusHandler.class, (handler, context) -> when(handler.handlerRequest(any(ServiceRoleInfo.class))).thenReturn(ExecResult.success()))) {
            String id = "upg-recovery-restore";
            var attempt = recoveryAttempt(f, id, ServiceUpgradePhase.ROLLBACK_RESTORING_NODES, "node-a", "node-b");
            attempt.setRecoveryCommandId("cmd-recovery");
            Map<String, Object> original = Map.of("nodeKind", "EXISTING", "currentInstallDir", "zk-3.6.3",
                    "targetInstallDir", "zk-3.8.4", "stableLink", "zookeeper", "sourceExisted", true,
                    "stableLinkExisted", true, "originalLinkTarget", "zk-3.6.3", "targetWasAbsent", true);
            var prepared = Map.of("_service", Map.of("PREPARE_NODE", "NODE_PREPARED", "nodeOriginalState", original));
            attempt.setNodeStateJson(UpgradeJson.toJson(Map.of("node-a", prepared, "node-b", prepared)));
            f.mapper.insert(attempt);
            f.insertCommand("cmd-original", CommandType.UPGRADE_SERVICE, CommandState.FAILED);
            var roles = List.of(rollbackRole("Collector", "node-a", 1), rollbackRole("Collector", "node-b", 2));
            when(f.admission.sourceRoles(any())).thenReturn(roles);
            when(f.admission.targetRoles(any())).thenReturn(roles);
            stubRecoveryNodeRequests(f);
            AtomicBoolean failed = new AtomicBoolean(true);
            List<String> restored = new ArrayList<>();
            when(f.workers.executeServiceUpgrade(any(), any(), anyLong())).thenAnswer(inv -> {
                ServiceUpgradeRequest r = inv.getArgument(1);
                String host = inv.getArgument(0);
                if (r.getOperation() == ServiceUpgradeOperation.REVOKE_COMMAND) {
                    return recoveryReply(r, ServiceUpgradeResult.COMMAND_REVOKED_QUIESCENT);
                }
                if (r.getOperation() == ServiceUpgradeOperation.OPEN_RECOVERY || r.getOperation() == ServiceUpgradeOperation.ADVANCE_RECOVERY) {
                    return recoveryReply(r, ServiceUpgradeResult.RECOVERY_FENCE_READY);
                }
                if (r.getOperation() == ServiceUpgradeOperation.CLOSE_RECOVERY) {
                    return recoveryReply(r, ServiceUpgradeResult.RECOVERY_CLOSED);
                }
                assertThat(r.getOperation()).isEqualTo(ServiceUpgradeOperation.RESTORE_NODE);
                restored.add(host);
                return recoveryReply(r, failed.get() && host.equals("node-b") ? ServiceUpgradeResult.REJECTED : ServiceUpgradeResult.NODE_RESTORED)
                        .toBuilder().setNodeKind(ServiceNodeKind.EXISTING).setNodeStateJson(UpgradeJson.toJson(original)).build();
            });
            assertThatThrownBy(() -> f.recovery.confirmBackupRestored(CLUSTER_ID, id, true, "backup-17", "admin"))
                    .isInstanceOf(BusinessException.class);
            var interrupted = f.store.findByUpgradeId(id);
            assertThat(interrupted.getPhase()).isEqualTo("ROLLBACK_RESTORING_NODES");
            assertThat(interrupted.getLastResult()).isEqualTo("RETRY_REQUIRED");
            assertThat(interrupted.getActiveServiceInstanceId()).isEqualTo(INSTANCE_ID);
            // Model a crash after node A restored but before its API receipt was committed.
            interrupted.setNodeStateJson(UpgradeJson.toJson(Map.of("node-a", prepared, "node-b", prepared)));
            f.mapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<ServiceUpgradeAttemptEntity>()
                    .eq(ServiceUpgradeAttemptEntity::getUpgradeId, id)
                    .set(ServiceUpgradeAttemptEntity::getNodeStateJson, interrupted.getNodeStateJson()));
            failed.set(false);
            assertThat(f.recovery.confirmBackupRestored(CLUSTER_ID, id, true, "backup-17", "admin").getPhase()).isEqualTo("ROLLED_BACK");
            assertThat(restored).containsExactly("node-a", "node-b", "node-a", "node-b");
            assertThat(f.store.findActive(INSTANCE_ID)).isNull();
        }
    }

    @Test
    void lostCloseReplyRetainsOccupancyAndRetryOnlyReadsHealthAndCloses() throws Exception {
        Set<String> running = new java.util.HashSet<>();
        Set<String> closed = new java.util.HashSet<>();
        List<String> writes = new ArrayList<>();
        try (
                Fixture f = new Fixture();
                var configs = mockStatic(ServiceConfigUtils.class);
                var commands = mockStatic(ServiceCommandUtils.class);
                var statuses = mockConstruction(ServiceStatusHandler.class, (handler, context) -> when(handler.handlerRequest(any(ServiceRoleInfo.class))).thenAnswer(inv -> {
                    var role = (ServiceRoleInfo) inv.getArgument(0);
                    return running.contains(role.getHostname()) ? ExecResult.success() : ExecResult.error(ServiceRoleStopHelper.STOP_VERIFIED);
                }));
                var starts = mockConstruction(ServiceStartHandler.class, (handler, context) -> when(handler.handlerRequest(any(ServiceRoleInfo.class))).thenAnswer(inv -> {
                    var role = (ServiceRoleInfo) inv.getArgument(0);
                    assertThat(role.getUpgradeId()).isNull();
                    assertThat(role.getExpectedPackageSha256()).isNull();
                    assertThat(role.getCommandType()).isEqualTo(CommandType.START_SERVICE);
                    assertThat(com.datasophon.api.master.transport.DsCommandDispatchContext.currentForWorker().commandId()).isEqualTo("cmd-recovery");
                    running.add(role.getHostname());
                    return ExecResult.success();
                }))) {
            String id = "upg-recovery-close";
            var attempt = recoveryAttempt(f, id, ServiceUpgradePhase.ROLLBACK_STARTING_OLD, "node-a", "node-b");
            attempt.setRecoveryCommandId("cmd-recovery");
            f.mapper.insert(attempt);
            f.insertCommand("cmd-original", CommandType.UPGRADE_SERVICE, CommandState.FAILED);
            when(f.admission.sourceRoles(any())).thenReturn(List.of(rollbackRole("Collector", "node-a", 1), rollbackRole("Collector", "node-b", 2)));
            when(f.admission.targetRoles(any())).thenReturn(List.of());
            AtomicBoolean loseClose = new AtomicBoolean(true);
            when(f.workers.executeServiceUpgrade(any(), any(), anyLong())).thenAnswer(inv -> {
                ServiceUpgradeRequest r = inv.getArgument(1);
                String host = inv.getArgument(0);
                writes.add(r.getOperation() + ":" + host);
                if (r.getOperation() == ServiceUpgradeOperation.REVOKE_COMMAND) {
                    return recoveryReply(r, ServiceUpgradeResult.COMMAND_REVOKED_QUIESCENT);
                }
                if (r.getOperation() == ServiceUpgradeOperation.CLOSE_RECOVERY) {
                    assertThat(running).containsExactlyInAnyOrder("node-a", "node-b");
                    assertThat(f.store.findActive(INSTANCE_ID)).isNotNull();
                    assertThat(f.store.findByUpgradeId(id).getPhase()).isEqualTo("ROLLBACK_STARTING_OLD");
                    closed.add(host);
                    if (host.equals("node-b") && loseClose.getAndSet(false)) {
                        throw io.grpc.Status.DEADLINE_EXCEEDED.asRuntimeException();
                    }
                    return recoveryReply(r, ServiceUpgradeResult.RECOVERY_CLOSED);
                }
                if (closed.contains(host)) {
                    return recoveryReply(r, ServiceUpgradeResult.REJECTED);
                }
                return recoveryReply(r, ServiceUpgradeResult.RECOVERY_FENCE_READY);
            });
            assertThatThrownBy(() -> f.recovery.confirmBackupRestored(CLUSTER_ID, id, true, "backup-17", "admin"))
                    .isInstanceOf(BusinessException.class);
            assertThat(f.store.findActive(INSTANCE_ID).getPhase()).isEqualTo("ROLLBACK_STARTING_OLD");
            assertThat(f.store.findActive(INSTANCE_ID).getLastResult()).isEqualTo("RETRY_REQUIRED");
            assertThat(closed).containsExactlyInAnyOrder("node-a", "node-b");
            running.remove("node-b");
            assertThatThrownBy(() -> f.recovery.confirmBackupRestored(CLUSTER_ID, id, true, "backup-17", "admin"))
                    .isInstanceOf(BusinessException.class);
            assertThat(f.store.findActive(INSTANCE_ID).getPhase()).isEqualTo("ROLLBACK_STARTING_OLD");
            assertThat(starts.constructed()).hasSize(2);
            running.add("node-b");
            writes.clear();
            assertThat(f.recovery.confirmBackupRestored(CLUSTER_ID, id, true, "backup-17", "admin").getPhase()).isEqualTo("ROLLED_BACK");
            assertThat(writes).containsExactly("CLOSE_RECOVERY:node-a", "CLOSE_RECOVERY:node-b");
            assertThat(starts.constructed()).hasSize(2);
            assertThat(f.store.findActive(INSTANCE_ID)).isNull();
        }
    }

    @ParameterizedTest
    @CsvSource({"false,rollback", "true,rollback", "true,retry", "true,dispatched"})
    void operatorStopFailureBeforeReadyRestoresAcceptanceAndAllowsRollback(boolean partialEnrollment, String next) throws Exception {
        try (Fixture f = new Fixture(true)) {
            var admission = new StatelessFixture(f).admission;
            String id = "upg-stop-before-ready";
            String stop = "cmd-operator";
            var attempt = recoveryAttempt(f, id, ServiceUpgradePhase.AWAITING_ACCEPTANCE, "node-a", "node-b");
            f.mapper.insert(attempt);
            f.insertCommand("cmd-original", CommandType.UPGRADE_SERVICE, CommandState.SUCCESS);
            var tx = new TransactionTemplate(new DataSourceTransactionManager(f.db));
            tx.executeWithoutResult(status -> f.store.reserveOperatorStop(id, INSTANCE_ID, stop));
            f.insertCommand(stop, CommandType.STOP_SERVICE, CommandState.RUNNING);

            List<String> enrolled = new ArrayList<>();
            List<String> cleanup = new ArrayList<>();
            List<String> revoked = new ArrayList<>();
            List<String> granted = new ArrayList<>();
            stubRecoveryNodeRequests(f);
            when(f.workers.executeServiceUpgrade(any(), any(), anyLong())).thenAnswer(inv -> {
                ServiceUpgradeRequest request = inv.getArgument(1);
                String host = inv.getArgument(0);
                if (request.getOperation() == ServiceUpgradeOperation.OPEN_COMMAND) {
                    if (!"final-stop".equals(request.getCommandId()) && (!partialEnrollment || host.equals("node-b"))) {
                        throw io.grpc.Status.UNAVAILABLE.asRuntimeException();
                    }
                    enrolled.add(host);
                    return recoveryReply(request, ServiceUpgradeResult.COMMAND_FENCE_READY);
                }
                if (request.getOperation() == ServiceUpgradeOperation.OPEN_RECOVERY) {
                    assertThat(request.getOriginalCommandId()).isEqualTo("cmd-original");
                    assertThat(request.getOperatorStopCommandId()).isEmpty();
                    granted.add(host);
                    return recoveryReply(request, ServiceUpgradeResult.RECOVERY_FENCE_READY);
                }
                if (request.getOperation() == ServiceUpgradeOperation.INSPECT_NODE) {
                    return recoveryReply(request, ServiceUpgradeResult.NODE_UNTOUCHED);
                }
                assertThat(request.getOperation()).isEqualTo(ServiceUpgradeOperation.REVOKE_COMMAND);
                if (!"cmd-original".equals(request.getCommandId())) {
                    cleanup.add(host + ":" + request.getCommandId());
                    if (!enrolled.contains(host)) {
                        throw io.grpc.Status.UNAVAILABLE.asRuntimeException();
                    }
                    return recoveryReply(request, ServiceUpgradeResult.COMMAND_REVOKED_QUIESCENT);
                }
                revoked.add(host + ":" + request.getCommandId());
                assertThat(request.getCommandId()).isEqualTo("cmd-original");
                return recoveryReply(request, ServiceUpgradeResult.COMMAND_REVOKED_QUIESCENT);
            });
            var upgrades = new ServiceUpgradeServiceImpl(f.store, admission, f.recovery, null, null);
            var executor = mock(ServiceRoleExecutor.class);
            var strategy = new StatefulFullStopUpgradeStrategy(upgrades, admission, f.store, f.workers, executor,
                    mock(ClusterServiceRoleGroupConfigService.class));
            var role = rollbackRole("FixtureMaster", "node-a", 1);
            role.setServiceInstanceId(INSTANCE_ID);
            ServiceNode node = new ServiceNode();
            node.setCommandType(CommandType.STOP_SERVICE);
            node.setServiceName(attempt.getServiceName());
            node.setMasterRoles(List.of(role));
            for (String command : List.of(stop, "retry-stop")) {
                if (!command.equals(stop)) {
                    tx.executeWithoutResult(status -> admission.assertCommandAdmission(f.instance, CommandType.STOP_SERVICE, command));
                    f.insertCommand(command, CommandType.STOP_SERVICE, CommandState.RUNNING);
                    assertThatThrownBy(() -> strategy.execute(node)).isInstanceOf(BusinessException.class);
                    assertThat(f.store.findActive(INSTANCE_ID).getOperatorStopCommandId()).isEqualTo(command);
                }
                node.setCommandId(command);
                enrolled.clear();
                cleanup.clear();
                tx.executeWithoutResult(status -> assertThatThrownBy(() -> strategy.execute(node))
                        .isInstanceOf(io.grpc.StatusRuntimeException.class));
                verifyNoInteractions(executor);
                assertThat(enrolled).hasSize(partialEnrollment ? 1 : 0);
                assertThat(cleanup).containsExactlyElementsOf(partialEnrollment
                        ? List.of("node-a:" + command, "node-b:" + command)
                        : List.of("node-a:" + command));
                assertThat(revoked).isEmpty();
                var retained = f.store.findActive(INSTANCE_ID);
                assertThat(retained.getPhase()).isEqualTo("AWAITING_ACCEPTANCE");
                assertThat(retained.getOperatorStopCommandId()).isNull();
                assertThat(retained.getCommandId()).isEqualTo("cmd-original");
                assertThat(retained.getLastError()).contains("UNAVAILABLE");
                assertThat(retained.getOperationHistoryJson()).contains(stop, command, "beforeDispatch");
                assertThat(f.commandMapper.selectById(command).getCommandState()).isEqualTo(CommandState.FAILED);
                assertThat(f.commandMapper.selectById("cmd-original").getCommandState()).isEqualTo(CommandState.SUCCESS);
                assertThatThrownBy(() -> f.store.requireCommandFenceEnrollment(id, command)).isInstanceOf(BusinessException.class);
            }
            if (next.equals("rollback")) {
                cleanup.clear();
                assertThat(f.recovery.confirmRollbackStop(CLUSTER_ID, id, true, "admin").getPhase())
                        .isEqualTo("ROLLBACK_WAIT_BACKUP_RESTORE");
                assertThat(cleanup).isEmpty();
                assertThat(revoked).containsExactly("node-a:cmd-original", "node-b:cmd-original");
                assertThat(granted).containsExactly("node-a", "node-b");
                return;
            }
            node.setCommandId("final-stop");
            tx.executeWithoutResult(status -> admission.assertCommandAdmission(f.instance, CommandType.STOP_SERVICE, "final-stop"));
            f.insertCommand("final-stop", CommandType.STOP_SERVICE, CommandState.RUNNING);
            if (next.equals("dispatched")) {
                org.mockito.Mockito.doThrow(new BusinessException("stop outcome unknown")).when(executor).execute(eq(node), any(), eq(true));
                assertThatThrownBy(() -> strategy.execute(node)).isInstanceOf(BusinessException.class).hasMessageContaining("stop outcome unknown");
                assertThat(f.store.findActive(INSTANCE_ID).getPhase()).isEqualTo("INDETERMINATE");
            } else {
                try (var commands = mockStatic(ServiceCommandUtils.class)) {
                    strategy.execute(node);
                }
                assertThat(f.store.findActive(INSTANCE_ID).getPhase()).isEqualTo("STOPPED_OPERATOR");
            }
            verify(executor).execute(eq(node), any(), eq(true));
            assertThat(f.store.findActive(INSTANCE_ID).getOperatorStopCommandId()).isEqualTo("final-stop");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"ready", "unknown", "missing", "wrong-id", "lock-lost"})
    void operatorStopRequiresIntactDispatchEvidence(String scenario) throws Exception {
        try (Fixture f = new Fixture(true)) {
            String id = "stop-uncertain";
            String stop = "cmd-operator";
            var attempt = recoveryAttempt(f, id, ServiceUpgradePhase.AWAITING_ACCEPTANCE, "node-a");
            f.mapper.insert(attempt);
            f.insertCommand("cmd-original", CommandType.UPGRADE_SERVICE, CommandState.SUCCESS);
            var tx = new TransactionTemplate(new DataSourceTransactionManager(f.db));
            tx.executeWithoutResult(status -> f.store.reserveOperatorStop(id, INSTANCE_ID, stop));
            f.insertCommand(stop, CommandType.STOP_SERVICE, CommandState.RUNNING);
            var service = new ServiceUpgradeServiceImpl(f.store, new StatelessFixture(f).admission, f.recovery, null, null);
            if (scenario.equals("lock-lost")) {
                assertThatThrownBy(() -> f.store.retainBeforeDispatchFailure(id, stop, "failure"))
                        .isInstanceOf(ServiceUpgradeAttemptStore.ExecutionLockException.class);
            } else {
                service.executeWithInstanceLock(INSTANCE_ID, stop, CommandType.STOP_SERVICE, () -> {
                    if (scenario.equals("ready")) {
                        f.store.pinCommandFenceReady(id, stop, nodePlan("node-a"), List.of("node-a"));
                        f.store.retainBeforeDispatchFailure(id, stop, "failure");
                    } else {
                        if (!scenario.equals("wrong-id")) {
                            var history = UpgradeJson.parseObjectList(f.store.findByUpgradeId(id).getOperationHistoryJson());
                            if (scenario.equals("unknown")) {
                                history.add(Map.of("operation", "UNKNOWN"));
                            } else {
                                history.removeLast();
                            }
                            f.mapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<ServiceUpgradeAttemptEntity>()
                                    .eq(ServiceUpgradeAttemptEntity::getUpgradeId, id)
                                    .set(ServiceUpgradeAttemptEntity::getOperationHistoryJson, UpgradeJson.toJson(history)));
                        }
                        assertThatThrownBy(() -> f.store.retainBeforeDispatchFailure(id,
                                scenario.equals("wrong-id") ? "stale-stop" : stop, "failure")).isInstanceOf(BusinessException.class);
                    }
                });
            }
            var blocked = f.store.findActive(INSTANCE_ID);
            assertThat(blocked.getPhase()).isEqualTo(scenario.equals("ready") ? "FAILED" : "STOPPING_OPERATOR");
            assertThat(blocked.getOperatorStopCommandId()).isEqualTo(stop);
        }
    }

    @Test
    void recoveryStopsAllRolesBeforeMigrationQuiescenceAndRevokesBothCommands() throws Exception {
        try (
                Fixture f = new Fixture();
                var lifecycle = mockStatic(ServiceLifecycleUtils.class);
                var commands = mockStatic(ServiceCommandUtils.class);
                var statuses = mockConstruction(ServiceStatusHandler.class, (handler, context) -> when(handler.handlerRequest(any(ServiceRoleInfo.class), any(DsCommandIdentity.class)))
                        .thenAnswer(inv -> {
                            assertThat(((DsCommandIdentity) inv.getArgument(1)).commandId()).isNotEqualTo("cmd-original");
                            return ExecResult.error(ServiceRoleStopHelper.DS_STOP_VERIFIED);
                        }))) {
            String id = "upg-recovery-stop";
            var attempt = recoveryAttempt(f, id, ServiceUpgradePhase.AWAITING_ACCEPTANCE, "node-b", "node-a");
            attempt.setServiceName("DS");
            attempt.setNodeStateJson(UpgradeJson.toJson(Map.of("node-a", Map.of("_service", Map.of("PREPARE_NODE", "NODE_PREPARED")))));
            attempt.setOperationHistoryJson(UpgradeJson.toJson(List.of(
                    fenceEvent(id, "cmd-original", "COMMAND_FENCE_V1_READY", List.of("node-b", "node-a")),
                    Map.of("operation", "INSTALL_TARGET_ROLE", "hostname", "node-a"))));
            f.mapper.insert(attempt);
            f.insertCommand("cmd-original", CommandType.UPGRADE_SERVICE, CommandState.SUCCESS);
            var tx = new TransactionTemplate(new DataSourceTransactionManager(f.db));
            tx.executeWithoutResult(status -> f.store.reserveOperatorStop(id, INSTANCE_ID, "cmd-operator"));
            assertThat(f.store.findByUpgradeId(id).getPhase()).isEqualTo("STOPPING_OPERATOR");
            assertThat(f.store.findByUpgradeId(id).getRecoveryCommandId()).isNull();
            f.store.withExecutionLock(INSTANCE_ID, () -> {
                f.store.finishOperatorStop(id, "cmd-operator");
                return null;
            });
            assertThat(f.store.findByUpgradeId(id).getPhase()).isEqualTo("STOPPED_OPERATOR");
            assertThat(f.store.findByUpgradeId(id).getRecoveryCommandId()).isNull();
            f.insertCommand("cmd-operator", CommandType.STOP_SERVICE, CommandState.SUCCESS);
            var sources = List.of(rollbackRole("MasterServer", "node-a", 1), rollbackRole("WorkerServer", "node-b", 2));
            var targets = List.of(rollbackRole("MasterServer", "node-a", 1));
            when(f.admission.sourceRoles(any())).thenReturn(sources);
            when(f.admission.targetRoles(any())).thenReturn(targets);
            stubRecoveryNodeRequests(f);
            List<String> actions = new ArrayList<>();
            when(f.workers.executeServiceUpgrade(any(), any(), anyLong())).thenAnswer(inv -> {
                ServiceUpgradeRequest request = inv.getArgument(1);
                String host = inv.getArgument(0);
                actions.add(request.getOperation() + ":" + host + ":" + request.getCommandId());
                if (request.getOperation() == ServiceUpgradeOperation.REVOKE_COMMAND) {
                    assertThat(f.store.findByUpgradeId(id).getRecoveryCommandId()).isNull();
                    return recoveryReply(request, ServiceUpgradeResult.COMMAND_REVOKED_QUIESCENT);
                }
                if (request.getOperation() == ServiceUpgradeOperation.OPEN_RECOVERY) {
                    assertThat(actions.stream().filter(x -> x.startsWith("REVOKE_COMMAND")).count()).isEqualTo(4);
                    assertThat(request.getOriginalCommandId()).isEqualTo("cmd-original");
                    assertThat(request.getOperatorStopCommandId()).isEqualTo("cmd-operator");
                    assertThat(request.getNodePlanDigest()).matches("[0-9a-f]{64}");
                    assertThat(request.getRecoveryStage()).isEqualTo(com.datasophon.grpc.api.ServiceRecoveryStage.RECOVERY_STOP);
                    assertThat(request.getPinnedSourceRolesList()).containsExactly(host.equals("node-a") ? "MasterServer" : "WorkerServer");
                    return recoveryReply(request, ServiceUpgradeResult.RECOVERY_FENCE_READY);
                }
                assertThat(request.getOperation()).isEqualTo(ServiceUpgradeOperation.INSPECT_NODE);
                assertThat(request.getCommandId()).isEqualTo(f.store.findByUpgradeId(id).getRecoveryCommandId());
                return recoveryReply(request, ServiceUpgradeResult.NODE_UNTOUCHED);
            });
            lifecycle.when(() -> ServiceLifecycleUtils.stopService(any())).thenAnswer(inv -> {
                ServiceRoleInfo role = inv.getArgument(0);
                assertThat(com.datasophon.api.master.transport.DsCommandDispatchContext.current()).isNull();
                assertThat(com.datasophon.api.master.transport.DsCommandDispatchContext.currentForWorker().commandId())
                        .isEqualTo(f.store.findByUpgradeId(id).getRecoveryCommandId());
                actions.add("STOP:" + role.getHostname());
                return ExecResult.success(ServiceRoleStopHelper.DS_STOP_VERIFIED);
            });
            var migration = mock(ServiceMigrationAdapter.class);
            when(f.admission.resolveMigrationAdapter(any(), any())).thenReturn(migration);
            when(f.admission.sourceMaster(any())).thenReturn(sources.getFirst());
            when(migration.verifyQuiescence(any(), any(), any())).thenAnswer(inv -> {
                assertThat(actions).anyMatch(x -> x.equals("STOP:node-a")).anyMatch(x -> x.equals("STOP:node-b"));
                actions.add("QUIESCENCE");
                return ServiceUpgradeReply.newBuilder().setUpgradeId(id).setTargetPackageSha256(SHA256)
                        .setResult(ServiceUpgradeResult.MIGRATION_QUIESCENT).setSchemaFingerprint("fingerprint").build();
            });
            assertThat(f.recovery.confirmRollbackStop(CLUSTER_ID, id, true, "admin").getPhase())
                    .isEqualTo("ROLLBACK_WAIT_BACKUP_RESTORE");
            assertThat(actions.getLast()).isEqualTo("QUIESCENCE");
            assertThat(f.store.findActive(INSTANCE_ID)).isNotNull();
            assertThat(f.store.findByUpgradeId(id).getOperationHistoryJson()).contains("originalCommandId", "RECOVERY_STOP");
        }
    }

    @Test
    void missingMigrationAdapterBlocksRollbackBeforeCommandRevocation() throws Exception {
        try (Fixture f = new Fixture()) {
            String id = "missing-adapter";
            var attempt = recoveryAttempt(f, id, ServiceUpgradePhase.AWAITING_ACCEPTANCE, "node-a");
            f.mapper.insert(attempt);
            f.insertCommand("cmd-original", CommandType.UPGRADE_SERVICE, CommandState.SUCCESS);
            when(f.admission.resolveMigrationAdapter(any(), any())).thenThrow(new BusinessException("迁移适配器未注册"));

            assertThatThrownBy(() -> f.recovery.confirmRollbackStop(CLUSTER_ID, id, true, "admin"))
                    .isInstanceOf(BusinessException.class).hasMessageContaining("迁移适配器未注册");
            verifyNoInteractions(f.workers);
            var stored = f.store.findByUpgradeId(id);
            assertThat(stored.getPhase()).isEqualTo("AWAITING_ACCEPTANCE");
            assertThat(stored.getRecoveryCommandId()).isNull();
        }
    }

    private static ServiceUpgradeAttemptEntity recoveryAttempt(Fixture f, String id, ServiceUpgradePhase phase, String... hosts) {
        var attempt = f.attempt(id, "UPGRADE", phase, "cmd-original", nodePlan(hosts));
        attempt.setBackupReference("backup-17");
        attempt.setSchemaFingerprint("fingerprint");
        attempt.setSourceSchemaVersion("3.6.3");
        attempt.setCurrentInstallDir("zk-3.6.3");
        attempt.setOperationHistoryJson(UpgradeJson.toJson(List.of(
                fenceEvent(id, "cmd-original", "COMMAND_FENCE_V1_READY", List.of(hosts)))));
        return attempt;
    }

    private static ServiceUpgradeReply recoveryReply(ServiceUpgradeRequest request, ServiceUpgradeResult result) {
        return ServiceUpgradeReply.newBuilder().setUpgradeId(request.getUpgradeId()).setCommandId(request.getCommandId())
                .setOriginalCommandId(request.getOriginalCommandId()).setTargetPackageSha256(request.getTargetPackageSha256())
                .setRecoveryStage(request.getRecoveryStage()).setResult(result).build();
    }

    private static void stubRecoveryNodeRequests(Fixture f) {
        when(f.admission.nodeRequest(any(), any(), any())).thenAnswer(inv -> {
            ServiceUpgradeAttemptEntity attempt = inv.getArgument(0);
            var role = (ServiceRoleInfo) inv.getArgument(2);
            var raw = UpgradeJson.parseObjectOrEmpty(attempt.getNodePlanJson());
            @SuppressWarnings("unchecked")
            var entry = (Map<String, Object>) raw.get(role.getHostname());
            return ServiceUpgradeRequest.newBuilder().setOperation(inv.getArgument(1)).setUpgradeId(attempt.getUpgradeId())
                    .setClusterId(CLUSTER_ID).setServiceInstanceId(INSTANCE_ID).setServiceName(attempt.getServiceName())
                    .setCommandId(attempt.getCommandId()).setTargetPackageSha256(SHA256).setNodeKind(ServiceNodeKind.EXISTING)
                    .setCurrentInstallDir((String) entry.get("currentInstallDir"))
                    .setTargetInstallDir((String) entry.get("targetInstallDir")).setStableLink((String) entry.get("stableLink")).build();
        });
    }

    @Test
    void recoveryDispatchWritesRealStoreDespiteFailedDagWhileDagRemainsFenced() throws Exception {
        try (Fixture f = new Fixture()) {
            String upgradeId = "upg-recovery-context";
            f.mapper.insert(f.attempt(upgradeId, "UPGRADE", ServiceUpgradePhase.ROLLBACK_RESTORING_NODES,
                    "cmd-failed", nodePlan("node-1")));
            f.insertCommand("cmd-failed", CommandType.UPGRADE_SERVICE, CommandState.FAILED);
            var recovery = new com.datasophon.common.model.DsCommandIdentity(CLUSTER_ID, INSTANCE_ID, upgradeId, "cmd-recovery");
            var dag = new com.datasophon.common.model.DsCommandIdentity(CLUSTER_ID, INSTANCE_ID, upgradeId, "cmd-failed");
            var client = mock(com.datasophon.api.grpc.WorkerCommandClient.class);
            var transport = new com.datasophon.api.master.transport.GrpcWorkerCallAdapter(client);
            f.store.withExecutionLock(INSTANCE_ID, () -> {
                Runnable execution = () -> {
                    var stop = new com.datasophon.common.command.ServiceRoleOperateCommand();
                    stop.setClusterId(CLUSTER_ID);
                    stop.setServiceName("ZOOKEEPER");
                    transport.stopServiceRole("node-1", stop);
                    assertThat(stop.getDsCommandIdentity()).isEqualTo(recovery);
                    f.store.recordOperation(upgradeId, "RECOVERY_STOP", "node-1", null, "STOPPED", null);
                    transport.executeServiceUpgrade("node-1", ServiceUpgradeRequest.newBuilder()
                            .setClusterId(CLUSTER_ID).setServiceInstanceId(INSTANCE_ID).setUpgradeId(upgradeId)
                            .setOperation(ServiceUpgradeOperation.RESTORE_NODE).setCommandId("cmd-failed").build(), 60);
                    f.store.transition(upgradeId, ServiceUpgradePhase.ROLLBACK_RESTORING_NODES,
                            ServiceUpgradePhase.ROLLBACK_STARTING_OLD, "RECOVERY_RESTORE", "RESTORED", "");
                    var start = new com.datasophon.common.command.ServiceRoleOperateCommand();
                    start.setClusterId(CLUSTER_ID);
                    start.setServiceName("ZOOKEEPER");
                    transport.startServiceRole("node-1", start);
                    assertThat(start.getDsCommandIdentity()).isEqualTo(recovery);
                    f.store.stopWithFailure(upgradeId, false, "RECOVERY_RETRY", "test");
                };
                com.datasophon.api.master.transport.DsCommandDispatchContext.runRecovery(recovery, execution);
                assertThat(f.store.findByUpgradeId(upgradeId).getPhase()).isEqualTo("FAILED");
                assertThat(f.store.findByUpgradeId(upgradeId).getOperationHistoryJson()).contains("RECOVERY_STOP");
                com.datasophon.api.master.transport.DsCommandDispatchContext.run(dag, () -> assertThatThrownBy(() -> f.store.recordOperation(upgradeId, "DAG_WRITE", "node-1", null, "BAD", null))
                        .isInstanceOf(BusinessException.class));
                return null;
            });
            var request = org.mockito.ArgumentCaptor.forClass(ServiceUpgradeRequest.class);
            verify(client).executeServiceUpgrade(eq("node-1"), request.capture(), eq(60L));
            assertThat(request.getValue().getCommandId()).isEqualTo("cmd-recovery");
            assertThat(com.datasophon.api.master.transport.DsCommandDispatchContext.current()).isNull();
        }
    }

    @Test
    void recoveryIdentityIsAllocatedOnceUnderExecutionLockAndRejectsUnrecoverableAttempts() throws Exception {
        try (Fixture f = new Fixture(true)) {
            var method = ServiceUpgradeAttemptStoreImpl.class.getMethod("ensureRecoveryCommandId", String.class);
            var tx = new TransactionTemplate(new DataSourceTransactionManager(f.db));
            var attempt = f.attempt("upg-recovery-allocation", "UPGRADE", ServiceUpgradePhase.FAILED, "cmd-original", nodePlan("node-1"));
            attempt.setOperatorStopCommandId("cmd-stop");
            f.mapper.insert(attempt);
            f.insertCommand("cmd-original", CommandType.UPGRADE_SERVICE, CommandState.FAILED);
            assertThatThrownBy(() -> f.store.ensureRecoveryCommandId(attempt.getUpgradeId()))
                    .isInstanceOf(ServiceUpgradeAttemptStore.ExecutionLockAcquireException.class);
            String id = f.store.withExecutionLock(INSTANCE_ID, () -> tx.execute(status -> f.store.ensureRecoveryCommandId(attempt.getUpgradeId())));
            assertThat(id).isNotBlank().isNotIn("cmd-original", "cmd-stop");
            assertThat(method.getAnnotation(org.springframework.transaction.annotation.Transactional.class)).isNotNull();
            String repeated = f.store.withExecutionLock(INSTANCE_ID,
                    () -> tx.execute(status -> f.store.ensureRecoveryCommandId(attempt.getUpgradeId())));
            assertThat(repeated).isEqualTo(id);
            var response = com.datasophon.api.dto.upgrade.ServiceUpgradeStatusResponse.from(f.store.findByUpgradeId(attempt.getUpgradeId()));
            assertThat(response.getRecoveryCommandId()).isEqualTo(id);
            assertThat(f.store.findByUpgradeId(attempt.getUpgradeId()).getOperationHistoryJson())
                    .containsOnlyOnce("RECOVERY_COMMAND_ALLOCATED").contains(id);
            f.insertCommand("cmd-pending", CommandType.START_SERVICE, CommandState.RUNNING);
            assertThatThrownBy(() -> f.store.withExecutionLock(INSTANCE_ID, () -> tx.execute(status -> f.store.ensureRecoveryCommandId(attempt.getUpgradeId()))))
                    .isInstanceOf(BusinessException.class);
            verifyNoInteractions(f.workers);
        }
        for (String invalid : List.of("INSTALL", "PREPARED", "SUCCEEDED", "ROLLED_BACK", "CANCELLED", "NO_COMMAND", "NO_PLAN", "NO_OCCUPANCY")) {
            try (Fixture f = new Fixture(true)) {
                var attempt = f.attempt("upg-no-recovery", "INSTALL".equals(invalid) ? "INSTALL" : "UPGRADE",
                        ServiceUpgradePhase.FAILED, "cmd-original", nodePlan("node-1"));
                switch (invalid) {
                    case "PREPARED", "SUCCEEDED", "ROLLED_BACK", "CANCELLED" -> attempt.setPhase(invalid);
                    case "NO_COMMAND" -> attempt.setCommandId(null);
                    case "NO_PLAN" -> attempt.setNodePlanJson("{}");
                    case "NO_OCCUPANCY" -> attempt.setActiveServiceInstanceId(null);
                    default -> {
                    }
                }
                f.mapper.insert(attempt);
                var tx = new TransactionTemplate(new DataSourceTransactionManager(f.db));
                assertThatThrownBy(
                        () -> f.store.withExecutionLock(INSTANCE_ID, () -> tx.execute(status -> f.store.ensureRecoveryCommandId(attempt.getUpgradeId()))))
                        .isInstanceOf(BusinessException.class);
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"false,roles", "false,plan", "false,config", "false,fence",
            "true,roles", "true,plan", "true,config", "true,fence"})
    void preDispatchFailureAllowsCancellationAndFreshRetryForBothStrategies(boolean stateful, String failure) throws Exception {
        try (Fixture f = new Fixture(true)) {
            StatelessFixture dag = new StatelessFixture(f);
            String id = prepareDeployment(f, dag, stateful);
            String first = dag.admission.executeUpgrade(CLUSTER_ID, id, "admin").commandId();
            failDeployment(f, first, stateful, failure);
            var retained = f.store.findByUpgradeId(id);
            assertThat(retained.getPhase()).isEqualTo("PREPARED");
            assertThat(retained.getLastError()).contains(failure);
            assertThat(f.commandMapper.selectById(first).getCommandState()).isEqualTo(CommandState.FAILED);
            assertThat(retained.getOperationHistoryJson()).contains(first, "RECONCILE_INTERRUPTED", "beforeDispatch");
            assertThat(f.store.findActive(INSTANCE_ID).getActiveServiceInstanceId()).isEqualTo(INSTANCE_ID);
            String retry = dag.admission.executeUpgrade(CLUSTER_ID, id, "admin").commandId();
            assertThat(retry).isNotEqualTo(first);
            assertThat(f.store.findByCommandId(first)).isNull();
            assertThatThrownBy(() -> f.store.requireCommandFenceEnrollment(id, first)).isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> dag.admission.assertCommandAllowed(INSTANCE_ID, first, CommandType.UPGRADE_SERVICE))
                    .isInstanceOf(BusinessException.class);
            failDeployment(f, retry, stateful, failure);
            var events = UpgradeJson.parseObjectList(f.store.findByUpgradeId(id).getOperationHistoryJson());
            assertThat(events).filteredOn(event -> "COMMAND_FENCE_V1_REQUIRED".equals(event.get("operation")))
                    .extracting(event -> event.get("commandId")).containsExactly(first, retry);
            assertThat(events).filteredOn(event -> "RECONCILE_INTERRUPTED".equals(event.get("operation"))
                    && Boolean.TRUE.equals(event.get("beforeDispatch")))
                    .extracting(event -> event.get("commandId")).containsExactly(first, retry);
            assertThat(f.commandMapper.selectById(retry).getCommandState()).isEqualTo(CommandState.FAILED);
            assertThat(f.recovery.cancel(CLUSTER_ID, id, "admin").getPhase()).isEqualTo("CANCELLED");
            assertThat(f.store.findByUpgradeId(id).getActiveServiceInstanceId()).isNull();
        }
    }

    private static String prepareDeployment(Fixture f, StatelessFixture dag, boolean stateful) {
        String id = dag.prepare();
        if (stateful) {
            f.mapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<ServiceUpgradeAttemptEntity>()
                    .eq(ServiceUpgradeAttemptEntity::getUpgradeId, id)
                    .set(ServiceUpgradeAttemptEntity::getUpgradeMode, "STATEFUL_FULL_STOP")
                    .set(ServiceUpgradeAttemptEntity::getDrainConfirmed, true)
                    .set(ServiceUpgradeAttemptEntity::getBackupRecoverabilityConfirmed, true)
                    .set(ServiceUpgradeAttemptEntity::getBackupReference, "backup")
                    .set(ServiceUpgradeAttemptEntity::getBackupConfirmedBy, "admin")
                    .set(ServiceUpgradeAttemptEntity::getBackupConfirmedTime, new Date()));
        }
        return id;
    }

    private static void failDeployment(Fixture f, String commandId, boolean stateful, String point) {
        when(f.admission.findByCommandId(commandId)).thenAnswer(inv -> f.store.findByCommandId(commandId));
        var upgrades = new ServiceUpgradeServiceImpl(f.store, f.admission, f.recovery, null, null);
        var problem = new BusinessException("injected " + point);
        if (point.equals("roles")) {
            org.mockito.Mockito.doThrow(problem).when(f.admission).assertTargetRolesMatch(any(), any());
        }
        doAnswer(inv -> {
            if (point.equals("plan")) {
                throw problem;
            }
            ServiceUpgradeAttemptEntity attempt = inv.getArgument(0);
            f.store.updateNodePlan(attempt.getUpgradeId(), nodePlan("fixture-node"));
            return null;
        }).when(f.admission).pinNodePlan(any());
        var executor = mock(ServiceRoleExecutor.class);
        if (point.equals("config")) {
            org.mockito.Mockito.doThrow(problem).when(executor).prepareRoleInfoWithoutConfig(any());
        }
        doAnswer(inv -> {
            if (point.equals("ready")) {
                ServiceUpgradeAttemptEntity attempt = inv.getArgument(0);
                f.store.pinCommandFenceReady(attempt.getUpgradeId(), commandId, nodePlan("fixture-node"), List.of("fixture-node"));
            }
            throw problem;
        }).when(f.admission).openCommandFence(any(), eq(commandId));
        var tx = new TransactionTemplate(new DataSourceTransactionManager(f.db));
        tx.executeWithoutResult(status -> assertThatThrownBy(() -> executeDeployment(f, upgrades, commandId, stateful, executor))
                .isInstanceOf(BusinessException.class).hasMessageContaining("injected " + point));
    }

    private static void executeDeployment(Fixture f, ServiceUpgradeService upgrades, String commandId, boolean stateful, ServiceRoleExecutor executor) {
        ServiceNode node = new ServiceNode();
        node.setServiceName("ZOOKEEPER");
        node.setCommandType(CommandType.UPGRADE_SERVICE);
        node.setCommandId(commandId);
        var role = rollbackRole("FixtureMaster", "fixture-node", 1);
        role.setServiceInstanceId(INSTANCE_ID);
        node.setMasterRoles(List.of(role));
        var groups = mock(ClusterServiceRoleGroupConfigService.class);
        if (stateful) {
            new StatefulFullStopUpgradeStrategy(upgrades, f.admission, f.store, f.workers, executor, groups).execute(node);
        } else {
            new StatelessDirectUpgradeStrategy(upgrades, f.admission, f.store, f.workers, executor, groups).execute(node);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void retryCanOpenFenceAndStopOldRolesWithoutReplayingOldCommand(boolean stateful) throws Exception {
        try (Fixture f = new Fixture(true)) {
            StatelessFixture dag = new StatelessFixture(f);
            String id = prepareDeployment(f, dag, stateful);
            String first = dag.admission.executeUpgrade(CLUSTER_ID, id, "admin").commandId();
            failDeployment(f, first, stateful, "fence");
            when(f.workers.executeServiceUpgrade(eq("fixture-node"), any(), anyLong())).thenAnswer(inv -> recoveryReply(inv.getArgument(1), ServiceUpgradeResult.COMMAND_FENCE_READY));
            String retry = dag.admission.executeUpgrade(CLUSTER_ID, id, "admin").commandId();
            var service = new ServiceUpgradeServiceImpl(f.store, dag.admission, f.recovery, null, null);
            assertThatThrownBy(() -> service.executeWithInstanceLock(INSTANCE_ID, first, CommandType.UPGRADE_SERVICE,
                    () -> f.store.stopWithFailure(id, false, "LATE", "late"))).isInstanceOf(BusinessException.class);
            when(f.admission.findByCommandId(retry)).thenAnswer(inv -> f.store.findByCommandId(retry));
            doAnswer(inv -> {
                dag.admission.openCommandFence(inv.getArgument(0), retry);
                return null;
            }).when(f.admission).openCommandFence(any(), eq(retry));
            // 在读取旧角色时模拟丢锁，停在真实的 STOPPING_OLD_ROLES 边界，不派发停机。
            when(f.admission.sourceRoles(any())).thenThrow(new ServiceUpgradeAttemptStore.ExecutionLockLostException("stop boundary"));
            var retryService = new ServiceUpgradeServiceImpl(f.store, f.admission, f.recovery, null, null);
            assertThatThrownBy(() -> executeDeployment(f, retryService, retry, stateful, mock(ServiceRoleExecutor.class)))
                    .isInstanceOf(ServiceUpgradeAttemptStore.ExecutionLockLostException.class).hasMessageContaining("stop boundary");
            assertThat(f.store.findByUpgradeId(id).getPhase()).isEqualTo("STOPPING_OLD_ROLES");
            assertThat(f.store.findByUpgradeId(id).getCommandId()).isEqualTo(retry);
        }
    }

    @Test
    void failedRetryBuildRollsBackUnbindingAndPreservesCancellation() throws Exception {
        try (Fixture f = new Fixture(true)) {
            StatelessFixture dag = new StatelessFixture(f);
            String id = dag.prepare();
            String command = dag.admission.executeUpgrade(CLUSTER_ID, id, "admin").commandId();
            failDeployment(f, command, false, "plan");
            var before = f.store.findByUpgradeId(id);
            when(dag.definitions.getAllServiceRoleList(TARGET_FRAME_ID)).thenReturn(new ArrayList<>());
            assertThatThrownBy(() -> dag.admission.executeUpgrade(CLUSTER_ID, id, "admin"))
                    .isInstanceOf(BusinessException.class).hasMessageContaining("缺少可升级角色主机拓扑");
            var after = f.store.findByUpgradeId(id);
            assertThat(after.getCommandId()).isEqualTo(command);
            assertThat(after.getOperationHistoryJson()).isEqualTo(before.getOperationHistoryJson());
            assertThat(f.recovery.cancel(CLUSTER_ID, id, "admin").getPhase()).isEqualTo("CANCELLED");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "[{\"operation\":\"UNKNOWN\"}]"})
    void missingOrUnverifiedDispatchHistoryBlocksCancellationAndRetry(String history) throws Exception {
        try (Fixture f = new Fixture(true)) {
            StatelessFixture dag = new StatelessFixture(f);
            String id = dag.prepare();
            String command = dag.admission.executeUpgrade(CLUSTER_ID, id, "admin").commandId();
            f.mapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<ServiceUpgradeAttemptEntity>()
                    .eq(ServiceUpgradeAttemptEntity::getUpgradeId, id)
                    .set(ServiceUpgradeAttemptEntity::getOperationHistoryJson, history));
            f.store.withExecutionLock(INSTANCE_ID, () -> {
                assertThatThrownBy(() -> f.store.retainBeforeDispatchFailure(id, command, "uncertain"))
                        .isInstanceOf(BusinessException.class);
                return null;
            });
            var failed = f.commandMapper.selectById(command);
            failed.setCommandState(CommandState.FAILED);
            f.commandMapper.updateById(failed);
            assertThatThrownBy(() -> f.recovery.cancel(CLUSTER_ID, id, "admin")).isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> dag.admission.executeUpgrade(CLUSTER_ID, id, "admin")).isInstanceOf(BusinessException.class);
            assertThat(f.store.findActive(INSTANCE_ID).getCommandId()).isEqualTo(command);
        }
    }

    @Test
    void readyWrittenBeforeLocalFlagMustStillFail() throws Exception {
        try (Fixture f = new Fixture(true)) {
            StatelessFixture dag = new StatelessFixture(f);
            String id = dag.prepare();
            String command = dag.admission.executeUpgrade(CLUSTER_ID, id, "admin").commandId();
            failDeployment(f, command, false, "ready");
            assertThat(f.store.findByUpgradeId(id).getPhase()).isEqualTo("FAILED");
            assertThatThrownBy(() -> f.recovery.cancel(CLUSTER_ID, id, "admin")).isInstanceOf(BusinessException.class);
        }
    }

    @Test
    void installPreflightClosureCannotReleaseAnUpgradeReservation() throws Exception {
        try (Fixture f = new Fixture(true)) {
            StatelessFixture stateless = new StatelessFixture(f);
            String dispatched = stateless.prepare();
            var bound = stateless.admission.executeUpgrade(CLUSTER_ID, dispatched, "admin");
            var tx = new TransactionTemplate(new DataSourceTransactionManager(f.db));
            f.store.withExecutionLock(INSTANCE_ID, () -> {
                assertThatThrownBy(() -> tx.executeWithoutResult(status -> f.store.closeRejectedPreflight(
                        CLUSTER_ID, dispatched, bound.commandId(), "missing target config")))
                        .isInstanceOf(BusinessException.class).hasMessageContaining("保留升级占位");
                f.store.updateNodePlan(dispatched, nodePlan("fixture-node"));
                f.store.pinCommandFenceReady(dispatched, bound.commandId(), nodePlan("fixture-node"), List.of("fixture-node"));
                assertThatThrownBy(() -> tx.executeWithoutResult(status -> f.store.closeRejectedPreflight(
                        CLUSTER_ID, dispatched, bound.commandId(), "missing target config")))
                        .isInstanceOf(BusinessException.class).hasMessageContaining("保留升级占位");
                return null;
            });
            assertThat(f.store.findActive(INSTANCE_ID).getUpgradeId()).isEqualTo(dispatched);
            assertThat(f.commandMapper.selectById(bound.commandId()).getCommandState()).isEqualTo(CommandState.RUNNING);
        }
    }

    @Test
    void prepareRejectsDeletingClusterEvenWhenTheEarlierAdmissionReadSawItAvailable() throws Exception {
        try (Fixture f = new Fixture(true)) {
            StatelessFixture stateless = new StatelessFixture(f);
            try (
                    var connection = f.db.getConnection();
                    var statement = connection.prepareStatement("UPDATE t_ddh_cluster_info SET cluster_state = ? WHERE id = ?")) {
                statement.setInt(1, ClusterState.DELETING.getValue());
                statement.setInt(2, CLUSTER_ID);
                statement.executeUpdate();
            }

            assertThatThrownBy(stateless::prepare).isInstanceOf(BusinessException.class).hasMessageContaining("正在删除");
            assertThat(f.mapper.selectCount(null)).isZero();
        }
    }

    @Test
    void preparedAttemptCanCancelAndRejectsRollbackBeforeAnyWorkerRpc() throws Exception {
        try (Fixture f = new Fixture()) {
            f.mapper.insert(f.attempt("upg-prep", "UPGRADE", ServiceUpgradePhase.PREPARED, null, "{}"));

            assertThatThrownBy(() -> f.recovery.confirmRollbackStop(CLUSTER_ID, "upg-prep", true, "admin"))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("未进入执行阶段");
            verifyNoInteractions(f.workers);

            var cancelled = f.recovery.cancel(CLUSTER_ID, "upg-prep", "admin-1");
            assertThat(cancelled.getPhase()).isEqualTo("CANCELLED");
            assertThat(cancelled.getCancelledBy()).isEqualTo("admin-1");
            assertThat(cancelled.getCancelledTime()).isNotNull();
            assertThat(f.store.findActive(INSTANCE_ID)).isNull();
        }
    }

    @Test
    void currentSummaryCarriesTheActiveUpgradeId() throws Exception {
        try (Fixture f = new Fixture()) {
            f.mapper.insert(f.attempt("upg-summary", "UPGRADE", ServiceUpgradePhase.PREPARED, null, "{}"));

            assertThat(f.store.findCurrentSummaries(CLUSTER_ID, List.of(INSTANCE_ID)).get(INSTANCE_ID))
                    .extracting(ServiceUpgradeAttemptEntity::getUpgradeId).isEqualTo("upg-summary");
        }
    }

    @Test
    void readyFenceRequiresRevocationEvenBeforeTheFirstNodeReceipt() throws Exception {
        try (Fixture f = new Fixture(true)) {
            StatelessFixture stateless = new StatelessFixture(f);
            String upgradeId = stateless.prepare();
            var command = stateless.admission.executeUpgrade(CLUSTER_ID, upgradeId, "admin");
            var tx = new TransactionTemplate(new DataSourceTransactionManager(f.db));
            var snapshot = f.store.withExecutionLock(INSTANCE_ID, () -> {
                String plan = nodePlan("fixture-node");
                f.store.updateNodePlan(upgradeId, plan);
                tx.executeWithoutResult(status -> f.store.pinCommandFenceReady(upgradeId, command.commandId(), plan,
                        List.of("fixture-node")));
                return tx.execute(status -> f.store.reconciliationSnapshot(CLUSTER_ID, upgradeId, command.commandId()));
            });

            assertThat(snapshot.beforeDispatch()).isFalse();
            assertThat(snapshot.hosts()).containsExactly("fixture-node");
        }
    }

    @Test
    void statefulRollbackAfterMigrationFailureRequiresUntouchedTargetProof() throws Exception {
        try (Fixture f = new Fixture(); var lifecycle = mockStatic(ServiceLifecycleUtils.class)) {
            String upgradeId = "upg-migration-failed";
            ServiceUpgradeAttemptEntity attempt = f.attempt(upgradeId, "UPGRADE",
                    ServiceUpgradePhase.INDETERMINATE, "cmd-timeout",
                    "{\"node-1\":{\"nodeKind\":\"EXISTING\",\"currentInstallDir\":\"ds-3.4.1\","
                            + "\"targetInstallDir\":\"ds-3.4.3\",\"stableLink\":\"ds\"}}");
            attempt.setServiceName("DS");
            prepareRecoveryFixture(f, attempt);
            f.mapper.insert(attempt);
            ServiceRoleInfo target = new ServiceRoleInfo();
            target.setName("AlertServer");
            target.setHostname("node-1");
            target.setRoleType(ServiceRoleType.MASTER);
            lifecycle.when(() -> ServiceLifecycleUtils.stopService(target))
                    .thenReturn(ExecResult.error("目标目录不属于当前升级尝试"));
            when(f.admission.targetRoles(any())).thenReturn(List.of(target));
            ServiceUpgradeRequest inspect = ServiceUpgradeRequest.newBuilder()
                    .setOperation(ServiceUpgradeOperation.INSPECT_NODE)
                    .setUpgradeId(upgradeId)
                    .setCommandId("recovery-cmd-timeout")
                    .setTargetPackageSha256(SHA256)
                    .build();
            when(f.admission.nodeRequest(any(), eq(ServiceUpgradeOperation.INSPECT_NODE), eq(target)))
                    .thenReturn(inspect);
            when(f.workers.executeServiceUpgrade(eq("node-1"), eq(inspect), anyLong()))
                    .thenReturn(ServiceUpgradeReply.newBuilder()
                            .setUpgradeId(upgradeId)
                            .setCommandId("recovery-cmd-timeout")
                            .setTargetPackageSha256(SHA256)
                            .setResult(ServiceUpgradeResult.INDETERMINATE)
                            .build());

            assertThatThrownBy(() -> f.recovery.confirmRollbackStop(CLUSTER_ID, upgradeId, true, "operator"))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("未获得新版节点未变更的明确回执");

            when(f.workers.executeServiceUpgrade(eq("node-1"), eq(inspect), anyLong()))
                    .thenReturn(ServiceUpgradeReply.newBuilder()
                            .setUpgradeId(upgradeId)
                            .setCommandId("recovery-cmd-timeout")
                            .setTargetPackageSha256(SHA256)
                            .setResult(ServiceUpgradeResult.NODE_UNTOUCHED)
                            .build());
            var confirmed = f.recovery.confirmRollbackStop(CLUSTER_ID, upgradeId, true, "operator");
            assertThat(confirmed.getPhase()).isEqualTo("ROLLBACK_WAIT_BACKUP_RESTORE");
            verify(f.workers, times(2)).executeServiceUpgrade("node-1", inspect, 30);
            lifecycle.verifyNoInteractions();
        }
    }

    @Test
    void statefulRollbackInspectRejectsIdentityMismatchAndStopsSourceWithSourceIdentity() throws Exception {
        try (
                Fixture f = new Fixture();
                var lifecycle = mockStatic(ServiceLifecycleUtils.class);
                var commandUtils = mockStatic(ServiceCommandUtils.class)) {
            String upgradeId = "upg-source-identity";
            ServiceUpgradeAttemptEntity attempt = f.attempt(upgradeId, "UPGRADE",
                    ServiceUpgradePhase.INDETERMINATE, "cmd-timeout",
                    "{\"node-1\":{\"nodeKind\":\"EXISTING\",\"currentInstallDir\":\"ds-3.4.1\","
                            + "\"targetInstallDir\":\"ds-3.4.3\",\"stableLink\":\"ds\"}}");
            attempt.setServiceName("DS");
            prepareRecoveryFixture(f, attempt);
            f.mapper.insert(attempt);

            ServiceRoleInfo target = new ServiceRoleInfo();
            target.setName("AlertServer");
            target.setHostname("node-1");
            target.setRoleType(ServiceRoleType.MASTER);
            target.setSortNum(2);
            ServiceRoleInfo source = new ServiceRoleInfo();
            source.setName("AlertServer");
            source.setHostname("node-1");
            source.setRoleType(ServiceRoleType.MASTER);
            source.setSortNum(2);
            source.setUpgradeId(upgradeId);
            source.setExpectedPackageSha256(SHA256);

            when(f.admission.targetRoles(any())).thenReturn(List.of(target));
            when(f.admission.sourceRoles(any())).thenReturn(List.of(source));

            ServiceUpgradeRequest inspect = ServiceUpgradeRequest.newBuilder()
                    .setOperation(ServiceUpgradeOperation.INSPECT_NODE)
                    .setUpgradeId(upgradeId)
                    .setCommandId("recovery-cmd-timeout")
                    .setTargetPackageSha256(SHA256)
                    .build();
            when(f.admission.nodeRequest(any(), eq(ServiceUpgradeOperation.INSPECT_NODE), eq(target)))
                    .thenReturn(inspect);

            // Wrong commandId must be rejected even if Worker claims NODE_UNTOUCHED.
            when(f.workers.executeServiceUpgrade(eq("node-1"), eq(inspect), anyLong()))
                    .thenReturn(ServiceUpgradeReply.newBuilder()
                            .setUpgradeId(upgradeId)
                            .setCommandId("cmd-other")
                            .setTargetPackageSha256(SHA256)
                            .setResult(ServiceUpgradeResult.NODE_UNTOUCHED)
                            .build());
            assertThatThrownBy(() -> f.recovery.confirmRollbackStop(CLUSTER_ID, upgradeId, true, "operator"))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("未获得新版节点未变更的明确回执");
            assertThat(f.store.findActive(INSTANCE_ID)).isNotNull();
            lifecycle.verifyNoInteractions();

            // Valid NODE_UNTOUCHED skips target stop but still stops source role with cleared upgrade identity.
            when(f.workers.executeServiceUpgrade(eq("node-1"), eq(inspect), anyLong()))
                    .thenReturn(ServiceUpgradeReply.newBuilder()
                            .setUpgradeId(upgradeId)
                            .setCommandId("recovery-cmd-timeout")
                            .setTargetPackageSha256(SHA256)
                            .setResult(ServiceUpgradeResult.NODE_UNTOUCHED)
                            .build());
            List<ServiceRoleInfo> stoppedRoles = new ArrayList<>();
            lifecycle.when(() -> ServiceLifecycleUtils.stopService(any())).thenAnswer(inv -> {
                ServiceRoleInfo role = inv.getArgument(0);
                stoppedRoles.add(role);
                assertThat(role.getUpgradeId()).isNull();
                assertThat(role.getExpectedPackageSha256()).isNull();
                return ExecResult.success(ServiceRoleStopHelper.DS_STOP_VERIFIED);
            });

            var confirmed = f.recovery.confirmRollbackStop(CLUSTER_ID, upgradeId, true, "operator");
            assertThat(confirmed.getPhase()).isEqualTo("ROLLBACK_WAIT_BACKUP_RESTORE");
            assertThat(stoppedRoles).containsExactly(source);
            lifecycle.verify(() -> ServiceLifecycleUtils.stopService(target), never());
        }
    }

    @Test
    void statefulRollbackStopsPreparedTargetRolesAndInspectsPreparedSourceRolesReadOnly() throws Exception {
        try (
                Fixture f = new Fixture();
                var lifecycle = mockStatic(ServiceLifecycleUtils.class);
                var commandUtils = mockStatic(ServiceCommandUtils.class)) {
            String upgradeId = "upg-mixed-nodes";
            ServiceUpgradeAttemptEntity attempt = f.attempt(upgradeId, "UPGRADE",
                    ServiceUpgradePhase.INDETERMINATE, "cmd-mixed",
                    "{\"node-a\":{\"nodeKind\":\"EXISTING\",\"currentInstallDir\":\"ds-3.4.1\","
                            + "\"targetInstallDir\":\"ds-3.4.3\",\"stableLink\":\"ds\"},"
                            + "\"node-b\":{\"nodeKind\":\"EXISTING\",\"currentInstallDir\":\"ds-3.4.1\","
                            + "\"targetInstallDir\":\"ds-3.4.3\",\"stableLink\":\"ds\"},"
                            + "\"node-c\":{\"nodeKind\":\"ADDED\",\"currentInstallDir\":\"\","
                            + "\"targetInstallDir\":\"ds-3.4.3\",\"stableLink\":\"ds\"}}");
            attempt.setServiceName("DS");
            attempt.setNodeStateJson("""
                    {"node-a":{"_service":{"PREPARE_NODE":"NODE_PREPARED"}},
                     "node-c":{"_service":{"PREPARE_NODE":"NODE_PREPARED"}}}
                    """);
            attempt.setOperationHistoryJson(UpgradeJson.toJson(List.of(Map.of(
                    "operation", "COMMAND_FENCE_V1_READY", "upgradeId", upgradeId, "commandId", "cmd-mixed",
                    "protocolVersion", 1, "clusterId", CLUSTER_ID, "serviceInstanceId", INSTANCE_ID,
                    "hosts", List.of("node-a", "node-b", "node-c")),
                    Map.of(
                            "operation", "INSTALL_TARGET_ROLE", "hostname", "node-a", "result", "IN_PROGRESS"))));
            prepareRecoveryFixture(f, attempt);
            f.mapper.insert(attempt);

            ServiceRoleInfo targetA = new ServiceRoleInfo();
            targetA.setName("MasterServer");
            targetA.setHostname("node-a");
            targetA.setRoleType(ServiceRoleType.MASTER);
            targetA.setSortNum(1);
            ServiceRoleInfo targetB = new ServiceRoleInfo();
            targetB.setName("WorkerServer");
            targetB.setHostname("node-b");
            targetB.setRoleType(ServiceRoleType.WORKER);
            targetB.setSortNum(2);

            ServiceRoleInfo sourceA = new ServiceRoleInfo();
            sourceA.setName("MasterServer");
            sourceA.setHostname("node-a");
            sourceA.setRoleType(ServiceRoleType.MASTER);
            sourceA.setSortNum(1);
            ServiceRoleInfo sourceB = new ServiceRoleInfo();
            sourceB.setName("WorkerServer");
            sourceB.setHostname("node-b");
            sourceB.setRoleType(ServiceRoleType.WORKER);
            sourceB.setSortNum(2);

            ServiceRoleInfo reservedTarget = rollbackRole("WorkerServer", "node-c", 3);
            when(f.admission.targetRoles(any())).thenReturn(List.of(targetA, targetB, reservedTarget));
            when(f.admission.sourceRoles(any())).thenReturn(List.of(sourceA, sourceB));

            ServiceUpgradeRequest inspectB = ServiceUpgradeRequest.newBuilder()
                    .setOperation(ServiceUpgradeOperation.INSPECT_NODE)
                    .setUpgradeId(upgradeId)
                    .setCommandId("recovery-cmd-mixed")
                    .setTargetPackageSha256(SHA256)
                    .build();
            when(f.admission.nodeRequest(any(), eq(ServiceUpgradeOperation.INSPECT_NODE), eq(targetB)))
                    .thenReturn(inspectB);
            when(f.workers.executeServiceUpgrade(eq("node-b"), eq(inspectB), anyLong()))
                    .thenReturn(ServiceUpgradeReply.newBuilder()
                            .setUpgradeId(upgradeId)
                            .setCommandId("recovery-cmd-mixed")
                            .setTargetPackageSha256(SHA256)
                            .setResult(ServiceUpgradeResult.NODE_UNTOUCHED)
                            .build());
            when(f.admission.nodeRequest(any(), eq(ServiceUpgradeOperation.INSPECT_NODE), eq(reservedTarget))).thenReturn(inspectB);
            when(f.workers.executeServiceUpgrade(eq("node-c"), eq(inspectB), anyLong())).thenReturn(ServiceUpgradeReply.newBuilder()
                    .setUpgradeId(upgradeId)
                    .setCommandId("recovery-cmd-mixed")
                    .setTargetPackageSha256(SHA256)
                    .setResult(ServiceUpgradeResult.NODE_PREPARED)
                    .setNodeKind(ServiceNodeKind.ADDED)
                    .setTargetInstallReserved(true)
                    .setNodeStateJson("""
                            {"nodeKind":"ADDED","currentInstallDir":"","targetInstallDir":"ds-3.4.3","stableLink":"ds",
                             "sourceExisted":false,"stableLinkExisted":false,"originalLinkTarget":"","targetWasAbsent":true}
                            """)
                    .build());

            List<ServiceRoleInfo> stopped = new ArrayList<>();
            lifecycle.when(() -> ServiceLifecycleUtils.stopService(any())).thenAnswer(inv -> {
                ServiceRoleInfo role = inv.getArgument(0);
                stopped.add(role);
                return ExecResult.success(ServiceRoleStopHelper.DS_STOP_VERIFIED);
            });

            List<DsCommandIdentity> inspectedIdentities = new ArrayList<>();
            try (
                    var statuses = mockConstruction(ServiceStatusHandler.class,
                            (handler, ctx) -> when(handler.handlerRequest(eq(sourceA), any(DsCommandIdentity.class)))
                                    .thenAnswer(inv -> {
                                        ServiceRoleInfo role = inv.getArgument(0);
                                        assertThat(role.getUpgradeId()).isNull();
                                        assertThat(role.getExpectedPackageSha256()).isNull();
                                        inspectedIdentities.add(inv.getArgument(1));
                                        return ExecResult.error(ServiceRoleStopHelper.DS_STOP_VERIFIED);
                                    }))) {
                var confirmed = f.recovery.confirmRollbackStop(CLUSTER_ID, upgradeId, true, "operator");
                assertThat(confirmed.getPhase()).isEqualTo("ROLLBACK_WAIT_BACKUP_RESTORE");
                assertThat(statuses.constructed()).hasSize(1);
            }

            // node-a target stopped with upgrade ownership; node-b target skipped; node-b source stopped with source identity.
            assertThat(stopped).containsExactly(targetA, sourceB);
            assertThat(f.store.findByUpgradeId(upgradeId).getOperationHistoryJson()).contains("TARGET_INSTALL_RESERVED");
            assertThat(targetA.getUpgradeId()).isEqualTo(upgradeId);
            assertThat(targetA.getExpectedPackageSha256()).isEqualTo(SHA256);
            assertThat(sourceB.getUpgradeId()).isNull();
            assertThat(sourceB.getExpectedPackageSha256()).isNull();
            assertThat(inspectedIdentities).singleElement().satisfies(id -> {
                assertThat(id.upgradeId()).isEqualTo(upgradeId);
                assertThat(id.commandId()).isEqualTo("recovery-cmd-mixed");
            });
            verify(f.workers, times(1)).executeServiceUpgrade("node-b", inspectB, 30);
        }
    }

    @Test
    void dsMigrationAdapterVerifyQuiescenceSetsMutationDispatchedAndCommandId() {
        WorkerCallAdapter workers = mock(WorkerCallAdapter.class);
        DsMigrationAdapter adapter = new DsMigrationAdapter(workers);

        ServiceUpgradeAttemptEntity attempt = new ServiceUpgradeAttemptEntity();
        attempt.setUpgradeId("upg-q");
        attempt.setClusterId(CLUSTER_ID);
        attempt.setServiceInstanceId(INSTANCE_ID);
        attempt.setCommandId("cmd-q");
        attempt.setCurrentInstallDir("apache-dolphinscheduler-3.4.1-bin");
        attempt.setSourceProgramVersion("3.4.1");
        attempt.setSchemaFingerprint("b".repeat(64));
        attempt.setTargetPackageSha256(SHA256);
        attempt.setNodeStateJson("{\"host-1\":{\"_service\":{\"MIGRATE_SCHEMA\":\"INDETERMINATE\"}}}");

        ServiceRoleInfo anchor = new ServiceRoleInfo();
        anchor.setHostname("host-1");

        adapter.verifyQuiescence(attempt, anchor, null);

        ArgumentCaptor<ServiceUpgradeRequest> captor = ArgumentCaptor.forClass(ServiceUpgradeRequest.class);
        verify(workers).executeServiceUpgrade(eq("host-1"), captor.capture(), eq(60L));
        ServiceUpgradeRequest req = captor.getValue();
        assertThat(req.getOperation()).isEqualTo(ServiceUpgradeOperation.VERIFY_MIGRATION_QUIESCENCE);
        assertThat(req.getCommandId()).isEqualTo("cmd-q");
        assertThat(req.hasSchemaMutationDispatched()).isTrue();
        assertThat(req.getSchemaMutationDispatched()).isTrue();

        attempt.setNodeStateJson("{\"host-1\":{\"_service\":{\"MIGRATE_SCHEMA\":\"REJECTED_UNTOUCHED\"}}}");
        adapter.verifyQuiescence(attempt, anchor, null);
        verify(workers, times(2)).executeServiceUpgrade(eq("host-1"), captor.capture(), eq(60L));
        assertThat(captor.getValue().hasSchemaMutationDispatched()).isTrue();
        assertThat(captor.getValue().getSchemaMutationDispatched()).isFalse();
    }

    @Test
    void statelessPrepareCanBeCancelledAfterExecutionRollsBackAndCancellationIsIdempotent() throws Exception {
        try (Fixture f = new Fixture(true)) {
            StatelessFixture stateless = new StatelessFixture(f);
            String upgradeId = stateless.prepare();
            ServiceUpgradeAttemptEntity prepared = f.store.findByUpgradeId(upgradeId);
            assertThat(prepared.getOperationHistoryJson()).contains("PREPARE_ADMISSION");
            assertThat(prepared.getCommandId()).isNull();

            when(stateless.definitions.getAllServiceRoleList(TARGET_FRAME_ID)).thenReturn(new ArrayList<>());
            assertThatThrownBy(() -> stateless.admission.executeUpgrade(CLUSTER_ID, upgradeId, "admin"))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("缺少可升级角色主机拓扑");
            assertThat(f.commandMapper.selectCount(null)).isZero();
            ServiceUpgradeAttemptEntity rolledBack = f.store.findByUpgradeId(upgradeId);
            assertThat(rolledBack.getCommandId()).isNull();
            assertThat(rolledBack.getOperationHistoryJson()).isEqualTo(prepared.getOperationHistoryJson());
            verifyNoInteractions(stateless.executor);

            var cancelled = f.recovery.cancel(CLUSTER_ID, upgradeId, "admin");
            var repeated = f.recovery.cancel(CLUSTER_ID, upgradeId, "another-admin");
            assertThat(cancelled.getPhase()).isEqualTo("CANCELLED");
            assertThat(repeated.getCancelledBy()).isEqualTo("admin");
            assertThat(f.store.findActive(INSTANCE_ID)).isNull();
            var history = com.alibaba.fastjson2.JSON.parseArray(f.store.findByUpgradeId(upgradeId).getOperationHistoryJson(), JSONObject.class);
            assertThat(history).extracting(event -> event.getString("operation"))
                    .containsExactly("PREPARE_ADMISSION", "CANCEL_PREPARED");
            assertThat(f.commandMapper.selectCount(null)).isZero();
        }
    }

    @Test
    void statelessDagRoundTripsMultiArchitectureRolesAndDispatchSeesCommittedCommand() throws Exception {
        try (Fixture f = new Fixture(true)) {
            StatelessFixture stateless = new StatelessFixture(f);
            String upgradeId = stateless.prepare();
            var written = new AtomicReference<ServiceNode>();
            doAnswer(call -> {
                List<com.datasophon.dao.entity.dag.NodeDefinitionEntity> nodes = call.getArgument(1);
                written.set(JSONObject.parseObject(nodes.getFirst().getNodeConfig(), ServiceNode.class));
                return null;
            }).when(stateless.dag).saveNodes(eq("upgrade-dag"), any());
            var committedCommand = new CompletableFuture<String>();
            doAnswer(call -> {
                try (
                        var connection = f.db.getConnection();
                        var statement = connection.prepareStatement("SELECT command_id FROM t_ddh_cluster_service_command");
                        var rows = statement.executeQuery()) {
                    committedCommand.complete(rows.next() ? rows.getString(1) : null);
                } catch (Exception error) {
                    committedCommand.completeExceptionally(error);
                }
                return null;
            }).when(stateless.executor).execDAG(any());

            var result = stateless.admission.executeUpgrade(CLUSTER_ID, upgradeId, "admin");
            assertThat(result.dagId()).isEqualTo("upgrade-dag");
            assertThat(committedCommand.get(5, TimeUnit.SECONDS)).isEqualTo(result.commandId());
            assertThat(written.get().getMasterRoles()).singleElement().satisfies(role -> {
                assertThat(role.getArchInfoMap()).containsOnlyKeys("x86_64", "aarch64");
                assertThat(role.getArchInfoMap().get("x86_64").getPackageName()).isEqualTo("zk-3.8.4-x86.tar.gz");
                assertThat(role.getArchInfoMap().get("aarch64").getPackageName()).isEqualTo("zk-3.8.4-arm.tar.gz");
                assertThat(role.getUpgradeId()).isEqualTo(upgradeId);
                assertThat(role.getExpectedPackageSha256()).isEqualTo(SHA256);
                assertThat(role.getMetaPath()).isEqualTo("3.8.4");
            });
        }
    }

    @Test
    void rejectedDagDispatchIsVisibleAndLeavesTheCommittedCommandFailed() throws Exception {
        try (Fixture f = new Fixture(true)) {
            StatelessFixture stateless = new StatelessFixture(f);
            String upgradeId = stateless.prepare();
            org.mockito.Mockito.doThrow(new org.springframework.core.task.TaskRejectedException("executor full"))
                    .when(stateless.executor).execDAG(any());
            assertThatThrownBy(() -> stateless.admission.executeUpgrade(CLUSTER_ID, upgradeId, "admin"))
                    .isInstanceOf(BusinessException.class).hasMessageContaining("调度线程池拒绝");
            var command = f.commandMapper.selectList(null).getFirst();
            assertThat(command.getCommandState()).isEqualTo(CommandState.FAILED);
            assertThat(f.store.findActive(INSTANCE_ID).getUpgradeId()).isEqualTo(upgradeId);
        }
    }

    @Test
    void closesFailedInstallWithoutSideEffectsSoRetryCanProceed() throws Exception {
        try (Fixture f = new Fixture()) {
            f.instance.setServiceState(ServiceState.WAIT_INSTALL);
            f.instanceMapper.updateById(f.instance);
            f.mapper.insert(f.attempt("inst-fail", "INSTALL", ServiceUpgradePhase.PREPARED, "cmd-inst", "{}"));
            f.insertCommand("cmd-inst", CommandType.INSTALL_SERVICE, CommandState.FAILED);

            var closed = f.recovery.closeFailedInstall(CLUSTER_ID, "inst-fail", true, false, null, "admin");
            assertThat(closed.getPhase()).isEqualTo("CANCELLED");
            assertThat(f.store.findActive(INSTANCE_ID)).isNull();

            ServiceUpgradeAttemptEntity retry = f.attempt("inst-retry", "INSTALL", ServiceUpgradePhase.PREPARED,
                    "cmd-inst-2", "{}");
            retry.setActiveServiceInstanceId(null);
            f.store.createInstallAfterAdmission(retry);
            assertThat(f.store.findActive(INSTANCE_ID).getUpgradeId()).isEqualTo("inst-retry");
        }
    }

    @Test
    void schemaLessInstallPreflightFailureReleasesThePlaceholderAndKeepsTheConfigError() throws Exception {
        try (Fixture f = new Fixture(true)) {
            f.instance.setServiceState(ServiceState.WAIT_INSTALL);
            f.instanceMapper.updateById(f.instance);
            String upgradeId = "install-preflight";
            String commandId = "cmd-preflight";
            ServiceUpgradeAttemptEntity attempt = f.attempt(upgradeId, "INSTALL", ServiceUpgradePhase.PREPARED,
                    commandId, "{}");
            f.insertCommand(commandId, CommandType.INSTALL_SERVICE, CommandState.RUNNING);
            TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(f.db));
            tx.executeWithoutResult(status -> f.store.createInstallAfterAdmission(attempt));

            ServiceUpgradeService upgrades = mock(ServiceUpgradeService.class);
            ServiceUpgradeAttemptStore attempts = mock(ServiceUpgradeAttemptStore.class);
            ServiceRoleExecutor executor = mock(ServiceRoleExecutor.class);
            doAnswer(invocation -> {
                throw new BusinessException("bad yaml key");
            }).when(executor).prepareRoleInfoWithoutConfig(any());
            doAnswer(invocation -> {
                invocation.<Runnable>getArgument(3).run();
                return null;
            }).when(upgrades).executeWithInstanceLock(any(), any(), any(), any());
            doAnswer(invocation -> {
                f.store.assertExecutionLockHeld(invocation.getArgument(0));
                return null;
            }).when(attempts).assertExecutionLockHeld(any());
            when(upgrades.beginDeployment(commandId)).thenAnswer(invocation -> f.store.findByCommandId(commandId));
            when(f.admission.findByCommandId(commandId)).thenAnswer(invocation -> f.store.findByCommandId(commandId));
            doAnswer(invocation -> {
                tx.executeWithoutResult(status -> f.store.closeRejectedPreflight(invocation.getArgument(0),
                        invocation.getArgument(1), invocation.getArgument(2), invocation.getArgument(3)));
                return null;
            }).when(attempts).closeRejectedPreflight(eq(CLUSTER_ID), eq(upgradeId), eq(commandId), any());

            ServiceRoleInfo role = rollbackRole("ApiServer", "ddh-01", 1);
            role.setServiceInstanceId(INSTANCE_ID);
            ServiceNode node = new ServiceNode();
            node.setServiceName("ZOOKEEPER");
            node.setCommandId(commandId);
            node.setCommandType(CommandType.INSTALL_SERVICE);
            node.setMasterRoles(List.of(role));
            StatefulFullStopUpgradeStrategy strategy = new StatefulFullStopUpgradeStrategy(
                    upgrades, f.admission, attempts, mock(WorkerCallAdapter.class), executor,
                    mock(ClusterServiceRoleGroupConfigService.class));

            f.store.withExecutionLock(INSTANCE_ID, () -> {
                assertThatThrownBy(() -> strategy.execute(node))
                        .isInstanceOf(BusinessException.class)
                        .hasMessageContaining("目标角色配置预检失败")
                        .hasMessageContaining("bad yaml key");
                return null;
            });

            ServiceUpgradeAttemptEntity closed = f.store.findByUpgradeId(upgradeId);
            assertThat(closed.getPhase()).isEqualTo("CANCELLED");
            assertThat(closed.getLastError()).contains("bad yaml key");
            assertThat(f.store.findActive(INSTANCE_ID)).isNull();
            assertThat(f.commandMapper.selectById(commandId).getCommandState()).isEqualTo(CommandState.FAILED);
        }
    }

    @Test
    void installFailedBeforeFenceReadyReleasesItsPlaceholder() throws Exception {
        try (Fixture f = new Fixture(true)) {
            renameService(f, "DS");
            f.instance.setServiceState(ServiceState.WAIT_INSTALL);
            f.instanceMapper.updateById(f.instance);
            String upgradeId = "ds-install-before-fence";
            String commandId = "cmd-ds-before-fence";
            ServiceUpgradeAttemptEntity attempt = f.attempt(upgradeId, "INSTALL", ServiceUpgradePhase.PREPARED,
                    commandId, "{}");
            attempt.setServiceName("DS");
            f.insertCommand(commandId, CommandType.INSTALL_SERVICE, CommandState.RUNNING);
            renameCommand(f, commandId, "DS");
            TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(f.db));
            tx.executeWithoutResult(status -> f.store.createInstallAfterAdmission(attempt));
            f.store.withExecutionLock(INSTANCE_ID, () -> {
                f.store.stopWithFailure(upgradeId, false, "DEPLOYMENT", "UNIMPLEMENTED");
                return null;
            });

            f.seedCommandChildren(commandId);
            var closed = f.recovery.closeFailedInstall(CLUSTER_ID, upgradeId, true, true,
                    "fence never became ready", "admin");

            f.assertCommandChildrenFailed("派发前失败的新装命令已收口");
            assertThat(closed.getPhase()).isEqualTo("CANCELLED");
            assertThat(f.store.findActive(INSTANCE_ID)).isNull();
            assertThat(f.commandMapper.selectById(commandId).getCommandState()).isEqualTo(CommandState.FAILED);
        }
    }

    @Test
    void failedInstallNeedsVerifiedRevocationBeforeReleasingItsReservation() throws Exception {
        try (Fixture f = new Fixture(true)) {
            f.instance.setServiceState(ServiceState.WAIT_INSTALL);
            f.instanceMapper.updateById(f.instance);
            String upgradeId = "install-with-effects";
            String commandId = "cmd-install-with-effects";
            var attempt = f.attempt(upgradeId, "INSTALL", ServiceUpgradePhase.PREPARED, commandId, nodePlan("fixture-node"));
            f.insertCommand(commandId, CommandType.INSTALL_SERVICE, CommandState.FAILED);
            var tx = new TransactionTemplate(new DataSourceTransactionManager(f.db));
            tx.executeWithoutResult(status -> f.store.createInstallAfterAdmission(attempt));

            f.store.withExecutionLock(INSTANCE_ID, () -> {
                tx.executeWithoutResult(status -> f.store.pinCommandFenceReady(upgradeId, commandId,
                        attempt.getNodePlanJson(), List.of("fixture-node")));
                f.store.stopWithFailure(upgradeId, false, "INSTALL_TARGET", "fixture failure");
                assertThatThrownBy(() -> tx.execute(status -> f.store.closeFailedInstall(CLUSTER_ID, INSTANCE_ID, upgradeId, "admin")))
                        .isInstanceOf(BusinessException.class).hasMessageContaining("撤销");
                assertThatThrownBy(() -> tx.execute(status -> f.store.forceCloseFailedInstall(
                        CLUSTER_ID, INSTANCE_ID, upgradeId, "admin", "fixture cleanup complete")))
                        .isInstanceOf(BusinessException.class).hasMessageContaining("撤销凭据");
                assertThat(f.store.findActive(INSTANCE_ID).getUpgradeId()).isEqualTo(upgradeId);

                var snapshot = tx.execute(status -> f.store.reconciliationSnapshot(CLUSTER_ID, upgradeId, commandId));
                assertThat(snapshot.beforeDispatch()).isFalse();
                var checks = List.of(new ServiceUpgradeReconcileResponse.Check("REVOKE_COMMAND", "fixture-node", true,
                        "RPC_CHAINS_EXITED"));
                tx.executeWithoutResult(status -> f.store.finishReconciliation(snapshot, "admin", checks, Map.of()));
                when(f.roleInstanceMapper.selectCount(any())).thenReturn(1L, 0L);
                assertThatThrownBy(() -> tx.execute(status -> f.store.forceCloseFailedInstall(
                        CLUSTER_ID, INSTANCE_ID, upgradeId, "admin", "fixture cleanup complete")))
                        .isInstanceOf(BusinessException.class).hasMessageContaining("角色仍在运行");
                assertThat(f.store.findActive(INSTANCE_ID).getUpgradeId()).isEqualTo(upgradeId);
                var closed = tx.execute(status -> f.store.forceCloseFailedInstall(
                        CLUSTER_ID, INSTANCE_ID, upgradeId, "admin", "fixture cleanup complete"));
                assertThat(closed.getPhase()).isEqualTo("CANCELLED");
                assertThat(closed.getOperationHistoryJson()).contains("CONFIRM_FAILED_INSTALL_CLEANUP", "fixture cleanup complete");
                assertThat(f.store.findActive(INSTANCE_ID)).isNull();
                return null;
            });
        }
    }

    @Test
    void failedInstallCanCloseAfterExplicitCleanupAndVerifiedHostRevocation() throws Exception {
        for (CommandState commandState : List.of(CommandState.FAILED, CommandState.CANCEL)) {
            try (Fixture f = new Fixture(true)) {
                f.instance.setServiceState(ServiceState.WAIT_INSTALL);
                f.instanceMapper.updateById(f.instance);
                String upgradeId = "install-cleanup";
                String commandId = "cmd-cleanup";
                var attempt = f.attempt(upgradeId, "INSTALL", ServiceUpgradePhase.PREPARED, commandId, nodePlan("fixture-node"));
                f.insertCommand(commandId, CommandType.INSTALL_SERVICE, commandState);
                var tx = new TransactionTemplate(new DataSourceTransactionManager(f.db));
                tx.executeWithoutResult(status -> f.store.createInstallAfterAdmission(attempt));
                f.store.withExecutionLock(INSTANCE_ID, () -> {
                    tx.executeWithoutResult(status -> f.store.pinCommandFenceReady(upgradeId, commandId,
                            attempt.getNodePlanJson(), List.of("fixture-node")));
                    f.store.stopWithFailure(upgradeId, true, "INSTALL_TARGET", "interrupted install");
                    return null;
                });
                assertThatThrownBy(() -> f.recovery.closeFailedInstall(CLUSTER_ID, upgradeId, true, false, null, "admin"))
                        .hasMessageContaining("清理");
                f.insertCommand("cleanup-busy", CommandType.START_SERVICE, CommandState.RUNNING);
                assertThatThrownBy(() -> f.recovery.closeFailedInstall(CLUSTER_ID, upgradeId, true, true, "cleaned", "admin"))
                        .hasMessageContaining("在途命令");
                f.commandMapper.deleteById("cleanup-busy");
                verifyNoInteractions(f.workers);
                ServiceRoleInfo target = rollbackRole("QuorumPeerMain", "fixture-node", 1);
                when(f.admission.targetRoles(any())).thenReturn(List.of(target));
                ServiceUpgradeReply goodReply = ServiceUpgradeReply.newBuilder().setResult(ServiceUpgradeResult.COMMAND_REVOKED_QUIESCENT)
                        .setUpgradeId(upgradeId).setCommandId(commandId).setTargetPackageSha256(SHA256).build();
                when(f.workers.executeServiceUpgrade(eq("fixture-node"), any(), anyLong())).thenReturn(ServiceUpgradeReply.newBuilder()
                        .setResult(ServiceUpgradeResult.COMMAND_REVOKED_QUIESCENT).setUpgradeId(upgradeId).setCommandId(commandId)
                        .setTargetPackageSha256(SHA256).setUpgradeId("different-attempt").build(), goodReply, goodReply);
                assertThatThrownBy(() -> f.recovery.closeFailedInstall(CLUSTER_ID, upgradeId, true, true, "cleaned", "admin"))
                        .hasMessageContaining("未核实全部固定主机");
                assertThat(f.store.findActive(INSTANCE_ID)).isNotNull();
                AtomicBoolean roleRunning = new AtomicBoolean(true);
                try (
                        var statuses = mockConstruction(ServiceStatusHandler.class,
                                (handler, context) -> when(handler.handlerRequest(any(ServiceRoleInfo.class), any(DsCommandIdentity.class)))
                                        .thenAnswer(inv -> roleRunning.get() ? ExecResult.success() : ExecResult.error(ServiceRoleStopHelper.STOP_VERIFIED)))) {
                    assertThatThrownBy(() -> f.recovery.closeFailedInstall(CLUSTER_ID, upgradeId, true, true, "cleaned", "admin"))
                            .hasMessageContaining("角色仍在运行");
                    assertThat(f.store.findActive(INSTANCE_ID)).isNotNull();
                    roleRunning.set(false);
                    var closed = f.recovery.closeFailedInstall(CLUSTER_ID, upgradeId, true, true,
                            "isolated install directory and external database cleaned", "admin");
                    assertThat(closed.getPhase()).isEqualTo("CANCELLED");
                    assertThat(f.store.findActive(INSTANCE_ID)).isNull();
                    assertThat(f.store.findByUpgradeId(upgradeId).getOperationHistoryJson())
                            .contains("CONFIRM_FAILED_INSTALL_CLEANUP", "isolated install directory and external database cleaned");
                }
                verify(f.workers, times(3)).executeServiceUpgrade(eq("fixture-node"), org.mockito.ArgumentMatchers.argThat(
                        request -> request.getOperation() == ServiceUpgradeOperation.REVOKE_COMMAND), eq(30L));
            }
        }
    }

    @Test
    void dsAbsentStopReleasesAFailedInstallAndWeakProofsDoNot() throws Exception {
        try (Fixture f = new Fixture(true)) {
            String upgradeId = "ds-absent-stop";
            String commandId = "cmd-ds-absent";
            prepareRevocableInstall(f, upgradeId, commandId, "DS");
            ServiceRoleInfo target = rollbackRole("MasterServer", "fixture-node", 1);
            when(f.admission.targetRoles(any())).thenReturn(List.of(target));
            when(f.workers.executeServiceUpgrade(eq("fixture-node"), any(), eq(30L))).thenReturn(revoked(upgradeId, commandId));

            try (var statuses = statusResult(ExecResult.error("DS_ABSENT_STOP_VERIFIED"))) {
                var closed = f.recovery.closeFailedInstall(CLUSTER_ID, upgradeId, true, true,
                        "removed the failed install directory", "admin");
                assertThat(closed.getPhase()).isEqualTo("CANCELLED");
            }
            assertThat(f.store.findActive(INSTANCE_ID)).isNull();
            assertThat(f.store.findByUpgradeId(upgradeId).getRecoveryCommandId()).isNull();
            assertThat(f.store.findByUpgradeId(upgradeId).getOperationHistoryJson()).contains("STOPPED_ABSENT");
        }
        for (String proof : List.of(
                "DolphinScheduler role status could not be verified",
                "DolphinScheduler role JVM is still alive after install directory removal")) {
            try (Fixture f = new Fixture(true)) {
                String upgradeId = "ds-weak-" + proof.hashCode();
                String commandId = "cmd-weak";
                prepareRevocableInstall(f, upgradeId, commandId, "DS");
                when(f.admission.targetRoles(any())).thenReturn(List.of(rollbackRole("MasterServer", "fixture-node", 1)));
                when(f.workers.executeServiceUpgrade(eq("fixture-node"), any(), eq(30L)))
                        .thenReturn(revoked(upgradeId, commandId));
                try (var statuses = statusResult(ExecResult.error(proof))) {
                    assertThatThrownBy(() -> f.recovery.closeFailedInstall(CLUSTER_ID, upgradeId, true, true,
                            "cleanup attempted", "admin")).isInstanceOf(BusinessException.class);
                }
                assertThat(f.store.findActive(INSTANCE_ID)).isNotNull();
            }
        }
    }

    @Test
    void unmarkedWorkerFailureBlocksAcceptance() throws Exception {
        try (Fixture f = new Fixture(true); var statuses = statusResult(ExecResult.error("worker unavailable"))) {
            String id = "accept-offline";
            f.mapper.insert(f.attempt(id, "UPGRADE", ServiceUpgradePhase.AWAITING_ACCEPTANCE, "cmd-accept", nodePlan("fixture-node")));
            when(f.admission.sourceRoles(any())).thenReturn(List.of(healthRole("fixture-node")));
            when(f.admission.targetRoles(any())).thenReturn(List.of());
            assertThatThrownBy(() -> f.recovery.accept(CLUSTER_ID, id, true, "admin"))
                    .isInstanceOf(BusinessException.class).hasMessageContaining("仍在运行或状态不明确");
            assertThat(f.store.findActive(INSTANCE_ID).getPhase()).isEqualTo("AWAITING_ACCEPTANCE");
        }
    }

    @Test
    void unmarkedWorkerFailureBlocksInstallCleanup() throws Exception {
        try (Fixture f = new Fixture(true); var statuses = statusResult(ExecResult.error("worker unavailable"))) {
            String id = "install-offline";
            String cmd = "cmd-offline";
            pinRunningInstall(f, id, cmd, ServiceUpgradePhase.CONFIGURING_TARGET);
            when(f.admission.targetRoles(any())).thenReturn(List.of(healthRole("fixture-node")));
            when(f.workers.executeServiceUpgrade(eq("fixture-node"), any(), eq(30L))).thenReturn(revoked(id, cmd));
            assertThatThrownBy(() -> f.recovery.closeFailedInstall(CLUSTER_ID, id, true, true, "cleaned", "admin"))
                    .isInstanceOf(BusinessException.class).hasMessageContaining("角色仍在运行");
            assertThat(f.store.findActive(INSTANCE_ID)).isNotNull();
        }
    }

    @Test
    void stopReceiptMustBeSuccessfulAndRoleSpecific() {
        for (String marker : List.of("stopped", "DS_STOP_VERIFIED", "DS_ABSENT_STOP_VERIFIED", "CLIENT_NO_PROCESS", "OTEL_RESERVED_STOP_VERIFIED")) {
            assertThat(ServiceRoleStopHelper.isStopVerified(ExecResult.success(marker), false)).isFalse();
        }
        assertThat(ServiceRoleStopHelper.isStopVerified(ExecResult.error("STOP_VERIFIED"), false)).isFalse();
        assertThat(ServiceRoleStopHelper.isStopVerified(ExecResult.success("STOP_VERIFIED"), true)).isFalse();
        assertThat(ServiceRoleStopHelper.isStopVerified(ExecResult.success("STOP_VERIFIED"), false)).isTrue();
    }

    @Test
    void acceptAndReconcileStillRejectAbsentDsStop() throws Exception {
        try (Fixture f = new Fixture(true)) {
            renameService(f, "DS");
            ServiceUpgradeAttemptEntity awaiting = f.attempt("ds-accept-absent", "UPGRADE",
                    ServiceUpgradePhase.AWAITING_ACCEPTANCE, "cmd-accept", nodePlan("fixture-node"));
            awaiting.setServiceName("DS");
            f.mapper.insert(awaiting);
            when(f.admission.sourceRoles(any())).thenReturn(List.of(rollbackRole("MasterServer", "fixture-node", 1)));
            when(f.admission.targetRoles(any())).thenReturn(List.of());
            try (var statuses = statusResult(ExecResult.error("DS_ABSENT_STOP_VERIFIED"))) {
                assertThatThrownBy(() -> f.recovery.accept(CLUSTER_ID, "ds-accept-absent", true, "admin"))
                        .isInstanceOf(BusinessException.class)
                        .hasMessageContaining("仍在运行或状态不明确");
            }
            assertThat(f.store.findActive(INSTANCE_ID)).isNotNull();
        }
        try (Fixture f = new Fixture(true)) {
            renameService(f, "DS");
            String upgradeId = "ds-reconcile-absent";
            String commandId = "cmd-reconcile-absent";
            ServiceUpgradeAttemptEntity attempt = f.attempt(upgradeId, "UPGRADE",
                    ServiceUpgradePhase.INSTALLING_TARGET, commandId, nodePlan("fixture-node"));
            attempt.setServiceName("DS");
            attempt.setOperationHistoryJson(UpgradeJson.toJson(List.of(
                    fenceEvent(upgradeId, commandId, "COMMAND_FENCE_V1_REQUIRED", null),
                    fenceEvent(upgradeId, commandId, "COMMAND_FENCE_V1_READY", List.of("fixture-node")))));
            f.mapper.insert(attempt);
            f.insertCommand(commandId, CommandType.UPGRADE_SERVICE, CommandState.RUNNING);
            renameCommand(f, commandId, "DS");
            when(f.admission.sourceRoles(any())).thenReturn(List.of(rollbackRole("MasterServer", "fixture-node", 1)));
            when(f.admission.targetRoles(any())).thenReturn(List.of());
            when(f.workers.executeServiceUpgrade(eq("fixture-node"), any(), eq(30L))).thenReturn(revoked(upgradeId, commandId));
            try (var statuses = statusResult(ExecResult.error("DS_ABSENT_STOP_VERIFIED"))) {
                ServiceUpgradeReconcileResponse response = f.recovery.reconcileInterrupted(
                        CLUSTER_ID, upgradeId, commandId, true, "admin");
                assertThat(statuses.constructed()).isNotEmpty();
                for (ServiceStatusHandler handler : statuses.constructed()) {
                    verify(handler, never()).setVerifyStableHealth(true);
                }
                assertThat(response.reconciled()).isFalse();
            }
            assertThat(f.store.findActive(INSTANCE_ID).getPhase()).isEqualTo("INSTALLING_TARGET");
            assertThat(f.commandMapper.selectById(commandId).getCommandState()).isEqualTo(CommandState.RUNNING);
        }
    }

    @Test
    void interruptedInstallClosesFromLaterPhasesWhenItsOwnCommandIsStillRunning() throws Exception {
        for (ServiceUpgradePhase phase : List.of(ServiceUpgradePhase.CONFIGURING_TARGET,
                ServiceUpgradePhase.INITIALIZING_SCHEMA, ServiceUpgradePhase.STARTING_TARGET)) {
            try (Fixture f = new Fixture(true)) {
                String upgradeId = "install-" + phase.name();
                String commandId = "cmd-" + phase.name();
                pinRunningInstall(f, upgradeId, commandId, phase);
                when(f.admission.targetRoles(any())).thenReturn(List.of(rollbackRole("QuorumPeerMain", "fixture-node", 1)));
                when(f.workers.executeServiceUpgrade(eq("fixture-node"), any(), eq(30L))).thenReturn(revoked(upgradeId, commandId));
                try (var statuses = statusResult(ExecResult.error(ServiceRoleStopHelper.STOP_VERIFIED))) {
                    var closed = f.recovery.closeFailedInstall(CLUSTER_ID, upgradeId, true, true,
                            "cleaned the interrupted install", "admin");
                    assertThat(closed.getPhase()).isEqualTo("CANCELLED");
                }
                assertThat(f.store.findActive(INSTANCE_ID)).isNull();
                assertThat(f.commandMapper.selectById(commandId).getCommandState()).isEqualTo(CommandState.FAILED);
            }
        }
    }

    @Test
    void interruptedInstallStillRejectsADifferentPendingCommand() throws Exception {
        try (Fixture f = new Fixture(true)) {
            pinRunningInstall(f, "install-other-cmd", "cmd-own", ServiceUpgradePhase.CONFIGURING_TARGET);
            f.insertCommand("cmd-other", CommandType.START_SERVICE, CommandState.RUNNING);

            assertThatThrownBy(() -> f.recovery.closeFailedInstall(CLUSTER_ID, "install-other-cmd", true, true,
                    "cleaned", "admin")).hasMessageContaining("在途命令");
            assertThat(f.store.findActive(INSTANCE_ID)).isNotNull();
            assertThat(f.commandMapper.selectById("cmd-own").getCommandState()).isEqualTo(CommandState.RUNNING);
        }
    }

    @Test
    void forceCloseRejectsRolesThatAreNotStopped() throws Exception {
        try (Fixture f = new Fixture(true)) {
            String upgradeId = "install-unknown-role";
            String commandId = "cmd-unknown-role";
            prepareRevocableInstall(f, upgradeId, commandId, "ZOOKEEPER");
            when(f.admission.targetRoles(any())).thenReturn(List.of(rollbackRole("QuorumPeerMain", "fixture-node", 1)));
            when(f.workers.executeServiceUpgrade(eq("fixture-node"), any(), eq(30L))).thenReturn(revoked(upgradeId, commandId));
            when(f.roleInstanceMapper.selectCount(any())).thenAnswer(invocation -> {
                Object argument = invocation.getArgument(0);
                if (argument instanceof com.baomidou.mybatisplus.core.conditions.Wrapper<?> wrapper
                        && wrapper.getSqlSegment() != null && wrapper.getSqlSegment().contains("<>")) {
                    return 1L;
                }
                return 0L;
            });
            try (var statuses = statusResult(ExecResult.error(ServiceRoleStopHelper.STOP_VERIFIED))) {
                assertThatThrownBy(() -> f.recovery.closeFailedInstall(CLUSTER_ID, upgradeId, true, true,
                        "directory cleaned but a role is unknown", "admin"))
                        .isInstanceOf(BusinessException.class)
                        .hasMessageContaining("角色仍在运行");
            }
            assertThat(f.store.findActive(INSTANCE_ID)).isNotNull();
        }
    }

    @Test
    void reconcilesInterruptedBeforeDispatchCommandIntoFailedWhileRetainingAttempt() throws Exception {
        try (Fixture f = new Fixture()) {
            ServiceUpgradeAttemptEntity attempt = f.attempt("upg-int", "UPGRADE",
                    ServiceUpgradePhase.PREPARED, "cmd-upg",
                    "{\"node-1\":{\"nodeKind\":\"EXISTING\",\"currentInstallDir\":\"ds-3.4.1\","
                            + "\"targetInstallDir\":\"ds-3.4.3\",\"stableLink\":\"ds\"}}");
            attempt.setOperationHistoryJson(UpgradeJson.toJson(List.of(Map.of(
                    "operation", "COMMAND_FENCE_V1_REQUIRED",
                    "commandId", "cmd-upg",
                    "upgradeId", "upg-int",
                    "clusterId", CLUSTER_ID,
                    "serviceInstanceId", INSTANCE_ID,
                    "protocolVersion", 1))));
            f.mapper.insert(attempt);
            f.insertCommand("cmd-upg", CommandType.UPGRADE_SERVICE, CommandState.RUNNING);

            f.seedCommandChildren("cmd-upg");
            ServiceUpgradeReconcileResponse response = f.recovery.reconcileInterrupted(
                    CLUSTER_ID, "upg-int", "cmd-upg", true, "reconciler-1");

            assertThat(response.reconciled()).isTrue();
            f.assertCommandChildrenFailed("中断命令已核对收口，升级尝试仍保留");
            assertThat(response.attempt().getReconciledBy()).isEqualTo("reconciler-1");
            assertThat(response.attempt().getReconciledTime()).isNotNull();
            assertThat(f.store.findActive(INSTANCE_ID)).isNotNull();
            assertThat(f.commandMapper.selectById("cmd-upg").getCommandState()).isEqualTo(CommandState.FAILED);
        }
    }

    @Test
    void longHistoryKeepsFenceAndRepairsMissingOriginalStateFromEarlyReceipt() throws Exception {
        try (Fixture f = new Fixture()) {
            String id = "upg-history";
            String command = "cmd-history";
            var attempt = f.attempt(id, "UPGRADE", ServiceUpgradePhase.PREPARING_NODES, command, nodePlan("node-a", "node-b"));
            var original = Map.of("nodeKind", "EXISTING", "originalLinkTarget", "/opt/zk-3.6.3", "targetWasAbsent", true);
            var history = new ArrayList<Map<String, Object>>();
            history.add(fenceEvent(id, command, "COMMAND_FENCE_V1_REQUIRED", null));
            history.add(fenceEvent(id, command, "COMMAND_FENCE_V1_READY", List.of("node-a", "node-b")));
            history.add(Map.of("operation", "PREPARE_NODE", "hostname", "node-a", "result", "NODE_PREPARED",
                    "nodeStateJson", UpgradeJson.toJson(original)));
            // Seed a long history without replaying hundreds of database writes.
            for (int i = 0; i < 256; i++) {
                history.add(Map.of("operation", "INSPECT_NODE", "hostname", "node-b", "result", "IN_PROGRESS", "recordedAt", i));
            }
            attempt.setOperationHistoryJson(UpgradeJson.toJson(history));
            f.mapper.insert(attempt);

            f.store.withExecutionLock(INSTANCE_ID, () -> {
                f.store.recordOperation(id, "INSPECT_NODE", "node-b", null, "NODE_PREPARED", null);
                f.store.recordOperation(id, "PREPARE_NODE", "node-a", null, "NODE_PREPARED", null);
                return null;
            });

            var repaired = f.store.requireCommandFenceEnrollment(id, command);
            var events = UpgradeJson.parseObjectList(repaired.getOperationHistoryJson());
            assertThat(events).hasSize(history.size() + 2);
            assertThat(events.subList(0, history.size())).isEqualTo(history);
            var nodes = UpgradeJson.parseObjectOrEmpty(repaired.getNodeStateJson());
            assertThat(nodes.get("node-a")).isEqualTo(Map.of("_service", Map.of(
                    "PREPARE_NODE", "NODE_PREPARED", "nodeOriginalState", original, "originalStateRepairedFromHistory", true)));
        }
    }

    @Test
    void recordOperationPersistsNodeOriginalStateAtomicallyAndRejectsConflict() throws Exception {
        try (Fixture f = new Fixture()) {
            ServiceUpgradeAttemptEntity attempt = f.attempt("upg-orig", "UPGRADE",
                    ServiceUpgradePhase.PREPARING_NODES, "cmd-1",
                    "{\"node-1\":{\"nodeKind\":\"EXISTING\",\"currentInstallDir\":\"ds-3.4.1\","
                            + "\"targetInstallDir\":\"ds-3.4.3\",\"stableLink\":\"ds\"}}");
            f.mapper.insert(attempt);

            String stateJson = "{\"nodeKind\":\"EXISTING\",\"currentInstallDir\":\"ds-3.4.1\","
                    + "\"targetInstallDir\":\"ds-3.4.3\",\"stableLink\":\"ds\",\"targetWasAbsent\":true,"
                    + "\"sourceExisted\":true,\"stableLinkExisted\":true,\"originalLinkTarget\":\"/opt/ds-3.4.1\"}";
            ServiceUpgradeReply reply = ServiceUpgradeReply.newBuilder()
                    .setUpgradeId("upg-orig")
                    .setResult(ServiceUpgradeResult.NODE_PREPARED)
                    .setNodeKind(ServiceNodeKind.EXISTING)
                    .setTargetPackageSha256(SHA256)
                    .setNodeStateJson(stateJson)
                    .build();

            f.store.withExecutionLock(INSTANCE_ID, () -> {
                f.store.recordOperation("upg-orig", "PREPARE_NODE", "node-1", null, "NODE_PREPARED", reply);
                return null;
            });

            ServiceUpgradeAttemptEntity persisted = f.store.findByUpgradeId("upg-orig");
            assertThat(persisted.getLockVersion()).isEqualTo(1);
            Map<String, Object> nodeStates = UpgradeJson.parseObjectOrEmpty(persisted.getNodeStateJson());
            assertThat(nodeStates).containsKey("node-1");
            assertThat(persisted.getNodeStateJson()).contains("nodeOriginalState").contains("/opt/ds-3.4.1");

            ServiceUpgradeReply driftingReply = reply.toBuilder()
                    .setNodeStateJson(stateJson.replace("/opt/ds-3.4.1", "/opt/other"))
                    .build();
            assertThatThrownBy(() -> f.store.withExecutionLock(INSTANCE_ID, () -> {
                f.store.recordOperation("upg-orig", "PREPARE_NODE", "node-1", null, "NODE_PREPARED", driftingReply);
                return null;
            })).isInstanceOf(BusinessException.class).hasMessageContaining("冲突");
        }
    }

    @Test
    void saturatedLifecycleLocksRequireReconciliationBeforeRetryingFailedUpgradeCommand() throws Exception {
        try (Fixture f = new Fixture(true); var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var dag = new StatelessFixture(f);
            var service = new ServiceUpgradeServiceImpl(f.store, dag.admission, f.recovery, null, null);
            String id = dag.prepare();
            String first = dag.admission.executeUpgrade(CLUSTER_ID, id, "admin").commandId();

            // Distinct service instances have independent MySQL locks but share the Manager's permits.
            doAnswer(inv -> lockConnection(new AtomicBoolean())).when(f.lockSource).getConnection();
            org.mockito.Mockito.clearInvocations(f.lockSource);
            CountDownLatch ready = new CountDownLatch(16);
            CountDownLatch releaseFirst = new CountDownLatch(1);
            CountDownLatch releaseOthers = new CountDownLatch(1);
            List<Future<?>> holders = new ArrayList<>();
            try {
                for (int index = 0; index < 16; index++) {
                    int instanceId = 100 + index;
                    String command = "lifecycle-" + instanceId;
                    CommandType type = index % 2 == 0 ? CommandType.START_SERVICE : CommandType.STOP_SERVICE;
                    var instance = new ClusterServiceInstanceEntity();
                    instance.setId(instanceId);
                    instance.setFrameServiceId(TARGET_FRAME_ID);
                    when(dag.instances.getById(instanceId)).thenReturn(instance);
                    assertThat(dag.admission.requiresLifecycleGuard(instanceId)).isTrue();
                    f.insertCommand(instanceId, command, type, CommandState.WAIT);
                    CountDownLatch release = index == 0 ? releaseFirst : releaseOthers;
                    holders.add(pool.submit(() -> service.executeWithInstanceLock(instanceId, command, type, () -> {
                        ready.countDown();
                        awaitRelease(release);
                    })));
                }
                assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
                Runnable unexpectedDispatch = () -> {
                    throw new AssertionError("A rejected command must not dispatch");
                };
                assertThatThrownBy(() -> service.executeWithInstanceLock(INSTANCE_ID, first, CommandType.UPGRADE_SERVICE, unexpectedDispatch))
                        .isInstanceOf(ServiceUpgradeAttemptStore.ExecutionLockBusyException.class).hasMessageContaining("并发上限");

                // Simulate DAGExecutor.onNodeFail marking the bound, undispatched command failed.
                var failed = f.commandMapper.selectById(first);
                failed.setCommandState(CommandState.FAILED);
                assertThat(f.commandMapper.updateById(failed)).isEqualTo(1);
                assertThatThrownBy(() -> f.recovery.reconcileInterrupted(CLUSTER_ID, id, first, true, "admin"))
                        .isInstanceOf(ServiceUpgradeAttemptStore.ExecutionLockBusyException.class).hasMessageContaining("并发上限");
                verify(f.lockSource, times(16)).getConnection();
                var retained = f.store.findActive(INSTANCE_ID);
                assertThat(retained.getPhase()).isEqualTo("PREPARED");
                assertThat(retained.getCommandId()).isEqualTo(first);
                assertThat(retained.getReconciledTime()).isNull();

                releaseFirst.countDown();
                holders.getFirst().get(5, TimeUnit.SECONDS);
                assertThatThrownBy(() -> dag.admission.executeUpgrade(CLUSTER_ID, id, "admin"))
                        .isInstanceOf(BusinessException.class).hasMessageContaining("原升级命令未核实为派发前失败");
                assertThat(f.recovery.reconcileInterrupted(CLUSTER_ID, id, first, true, "admin").reconciled()).isTrue();
                var history = UpgradeJson.parseObjectList(f.store.findActive(INSTANCE_ID).getOperationHistoryJson());
                assertThat(history.getLast()).containsEntry("operation", "RECONCILE_INTERRUPTED")
                        .containsEntry("commandId", first).containsEntry("beforeDispatch", true);
                String retry = dag.admission.executeUpgrade(CLUSTER_ID, id, "admin").commandId();
                assertThat(retry).isNotEqualTo(first);
                assertThat(f.store.findByCommandId(first)).isNull();

                CountDownLatch enteredUpgrade = new CountDownLatch(1);
                holders.add(pool.submit(() -> service.executeWithInstanceLock(INSTANCE_ID, retry, CommandType.UPGRADE_SERVICE, () -> {
                    enteredUpgrade.countDown();
                    awaitRelease(releaseOthers);
                })));
                assertThat(enteredUpgrade.await(5, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> service.executeWithInstanceLock(100, "lifecycle-100", CommandType.START_SERVICE, unexpectedDispatch))
                        .isInstanceOf(ServiceUpgradeAttemptStore.ExecutionLockBusyException.class).hasMessageContaining("并发上限");
                verifyNoInteractions(f.workers);
            } finally {
                releaseFirst.countDown();
                releaseOthers.countDown();
                for (var holder : holders) {
                    holder.get(5, TimeUnit.SECONDS);
                }
            }
        }
    }

    private static void awaitRelease(CountDownLatch release) {
        try {
            assertThat(release.await(30, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    @Test
    void acceptDoesNotLockTheInstanceOutsideItsTransaction() throws Exception {
        try (Fixture f = new Fixture()) {
            ServiceUpgradeAttemptStoreImpl store = spy(f.store);
            ReflectionTestUtils.setField(f.recovery, "attempts", store);
            f.mapper.insert(f.attempt("upg-accept-lock", "UPGRADE", ServiceUpgradePhase.PREPARED, "cmd-accept-lock", "{}"));

            assertThatThrownBy(() -> f.recovery.accept(CLUSTER_ID, "upg-accept-lock", true, "admin"))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("待验收");
            verify(store, never()).lockServiceInstance(any());
        }
    }

    @Test
    void acceptancePersistsMergedTargetConfigsAndExecutionLockSerializesConcurrentAcceptVsRollback() throws Exception {
        try (Fixture f = new Fixture()) {
            ServiceUpgradeAttemptEntity awaiting = f.attempt("upg-acc", "UPGRADE",
                    ServiceUpgradePhase.AWAITING_ACCEPTANCE, "cmd-1",
                    "{\"node-1\":{\"nodeKind\":\"EXISTING\",\"currentInstallDir\":\"zk-3.6\","
                            + "\"targetInstallDir\":\"zk-3.8\",\"stableLink\":\"zookeeper\"}}");
            awaiting.setMergedConfigJson(UpgradeJson.toJson(Map.of("newFlag", "custom-enabled")));
            f.mapper.insert(awaiting);

            CountDownLatch enteredLock = new CountDownLatch(1);
            CountDownLatch allowProceed = new CountDownLatch(1);
            var pool = Executors.newFixedThreadPool(2);
            try {
                Future<?> acceptFuture = pool.submit(() -> f.store.withExecutionLock(INSTANCE_ID, () -> {
                    enteredLock.countDown();
                    try {
                        allowProceed.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    f.store.finalizeAcceptance("upg-acc", "accepter-1", new Date(), false);
                    return null;
                }));
                enteredLock.await();
                // While accept holds the named execution lock, rollback admission must immediately fail busy.
                assertThatThrownBy(() -> f.recovery.confirmRollbackStop(CLUSTER_ID, "upg-acc", true, "rollback-1"))
                        .isInstanceOf(ServiceUpgradeAttemptStore.ExecutionLockBusyException.class);
                allowProceed.countDown();
                acceptFuture.get();
            } finally {
                pool.shutdownNow();
            }

            ServiceUpgradeAttemptEntity succeeded = f.store.findByUpgradeId("upg-acc");
            assertThat(succeeded.getPhase()).isEqualTo("SUCCEEDED");
            assertThat(succeeded.getActiveServiceInstanceId()).isNull();
            assertThat(succeeded.getAcceptedBy()).isEqualTo("accepter-1");
            assertThat(succeeded.getLastResult()).isEqualTo("ACCEPTED");
            assertThat(succeeded.getOperationHistoryJson()).isEqualTo(awaiting.getOperationHistoryJson());
            assertThat(succeeded.getLastOperation()).isEqualTo("MANUAL_ACCEPTANCE");
            assertThat(f.instanceMapper.selectById(INSTANCE_ID).getFrameServiceId()).isEqualTo(TARGET_FRAME_ID);

            // Merged version-2 config persisted cleanly with custom preserved + override.
            List<ClusterServiceRoleGroupConfig> configs = f.roleGroupConfigMapper.selectList(null);
            assertThat(configs).hasSize(2);
            ClusterServiceRoleGroupConfig newest = configs.stream()
                    .max((a, b) -> Integer.compare(a.getConfigVersion(), b.getConfigVersion()))
                    .orElseThrow();
            assertThat(newest.getConfigVersion()).isEqualTo(2);
            assertThat(newest.getConfigJson()).contains("live-tick").contains("custom-enabled");
            assertThat(newest.getConfigFileJson()).contains("custom-enabled");
        }
    }

    @Test
    void wrongBackupReferenceDoesNotMutateAttemptAndMatchingReferenceRollsBack() throws Exception {
        String upgradeId = "upg-backup-ref";
        try (
                Fixture f = new Fixture();
                var configs = mockStatic(ServiceConfigUtils.class);
                var commands = mockStatic(ServiceCommandUtils.class);
                var statuses = mockConstruction(ServiceStatusHandler.class,
                        (mock, context) -> when(mock.handlerRequest(any(ServiceRoleInfo.class))).thenReturn(ExecResult.success()));
                var starts = mockConstruction(ServiceStartHandler.class,
                        (mock, context) -> when(mock.handlerRequest(any(ServiceRoleInfo.class))).thenReturn(ExecResult.success()))) {
            ServiceUpgradeAttemptEntity attempt = rollbackAttempt(f, upgradeId,
                    ServiceUpgradePhase.ROLLBACK_WAIT_BACKUP_RESTORE, "STATEFUL_FULL_STOP");
            prepareRecoveryFixture(f, attempt);
            f.mapper.insert(attempt);
            ServiceRoleInfo source = rollbackRole("QuorumPeerMain", "node-1", 1);
            stubUntouchedRestore(f, upgradeId, List.of(source));

            f.insertCommand("cmd-busy", CommandType.START_SERVICE, CommandState.RUNNING);
            assertThatThrownBy(() -> f.recovery.confirmBackupRestored(CLUSTER_ID, upgradeId, true, "backup-17", "operator"))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("仍有等待或执行中的命令");
            assertRollbackUnchanged(f, upgradeId, ServiceUpgradePhase.ROLLBACK_WAIT_BACKUP_RESTORE, 0);
            f.commandMapper.deleteById("cmd-busy");

            assertThatThrownBy(() -> f.recovery.confirmBackupRestored(CLUSTER_ID, upgradeId, true, "wrong-backup", "operator"))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("回滚备份标识与升级前记录不匹配");
            assertRollbackUnchanged(f, upgradeId, ServiceUpgradePhase.ROLLBACK_WAIT_BACKUP_RESTORE, 0);
            verifyNoInteractions(f.workers);

            var rolled = f.recovery.confirmBackupRestored(CLUSTER_ID, upgradeId, true, "backup-17", "operator");
            assertThat(rolled.getPhase()).isEqualTo("ROLLED_BACK");
            assertThat(starts.constructed()).isEmpty();
            assertThat(statuses.constructed()).isNotEmpty();
            ServiceUpgradeAttemptEntity stored = f.store.findByUpgradeId(upgradeId);
            assertThat(stored.getBackupRestoreConfirmedBy()).isEqualTo("operator");
            int lockVersion = stored.getLockVersion();

            var repeated = f.recovery.confirmBackupRestored(CLUSTER_ID, upgradeId, true, "backup-17", "operator");
            assertThat(repeated.getPhase()).isEqualTo("ROLLED_BACK");
            assertThat(f.store.findByUpgradeId(upgradeId).getLockVersion()).isEqualTo(lockVersion);
            assertThat(statuses.constructed()).hasSize(1);
            configs.verify(() -> ServiceConfigUtils.generateClusterVariable(any(), any(), any(), any()), atLeastOnce());
            commands.verify(() -> ServiceCommandUtils.updateServiceRoleState(
                    any(), any(), any(), any(), any()), atLeastOnce());
        }
    }

    @Test
    void statelessAttemptCannotAdvanceThroughStatefulBackupConfirmation() throws Exception {
        String upgradeId = "upg-stateless-guard";
        try (Fixture f = new Fixture()) {
            ServiceUpgradeAttemptEntity attempt = rollbackAttempt(f, upgradeId,
                    ServiceUpgradePhase.ROLLBACK_RESTORING_NODES, "STATELESS_DIRECT");
            attempt.setBackupRestoreConfirmedBy("first-operator");
            f.mapper.insert(attempt);

            assertThatThrownBy(() -> f.recovery.confirmBackupRestored(CLUSTER_ID, upgradeId, true, "backup-17", "operator"))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("无状态直接更新模式请调用一键回滚接口");
            ServiceUpgradeAttemptEntity stored = f.store.findByUpgradeId(upgradeId);
            assertThat(stored.getPhase()).isEqualTo(ServiceUpgradePhase.ROLLBACK_RESTORING_NODES.name());
            assertThat(stored.getLockVersion()).isZero();
            assertThat(stored.getBackupRestoreConfirmedBy()).isEqualTo("first-operator");
            verifyNoInteractions(f.workers);
        }
    }

    @Test
    void verifyRollbackSourceFailureKeepsBackupConfirmationRetryable() throws Exception {
        String upgradeId = "upg-verify-fail";
        ServiceMigrationAdapter adapter = mock(ServiceMigrationAdapter.class);
        AtomicBoolean rejectSource = new AtomicBoolean(true);
        when(adapter.verifyRollbackSource(any(), any(), any())).thenAnswer(inv -> {
            if (rejectSource.get()) {
                throw new BusinessException("源库身份读回失败");
            }
            return ServiceUpgradeReply.newBuilder()
                    .setUpgradeId(upgradeId)
                    .setResult(ServiceUpgradeResult.SCHEMA_VERSION_READ)
                    .setSchemaFingerprint("fp-17")
                    .setSchemaVersion("3.4.1")
                    .build();
        });
        when(adapter.verifyQuiescence(any(), any(), any())).thenReturn(ServiceUpgradeReply.newBuilder()
                .setUpgradeId(upgradeId)
                .setResult(ServiceUpgradeResult.MIGRATION_QUIESCENT)
                .setSchemaFingerprint("fp-17")
                .setTargetPackageSha256(SHA256)
                .build());
        try (
                Fixture f = new Fixture();
                var lifecycle = mockStatic(ServiceLifecycleUtils.class);
                var configs = mockStatic(ServiceConfigUtils.class);
                var commands = mockStatic(ServiceCommandUtils.class);
                var statuses = mockConstruction(ServiceStatusHandler.class,
                        (mock, context) -> when(mock.handlerRequest(any(ServiceRoleInfo.class))).thenReturn(ExecResult.success()));
                var starts = mockConstruction(ServiceStartHandler.class)) {
            ServiceUpgradeAttemptEntity attempt = rollbackAttempt(f, upgradeId,
                    ServiceUpgradePhase.ROLLBACK_WAIT_BACKUP_RESTORE, "STATEFUL_FULL_STOP");
            attempt.setSchemaFingerprint("fp-17");
            attempt.setSourceSchemaVersion("3.4.1");
            prepareRecoveryFixture(f, attempt);
            f.mapper.insert(attempt);
            ServiceRoleInfo source = rollbackRole("QuorumPeerMain", "node-1", 1);
            stubUntouchedRestore(f, upgradeId, List.of(source));
            when(f.admission.resolveMigrationAdapter(any(), any())).thenReturn(adapter);
            when(f.admission.sourceMaster(any())).thenReturn(source);
            lifecycle.when(() -> ServiceLifecycleUtils.stopService(any())).thenReturn(ExecResult.success());

            assertThatThrownBy(() -> f.recovery.confirmBackupRestored(CLUSTER_ID, upgradeId, true, "backup-17", "operator"))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("源库身份读回失败");
            assertThat(f.store.findByUpgradeId(upgradeId).getPhase()).isEqualTo("ROLLBACK_WAIT_BACKUP_RESTORE");
            assertThat(f.store.findByUpgradeId(upgradeId).getLastError()).contains("源库身份读回失败");
            assertThat(f.store.findByUpgradeId(upgradeId).getBackupRestoreConfirmedBy()).isNull();
            verifyNoInteractions(f.workers);

            rejectSource.set(false);
            var rolled = f.recovery.confirmBackupRestored(CLUSTER_ID, upgradeId, true, "backup-17", "operator");
            assertThat(rolled.getPhase()).isEqualTo("ROLLED_BACK");
            assertThat(starts.constructed()).isEmpty();
            assertThat(statuses.constructed()).hasSize(1);
            configs.verify(() -> ServiceConfigUtils.generateClusterVariable(any(), any(), any(), any()), atLeastOnce());
            commands.verify(() -> ServiceCommandUtils.updateServiceRoleState(any(), any(), any(), any(), any()),
                    atLeastOnce());
        }
    }

    @Test
    void nodeRestoreRetryKeepsTheStageAndSkipsHostsAlreadyRestored() throws Exception {
        String upgradeId = "rollback-partial-nodes";
        try (
                Fixture f = new Fixture();
                var configs = mockStatic(ServiceConfigUtils.class);
                var commands = mockStatic(ServiceCommandUtils.class);
                var statuses = mockConstruction(ServiceStatusHandler.class,
                        (handler, context) -> when(handler.handlerRequest(any(ServiceRoleInfo.class))).thenReturn(ExecResult.success()));
                var starts = mockConstruction(ServiceStartHandler.class)) {
            var attempt = rollbackAttempt(f, upgradeId, ServiceUpgradePhase.ROLLBACK_RESTORING_NODES, "STATEFUL_FULL_STOP");
            attempt.setNodePlanJson(nodePlan("node-1", "node-2"));
            Map<String, Object> original = Map.of("nodeKind", "EXISTING", "currentInstallDir", "zk-3.6.3",
                    "targetInstallDir", "zk-3.8.4", "stableLink", "zookeeper", "sourceExisted", true,
                    "stableLinkExisted", true, "originalLinkTarget", "zk-3.6.3", "targetWasAbsent", true);
            Map<String, Object> prepared = Map.of("_service", Map.of("PREPARE_NODE", "NODE_PREPARED", "nodeOriginalState", original));
            attempt.setNodeStateJson(UpgradeJson.toJson(Map.of("node-1", prepared, "node-2", prepared)));
            prepareRecoveryFixture(f, attempt);
            f.mapper.insert(attempt);
            List<ServiceRoleInfo> roles = List.of(rollbackRole("Collector", "node-1", 1), rollbackRole("Collector", "node-2", 2));
            when(f.admission.sourceRoles(any())).thenReturn(roles);
            when(f.admission.targetRoles(any())).thenReturn(roles);
            when(f.admission.nodeRequest(any(), eq(ServiceUpgradeOperation.RESTORE_NODE), any())).thenReturn(
                    ServiceUpgradeRequest.newBuilder().setOperation(ServiceUpgradeOperation.RESTORE_NODE).setUpgradeId(upgradeId).build());
            AtomicBoolean secondHostUnavailable = new AtomicBoolean(true);
            when(f.workers.executeServiceUpgrade(any(), any(), anyLong())).thenAnswer(inv -> {
                ServiceUpgradeRequest request = inv.getArgument(1);
                if (isRecoveryControl(request)) {
                    return recoveryProtocolReply(request);
                }
                if ("node-2".equals(inv.getArgument(0)) && secondHostUnavailable.get()) {
                    throw io.grpc.Status.UNAVAILABLE.asRuntimeException();
                }
                return ServiceUpgradeReply.newBuilder().setUpgradeId(upgradeId).setTargetPackageSha256(SHA256)
                        .setNodeKind(ServiceNodeKind.EXISTING).setNodeStateJson(UpgradeJson.toJson(original))
                        .setResult(ServiceUpgradeResult.NODE_RESTORED).build();
            });
            assertThatThrownBy(() -> f.recovery.confirmBackupRestored(CLUSTER_ID, upgradeId, true, "backup-17", "operator"))
                    .hasMessageContaining("RPC 结果不确定");
            var interrupted = f.store.findByUpgradeId(upgradeId);
            assertThat(interrupted.getPhase()).isEqualTo("ROLLBACK_RESTORING_NODES");
            assertThat(interrupted.getNodeStateJson()).contains("NODE_RESTORED", "INDETERMINATE");
            secondHostUnavailable.set(false);
            assertThat(f.recovery.confirmBackupRestored(CLUSTER_ID, upgradeId, true, "backup-17", "operator").getPhase())
                    .isEqualTo("ROLLED_BACK");
            verify(f.workers, times(1)).executeServiceUpgrade(eq("node-1"), org.mockito.ArgumentMatchers.argThat(r -> r.getOperation() == ServiceUpgradeOperation.RESTORE_NODE), eq(60L));
            verify(f.workers, times(2)).executeServiceUpgrade(eq("node-2"), org.mockito.ArgumentMatchers.argThat(r -> r.getOperation() == ServiceUpgradeOperation.RESTORE_NODE), eq(60L));
            assertThat(starts.constructed()).isEmpty();
        }
    }

    @Test
    void startRetryReadsBackAStartedRoleWithoutRepeatingRestoreOrStart() throws Exception {
        String upgradeId = "rollback-start-timeout";
        AtomicBoolean running = new AtomicBoolean();
        try (
                Fixture f = new Fixture();
                var configs = mockStatic(ServiceConfigUtils.class);
                var commands = mockStatic(ServiceCommandUtils.class);
                var statuses = mockConstruction(ServiceStatusHandler.class,
                        (handler, context) -> when(handler.handlerRequest(any(ServiceRoleInfo.class)))
                                .thenAnswer(inv -> running.get() ? ExecResult.success() : ExecResult.error(ServiceRoleStopHelper.STOP_VERIFIED)));
                var starts = mockConstruction(ServiceStartHandler.class,
                        (handler, context) -> when(handler.handlerRequest(any(ServiceRoleInfo.class))).thenAnswer(inv -> {
                            running.set(true);
                            throw io.grpc.Status.DEADLINE_EXCEEDED.asRuntimeException();
                        }))) {
            var attempt = rollbackAttempt(f, upgradeId, ServiceUpgradePhase.ROLLBACK_STARTING_OLD, "STATEFUL_FULL_STOP");
            prepareRecoveryFixture(f, attempt);
            f.mapper.insert(attempt);
            when(f.admission.sourceRoles(any())).thenReturn(List.of(rollbackRole("Collector", "node-1", 1)));
            assertThatThrownBy(() -> f.recovery.confirmBackupRestored(CLUSTER_ID, upgradeId, true, "backup-17", "operator"))
                    .hasMessageContaining("启动旧版角色 RPC 结果不确定");
            assertThat(f.store.findByUpgradeId(upgradeId).getPhase()).isEqualTo("ROLLBACK_STARTING_OLD");
            assertThat(f.recovery.confirmBackupRestored(CLUSTER_ID, upgradeId, true, "backup-17", "operator").getPhase())
                    .isEqualTo("ROLLED_BACK");
            assertThat(starts.constructed()).hasSize(1);
            verify(f.workers, atLeastOnce()).executeServiceUpgrade(any(), org.mockito.ArgumentMatchers.argThat(r -> r.getOperation() == ServiceUpgradeOperation.CLOSE_RECOVERY), eq(30L));
            configs.verifyNoInteractions();
        }
    }

    @Test
    void crashedRollbackPhasesResumeWithoutRestartingRunningRoles() throws Exception {
        resumeStatefulBackupRestore(ServiceUpgradePhase.ROLLBACK_RESTORING_NODES);
        resumeStatefulBackupRestore(ServiceUpgradePhase.ROLLBACK_STARTING_OLD);
        resumeStatelessRollback(ServiceUpgradePhase.ROLLBACK_RESTORING_NODES);
        resumeStatelessRollback(ServiceUpgradePhase.ROLLBACK_STARTING_OLD);
    }

    private static void resumeStatefulBackupRestore(ServiceUpgradePhase phase) throws Exception {
        String upgradeId = "upg-stateful-" + phase.name();
        List<String> seen = new ArrayList<>();
        try (
                Fixture f = new Fixture();
                var configs = mockStatic(ServiceConfigUtils.class);
                var commands = mockStatic(ServiceCommandUtils.class);
                var statuses = mockConstruction(ServiceStatusHandler.class, (mock, context) -> when(mock.handlerRequest(any(ServiceRoleInfo.class)))
                        .thenAnswer(inv -> {
                            seen.add(((ServiceRoleInfo) inv.getArgument(0)).getHostname());
                            return ExecResult.success();
                        }));
                var starts = mockConstruction(ServiceStartHandler.class)) {
            ServiceUpgradeAttemptEntity attempt = rollbackAttempt(f, upgradeId, phase, "STATEFUL_FULL_STOP");
            attempt.setBackupRestoreConfirmedBy("first-operator");
            attempt.setBackupRestoreConfirmedTime(new Date(1_700_000_000_000L));
            attempt.setNodePlanJson(nodePlan("node-a", "node-b"));
            prepareRecoveryFixture(f, attempt);
            f.mapper.insert(attempt);
            stubUntouchedRestore(f, upgradeId, List.of(
                    rollbackRole("Late", "node-b", 2),
                    rollbackRole("Early", "node-a", 1)));

            var rolled = f.recovery.confirmBackupRestored(CLUSTER_ID, upgradeId, true, "backup-17", "second-operator");
            assertThat(rolled.getPhase()).isEqualTo("ROLLED_BACK");
            assertThat(seen).containsExactly("node-a", "node-b");
            assertThat(statuses.constructed()).hasSize(2);
            assertThat(starts.constructed()).isEmpty();
            ServiceUpgradeAttemptEntity stored = f.store.findByUpgradeId(upgradeId);
            assertThat(stored.getBackupRestoreConfirmedBy()).isEqualTo("first-operator");
            assertThat(stored.getOperationHistoryJson()).contains("ROLLBACK_RESUME");
            int lockVersion = stored.getLockVersion();

            var repeated = f.recovery.confirmBackupRestored(CLUSTER_ID, upgradeId, true, "backup-17", "second-operator");
            assertThat(repeated.getPhase()).isEqualTo("ROLLED_BACK");
            assertThat(f.store.findByUpgradeId(upgradeId).getLockVersion()).isEqualTo(lockVersion);
            if (phase == ServiceUpgradePhase.ROLLBACK_STARTING_OLD) {
                configs.verifyNoInteractions();
                verify(f.workers, atLeastOnce()).executeServiceUpgrade(any(), org.mockito.ArgumentMatchers.argThat(r -> r.getOperation() == ServiceUpgradeOperation.CLOSE_RECOVERY), eq(30L));
            } else {
                configs.verify(() -> ServiceConfigUtils.generateClusterVariable(any(), any(), any(), any()), atLeastOnce());
            }
            commands.verify(() -> ServiceCommandUtils.updateServiceRoleState(any(), any(), any(), any(), any()),
                    atLeastOnce());
        }
    }

    private static void resumeStatelessRollback(ServiceUpgradePhase phase) throws Exception {
        String upgradeId = "upg-stateless-" + phase.name();
        try (
                Fixture f = new Fixture();
                var lifecycle = mockStatic(ServiceLifecycleUtils.class);
                var configs = mockStatic(ServiceConfigUtils.class);
                var commands = mockStatic(ServiceCommandUtils.class);
                var statuses = mockConstruction(ServiceStatusHandler.class,
                        (mock, context) -> when(mock.handlerRequest(any(ServiceRoleInfo.class))).thenReturn(ExecResult.success()));
                var starts = mockConstruction(ServiceStartHandler.class)) {
            ServiceUpgradeAttemptEntity attempt = rollbackAttempt(f, upgradeId, phase, "STATELESS_DIRECT");
            String originalState = """
                    {"nodeKind":"EXISTING","currentInstallDir":"zk-3.6.3","targetInstallDir":"zk-3.8.4",
                     "stableLink":"zookeeper","sourceExisted":true,"stableLinkExisted":true,
                     "originalLinkTarget":"zk-3.6.3","targetWasAbsent":true}
                    """;
            attempt.setNodeStateJson(UpgradeJson.toJson(Map.of("node-1", Map.of("_service", Map.of(
                    "PREPARE_NODE", "NODE_PREPARED", "nodeOriginalState", UpgradeJson.parseObjectOrEmpty(originalState))))));
            prepareRecoveryFixture(f, attempt);
            f.mapper.insert(attempt);
            ServiceRoleInfo source = rollbackRole("Collector", "node-1", 1);
            ServiceRoleInfo target = rollbackRole("Collector", "node-1", 1);
            when(f.admission.sourceRoles(any())).thenReturn(List.of(source));
            when(f.admission.targetRoles(any())).thenReturn(List.of(target));
            ServiceUpgradeRequest restore = ServiceUpgradeRequest.newBuilder()
                    .setOperation(ServiceUpgradeOperation.RESTORE_NODE)
                    .setUpgradeId(upgradeId).setCommandId(attempt.getRecoveryCommandId()).setTargetPackageSha256(SHA256).build();
            when(f.admission.nodeRequest(any(), eq(ServiceUpgradeOperation.RESTORE_NODE), eq(target))).thenReturn(restore);
            when(f.workers.executeServiceUpgrade("node-1", restore, 60)).thenReturn(ServiceUpgradeReply.newBuilder()
                    .setUpgradeId(upgradeId).setTargetPackageSha256(SHA256).setNodeKind(ServiceNodeKind.EXISTING)
                    .setResult(ServiceUpgradeResult.NODE_RESTORED).setNodeStateJson(originalState).build());

            var rolled = f.recovery.rollbackStateless(CLUSTER_ID, upgradeId, true, "operator");
            assertThat(rolled.getPhase()).isEqualTo("ROLLED_BACK");
            assertThat(statuses.constructed()).hasSize(1);
            assertThat(starts.constructed()).isEmpty();
            assertThat(f.store.findByUpgradeId(upgradeId).getOperationHistoryJson()).contains("ROLLBACK_RESUME");
            int lockVersion = f.store.findByUpgradeId(upgradeId).getLockVersion();

            var repeated = f.recovery.rollbackStateless(CLUSTER_ID, upgradeId, true, "operator");
            assertThat(repeated.getPhase()).isEqualTo("ROLLED_BACK");
            assertThat(f.store.findByUpgradeId(upgradeId).getLockVersion()).isEqualTo(lockVersion);
            lifecycle.verifyNoInteractions();
            if (phase == ServiceUpgradePhase.ROLLBACK_RESTORING_NODES) {
                verify(f.workers).executeServiceUpgrade("node-1", restore, 60);
                configs.verify(() -> ServiceConfigUtils.generateClusterVariable(any(), any(), any(), any()), atLeastOnce());
            } else {
                verify(f.workers, atLeastOnce()).executeServiceUpgrade(any(), org.mockito.ArgumentMatchers.argThat(r -> r.getOperation() == ServiceUpgradeOperation.CLOSE_RECOVERY), eq(30L));
                configs.verifyNoInteractions();
            }
            commands.verify(() -> ServiceCommandUtils.updateServiceRoleState(any(), any(), any(), any(), any()),
                    atLeastOnce());
        }
    }

    private static void prepareRecoveryFixture(Fixture f, ServiceUpgradeAttemptEntity attempt) {
        if (attempt.getCommandId() == null) {
            attempt.setCommandId("cmd-original");
        }
        attempt.setRecoveryCommandId("recovery-" + attempt.getCommandId());
        var history = UpgradeJson.parseObjectList(attempt.getOperationHistoryJson());
        if (history.stream().noneMatch(event -> "COMMAND_FENCE_V1_READY".equals(event.get("operation")))) {
            history.add(fenceEvent(attempt.getUpgradeId(), attempt.getCommandId(), "COMMAND_FENCE_V1_READY",
                    UpgradeJson.parseObjectOrEmpty(attempt.getNodePlanJson()).keySet().stream().sorted().toList()));
            attempt.setOperationHistoryJson(UpgradeJson.toJson(history));
        }
        f.insertCommand(attempt.getCommandId(), CommandType.UPGRADE_SERVICE, CommandState.FAILED);
        when(f.workers.executeServiceUpgrade(any(), org.mockito.ArgumentMatchers.argThat(ServiceUpgradeRecoveryAndConcurrencyTest::isRecoveryControl), anyLong()))
                .thenAnswer(inv -> recoveryProtocolReply(inv.getArgument(1)));
    }

    private static boolean isRecoveryControl(ServiceUpgradeRequest request) {
        return request != null && List.of(ServiceUpgradeOperation.REVOKE_COMMAND, ServiceUpgradeOperation.OPEN_RECOVERY,
                ServiceUpgradeOperation.ADVANCE_RECOVERY, ServiceUpgradeOperation.CLOSE_RECOVERY).contains(request.getOperation());
    }

    private static ServiceUpgradeReply recoveryProtocolReply(ServiceUpgradeRequest request) {
        return recoveryReply(request, switch (request.getOperation()) {
            case REVOKE_COMMAND -> ServiceUpgradeResult.COMMAND_REVOKED_QUIESCENT;
            case CLOSE_RECOVERY -> ServiceUpgradeResult.RECOVERY_CLOSED;
            default -> ServiceUpgradeResult.RECOVERY_FENCE_READY;
        });
    }

    private static ServiceUpgradeAttemptEntity rollbackAttempt(Fixture f, String upgradeId, ServiceUpgradePhase phase,
                                                               String mode) {
        ServiceUpgradeAttemptEntity attempt = f.attempt(upgradeId, "UPGRADE", phase, null, nodePlan("node-1"));
        attempt.setUpgradeMode(mode);
        attempt.setBackupReference("backup-17");
        return attempt;
    }

    private static void renameService(Fixture f, String serviceName) {
        f.instance.setServiceName(serviceName);
        f.instanceMapper.updateById(f.instance);
        FrameServiceEntity source = f.frameMapper.selectById(SOURCE_FRAME_ID);
        source.setServiceName(serviceName);
        f.frameMapper.updateById(source);
        FrameServiceEntity target = f.frameMapper.selectById(TARGET_FRAME_ID);
        target.setServiceName(serviceName);
        f.frameMapper.updateById(target);
    }

    private static void renameCommand(Fixture f, String commandId, String serviceName) {
        ClusterServiceCommandEntity command = f.commandMapper.selectById(commandId);
        command.setServiceName(serviceName);
        f.commandMapper.updateById(command);
    }

    private static void prepareRevocableInstall(Fixture f, String upgradeId, String commandId, String serviceName) {
        if (!"ZOOKEEPER".equals(serviceName)) {
            renameService(f, serviceName);
        }
        f.instance.setServiceState(ServiceState.WAIT_INSTALL);
        f.instanceMapper.updateById(f.instance);
        ServiceUpgradeAttemptEntity attempt = f.attempt(upgradeId, "INSTALL", ServiceUpgradePhase.PREPARED, commandId,
                nodePlan("fixture-node"));
        attempt.setServiceName(serviceName);
        f.insertCommand(commandId, CommandType.INSTALL_SERVICE, CommandState.FAILED);
        if (!"ZOOKEEPER".equals(serviceName)) {
            renameCommand(f, commandId, serviceName);
        }
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(f.db));
        tx.executeWithoutResult(status -> f.store.createInstallAfterAdmission(attempt));
        f.store.withExecutionLock(INSTANCE_ID, () -> {
            tx.executeWithoutResult(status -> f.store.pinCommandFenceReady(upgradeId, commandId,
                    nodePlan("fixture-node"), List.of("fixture-node")));
            f.store.stopWithFailure(upgradeId, true, "INSTALL_TARGET", "interrupted install");
            return null;
        });
    }

    private static void pinRunningInstall(Fixture f, String upgradeId, String commandId, ServiceUpgradePhase phase) throws Exception {
        f.instance.setServiceState(ServiceState.WAIT_INSTALL);
        f.instanceMapper.updateById(f.instance);
        ServiceUpgradeAttemptEntity attempt = f.attempt(upgradeId, "INSTALL", ServiceUpgradePhase.PREPARED, commandId,
                nodePlan("fixture-node"));
        f.insertCommand(commandId, CommandType.INSTALL_SERVICE, CommandState.RUNNING);
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(f.db));
        tx.executeWithoutResult(status -> f.store.createInstallAfterAdmission(attempt));
        f.store.withExecutionLock(INSTANCE_ID, () -> {
            tx.executeWithoutResult(status -> f.store.pinCommandFenceReady(upgradeId, commandId,
                    nodePlan("fixture-node"), List.of("fixture-node")));
            return null;
        });
        try (
                java.sql.Connection connection = f.db.getConnection();
                java.sql.PreparedStatement statement = connection.prepareStatement(
                        "UPDATE t_ddh_service_upgrade_attempt SET phase = ? WHERE upgrade_id = ?")) {
            statement.setString(1, phase.name());
            statement.setString(2, upgradeId);
            if (statement.executeUpdate() != 1) {
                throw new AssertionError("phase update missed " + upgradeId);
            }
        }
    }

    private static ServiceUpgradeReply revoked(String upgradeId, String commandId) {
        return ServiceUpgradeReply.newBuilder().setResult(ServiceUpgradeResult.COMMAND_REVOKED_QUIESCENT)
                .setUpgradeId(upgradeId).setCommandId(commandId).setTargetPackageSha256(SHA256).build();
    }

    private static org.mockito.MockedConstruction<ServiceStatusHandler> statusResult(ExecResult result) {
        return mockConstruction(ServiceStatusHandler.class,
                (handler, context) -> when(handler.handlerRequest(any(ServiceRoleInfo.class), any(DsCommandIdentity.class)))
                        .thenReturn(result));
    }

    private static Map<String, Object> fenceEvent(String upgradeId, String commandId, String operation, List<String> hosts) {
        Map<String, Object> event = new java.util.LinkedHashMap<>();
        event.put("operation", operation);
        event.put("commandId", commandId);
        event.put("upgradeId", upgradeId);
        event.put("clusterId", CLUSTER_ID);
        event.put("serviceInstanceId", INSTANCE_ID);
        event.put("protocolVersion", 1);
        if (hosts != null) {
            event.put("hosts", hosts);
        }
        return event;
    }

    private static String nodePlan(String... hosts) {
        StringBuilder json = new StringBuilder("{");
        for (int i = 0; i < hosts.length; i++) {
            if (i > 0) {
                json.append(',');
            }
            json.append('"').append(hosts[i]).append("\":{\"nodeKind\":\"EXISTING\",\"currentInstallDir\":\"zk-3.6.3\",")
                    .append("\"targetInstallDir\":\"zk-3.8.4\",\"stableLink\":\"zookeeper\"}");
        }
        json.append('}');
        return json.toString();
    }

    private static ServiceRoleInfo rollbackRole(String name, String hostname, int sortNum) {
        ServiceRoleInfo role = new ServiceRoleInfo();
        role.setName(name);
        role.setHostname(hostname);
        role.setRoleType(ServiceRoleType.MASTER);
        role.setSortNum(sortNum);
        role.setClusterId(CLUSTER_ID);
        return role;
    }

    private static void stubUntouchedRestore(Fixture f, String upgradeId, List<ServiceRoleInfo> sources) {
        when(f.admission.sourceRoles(any())).thenReturn(sources);
        when(f.admission.targetRoles(any())).thenReturn(List.of());
        when(f.admission.nodeRequest(any(), any(), any())).thenAnswer(inv -> ServiceUpgradeRequest.newBuilder()
                .setOperation(inv.getArgument(1))
                .setUpgradeId(upgradeId)
                .setTargetPackageSha256(SHA256)
                .build());
        when(f.workers.executeServiceUpgrade(any(), any(), anyLong())).thenAnswer(inv -> {
            ServiceUpgradeRequest request = inv.getArgument(1);
            return isRecoveryControl(request) ? recoveryProtocolReply(request)
                    : recoveryReply(request, ServiceUpgradeResult.NODE_UNTOUCHED);
        });
    }

    private static void assertRollbackUnchanged(Fixture f, String upgradeId, ServiceUpgradePhase phase, int lockVersion) {
        ServiceUpgradeAttemptEntity stored = f.store.findByUpgradeId(upgradeId);
        assertThat(stored.getPhase()).isEqualTo(phase.name());
        assertThat(stored.getLockVersion()).isEqualTo(lockVersion);
        assertThat(stored.getBackupRestoreConfirmedBy()).isNull();
    }

    private static class StatelessFixture {

        private final ClusterServiceInstanceService instances = mock(ClusterServiceInstanceService.class);
        private final FrameServiceRoleService definitions = mock(FrameServiceRoleService.class);
        private final DAGExecutor executor = mock(DAGExecutor.class);
        private final DAGService dag = mock(DAGService.class);
        private final ServiceUpgradeAdmissionServiceImpl admission;

        private StatelessFixture(Fixture fixture) {
            ClusterInfoService clusters = mock(ClusterInfoService.class);
            var cluster = new ClusterInfoEntity();
            cluster.setId(CLUSTER_ID);
            cluster.setArchType(ClusterArchType.physical);
            cluster.setClusterCode("stateless-v11-fixture");
            cluster.setClusterFrame("DDH");
            when(clusters.getById(CLUSTER_ID)).thenReturn(cluster);

            ClusterServiceRoleInstanceService roles = mock(ClusterServiceRoleInstanceService.class);
            var installed = new ClusterServiceRoleInstanceEntity();
            installed.setId(99);
            installed.setRoleGroupId(88);
            installed.setClusterId(CLUSTER_ID);
            installed.setRoleType(RoleType.MASTER);
            installed.setHostname("fixture-node");
            installed.setServiceRoleName("FixtureMaster");
            when(roles.getServiceRoleInstanceListByServiceId(INSTANCE_ID)).thenReturn(List.of(installed));
            when(fixture.roleInstanceMapper.selectList(any())).thenReturn(List.of(installed));

            FrameServiceService frames = mock(FrameServiceService.class);
            FrameServiceEntity source = fixture.frameMapper.selectById(SOURCE_FRAME_ID)
                    .setServiceJson("{\"name\":\"ZOOKEEPER\",\"version\":\"3.6.3\"}")
                    .setArch(arch("3.6.3"));
            FrameServiceEntity target = fixture.frameMapper.selectById(TARGET_FRAME_ID)
                    .setServiceJson("""
                            {"name":"ZOOKEEPER","version":"3.8.4","upgradePolicy":{
                              "mode":"STATELESS_DIRECT","packageSha256":"%s","stableLink":"zookeeper"
                            }}
                            """.formatted(SHA256))
                    .setArch(arch("3.8.4"))
                    .setMetaPath("3.8.4");
            when(frames.getById(SOURCE_FRAME_ID)).thenReturn(source);
            when(frames.getById(TARGET_FRAME_ID)).thenReturn(target);
            var role = new FrameServiceRoleEntity().setServiceRoleName("FixtureMaster")
                    .setServiceRoleType(RoleType.MASTER)
                    .setServiceRoleJson("{\"name\":\"FixtureMaster\",\"roleType\":\"MASTER\"}");
            when(definitions.getAllServiceRoleList(SOURCE_FRAME_ID)).thenReturn(new ArrayList<>(List.of(role)));
            when(definitions.getAllServiceRoleList(TARGET_FRAME_ID)).thenReturn(new ArrayList<>(List.of(role)));

            ClusterHostService hosts = mock(ClusterHostService.class);
            var host = new com.datasophon.dao.entity.ClusterHostDO();
            host.setCpuArchitecture("x86_64");
            when(hosts.getClusterHostByHostname("fixture-node")).thenReturn(host);
            ClusterServiceInstanceRoleGroupService groups = mock(ClusterServiceInstanceRoleGroupService.class);
            when(groups.getDefaultRoleGroupByServiceInstanceId(INSTANCE_ID)).thenReturn(fixture.roleGroupMapper.selectById(88));

            ClusterServiceCommandService commands = mock(ClusterServiceCommandService.class);
            when(commands.save(any())).thenAnswer(call -> fixture.commandMapper.insert(call.<ClusterServiceCommandEntity>getArgument(0)) == 1);
            when(commands.update(any(), any(com.baomidou.mybatisplus.core.conditions.Wrapper.class)))
                    .thenAnswer(call -> fixture.commandMapper.update(call.getArgument(0), call.getArgument(1)) == 1);
            ClusterServiceCommandHostService commandHosts = mock(ClusterServiceCommandHostService.class);
            when(commandHosts.saveBatch(any())).thenReturn(true);
            ClusterServiceCommandHostCommandService hostCommands = mock(ClusterServiceCommandHostCommandService.class);
            when(hostCommands.saveBatch(any())).thenReturn(true);
            when(dag.saveDAG(eq(CLUSTER_ID), any())).thenReturn("upgrade-dag");
            var transactionManager = new DataSourceTransactionManager(fixture.db);
            when(instances.getById(INSTANCE_ID)).thenAnswer(call -> fixture.instanceMapper.selectById(INSTANCE_ID));
            admission = new ServiceUpgradeAdmissionServiceImpl(fixture.store, clusters,
                    instances, roles, groups, mock(ClusterServiceRoleGroupConfigService.class),
                    frames, definitions, hosts, commands, commandHosts, hostCommands, dag,
                    transactionManager, executor, fixture.workers, List.of());
        }

        private String prepare() {
            System.setProperty("commonPropertiesLocation", Path.of("..", "conf", "api.properties").toAbsolutePath().toString());
            var request = new ServiceUpgradePrepareRequest();
            request.setServiceInstanceId(INSTANCE_ID);
            request.setTargetFrameServiceId(TARGET_FRAME_ID);
            request.setSchedulingDrained(true);
            return admission.prepare(CLUSTER_ID, request, "admin").getUpgradeId();
        }

        private String arch(String version) {
            return """
                    {
                      "x86_64":{"packageName":"zk-%1$s-x86.tar.gz","decompressPackageName":"zk-%1$s"},
                      "aarch64":{"packageName":"zk-%1$s-arm.tar.gz","decompressPackageName":"zk-%1$s"}
                    }
                    """.formatted(version);
        }
    }

    private static class Fixture implements AutoCloseable {

        private final SqlSession session;
        private final JdbcDataSource db = new JdbcDataSource();
        private final DataSource lockSource = mock(DataSource.class);
        private final ClusterServiceRoleInstanceMapper roleInstanceMapper = mock(ClusterServiceRoleInstanceMapper.class);
        private final ServiceUpgradeAttemptMapper mapper;
        private final ClusterServiceInstanceMapper instanceMapper;
        private final FrameServiceMapper frameMapper;
        private final ClusterServiceCommandMapper commandMapper;
        private final ClusterServiceInstanceRoleGroupMapper roleGroupMapper;
        private final ClusterServiceRoleGroupConfigMapper roleGroupConfigMapper;
        private final ClusterServiceInstanceEntity instance = new ClusterServiceInstanceEntity();
        private final WorkerCallAdapter workers = mock(WorkerCallAdapter.class);
        private final ServiceUpgradeAttemptStoreImpl store;
        private final ServiceUpgradeAdmissionService admission = mock(ServiceUpgradeAdmissionService.class);
        private final ServiceUpgradeRecoveryServiceImpl recovery;

        private Fixture() throws Exception {
            this(false);
        }

        private Fixture(boolean springTransactions) throws Exception {
            db.setURL("jdbc:h2:mem:srv-upgrade-test-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
            try (var conn = db.getConnection(); var st = conn.createStatement()) {
                st.execute("CREATE TABLE t_ddh_cluster_info (id int PRIMARY KEY, cluster_state int NOT NULL)");
                st.execute("INSERT INTO t_ddh_cluster_info VALUES (" + CLUSTER_ID + ", " + ClusterState.STOP.getValue() + ")");
                st.execute("""
                        CREATE TABLE t_ddh_cluster_service_instance (
                          id int NOT NULL AUTO_INCREMENT, cluster_id int NOT NULL, service_name varchar(64) NOT NULL,
                          label varchar(64), service_state int, frame_service_id int, sort_num int,
                          need_restart int, create_time datetime(3), update_time datetime(3), PRIMARY KEY (id)
                        )""");
                st.execute("""
                        CREATE TABLE t_ddh_frame_service (
                          id int NOT NULL AUTO_INCREMENT, frame_id int, frame_code varchar(64), service_name varchar(64),
                          label varchar(64), service_version varchar(64), service_desc varchar(255), arch longtext,
                          dependencies varchar(255), decompress_package_name varchar(255), sort_num int, type varchar(64),
                          service_config longtext, config_file_json longtext, config_file_json_md5 varchar(64), service_json longtext, service_json_md5 varchar(64),
                          installed int, PRIMARY KEY (id)
                        )""");
                try (var ddl = Files.newBufferedReader(Path.of("src/main/resources/db/migration/2.3.3/V2.3.3__DDL.sql"))) {
                    ScriptRunner runner = new ScriptRunner(conn);
                    runner.setStopOnError(true);
                    runner.setLogWriter(null);
                    runner.runScript(ddl);
                }
                st.execute("""
                        CREATE TABLE t_ddh_cluster_service_command (
                          command_id varchar(64) NOT NULL, cluster_id int, command_name varchar(255), service_name varchar(64),
                          command_type int, command_state int, command_progress int, create_by varchar(64),
                          create_time datetime(3), end_time datetime(3), service_instance_id int,
                          duration_time bigint, PRIMARY KEY (command_id)
                        )""");
                st.execute("""
                        CREATE TABLE t_ddh_cluster_service_instance_role_group (
                          id int NOT NULL AUTO_INCREMENT, role_group_name varchar(64), service_instance_id int,
                          service_name varchar(64), cluster_id int, role_group_type varchar(32),
                          need_restart int, PRIMARY KEY (id)
                        )""");
                st.execute("""
                        CREATE TABLE t_ddh_cluster_service_role_group_config (
                          id int NOT NULL AUTO_INCREMENT, role_group_id int, config_json longtext,
                          config_json_md5 varchar(64), config_file_json longtext, config_file_json_md5 varchar(64),
                          cluster_id int, service_name varchar(64), config_version int,
                          create_time datetime(3), update_time datetime(3), PRIMARY KEY (id)
                        )""");
            }
            MybatisConfiguration cfg = new MybatisConfiguration();
            cfg.setEnvironment(new Environment("test",
                    springTransactions ? new SpringManagedTransactionFactory() : new JdbcTransactionFactory(), db));
            cfg.addMapper(ServiceUpgradeAttemptMapper.class);
            cfg.addMapper(ClusterInfoMapper.class);
            cfg.addMapper(ClusterServiceInstanceMapper.class);
            cfg.addMapper(FrameServiceMapper.class);
            cfg.addMapper(ClusterServiceCommandMapper.class);
            cfg.addMapper(ClusterServiceCommandHostMapper.class);
            cfg.addMapper(ClusterServiceCommandHostCommandMapper.class);
            cfg.addMapper(ClusterServiceInstanceRoleGroupMapper.class);
            cfg.addMapper(ClusterServiceRoleGroupConfigMapper.class);
            cfg.addMapper(ClusterServiceRoleInstanceMapper.class);
            var factory = new MybatisSqlSessionFactoryBuilder().build(cfg);
            session = springTransactions ? new SqlSessionTemplate(factory) : factory.openSession(true);

            mapper = session.getMapper(ServiceUpgradeAttemptMapper.class);
            instanceMapper = session.getMapper(ClusterServiceInstanceMapper.class);
            frameMapper = session.getMapper(FrameServiceMapper.class);
            commandMapper = session.getMapper(ClusterServiceCommandMapper.class);
            roleGroupMapper = session.getMapper(ClusterServiceInstanceRoleGroupMapper.class);
            roleGroupConfigMapper = session.getMapper(ClusterServiceRoleGroupConfigMapper.class);
            when(roleInstanceMapper.selectCount(any())).thenReturn(0L);

            seedClusterData();

            AtomicBoolean lockHeld = new AtomicBoolean();
            when(lockSource.getConnection()).thenAnswer(inv -> lockConnection(lockHeld));

            store = new ServiceUpgradeAttemptStoreImpl(
                    instanceMapper, commandMapper, roleInstanceMapper, frameMapper, lockSource);
            ReflectionTestUtils.setField(store, "baseMapper", mapper);
            ReflectionTestUtils.setField(store, "clusterMapper", session.getMapper(ClusterInfoMapper.class));
            ReflectionTestUtils.setField(store, "roleGroupMapper", roleGroupMapper);
            ReflectionTestUtils.setField(store, "roleGroupConfigMapper", roleGroupConfigMapper);
            ReflectionTestUtils.setField(store, "commandHostMapper", mock(ClusterServiceCommandHostMapper.class));
            ReflectionTestUtils.setField(store, "hostCommandMapper", mock(ClusterServiceCommandHostCommandMapper.class));

            when(admission.requireAttempt(any())).thenAnswer(inv -> store.findByUpgradeId(inv.getArgument(0)));
            recovery = new ServiceUpgradeRecoveryServiceImpl(
                    store, admission, workers,
                    mock(ClusterServiceRoleInstanceService.class),
                    mock(ClusterServiceRoleInstanceWebuisService.class),
                    mock(ServiceRoleExecutor.class));
        }

        private void seedClusterData() {
            instance.setId(INSTANCE_ID);
            instance.setClusterId(CLUSTER_ID);
            instance.setServiceName("ZOOKEEPER");
            instance.setFrameServiceId(SOURCE_FRAME_ID);
            instance.setServiceState(ServiceState.RUNNING);
            instance.setNeedRestart(NeedRestart.NO);
            instanceMapper.insert(instance);

            FrameServiceEntity source = new FrameServiceEntity()
                    .setId(SOURCE_FRAME_ID)
                    .setFrameCode("DDH")
                    .setServiceName("ZOOKEEPER")
                    .setServiceVersion("3.6.3")
                    .setServiceJsonMd5("source-ddl");
            FrameServiceEntity target = new FrameServiceEntity()
                    .setId(TARGET_FRAME_ID)
                    .setFrameCode("DDH")
                    .setServiceName("ZOOKEEPER")
                    .setServiceVersion("3.8.4")
                    .setServiceJsonMd5("target-ddl");
            Generators gen = new Generators();
            gen.setFilename("zoo.cfg");
            gen.setOutputDirectory("/opt/zk/conf");
            ServiceConfig p1 = config("tickTime", "2000");
            ServiceConfig p2 = config("newFlag", "default");
            target.setServiceConfig(UpgradeJson.toJson(List.of(p1, p2)));
            target.setConfigFileJson(UpgradeJson.serializeConfigFileMap(Map.of(gen, List.of(p1, p2))));
            frameMapper.insert(source);
            frameMapper.insert(target);

            ClusterServiceInstanceRoleGroup group = new ClusterServiceInstanceRoleGroup();
            group.setId(88);
            group.setClusterId(CLUSTER_ID);
            group.setServiceInstanceId(INSTANCE_ID);
            group.setServiceName("ZOOKEEPER");
            group.setRoleGroupType("default");
            group.setRoleGroupName("默认");
            group.setNeedRestart(NeedRestart.NO);
            roleGroupMapper.insert(group);

            ClusterServiceRoleGroupConfig saved = new ClusterServiceRoleGroupConfig();
            saved.setRoleGroupId(88);
            saved.setClusterId(CLUSTER_ID);
            saved.setServiceName("ZOOKEEPER");
            saved.setConfigVersion(1);
            saved.setConfigJson(UpgradeJson.toJson(List.of(config("tickTime", "live-tick"))));
            saved.setConfigJsonMd5("md5");
            roleGroupConfigMapper.insert(saved);
        }

        private void seedCommandChildren(String commandId) {
            JdbcTemplate jdbc = new JdbcTemplate(db);
            jdbc.execute("CREATE TABLE t_ddh_cluster_service_command_host (command_id varchar(64), command_state int)");
            jdbc.execute("CREATE TABLE t_ddh_cluster_service_command_host_command (command_id varchar(64), command_state int, result_msg varchar(255))");
            for (CommandState state : List.of(CommandState.WAIT, CommandState.RUNNING, CommandState.SUCCESS)) {
                jdbc.update("INSERT INTO t_ddh_cluster_service_command_host VALUES (?, ?)", commandId, state.getValue());
                jdbc.update("INSERT INTO t_ddh_cluster_service_command_host_command VALUES (?, ?, 'original')", commandId, state.getValue());
            }
            ReflectionTestUtils.setField(store, "commandHostMapper", session.getMapper(ClusterServiceCommandHostMapper.class));
            ReflectionTestUtils.setField(store, "hostCommandMapper", session.getMapper(ClusterServiceCommandHostCommandMapper.class));
        }

        private void assertCommandChildrenFailed(String message) {
            JdbcTemplate jdbc = new JdbcTemplate(db);
            assertThat(jdbc.queryForList("SELECT command_state FROM t_ddh_cluster_service_command_host", Integer.class))
                    .containsExactlyInAnyOrder(CommandState.FAILED.getValue(), CommandState.FAILED.getValue(), CommandState.SUCCESS.getValue());
            assertThat(jdbc.queryForList("SELECT result_msg FROM t_ddh_cluster_service_command_host_command WHERE command_state = ?",
                    String.class, CommandState.FAILED.getValue())).containsExactly(message, message);
            assertThat(jdbc.queryForList("SELECT result_msg FROM t_ddh_cluster_service_command_host_command WHERE command_state = ?",
                    String.class, CommandState.SUCCESS.getValue())).containsExactly("original");
        }

        private void insertCommand(String id, CommandType type, CommandState state) {
            insertCommand(INSTANCE_ID, id, type, state);
        }

        private void insertCommand(int instanceId, String id, CommandType type, CommandState state) {
            ClusterServiceCommandEntity cmd = new ClusterServiceCommandEntity();
            cmd.setCommandId(id);
            cmd.setClusterId(CLUSTER_ID);
            cmd.setServiceInstanceId(instanceId);
            cmd.setServiceName("ZOOKEEPER");
            cmd.setCommandType(type.getValue());
            cmd.setCommandState(state);
            commandMapper.insert(cmd);
        }

        private ServiceUpgradeAttemptEntity attempt(String upgradeId, String opKind, ServiceUpgradePhase phase,
                                                    String commandId, String nodePlanJson) {
            Date now = new Date();
            ServiceUpgradeAttemptEntity entity = new ServiceUpgradeAttemptEntity();
            entity.setUpgradeId(upgradeId);
            entity.setClusterId(CLUSTER_ID);
            entity.setServiceInstanceId(INSTANCE_ID);
            entity.setActiveServiceInstanceId(INSTANCE_ID);
            entity.setServiceName("ZOOKEEPER");
            entity.setUpgradeMode("STATEFUL_FULL_STOP");
            entity.setOperationKind(opKind);
            entity.setCommandId(commandId);
            entity.setSourceFrameServiceId(SOURCE_FRAME_ID);
            entity.setSourceDdlMd5("source-ddl");
            entity.setTargetFrameServiceId(TARGET_FRAME_ID);
            entity.setSourceProgramVersion("3.6.3");
            entity.setTargetProgramVersion("3.8.4");
            entity.setTargetDdlMd5("target-ddl");
            entity.setTargetPackageSha256(SHA256);
            entity.setTargetInstallDir("zk-3.8.4");
            entity.setStableLink("zookeeper");
            entity.setPhase(phase.name());
            entity.setLockVersion(0);
            entity.setDrainConfirmed(true);
            entity.setBackupRecoverabilityConfirmed(true);
            entity.setPreparedBy("admin");
            entity.setPreparedTime(now);
            entity.setNodePlanJson(nodePlanJson);
            entity.setNodeStateJson("{}");
            entity.setOperationHistoryJson("[]");
            entity.setCreateTime(now);
            entity.setUpdateTime(now);
            return entity;
        }

        private static ServiceConfig config(String name, Object value) {
            ServiceConfig c = new ServiceConfig();
            c.setName(name);
            c.setValue(value);
            c.setDefaultValue(value);
            c.setType("input");
            return c;
        }

        @Override
        public void close() {
            if (!(session instanceof SqlSessionTemplate)) {
                session.close();
            }
        }
    }

    private static Connection lockConnection(AtomicBoolean lockHeld) throws Exception {
        Connection conn = mock(Connection.class);
        when(conn.prepareStatement("SELECT GET_LOCK(?, 0)")).thenAnswer(inv -> {
            PreparedStatement st = mock(PreparedStatement.class);
            ResultSet rs = mock(ResultSet.class);
            when(rs.next()).thenReturn(true, false);
            when(rs.getInt(1)).thenAnswer(i -> lockHeld.compareAndSet(false, true) ? 1 : 0);
            when(st.executeQuery()).thenReturn(rs);
            return st;
        });
        when(conn.prepareStatement("SELECT IS_USED_LOCK(?) = CONNECTION_ID()")).thenAnswer(inv -> {
            PreparedStatement st = mock(PreparedStatement.class);
            ResultSet rs = mock(ResultSet.class);
            when(rs.next()).thenReturn(true, false);
            when(rs.getInt(1)).thenAnswer(i -> lockHeld.get() ? 1 : 0);
            when(st.executeQuery()).thenReturn(rs);
            return st;
        });
        when(conn.prepareStatement("SELECT RELEASE_LOCK(?)")).thenAnswer(inv -> {
            PreparedStatement st = mock(PreparedStatement.class);
            ResultSet rs = mock(ResultSet.class);
            when(rs.next()).thenReturn(true, false);
            when(rs.getInt(1)).thenAnswer(i -> lockHeld.compareAndSet(true, false) ? 1 : 0);
            when(st.executeQuery()).thenReturn(rs);
            return st;
        });
        return conn;
    }
}
