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

package com.datasophon.api.master.service;

import static com.datasophon.api.grpc.CommandReplyFixtures.noContractExit;
import static com.datasophon.api.grpc.CommandReplyFixtures.statusOutcome;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.datasophon.api.dto.v2.ServiceRoleInstanceResponse;
import com.datasophon.api.grpc.CommandReplyFixtures;
import com.datasophon.api.grpc.RpcCallOutcome;
import com.datasophon.api.master.InspectionDispatcher;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.ClusterAlertHistoryService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.frame.ServiceDefinitionResolver;
import com.datasophon.api.service.impl.ClusterAlertHistoryServiceImpl;
import com.datasophon.api.service.impl.ClusterServiceInstanceServiceImpl;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore;
import com.datasophon.api.service.upgrade.impl.ServiceUpgradeAttemptStoreImpl;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.model.ServiceRoleRunner;
import com.datasophon.common.utils.ProbeOutcome;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.enums.ServiceRoleState;
import com.datasophon.dao.enums.ServiceState;
import com.datasophon.dao.mapper.ClusterAlertHistoryMapper;
import com.datasophon.dao.mapper.ClusterServiceInstanceMapper;
import com.datasophon.dao.mapper.ClusterServiceRoleInstanceMapper;
import com.datasophon.dao.mapper.FrameServiceMapper;
import com.datasophon.dao.mapper.ServiceUpgradeAttemptMapper;
import com.datasophon.dao.mapper.cmd.ClusterServiceCommandMapper;
import com.datasophon.grpc.api.ExecResultPb;
import com.datasophon.grpc.api.ExecResultPb.ExecutionStatus;
import com.datasophon.grpc.api.ExecResultPb.ProbeStatus;
import com.datasophon.grpc.api.ExecResultPb.ReasonCode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;

import io.grpc.Status;

class RoleObservationConcurrencyTest {

    private static final RpcCallOutcome UP = statusOutcome(noContractExit(0));
    private static final RpcCallOutcome DOWN = statusOutcome(noContractExit(1));
    private static final RpcCallOutcome LOST = new RpcCallOutcome(RpcCallOutcome.State.UNKNOWN, ProbeOutcome.UNKNOWN,
            null, null, Status.Code.UNAVAILABLE);
    private static final RpcCallOutcome TIMEOUT = new RpcCallOutcome(RpcCallOutcome.State.UNKNOWN, ProbeOutcome.UNKNOWN,
            null, null, Status.Code.DEADLINE_EXCEEDED);
    private static final List<String> COMMAND = List.of("ds/status.sh", "master");

