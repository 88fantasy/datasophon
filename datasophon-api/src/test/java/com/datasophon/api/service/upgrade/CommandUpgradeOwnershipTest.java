package com.datasophon.api.service.upgrade;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.datasophon.api.master.recovery.CommandDagRunner;
import com.datasophon.api.master.recovery.CommandJournal;
import com.datasophon.api.master.recovery.CommandJournal.Reason;
import com.datasophon.api.master.recovery.CommandReconciliation;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.security.ImportedClusterWriteGuard;
import com.datasophon.api.service.upgrade.impl.ServiceUpgradeAttemptStoreImpl;
import com.datasophon.api.service.upgrade.impl.ServiceUpgradeRecoveryServiceImpl;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.model.ServiceNode;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.utils.JacksonUtils;
import com.datasophon.dao.mapper.ClusterServiceInstanceMapper;
import com.datasophon.dao.mapper.ServiceUpgradeAttemptMapper;
import com.datasophon.dao.mapper.cmd.ClusterServiceCommandHostCommandMapper;
import com.datasophon.dao.mapper.cmd.ClusterServiceCommandHostMapper;
import com.datasophon.dao.mapper.cmd.ClusterServiceCommandMapper;
import com.datasophon.grpc.api.ServiceUpgradeOperation;
import com.datasophon.grpc.api.ServiceUpgradeRequest;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Real journal, mapper CAS and transaction boundaries. Only the MySQL advisory session is simulated. */
class CommandUpgradeOwnershipTest {
    private static final String FENCE = """
            [{"operation":"COMMAND_FENCE_V1_REQUIRED","commandId":"cmd","upgradeId":"up",
              "clusterId":5,"serviceInstanceId":17,"protocolVersion":1}]
            """;
    private final JdbcDataSource db = UpgradeStoreFixtures.database("command-ownership");
    private final JdbcTemplate jdbc = new JdbcTemplate(db);
    private final DataSourceTransactionManager transactions = new DataSourceTransactionManager(db);
    private final AtomicBoolean held = new AtomicBoolean();
    private final DataSource sessions = mock(DataSource.class);
    private final WorkerCallAdapter workers = mock(WorkerCallAdapter.class);
    private final CommandDagRunner runner = mock(CommandDagRunner.class);
    private ServiceUpgradeAttemptStoreImpl store;
    private ServiceUpgradeRecoveryServiceImpl recovery;