    private final DriverManagerDataSource db = new DriverManagerDataSource(
            "jdbc:h2:mem:probe-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
    private final JdbcTemplate jdbc = new JdbcTemplate(db);
    private final DataSourceTransactionManager manager = new DataSourceTransactionManager(db);
    private final WorkerCallAdapter worker = mock(WorkerCallAdapter.class);
    private ClusterServiceRoleInstanceMapper roles;
    private ClusterServiceInstanceMapper services;
    private ServiceUpgradeAttemptStore attempts;
    private ServiceRoleStatusCheckService checker;

    @BeforeEach
    void setUp() throws Exception {
        // Use the production table definitions without MySQL-only storage options.
        String ddl = Files.readString(Path.of("src/main/resources/db/migration/1.1.0/V1.1.0__DDL.sql"));
        for (String table : List.of("service_instance", "service_role_instance", "alert_history")) {
            int start = ddl.indexOf("CREATE TABLE `t_ddh_cluster_" + table + "`");
            jdbc.execute(ddl.substring(start, ddl.indexOf(") AUTO_INCREMENT =", start) + 1));
        }
        String upgrade = Files.readString(Path.of("src/main/resources/db/migration/2.3.3/V2.3.3__DDL.sql"));
        jdbc.execute(upgrade.substring(0, upgrade.indexOf(';')));
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/2.3.4/V2.3.4__DDL.sql")).execute(db);
        jdbc.update("INSERT INTO t_ddh_cluster_service_instance (id,cluster_id,service_name,service_state,frame_service_id) VALUES (29,5,'DS',2,4)");
        jdbc.update("""
                INSERT INTO t_ddh_cluster_service_role_instance (id,service_id,cluster_id,service_name,service_role_name,hostname)
                VALUES (17,29,5,'DS','MasterServer','node-a')
                """);

        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.addMapper(ClusterServiceInstanceMapper.class);
        configuration.addMapper(ClusterAlertHistoryMapper.class);
        configuration.addMapper(ServiceUpgradeAttemptMapper.class);
        MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(db);
        factory.setConfiguration(configuration);
        factory.setGlobalConfig(new GlobalConfig().setDbConfig(new GlobalConfig.DbConfig().setIdType(IdType.AUTO)));
        factory.setMapperLocations(new ClassPathResource("mapper/ClusterServiceRoleInstanceMapper.xml"));
        SqlSessionTemplate session = new SqlSessionTemplate(factory.getObject());
        roles = session.getMapper(ClusterServiceRoleInstanceMapper.class);
        services = session.getMapper(ClusterServiceInstanceMapper.class);
        var store = new ServiceUpgradeAttemptStoreImpl(services, mock(ClusterServiceCommandMapper.class), roles,
                mock(FrameServiceMapper.class), db);
        attempts = transactional(store, session.getMapper(ServiceUpgradeAttemptMapper.class), ServiceUpgradeAttemptStore.class);
        var instances = transactional(new ClusterServiceInstanceServiceImpl(), services, ClusterServiceInstanceService.class);
        var alerts = transactional(new ClusterAlertHistoryServiceImpl(), session.getMapper(ClusterAlertHistoryMapper.class),
                ClusterAlertHistoryService.class);

        var runner = new ServiceRoleRunner();
        runner.setProgram("status.sh");
        runner.setArgs(List.of("master"));
        var info = new ServiceRoleInfo();
        info.setParentName("DS");
        info.setStatusRunner(runner);
        var definitions = mock(ServiceDefinitionResolver.class);
        when(definitions.resolveRoleInfoForInstance(any(), eq("MasterServer"))).thenReturn(info);
        checker = new ServiceRoleStatusCheckService(definitions, instances, attempts, worker, roles, alerts, manager);
    }

    private <T> T transactional(T target, Object mapper, Class<T> type) {
        ReflectionTestUtils.setField(target, "baseMapper", mapper);
        ProxyFactory factory = new ProxyFactory(target);
        factory.addAdvice(new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource()));
        return type.cast(factory.getProxy());
    }

    @AfterEach
    void close() {
        jdbc.execute("SHUTDOWN");
    }

    @ParameterizedTest
    @ValueSource(strings = {"FIRST", "RUNNING", "STOP"})
    void twoUnknownsAndRecoveryPreserveTheLastReliableState(String initial) {
        boolean stopped = initial.equals("STOP");
        int history = stopped ? 1 : 0;
        ServiceRoleState state = initial.equals("FIRST") ? null : ServiceRoleState.valueOf(initial);
        if (state != null) {
            inspect(stopped ? DOWN : UP);
            if (stopped) {
                inspect(DOWN);
            }
        }
        var before = roles.selectById(17);
        Date reliable = before.getLastReliableTime();
        if (state == null) {
            assertThat(reliable).isNull();
            assertThat(ServiceRoleInstanceResponse.from(before).getProbeValid()).isNull();
        } else {
            assertThat(reliable).isNotNull();
        }
        long seq = state == null ? 0 : before.getObservationSeq();
        for (var failure : List.of(LOST, TIMEOUT)) {
            inspect(failure);
            assertRow(state, ProbeOutcome.UNKNOWN, failure == LOST ? "TRANSPORT_UNAVAILABLE" : "TRANSPORT_DEADLINE_EXCEEDED",
                    ++seq, stopped ? ServiceState.EXISTS_EXCEPTION : ServiceState.RUNNING);
            assertThat(roles.selectById(17).getLastReliableTime()).isEqualTo(reliable);
            assertAlerts(history, history);
        }
        Date recovery = new Date();
        inspect(UP);
        assertRow(ServiceRoleState.RUNNING, ProbeOutcome.RUNNING, "NO_CONTRACT_EXIT_ZERO", ++seq, ServiceState.RUNNING);
        assertThat(roles.selectById(17).getLastReliableTime()).isAfterOrEqualTo(recovery);
        assertAlerts(history, 0);
    }