    @BeforeEach
    void open() throws Exception {
        new ResourceDatabasePopulator(new ClassPathResource("command-recovery-schema.sql"),
                new ClassPathResource("db/migration/2.3.3/V2.3.3__DDL.sql"),
                new ClassPathResource("db/migration/2.3.5/V2.3.5__DDL.sql"),
                new ClassPathResource("db/migration/2.3.6/V2.3.6__DDL.sql")).execute(db);
        jdbc.execute("""
                ALTER TABLE t_ddh_cluster_service_command ADD (create_by VARCHAR(64),create_time TIMESTAMP,
                  command_name VARCHAR(64),command_progress INT,end_time TIMESTAMP)
                """);
        jdbc.execute("ALTER TABLE t_ddh_cluster_service_command_host_command ADD result_msg VARCHAR(255)");
        jdbc.update("INSERT INTO t_ddh_cluster_service_instance VALUES (17,5,'DS')");
        jdbc.update("""
                INSERT INTO t_ddh_cluster_service_command(command_id,cluster_id,service_instance_id,service_name,command_state,command_type)
                VALUES ('cmd',5,17,'DS',1,1)
                """);
        jdbc.update("INSERT INTO t_ddh_dag_definition_entity(id,cluster_id,status) VALUES ('dag',5,'PENDING')");
        jdbc.update("INSERT INTO t_ddh_node_definition_entity(id,dag_id,status,node_config) VALUES ('n','dag','PENDING',?)",
                config(CommandType.INSTALL_SERVICE));
        var session = new SqlSessionTemplate(UpgradeStoreFixtures.sessionFactory(db, true, ServiceUpgradeAttemptMapper.class,
                ClusterServiceInstanceMapper.class, ClusterServiceCommandMapper.class, ClusterServiceCommandHostMapper.class,
                ClusterServiceCommandHostCommandMapper.class));
        when(sessions.getConnection()).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return UpgradeStoreFixtures.lockConnection(held);
        });
        store = spy(new ServiceUpgradeAttemptStoreImpl(session.getMapper(ClusterServiceInstanceMapper.class),
                session.getMapper(ClusterServiceCommandMapper.class), null, null, sessions));
        ReflectionTestUtils.setField(store, "baseMapper", session.getMapper(ServiceUpgradeAttemptMapper.class));
        ReflectionTestUtils.setField(store, "commandHostMapper", session.getMapper(ClusterServiceCommandHostMapper.class));
        ReflectionTestUtils.setField(store, "hostCommandMapper", session.getMapper(ClusterServiceCommandHostCommandMapper.class));
        var proxy = new ProxyFactory(store);
        proxy.addAdvice(new TransactionInterceptor(transactions, new AnnotationTransactionAttributeSource()));
        var admission = mock(ServiceUpgradeAdmissionService.class);
        when(admission.requireAttempt(any())).thenAnswer(inv -> store.findByUpgradeId(inv.getArgument(0)));
        recovery = spy(new ServiceUpgradeRecoveryServiceImpl((ServiceUpgradeAttemptStore) proxy.getProxy(), admission, workers, null, null, null));
    }

    @AfterEach
    void close() {
        jdbc.execute("SHUTDOWN");
    }

    private static String config(CommandType type) {
        var node = new ServiceNode();
        node.setCommandId("cmd");
        node.setCommandType(type);
        node.setServiceName("DS");
        var role = new ServiceRoleInfo();
        role.setClusterId(5);
        role.setServiceInstanceId(17);
        role.setHostCommandId("host");
        role.setCommandType(type);
        node.setMasterRoles(List.of(role));
        return JacksonUtils.write(node);
    }

    private void crash(String phase, boolean ready) {
        var journal = new CommandJournal(jdbc, transactions);
        var required = new CommandJournal.Required("host", CommandJournal.Step.ROLE_RESULT, null, null);
        assertThat(journal.open("dag", List.of(new CommandJournal.Plan("n", "cmd", List.of(required))))).isTrue();
        if (!ready) {
            assertThat(journal.claim(journal.ready("dag").getFirst())).isTrue();
            jdbc.update("UPDATE t_ddh_command_step SET state='SUCCESS'");
        }
        boolean stop = phase.contains("OPERATOR");
        var type = stop ? CommandType.STOP_SERVICE : CommandType.UPGRADE_SERVICE;
        jdbc.update("UPDATE t_ddh_node_definition_entity SET node_config=?", config(type));
        jdbc.update("UPDATE t_ddh_cluster_service_command SET command_type=?", type.getValue());
        jdbc.update("""
                INSERT INTO t_ddh_service_upgrade_attempt (upgrade_id,cluster_id,service_instance_id,active_service_instance_id,
                  service_name,upgrade_mode,operation_kind,command_id,operator_stop_command_id,target_frame_service_id,
                  target_program_version,target_ddl_md5,target_package_sha256,target_install_dir,stable_link,prepared_by,
                  prepared_time,phase,lock_version,operation_history_json,node_state_json,create_time,update_time)
                VALUES ('up',5,17,17,'DS','STATEFUL_FULL_STOP','UPGRADE',?,?,2,'3.4.3','ddl',?,'dir','link','operator',
                  CURRENT_TIMESTAMP,?,7,?,'{}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """, stop ? "primary" : "cmd", stop ? "cmd" : null, "a".repeat(64), phase, FENCE);
    }

    private CommandReconciliation restart(boolean enabled) {
        return new CommandReconciliation(new CommandJournal(jdbc, transactions), null, workers, runner,
                mock(ImportedClusterWriteGuard.class), Runnable::run, true, true, true, recovery, enabled);
    }

    private void assertHeld(Reason reason, String nodeStatus) {
        assertThat(restart(false).details(5, "dag")).extracting(CommandJournal.Detail::reasonCode).containsExactly(reason);
        assertThat(jdbc.queryForObject("SELECT phase FROM t_ddh_command_node", String.class)).isEqualTo("REVIEW");
        assertThat(jdbc.queryForObject("SELECT status FROM t_ddh_node_definition_entity", String.class)).isEqualTo(nodeStatus);
        assertThat(jdbc.queryForObject("SELECT status FROM t_ddh_dag_definition_entity", String.class)).isEqualTo("RUNNING");
        verifyNoMoreInteractions(workers, runner);
    }

    @ParameterizedTest
    @CsvSource({"MIGRATING_SCHEMA,UPGRADE_REVIEW", "ROLLBACK_STOPPING_TARGET,UPGRADE_ROLLBACK",
            "ROLLBACK_WAIT_BACKUP_RESTORE,UPGRADE_ROLLBACK", "ROLLBACK_RESTORING_NODES,UPGRADE_ROLLBACK",
            "ROLLBACK_STARTING_OLD,UPGRADE_ROLLBACK", "STOPPING_OPERATOR,UPGRADE_OPERATOR_STOP", "STOPPED_OPERATOR,UPGRADE_OPERATOR_STOP"})
    void restartNeverReplaysACommittedMigrationOrResumesProtectedSteps(String phase, Reason reason) {
        crash(phase, false);
        jdbc.execute("CREATE TABLE t_ds_version (version VARCHAR(20))");
        jdbc.execute("CREATE TABLE migration_calls (version VARCHAR(20))");
        jdbc.update("INSERT INTO t_ds_version VALUES ('3.4.1')");
        var migration = ServiceUpgradeRequest.newBuilder().setUpgradeId("up").setCommandId("cmd")
                .setOperation(ServiceUpgradeOperation.MIGRATE_SCHEMA).build();
        when(workers.executeServiceUpgrade("worker", migration, 900)).thenAnswer(inv -> {
            new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                jdbc.update("INSERT INTO migration_calls VALUES ('3.4.3')");
                jdbc.update("UPDATE t_ds_version SET version='3.4.3'");
            });
            throw io.grpc.Status.DEADLINE_EXCEEDED.asRuntimeException();
        });
        assertThatThrownBy(() -> workers.executeServiceUpgrade("worker", migration, 900))
                .isInstanceOf(io.grpc.StatusRuntimeException.class);
        String receipt = phase.startsWith("ROLLBACK") ? "{\"worker\":{\"restored\":true}}" : "{}";
        jdbc.update("UPDATE t_ddh_service_upgrade_attempt SET node_state_json=?", receipt);
        restart(true).scan();
        restart(true).manual(5, "dag");
        verify(workers).executeServiceUpgrade("worker", migration, 900);
        assertHeld(reason, "RUNNING");
        assertThat(jdbc.queryForList("SELECT version FROM t_ds_version", String.class)).containsExactly("3.4.3");
        assertThat(jdbc.queryForList("SELECT version FROM migration_calls", String.class)).containsExactly("3.4.3");
        var row = store.findActive(17);
        assertThat(row.getPhase()).isEqualTo(phase);
        assertThat(row.getLockVersion()).isEqualTo(7);
        assertThat(row.getNodeStateJson()).isEqualTo(receipt);
        assertThat(row.getOperationHistoryJson()).isEqualTo(FENCE);
        assertThat(row.getObservedSchemaVersion()).isNull();
        assertThat(jdbc.queryForObject("SELECT state FROM t_ddh_command_step", String.class)).isEqualTo("SUCCESS");
        verify(recovery, times(2)).inspectCommandHint(any());
    }

    @Test
    void managedInstallCannotBeResumedFromAnOrdinaryStep() {
        crash("INSTALLING_TARGET", false);
        jdbc.update("UPDATE t_ddh_cluster_service_command SET command_type=1");
        jdbc.update("UPDATE t_ddh_node_definition_entity SET node_config=?", config(CommandType.INSTALL_SERVICE));
        jdbc.update("UPDATE t_ddh_service_upgrade_attempt SET operation_kind='INSTALL'");
        restart(true).scan();
        assertHeld(Reason.UPGRADE_REVIEW, "RUNNING");
        assertThat(store.findActive(17).getLockVersion()).isEqualTo(7);
    }

    @Test
    void retiredRecoveryIdentityCannotBecomeAnOrdinaryCommand() {
        crash("ROLLBACK_STARTING_OLD", false);
        jdbc.update("UPDATE t_ddh_cluster_service_command SET command_type=2");
        jdbc.update("UPDATE t_ddh_node_definition_entity SET node_config=?", config(CommandType.START_SERVICE));
        jdbc.update("""
                UPDATE t_ddh_service_upgrade_attempt SET command_id='original',recovery_command_id='cmd',
                    phase='ROLLED_BACK',active_service_instance_id=NULL,lock_version=8
                """);
        restart(true).scan();
        assertHeld(Reason.UPGRADE_STALE, "RUNNING");
        verify(recovery).inspectCommandHint(any());
        assertThat(store.findByUpgradeId("up").getLockVersion()).isEqualTo(8);
    }

    @Test
    void conflictingReceiptStaysVisibleWithoutConfirmingOrReplayingIt() {
        crash("MIGRATING_SCHEMA", false);
        jdbc.update("""
                INSERT INTO t_ddh_logical_command VALUES ('logical','host','other','cmd',5,17,'DS','master','worker',
                  'CONFIGURE_SERVICE_ROLE',?,'a','SUCCEEDED',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """, "a".repeat(64));
        jdbc.update("UPDATE t_ddh_command_step SET command_id='logical',attempt_id='a'");
        restart(true).scan();
        assertHeld(Reason.UPGRADE_CONFLICT, "RUNNING");
        assertThat(store.findActive(17).getLockVersion()).isEqualTo(7);
        assertThat(jdbc.queryForObject("SELECT status FROM t_ddh_logical_command", String.class)).isEqualTo("SUCCEEDED");
    }

    @Test
    void disabledBridgeStillFencesReadyAndLeavesConfirmedRecoveryIndependent() throws Exception {
        crash("PREPARED", true);
        restart(false).scan();
        assertHeld(Reason.UPGRADE_REVIEW, "PENDING");
        verify(sessions, never()).getConnection();
        verify(recovery, never()).inspectCommandHint(any());
        assertThat(recovery.reconcileInterrupted(5, "up", "cmd", true, "operator").reconciled()).isTrue();
        restart(true).scan();
        assertHeld(Reason.UPGRADE_REVOKED, "PENDING");
        assertThat(store.findActive(17).getLockVersion()).isEqualTo(8);
        assertThat(jdbc.queryForObject("SELECT command_state FROM t_ddh_cluster_service_command", Integer.class)).isEqualTo(3);
    }

    @Test
    void lostAdministratorLockBeforeCommitLeavesNoPartialUpdates() throws Exception {
        crash("PREPARED", false);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(inv -> {
            entered.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return inv.callRealMethod();
        }).when(store).finishReconciliation(any(), any(), any(), any());
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var admin = threads.submit(() -> recovery.reconcileInterrupted(5, "up", "cmd", true, "operator"));
            try {
                assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
                held.set(false);
                restart(true).scan();
                assertHeld(Reason.UPGRADE_REVIEW, "RUNNING");
            } finally {
                release.countDown();
            }
            assertThatThrownBy(() -> admin.get(10, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(ServiceUpgradeAttemptStore.ExecutionLockLostException.class);
        }
        var row = store.findActive(17);
        assertThat(row.getLockVersion()).isEqualTo(7);
        assertThat(row.getOperationHistoryJson()).isEqualTo(FENCE);
        assertThat(row.getReconciledTime()).isNull();
        assertThat(jdbc.queryForObject("SELECT command_state FROM t_ddh_cluster_service_command", Integer.class)).isOne();
    }

    @Test
    void competingScanCannotRevokeOrCommitWhileAdministratorHoldsTheLock() throws Exception {
        crash("PREPARED", false);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(inv -> {
            entered.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return inv.callRealMethod();
        }).when(store).finishReconciliation(any(), any(), any(), any());
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var admin = threads.submit(() -> recovery.reconcileInterrupted(5, "up", "cmd", true, "operator"));
            try {
                assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
                restart(true).scan();
                assertHeld(Reason.UPGRADE_LOCK_BUSY, "RUNNING");
                assertThat(store.findActive(17).getLockVersion()).isEqualTo(7);
            } finally {
                release.countDown();
            }
            assertThat(admin.get(10, TimeUnit.SECONDS).reconciled()).isTrue();
        }
        assertThat(recovery.reconcileInterrupted(5, "up", "cmd", true, "operator").reconciled()).isTrue();
        restart(true).scan();
        assertHeld(Reason.UPGRADE_REVOKED, "RUNNING");
        verify(store).finishReconciliation(any(), any(), any(), any());
        var current = store.findActive(17);
        assertThat(current.getLockVersion()).isEqualTo(8);
        assertThat(current.getOperationHistoryJson()).containsOnlyOnce("RECONCILE_INTERRUPTED");
        assertThat(current.getReconciledBy()).isEqualTo("operator");
    }

    @ParameterizedTest
    @ValueSource(strings = {"replaced", "version", "lockLost", "revision"})
    void staleObserverCannotCommit(String change) throws Exception {
        crash("MIGRATING_SCHEMA", false);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(inv -> {
            entered.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return inv.callRealMethod();
        }).when(store).findActive(17);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var scan = threads.submit(restart(true)::scan);
            try {
                assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
                switch (change) {
                    case "replaced" -> {
                        jdbc.update("UPDATE t_ddh_service_upgrade_attempt SET phase='CANCELLED',active_service_instance_id=NULL,lock_version=8");
                        var next = store.findByUpgradeId("up");
                        next.setId(null);
                        next.setCommandId("next-cmd");
                        next.setUpgradeId("next");
                        next.setActiveServiceInstanceId(17);
                        next.setPhase("PREPARED");
                        next.setLockVersion(0);
                        next.setOperationHistoryJson("[]");
                        assertThat(store.save(next)).isTrue();
                    }
                    case "version" -> jdbc.update("UPDATE t_ddh_service_upgrade_attempt SET lock_version=9");
                    case "lockLost" -> held.set(false);
                    case "revision" -> jdbc.update("UPDATE t_ddh_command_node SET revision=99");
                    default -> throw new AssertionError(change);
                }
            } finally {
                release.countDown();
            }
            scan.get(10, TimeUnit.SECONDS);
        }
        var current = store.findByUpgradeId("up");
        boolean replaced = "replaced".equals(change);
        if (replaced) {
            assertThat(store.findActive(17).getLockVersion()).isZero();
        }
        assertThat(current.getLockVersion()).isEqualTo(replaced ? 8 : "version".equals(change) ? 9 : 7);
        assertThat(current.getPhase()).isEqualTo(replaced ? "CANCELLED" : "MIGRATING_SCHEMA");
        assertThat(current.getOperationHistoryJson()).isEqualTo(FENCE);
        assertThat(jdbc.queryForObject("SELECT command_state FROM t_ddh_cluster_service_command", Integer.class)).isOne();
        verify(store, never()).finishReconciliation(any(), any(), any(), any());
        if ("revision".equals(change)) {
            assertThat(jdbc.queryForObject("SELECT phase FROM t_ddh_command_node", String.class)).isEqualTo("RUNNING");
            assertThat(jdbc.queryForObject("SELECT revision FROM t_ddh_command_node", Long.class)).isEqualTo(99);
        } else {
            assertHeld("lockLost".equals(change) ? Reason.UPGRADE_LOCK_LOST : Reason.UPGRADE_STALE, "RUNNING");
        }
    }
}