    static Stream<Arguments> unknownReplies() throws Exception {
        var exit = noContractExit(1).toBuilder();
        return Stream.of(
                Arguments.of(CommandReplyFixtures.failure(ExecutionStatus.TIMED_OUT, ReasonCode.PROCESS_TIMEOUT), "PROCESS_TIMEOUT"),
                Arguments.of(CommandReplyFixtures.failure(ExecutionStatus.REJECTED, ReasonCode.INVALID_COMMAND), "INVALID_COMMAND"),
                Arguments.of(CommandReplyFixtures.failure(ExecutionStatus.REJECTED, ReasonCode.WORKER_OVERLOADED), "WORKER_OVERLOADED"),
                Arguments.of(CommandReplyFixtures.failure(ExecutionStatus.START_FAILED, ReasonCode.PROCESS_START_FAILED), "PROCESS_START_FAILED"),
                Arguments.of(CommandReplyFixtures.failure(ExecutionStatus.EXECUTION_UNKNOWN, ReasonCode.EXECUTION_ERROR), "EXECUTION_ERROR"),
                Arguments.of(CommandReplyFixtures.legacy(true, "running", ""), "MISSING_CONTRACT_FIELDS"),
                Arguments.of(CommandReplyFixtures.legacy(false, "", "down"), "MISSING_CONTRACT_FIELDS"),
                Arguments.of(exit.clone().clearExitCode().build(), "INVALID_REPLY"),
                Arguments.of(exit.clone().setExecResult(true).build(), "INVALID_REPLY"),
                Arguments.of(exit.clone().setExecutionStatusValue(99).build(), "INVALID_REPLY"),
                Arguments.of(exit.clone().setProbeStatusValue(99).build(), "INVALID_REPLY"),
                Arguments.of(exit.clone().setReasonCodeValue(99).build(), "INVALID_REPLY"),
                Arguments.of(CommandReplyFixtures.otelExit(4, ProbeStatus.PROBE_UNKNOWN), "OTELCOLLECTOR_0_157_0_STATUS"));
    }

    @ParameterizedTest
    @MethodSource("unknownReplies")
    void uncertainRepliesNeverReclassifyOrResolveARealStop(ExecResultPb reply, String reason) {
        inspect(DOWN);
        Date confirmed = roles.selectById(17).getLastReliableTime();
        inspect(statusOutcome(reply));
        assertRow(ServiceRoleState.STOP, ProbeOutcome.UNKNOWN, reason, 2, ServiceState.EXISTS_EXCEPTION);
        assertThat(roles.selectById(17).getLastReliableTime()).isEqualTo(confirmed);
        assertAlerts(1, 1);
    }

    @Test
    void clientExceptionPreservesTheLastConfirmedRun() {
        inspect(UP);
        var before = roles.selectById(17);
        when(worker.executeCmdOutcome("node-a", COMMAND, 30L)).thenThrow(new IllegalStateException("test exception"));
        assertThat(checker.checkStatusRunner(before)).isOne();
        assertRow(ServiceRoleState.RUNNING, ProbeOutcome.UNKNOWN, "PROBE_EXCEPTION", 2, ServiceState.RUNNING);
        assertThat(roles.selectById(17).getLastReliableTime()).isEqualTo(before.getLastReliableTime());
        assertAlerts(0, 0);
    }

    @Test
    void aRunningProbeCannotCompleteInstallation() {
        jdbc.update("UPDATE t_ddh_cluster_service_instance SET service_state=1 WHERE id=29");
        inspect(UP);
        assertRow(ServiceRoleState.RUNNING, ProbeOutcome.RUNNING, "NO_CONTRACT_EXIT_ZERO", 1, ServiceState.WAIT_INSTALL);
        assertAlerts(0, 0);
    }

    @Test
    void legacyRunningRowStaysUndatedWhenWorkerIsNotRegistered() {
        jdbc.update("UPDATE t_ddh_cluster_service_role_instance SET service_role_state=1,update_time='2021-01-01' WHERE id=17");
        var unsent = new RpcCallOutcome(RpcCallOutcome.State.NOT_SENT, ProbeOutcome.UNKNOWN,
                null, RpcCallOutcome.LocalFailure.WORKER_NOT_REGISTERED, null);
        inspect(unsent);
        assertRow(ServiceRoleState.RUNNING, ProbeOutcome.UNKNOWN, "WORKER_NOT_REGISTERED", 1, ServiceState.RUNNING);
        assertThat(roles.selectById(17).getLastReliableTime()).isNull();
        assertAlerts(0, 0);
    }

    @Test
    void changedDefinitionRejectsTheOldReplyEvenAfterAdmissionEnds() throws Exception {
        inspect(UP);
        var before = roles.selectById(17);
        assertThat(resumeAfter(DOWN, () -> jdbc.update(
                "UPDATE t_ddh_cluster_service_instance SET frame_service_id=6 WHERE id=29"))).isZero();
        assertThat(roles.selectById(17)).isEqualTo(before);
        assertThat(services.selectById(29).getFrameServiceId()).isEqualTo(6);
        assertAlerts(0, 0);
    }

    @Test
    void recoveryCannotClearAStoppedOrAlarmingSibling() {
        inspect(DOWN);
        jdbc.update("""
                INSERT INTO t_ddh_cluster_service_role_instance (id,service_id,service_role_state,hostname)
                VALUES (18,29,2,'node-b'),(19,29,3,'node-c')
                """);
        inspect(UP);
        assertRow(ServiceRoleState.RUNNING, ProbeOutcome.RUNNING, "NO_CONTRACT_EXIT_ZERO", 2, ServiceState.EXISTS_EXCEPTION);
        assertAlerts(1, 0);
        jdbc.update("UPDATE t_ddh_cluster_service_role_instance SET service_role_state=1 WHERE id=18");
        inspect(UP);
        assertThat(services.selectById(29).getServiceState()).isEqualTo(ServiceState.EXISTS_ALARM);
    }

    @Test
    void lateStopCannotOverwriteNewerRunningOrRaiseAnAlert() throws Exception {
        int rows = resumeAfter(DOWN, () -> inspect(UP));
        assertThat(rows).isZero();
        assertRow(ServiceRoleState.RUNNING, ProbeOutcome.RUNNING, "NO_CONTRACT_EXIT_ZERO", 2, ServiceState.RUNNING);
        assertAlerts(0, 0);
        assertThat(attempts.findActive(29)).isNull();
    }

    @Test
    void lateRecoveryCannotCloseANewerStopAlert() throws Exception {
        assertThat(resumeAfter(UP, () -> inspect(DOWN))).isZero();
        assertRow(ServiceRoleState.STOP, ProbeOutcome.STOPPED, "NO_CONTRACT_EXIT_NONZERO", 2, ServiceState.EXISTS_EXCEPTION);
        assertAlerts(1, 1);
    }

    @Test
    void newerUnknownAlsoFencesLateStopAndStaleEntityUpdates() throws Exception {
        inspect(UP);
        ClusterServiceRoleInstanceEntity stale = roles.selectById(17);
        assertThat(resumeAfter(DOWN, () -> inspect(LOST))).isZero();
        stale.setRoleGroupId(77);
        assertThat(roles.updateById(stale)).isOne();
        assertRow(ServiceRoleState.RUNNING, ProbeOutcome.UNKNOWN, "TRANSPORT_UNAVAILABLE", 3, ServiceState.RUNNING);
        assertThat(roles.selectById(17).getLastReliableTime()).isEqualTo(stale.getLastReliableTime());
        assertThat(roles.selectById(17).getRoleGroupId()).isEqualTo(77);
        assertAlerts(0, 0);
    }

    @Test
    void admissionDuringTheRpcOwnsTheServiceBeforeTheReplyIsWritten() throws Exception {
        inspect(UP);
        var before = roles.selectById(17);
        int rows = resumeAfter(DOWN, () -> new TransactionTemplate(manager).executeWithoutResult(tx -> {
            attempts.lockServiceInstance(29);
            jdbc.update("""
                    INSERT INTO t_ddh_service_upgrade_attempt (
                      upgrade_id,cluster_id,service_instance_id,active_service_instance_id,service_name,
                      upgrade_mode,operation_kind,target_frame_service_id,target_program_version,target_ddl_md5,
                      target_package_sha256,target_install_dir,stable_link,prepared_by,prepared_time,phase,create_time,update_time)
                    VALUES ('upgrade-29',5,29,29,'DS','STATEFUL_FULL_STOP','UPGRADE',6,'3.4.3','ddl','package',
                      'ds-3.4.3','ds','operator',CURRENT_TIMESTAMP,'PREPARED',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                    """);
        }));
        assertThat(rows).isZero();
        assertThat(roles.selectById(17)).isEqualTo(before);
        assertRow(ServiceRoleState.RUNNING, ProbeOutcome.RUNNING, "NO_CONTRACT_EXIT_ZERO", 1, ServiceState.RUNNING);
        assertAlerts(0, 0);
        var active = attempts.findActive(29);
        assertThat(active.getUpgradeId()).isEqualTo("upgrade-29");
        assertThat(active.getPhase()).isEqualTo("PREPARED");
        assertThat(active.getLockVersion()).isZero();
        assertThat(active.getLastOperation()).isNull();
    }

    @Test
    void failedAlertInsertDoesNotUndoStopAndTheNextStopRetriesOnce() throws Exception {
        assertThat(resumeAfter(DOWN, () -> jdbc.execute(
                "ALTER TABLE t_ddh_cluster_alert_history ADD CONSTRAINT reject_alert CHECK (is_enabled<>1)"))).isOne();
        assertRow(ServiceRoleState.STOP, ProbeOutcome.STOPPED, "NO_CONTRACT_EXIT_NONZERO", 1, ServiceState.EXISTS_EXCEPTION);
        assertAlerts(0, 0);
        assertThat(attempts.findActive(29)).isNull();
        jdbc.execute("ALTER TABLE t_ddh_cluster_alert_history DROP CONSTRAINT reject_alert");
        inspect(DOWN);
        inspect(DOWN);
        assertAlerts(1, 1);
    }

    @Test
    void failedAlertRecoveryCannotTurnRunningIntoStop() throws Exception {
        inspect(DOWN);
        assertThat(resumeAfter(UP, () -> jdbc.execute(
                "ALTER TABLE t_ddh_cluster_alert_history ADD CONSTRAINT reject_recovery CHECK (is_enabled<>2)"))).isOne();
        assertRow(ServiceRoleState.RUNNING, ProbeOutcome.RUNNING, "NO_CONTRACT_EXIT_ZERO", 2, ServiceState.RUNNING);
        assertAlerts(1, 1);
        assertThat(attempts.findActive(29)).isNull();
        jdbc.execute("ALTER TABLE t_ddh_cluster_alert_history DROP CONSTRAINT reject_recovery");
        inspect(UP);
        assertAlerts(1, 0);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void skippedInspectionsCannotWriteAnObservationOrOpenOrCloseASurvivalAlert(boolean running) {
        inspect(running ? UP : DOWN);
        var before = roles.selectById(17);
        var dispatcher = new InspectionDispatcher(task -> {
            throw new java.util.concurrent.RejectedExecutionException();
        });
        Runnable changeState = () -> inspect(running ? DOWN : UP);
        dispatcher.submit("node-a", System.nanoTime() + TimeUnit.SECONDS.toNanos(30), changeState);
        dispatcher.submit("node-a", System.nanoTime(), changeState);
        assertThat(dispatcher.counts()).isEqualTo(new InspectionDispatcher.Counts(0, 0, 1, 1, 0, 0));
        assertThat(roles.selectById(17)).isEqualTo(before);
        int alerts = running ? 0 : 1;
        assertAlerts(alerts, alerts);
    }

    @Test
    void aggregateWriteFailureRollsBackTheRoleAndDoesNotPublishAnAlert() {
        inspect(UP);
        var before = roles.selectById(17);
        jdbc.execute("ALTER TABLE t_ddh_cluster_service_instance ADD CONSTRAINT reject_stop CHECK (service_state<>4)");
        assertThatThrownBy(() -> inspect(DOWN)).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThat(roles.selectById(17)).isEqualTo(before);
        assertThat(services.selectById(29).getServiceState()).isEqualTo(ServiceState.RUNNING);
        assertAlerts(0, 0);
    }

    private int resumeAfter(RpcCallOutcome reply, Runnable whilePaused) throws Exception {
        var sent = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(worker.executeCmdOutcome("node-a", COMMAND, 30L)).thenAnswer(invocation -> {
            sent.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return reply;
        });
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var old = executor.submit(() -> checker.checkStatusRunner(roles.selectById(17)));
            try {
                assertThat(sent.await(5, TimeUnit.SECONDS)).isTrue();
                whilePaused.run();
            } finally {
                release.countDown();
            }
            return old.get(5, TimeUnit.SECONDS);
        }
    }

    private void inspect(RpcCallOutcome outcome) {
        doReturn(outcome).when(worker).executeCmdOutcome("node-a", COMMAND, 30L);
        var role = roles.selectById(17);
        assertThat(checker.checkStatusRunner(role)).isOne();
        if (role.getServiceRoleState() != null) {
            assertThat(role.getServiceRoleStateCode()).isEqualTo(role.getServiceRoleState().getValue());
        }
    }

    private void assertRow(ServiceRoleState expected, ProbeOutcome probe, String reason, long seq, ServiceState aggregate) {
        var row = roles.selectById(17);
        assertThat(row.getServiceRoleState()).isEqualTo(expected);
        assertThat(row.getServiceRoleStateCode()).isEqualTo(expected == null ? null : expected.getValue());
        var response = ServiceRoleInstanceResponse.from(row);
        assertThat(response.getServiceRoleStateCode()).isEqualTo(expected == null ? null : expected.getValue());
        assertThat(response.getLastProbeStatus()).isEqualTo(probe);
        assertThat(response.getProbeValid()).isEqualTo(probe != ProbeOutcome.UNKNOWN);
        assertThat(response.getLastProbeReason()).isEqualTo(reason);
        assertThat(response.getObservationSeq()).isEqualTo(seq);
        assertThat(response.getLastReliableTime()).isEqualTo(row.getLastReliableTime());
        assertThat(services.selectById(29).getServiceState()).isEqualTo(aggregate);
    }

    private void assertAlerts(int total, int active) {
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM t_ddh_cluster_alert_history", Integer.class)).isEqualTo(total);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM t_ddh_cluster_alert_history WHERE service_role_instance_id=17 AND service_instance_id=29
                AND hostname='node-a' AND alert_target_name='MasterServer Survive' AND is_enabled=1
                """, Integer.class)).isEqualTo(active);
    }
}
