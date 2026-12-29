package com.datasophon.api.master.recovery;

import static com.datasophon.common.command.OtelInstall.SERVICE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datasophon.api.dag.model.NodeDefinition;
import com.datasophon.api.grpc.CommandDispatchStore;
import com.datasophon.api.grpc.WorkerCommandClient;
import com.datasophon.api.grpc.WorkerEndpoint;
import com.datasophon.api.grpc.WorkerRegistry;
import com.datasophon.api.load.Application;
import com.datasophon.api.master.recovery.CommandJournal.Step;
import com.datasophon.api.master.strategy.ServiceLifecycleStrategy;
import com.datasophon.api.master.strategy.ServiceRoleExecutor;
import com.datasophon.api.master.strategy.StatefulFullStopUpgradeStrategy;
import com.datasophon.api.master.transport.GrpcWorkerCallAdapter;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.security.ImportedClusterWriteGuard;
import com.datasophon.api.service.ClusterServiceRoleGroupConfigService;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.service.cmd.ClusterServiceCommandHostCommandService;
import com.datasophon.api.service.dag.DAGService;
import com.datasophon.api.service.host.ClusterHostService;
import com.datasophon.api.service.upgrade.ServiceUpgradeAdmissionService;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore.ExecutionLockBusyException;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore.ExecutionLockLostException;
import com.datasophon.api.service.upgrade.ServiceUpgradeService;
import com.datasophon.api.utils.ServiceCommandUtils;
import com.datasophon.api.utils.ServiceConfigUtils;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.model.Generators;
import com.datasophon.common.model.ServiceInfo;
import com.datasophon.common.model.ServiceNode;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.utils.ConfigurationPayloadDigest;
import com.datasophon.common.utils.JacksonUtils;
import com.datasophon.dao.entity.ClusterHostDO;
import com.datasophon.dao.entity.ClusterServiceRoleGroupConfig;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.dao.entity.cmd.ClusterServiceCommandHostCommandEntity;
import com.datasophon.dao.enums.NeedRestart;
import com.datasophon.grpc.api.CommandReceiptReply;
import com.datasophon.grpc.api.CommandReceiptRequest;
import com.datasophon.grpc.api.ExecResultPb;
import com.datasophon.grpc.api.RestartInspectionReply;
import com.datasophon.grpc.api.RestartInspectionRequest;
import com.datasophon.grpc.api.RestartProcess;
import com.datasophon.grpc.api.ServiceRoleRequest;
import com.datasophon.grpc.api.WorkerCommandServiceGrpc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;

class RestartReconciliationTest {
    private static final String HOST = "worker";
    private final ClusterServiceRoleInstanceEntity instance = new ClusterServiceRoleInstanceEntity();
    private final DriverManagerDataSource source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID()
            + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
    private final JdbcTemplate db = new JdbcTemplate(source);
    private final DataSourceTransactionManager transactions = new DataSourceTransactionManager(source);
    private final WorkerRegistry registry = new WorkerRegistry(event -> {
    });
    private final DAGService dags = mock(DAGService.class);
    private final ServiceUpgradeAttemptStore upgrades = mock(ServiceUpgradeAttemptStore.class);
    private final ImportedClusterWriteGuard guard = mock(ImportedClusterWriteGuard.class);
    private final ClusterServiceRoleGroupConfig config = new ClusterServiceRoleGroupConfig();
    private final Worker worker = new Worker();
    private final String channel = InProcessServerBuilder.generateName();
    private final WorkerCommandClient client = new WorkerCommandClient(registry, new ObjectMapper(), new CommandDispatchStore(db, transactions)) {
        @Override
        protected ManagedChannel buildChannel(String hostname, int port) {
            return InProcessChannelBuilder.forName(channel).directExecutor().build();
        }
    };
    private final WorkerCallAdapter adapter = new GrpcWorkerCallAdapter(client);
    private MockedStatic<Application> beans;
    private MockedStatic<ServiceCommandUtils> commands;
    private Server server;
    private ServiceRoleExecutor executor;
    private List<ServiceLifecycleStrategy> strategies = List.of();
    private boolean failOnRelease;
    private ServiceRoleInfo role;
    private int successors;

    @BeforeEach
    void setup() throws Exception {
        new ResourceDatabasePopulator(new ClassPathResource("command-recovery-schema.sql"),
                new ClassPathResource("db/migration/2.3.3/V2.3.3__DDL.sql"),
                new ClassPathResource("db/migration/2.3.5/V2.3.5__DDL.sql"),
                new ClassPathResource("db/migration/2.3.6/V2.3.6__DDL.sql")).execute(source);
        db.update("INSERT INTO t_ddh_dag_definition_entity (id,cluster_id,status) VALUES ('d',5,'PENDING')");
        db.update("INSERT INTO t_ddh_node_definition_entity (id,dag_id,status) VALUES ('A','d','PENDING')");
        db.update("INSERT INTO t_ddh_cluster_service_instance VALUES (714,5,'OTELCOLLECTOR')");
        doAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(worker.lockHeld).isFalse();
            worker.lockHeld = true;
            try {
                var result = call.<Supplier<?>>getArgument(1).get();
                if (failOnRelease) {
                    throw new ExecutionLockLostException("release failed");
                }
                return result;
            } finally {
                worker.lockHeld = false;
            }
        }).when(upgrades).withExecutionLock(eq(714), any());
        doAnswer(call -> {
            assertThat(worker.lockHeld).isTrue();
            return null;
        }).when(upgrades).assertExecutionLockHeld(714);
        registry.register(new WorkerEndpoint(HOST, "localhost", 1, "x86_64", 5));
        server = InProcessServerBuilder.forName(channel).directExecutor().addService(worker).build().start();
        var info = JacksonUtils.read(Files.readString(Path.of("..", "package/raw/meta/datacluster-physical/OTELCOLLECTOR/0.157.0/service_ddl.json")), ServiceInfo.class);
        role = info.getRoles().getFirst();
        role.setParentName(info.getName());
        role.setFrameServiceId(10);
        role.setClusterId(5);
        role.setHostCommandId("hA");
        role.setServiceInstanceId(714);
        role.setHostname(HOST);
        role.setArchInfoMap(info.getArch());
        role.setCreateDecompressDir(info.getCreateDecompressDir());
        var host = new ClusterHostDO();
        host.setCpuArchitecture("x86_64");
        var hosts = mock(ClusterHostService.class);
        when(hosts.getClusterHostByHostname(HOST)).thenReturn(host);
        var roles = mock(ClusterServiceRoleInstanceService.class);
        var configs = mock(ClusterServiceRoleGroupConfigService.class);
        config.setId(49);
        config.setRoleGroupId(32);
        config.setClusterId(5);
        config.setServiceName(SERVICE);
        config.setConfigFileJson(ServiceConfigUtils.serializeConfigFileMap(Map.of(generator("otelcol.yaml"), List.of(), generator("otelcol.env"), List.of())));
        when(configs.getConfigByRoleGroupId(32)).thenReturn(config);
        instance.setId(11);
        instance.setServiceId(714);
        instance.setRoleGroupId(32);
        instance.setClusterId(5);
        instance.setServiceRoleName("OtelCollector");
        instance.setHostname(HOST);
        instance.setNeedRestart(NeedRestart.NO);
        when(roles.getOneServiceRole("OtelCollector", HOST, 5)).thenReturn(instance);
        var results = mock(ClusterServiceCommandHostCommandService.class);
        when(results.getByHostCommandId(any())).thenAnswer(call -> new ClusterServiceCommandHostCommandEntity());
        beans = mockStatic(Application.class);
        beans.when(() -> Application.getBean(WorkerCallAdapter.class)).thenReturn(adapter);
        beans.when(() -> Application.getBean(ClusterHostService.class)).thenReturn(hosts);
        beans.when(() -> Application.getBean(ClusterServiceRoleInstanceService.class)).thenReturn(roles);
        commands = mockStatic(ServiceCommandUtils.class);
        executor = spy(new ServiceRoleExecutor(results, roles, configs));
        doAnswer(call -> {
            if ("B".equals(call.<ServiceNode>getArgument(0).getCommandId())) {
                successors++;
                CommandSteps.completed("hB", Step.ROLE_RESULT);
                return null;
            }
            return call.callRealMethod();
        }).when(executor).execute(any(ServiceNode.class));
    }

    private static Generators generator(String name) {
        Generators generator = new Generators();
        generator.setFilename(name);
        generator.setOutputDirectory("config");
        return generator;
    }

    private static NodeDefinition definition(String id, ServiceRoleInfo role) {
        var service = new ServiceNode();
        service.setCommandId(id);
        service.setServiceName(SERVICE);
        service.setCommandType(role.getCommandType());
        service.setWorkerRoles(List.of(role));
        var definition = new NodeDefinition();
        definition.setId(id);
        definition.setNodeConfig(JacksonUtils.write(service));
        return definition;
    }

    @AfterEach
    void close() throws Exception {
        if (beans != null) {
            beans.close();
        }
        if (commands != null) {
            commands.close();
        }
        client.destroy();
        if (server != null) {
            server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
        db.execute("SHUTDOWN");
    }

    private CommandDagRunner runner(CommandJournal journal) {
        var runner = new CommandDagRunner(journal, dags, executor, strategies, upgrades, null, registry, guard, adapter);
        runner.configureRestartReadiness(250, 20);
        return runner;
    }

    private String phase(String id) {
        return db.queryForObject("SELECT phase FROM t_ddh_command_node WHERE node_id=?", String.class, id);
    }

    private void begin(boolean configure, Step lost) {
        worker.lose = lost;
        prepareMixedDag(configure);
        assertThat(runner(new CommandJournal(db, transactions)).start("d", false)).isTrue();
    }

    private void prepareMixedDag(boolean configure) {
        var a = restartDefinition("A", configure);
        db.update("INSERT INTO t_ddh_node_definition_entity (id,dag_id,status) VALUES ('B','d','PENDING')");
        db.update("INSERT INTO t_ddh_edge_definition_entity VALUES ('d','A','B')");
        db.update("INSERT INTO t_ddh_cluster_service_command VALUES ('B',5,714,'OTELCOLLECTOR',1,2)");
        role.setCommandType(CommandType.START_SERVICE);
        role.setHostCommandId("hB");
        var b = definition("B", role);
        db.update("UPDATE t_ddh_node_definition_entity SET node_config=? WHERE id='B'", b.getNodeConfig());
        when(dags.getNodeById("B")).thenReturn(b);
        when(dags.getNodesByDagId("d", true)).thenReturn(List.of(a, b));
    }

    private NodeDefinition restartDefinition(String id, boolean configure) {
        var type = configure ? CommandType.RESTART_WITH_CONFIG : CommandType.RESTART_SERVICE;
        db.update("INSERT INTO t_ddh_cluster_service_command VALUES (?,5,714,'OTELCOLLECTOR',1,?)", id, type.getValue());
        db.update("INSERT INTO t_ddh_cluster_service_command_host_command VALUES (?,?,'OtelCollector','worker',1,?)", "h" + id, id, type.getValue());
        role.setHostCommandId("h" + id);
        role.setCommandType(type);
        var definition = definition(id, role);
        db.update("UPDATE t_ddh_node_definition_entity SET node_config=? WHERE id=?", definition.getNodeConfig(), id);
        when(dags.getNodeById(id)).thenReturn(definition);
        return definition;
    }

    private void scan(boolean enabled) {
        var journal = new CommandJournal(db, transactions);
        new CommandReconciliation(journal, registry, adapter, runner(journal), guard, Runnable::run, true, false, enabled, null, false).scan();
    }

    private String reason() {
        return db.queryForObject("SELECT reason_code FROM t_ddh_command_node WHERE node_id='A'", String.class);
    }

    private void review(String reason) {
        assertThat(phase("A")).as("reason %s", reason()).isEqualTo("REVIEW");
        assertThat(reason()).isEqualTo(reason);
        assertThat(phase("B")).isEqualTo("WAITING");
        assertThat(successors).isZero();
    }

    private void success(boolean configure) {
        assertThat(phase("A")).as("reason %s, calls %s", reason(), worker.calls).isEqualTo("SUCCESS");
        assertThat(reason()).isNull();
        assertThat(phase("B")).isEqualTo("SUCCESS");
        assertThat(successors).isOne();
        assertThat(worker.calls).containsExactlyElementsOf(configure ? List.of(Step.STOP, Step.CONFIGURE, Step.START, Step.CHECK)
                : List.of(Step.STOP, Step.START, Step.CHECK));
        assertThat(db.queryForObject("""
                SELECT COUNT(*) FROM t_ddh_command_step WHERE node_id='A' AND state='SUCCESS'
                  AND evidence_time IS NOT NULL AND role_group_id=32 AND COALESCE(config_id,0)=?
                """, Integer.class, configure ? 49 : 0)).isEqualTo(configure ? 5 : 4);
        assertThat(db.queryForObject("""
                SELECT COUNT(*) FROM t_ddh_command_attempt a JOIN t_ddh_command_step s ON s.attempt_id=a.attempt_id
                JOIN t_ddh_logical_command c ON c.command_id=s.command_id AND c.latest_attempt_id=s.attempt_id
                WHERE s.node_id='A' AND c.status='SUCCEEDED' AND a.status='SUCCEEDED' AND s.payload_digest=c.payload_digest
                """, Integer.class)).isEqualTo(configure ? 3 : 2);
    }

    static Stream<Arguments> matrix() {
        return Stream.of(false, true).flatMap(configure -> Stream.of(
                Arguments.of(configure, "alive", "RESTART_ORIGINAL_ALIVE"),
                Arguments.of(configure, "reused", "RESTART_PROCESS_CHANGED"),
                Arguments.of(configure, "ticks", "UNCONFIRMED"),
                Arguments.of(configure, "owner", "RESTART_PROCESS_CHANGED"),
                Arguments.of(configure, "unchanged", "RESTART_PROCESS_CHANGED"),
                Arguments.of(configure, "cold", "RESTART_NOT_READY"),
                Arguments.of(configure, "drift", "RESTART_CONFIG_CHANGED"),
                Arguments.of(configure, "complete", null)));
    }

    @ParameterizedTest
    @MethodSource("matrix")
    void onlyBoundReadyProcessReleasesSuccessor(boolean configure, String mode, String expected) {
        begin(configure, Step.START);
        review("UNCONFIRMED");
        worker.mode = mode;
        scan(true);
        scan(true);
        if (expected == null) {
            success(configure);
        } else {
            review(expected);
            assertThat(worker.calls).containsExactlyElementsOf(configure ? List.of(Step.STOP, Step.CONFIGURE, Step.START) : List.of(Step.STOP, Step.START));
            assertThat(db.queryForObject("""
                    SELECT COUNT(*) FROM t_ddh_command_step WHERE node_id='A' AND state='RUNNING' AND step_type='START'
                      AND payload_digest IS NOT NULL AND attempt_id IS NOT NULL AND command_id IS NOT NULL
                    """, Integer.class)).isOne();
            assertThat(db.queryForObject("SELECT COUNT(*) FROM t_ddh_command_step WHERE node_id='A' AND state='SUCCESS'", Integer.class))
                    .isEqualTo(configure ? 2 : 1);
        }
    }

    @ParameterizedTest
    @CsvSource({"false,STOP", "false,START", "true,STOP", "true,CONFIGURE", "true,START"})
    void lostReplyOnlyClaimsUntouchedSuffix(boolean configure, Step lost) {
        begin(configure, lost);
        review("UNCONFIRMED");
        assertThat(db.queryForObject("SELECT status FROM t_ddh_logical_command WHERE operation_type=?", String.class,
                lost.name() + "_SERVICE_ROLE")).isEqualTo("UNKNOWN");
        assertThat(worker.calls.getLast()).isEqualTo(lost);
        scan(true);
        scan(true);
        success(configure);
    }

    @Test
    void plainRestartWithPendingChangesKeepsItsThreeSeparateLosses() {
        instance.setNeedRestart(NeedRestart.YES);
        begin(false, Step.STOP);
        worker.lose = Step.CONFIGURE;
        scan(true);
        review("UNCONFIRMED");
        assertThat(worker.calls).containsExactly(Step.STOP, Step.CONFIGURE);
        worker.lose = Step.START;
        scan(true);
        review("UNCONFIRMED");
        assertThat(worker.calls).containsExactly(Step.STOP, Step.CONFIGURE, Step.START);
        scan(true);
        scan(true);
        success(true);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void disabledRecoveryDoesNotBlockLiveInspectionOrReplay(boolean configure) {
        begin(configure, Step.STOP);
        int probes = worker.probes;
        scan(false);
        scan(false);
        review("RESTART_RECOVERY_DISABLED");
        assertThat(worker.probes).isEqualTo(probes);
        assertThat(worker.calls).containsExactly(Step.STOP);
        scan(true);
        success(configure);
    }

    @Test
    void invalidReadinessBoundsAreRejected() {
        var runner = runner(new CommandJournal(db, transactions));
        assertThatIllegalArgumentException().isThrownBy(() -> runner.configureRestartReadiness(-1, 20));
        assertThatIllegalArgumentException().isThrownBy(() -> runner.configureRestartReadiness(250, 0));
    }

    @Test
    void zeroReadinessTimeoutStillInspectsOnce() {
        var runner = runner(new CommandJournal(db, transactions));
        runner.configureRestartReadiness(0, 20);
        worker.mode = "cold";
        prepareMixedDag(false);
        assertThat(runner.start("d", false)).isTrue();
        review("RESTART_NOT_READY");
        assertThat(worker.startProbes).isOne();
    }

    @Test
    void liveRestartChecksActualProcessBeforeRoleResult() {
        worker.mode = "cold";
        begin(true, null);
        review("RESTART_NOT_READY");
        assertThat(worker.startProbes).isGreaterThan(1);
        int probes = worker.startProbes;
        scan(true);
        review("RESTART_NOT_READY");
        assertThat(worker.startProbes).isEqualTo(probes + 1);
        worker.mode = "complete";
        scan(true);
        success(true);
    }

    @ParameterizedTest
    @CsvSource({"reused,RESTART_PROCESS_CHANGED", "drift,RESTART_CONFIG_CHANGED", "alive,RESTART_ORIGINAL_ALIVE",
            "ticks,UNCONFIRMED", "timeout,TIMEOUT", "old,UNSUPPORTED"})
    void readinessPollingStopsAtFirstConflictingProbe(String failure, String reason) {
        worker.startMode = probe -> probe == 1 ? "cold" : failure;
        begin(false, null);
        review(reason);
        assertThat(worker.startProbes).isEqualTo(2);
        assertThat(worker.calls).containsExactly(Step.STOP, Step.START);
    }

    @Test
    void interruptedReadinessWaitPreservesInterruptAndStopsPolling() {
        worker.startMode = probe -> {
            // The in-process Worker runs on the caller's thread.
            Thread.currentThread().interrupt();
            return "cold";
        };
        try {
            begin(false, null);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
        review("RESTART_NOT_READY");
        assertThat(worker.startProbes).isOne();
        assertThat(worker.calls).containsExactly(Step.STOP, Step.START);
    }

    @Test
    void changedAttemptStopsReadinessPollingBeforeAnotherProbe() {
        worker.startMode = probe -> {
            db.update("UPDATE t_ddh_logical_command SET latest_attempt_id='newer' WHERE operation_type='START_SERVICE_ROLE'");
            return "cold";
        };
        begin(false, null);
        review("EVIDENCE_CONFLICT");
        assertThat(worker.startProbes).isOne();
        assertThat(worker.calls).containsExactly(Step.STOP, Step.START);
    }

    @Test
    void coldCheckAfterReadyStartDoesNotPoll() {
        worker.startMode = probe -> probe == 2 ? "cold" : "complete";
        begin(false, null);
        review("RESTART_NOT_READY");
        assertThat(worker.startProbes).isEqualTo(2);
        assertThat(worker.calls).containsExactly(Step.STOP, Step.START, Step.CHECK);
    }

    @Test
    void oldWorkerIsDetectedBeforeAnyMutation() {
        worker.mode = "old";
        begin(false, null);
        review("UNSUPPORTED");
        scan(true);
        review("UNSUPPORTED");
        assertThat(worker.probes).isEqualTo(2);
        worker.mode = "complete";
        scan(true);
        review("NOT_SENT");
        assertThat(worker.calls).isEmpty();
    }

    @Test
    void directRestartNeverRequestsAnInspection() {
        var cmd = new com.datasophon.common.command.ServiceRoleOperateCommand();
        cmd.setServiceName(SERVICE);
        cmd.setServiceRoleName("OtelCollector");
        assertThat(adapter.restartServiceRole(HOST, cmd).isSuccess()).isTrue();
        assertThat(worker.direct).isOne();
        assertThat(worker.probes).isZero();
        assertThat(worker.calls).isEmpty();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM t_ddh_logical_command", Integer.class)).isZero();
    }

    @Test
    void changedConfigVersionAfterStopProhibitsConfiguration() {
        begin(true, Step.STOP);
        config.setId(50);
        scan(true);
        review("RESTART_CONFIG_CHANGED");
        assertThat(worker.calls).containsExactly(Step.STOP);
    }

    @Test
    void missingStartRunnerCannotLeaveTheCollectorStopped() {
        role.setStartRunner(null);
        begin(true, null);
        review("RESTART_OWNERSHIP_CONFLICT");
        assertThat(worker.calls).isEmpty();
    }

    @Test
    void mixedHostCommandsAreRejectedBeforeStop() {
        db.update("INSERT INTO t_ddh_cluster_service_command_host_command VALUES ('other','A','OtelCollector','other',1,4)");
        begin(false, null);
        review("RESTART_OWNERSHIP_CONFLICT");
        assertThat(worker.calls).isEmpty();
    }

    @Test
    void missingWorkerMethodDuringRecoveryDoesNotFallbackToConfigurationReceipt() {
        begin(true, Step.CONFIGURE);
        worker.mode = "old";
        scan(true);
        review("UNSUPPORTED");
        assertThat(worker.calls).containsExactly(Step.STOP, Step.CONFIGURE);
    }

    @Test
    void upgradeAppearingAfterClaimBlocksEvenTheFirstProbe() {
        when(upgrades.findActive(714)).thenAnswer(call -> worker.lockHeld ? new ServiceUpgradeAttemptEntity() : null);
        begin(false, null);
        review("RESTART_OWNERSHIP_CONFLICT");
        verify(upgrades).withExecutionLock(eq(714), any());
        assertThat(worker.probes).isZero();
        assertThat(worker.calls).isEmpty();
    }

    @Nested
    class GuardedRestart {
        @BeforeEach
        void registerStrategy() {
            var admission = mock(ServiceUpgradeAdmissionService.class);
            when(admission.requiresLifecycleGuard(714)).thenReturn(true);
            strategies = List.of(new StatefulFullStopUpgradeStrategy(mock(ServiceUpgradeService.class), admission, upgrades,
                    adapter, executor, mock(ClusterServiceRoleGroupConfigService.class)));
        }

        private boolean startSingle(boolean configure) {
            var node = restartDefinition("A", configure);
            assertThat(strategies.getFirst().supports(JacksonUtils.read((String) node.getNodeConfig(), ServiceNode.class))).isTrue();
            when(dags.getNodesByDagId("d", true)).thenReturn(List.of(node));
            return runner(new CommandJournal(db, transactions)).start("d", false);
        }

        private void noDispatch() {
            assertThat(worker.probes).isZero();
            assertThat(worker.direct).isZero();
            assertThat(worker.calls).isEmpty();
            assertThat(db.queryForObject("SELECT COUNT(*) FROM t_ddh_logical_command", Integer.class)).isZero();
        }

        @Test
        void coldStartBecomesReadyWithoutRecoveryOrAnotherAttempt() {
            worker.startMode = probe -> {
                assertThat(worker.lockHeld).isTrue();
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                return probe <= 2 ? "cold" : "complete";
            };
            assertThat(startSingle(false)).isTrue();
            assertThat(phase("A")).as("reason %s", reason()).isEqualTo("SUCCESS");
            assertThat(reason()).isNull();
            assertThat(db.queryForObject("SELECT status FROM t_ddh_dag_definition_entity WHERE id='d'", String.class)).isEqualTo("SUCCESS");
            assertThat(worker.startProbes).isEqualTo(4); // Three for START, one for CHECK.
            assertThat(worker.calls).containsExactly(Step.STOP, Step.START, Step.CHECK);
            assertThat(db.queryForList("""
                    SELECT c.operation_type FROM t_ddh_command_attempt a JOIN t_ddh_logical_command c ON a.command_id=c.command_id
                    """, String.class)).containsExactlyInAnyOrder("STOP_SERVICE_ROLE", "START_SERVICE_ROLE");
        }

        @ParameterizedTest
        @ValueSource(booleans = {false, true})
        void ordinaryRestartResumesUnderInstanceLock(boolean configure) {
            worker.lose = Step.STOP;
            assertThat(startSingle(configure)).isTrue();
            assertThat(phase("A")).isEqualTo("REVIEW");
            assertThat(reason()).isEqualTo("UNCONFIRMED");
            assertThat(worker.calls).containsExactly(Step.STOP);
            verify(upgrades).withExecutionLock(eq(714), any());
            assertThat(db.queryForObject("SELECT required_steps FROM t_ddh_command_node WHERE node_id='A'", Integer.class)).isEqualTo(configure ? 5 : 4);

            scan(true);
            scan(true);

            verify(upgrades, times(2)).withExecutionLock(eq(714), any());
            assertThat(phase("A")).isEqualTo("SUCCESS");
            assertThat(db.queryForObject("SELECT status FROM t_ddh_dag_definition_entity WHERE id='d'", String.class)).isEqualTo("SUCCESS");
            assertThat(db.queryForObject("SELECT COUNT(*) FROM t_ddh_command_step WHERE state='SUCCESS'", Integer.class)).isEqualTo(configure ? 5 : 4);
            assertThat(worker.calls).containsExactlyElementsOf(configure ? List.of(Step.STOP, Step.CONFIGURE, Step.START, Step.CHECK)
                    : List.of(Step.STOP, Step.START, Step.CHECK));
        }

        @Test
        void activeUpgradeRetainsOwnershipWithoutEnrollment() {
            when(upgrades.findActive(714)).thenReturn(new ServiceUpgradeAttemptEntity());
            assertThat(startSingle(false)).isFalse();
            assertThat(db.queryForObject("SELECT COUNT(*) FROM t_ddh_command_node", Integer.class)).isZero();
            verify(upgrades, never()).withExecutionLock(any(), any());
            noDispatch();
        }

        @Test
        void mixedDagWithGuardedStartRetainsStrategyOwnership() {
            prepareMixedDag(false);
            assertThat(runner(new CommandJournal(db, transactions)).start("d", false)).isFalse();
            assertThat(db.queryForObject("SELECT COUNT(*) FROM t_ddh_command_node", Integer.class)).isZero();
            noDispatch();
        }

        @ParameterizedTest
        @ValueSource(strings = {"DS", "0.167.0", "multiple", "STOP_SERVICE", "START_SERVICE", "UPGRADE_SERVICE",
                "upgradeId", "bound", "missingInstance", "otherStrategy"})
        void exceptionsToThePilotRetainTheirOwner(String scenario) {
            var node = restartDefinition("A", false);
            var service = JacksonUtils.read((String) node.getNodeConfig(), ServiceNode.class);
            var target = service.getWorkerRoles().getFirst();
            switch (scenario) {
                case "DS" -> service.setServiceName("DS");
                case "0.167.0" -> {
                    var arch = target.getArchInfoMap().get("x86_64");
                    arch.setPackageName("otelcol-contrib_0.167.0_linux_amd64.tar.gz");
                    arch.setDecompressPackageName("otelcol-contrib_0.167.0");
                }
                case "multiple" -> service.setWorkerRoles(List.of(target, target));
                case "STOP_SERVICE", "START_SERVICE", "UPGRADE_SERVICE" -> {
                    service.setCommandType(CommandType.valueOf(scenario));
                    target.setCommandType(service.getCommandType());
                }
                case "upgradeId" -> target.setUpgradeId("upgrade");
                case "bound" -> when(upgrades.findByCommandId("A")).thenReturn(new ServiceUpgradeAttemptEntity());
                case "missingInstance" -> target.setServiceInstanceId(null);
                case "otherStrategy" -> {
                    var other = mock(ServiceLifecycleStrategy.class);
                    when(other.supports(any())).thenReturn(true);
                    strategies = List.of(strategies.getFirst(), other);
                }
                default -> throw new AssertionError(scenario);
            }
            node.setNodeConfig(JacksonUtils.write(service));
            when(dags.getNodesByDagId("d", true)).thenReturn(List.of(node));
            assertThat(runner(new CommandJournal(db, transactions)).start("d", false)).isFalse();
            assertThat(db.queryForObject("SELECT COUNT(*) FROM t_ddh_command_node", Integer.class)).isZero();
            verify(upgrades, never()).withExecutionLock(any(), any());
            noDispatch();
        }

        @Test
        void busyInstanceStopsBeforeAnyProbe() {
            doThrow(new ExecutionLockBusyException()).when(upgrades).withExecutionLock(eq(714), any());
            assertThat(startSingle(true)).isTrue();
            assertThat(phase("A")).isEqualTo("REVIEW");
            assertThat(reason()).isEqualTo("RESTART_OWNERSHIP_CONFLICT");
            noDispatch();
        }

        @Test
        void busyRecoveryCannotDispatchTheClaimedSuffix() {
            worker.lose = Step.STOP;
            assertThat(startSingle(true)).isTrue();
            int probes = worker.probes;
            doThrow(new ExecutionLockBusyException()).when(upgrades).withExecutionLock(eq(714), any());
            scan(true);
            assertThat(worker.probes).isEqualTo(probes + 1);
            assertThat(worker.calls).containsExactly(Step.STOP);
            assertThat(phase("A")).isEqualTo("REVIEW");
            assertThat(reason()).isEqualTo("RESTART_OWNERSHIP_CONFLICT");
        }

        @Test
        void losingTheLockAfterStopPreventsConfigurationAndStart() {
            worker.during = () -> doThrow(new ExecutionLockLostException("session lost")).when(upgrades).assertExecutionLockHeld(714);
            assertThat(startSingle(true)).isTrue();
            assertThat(phase("A")).isEqualTo("REVIEW");
            assertThat(reason()).isEqualTo("RESTART_OWNERSHIP_CONFLICT");
            assertThat(worker.calls).containsExactly(Step.STOP);
        }

        @Test
        void releaseFailureDoesNotRewriteACommittedResult() {
            failOnRelease = true;
            assertThat(startSingle(false)).isTrue();
            assertThat(phase("A")).isEqualTo("SUCCESS");
            assertThat(reason()).isNull();
            assertThat(worker.calls).containsExactly(Step.STOP, Step.START, Step.CHECK);
        }
    }

    @Test
    void admissionDuringStopInspectionCannotReleaseStartOrConfirmStop() {
        begin(false, Step.STOP);
        int probes = worker.probes;
        worker.during = () -> CommandReconciliationTest.takeOwnership(db, 714);
        scan(true);
        scan(true);
        review("UPGRADE_CONFLICT");
        assertThat(worker.probes).isEqualTo(probes + 1);
        assertThat(worker.calls).containsExactly(Step.STOP);
        assertThat(db.queryForObject("SELECT status FROM t_ddh_logical_command", String.class)).isEqualTo("UNKNOWN");
    }

    @Test
    void concurrentUpgradePreventsContinuation() {
        begin(false, Step.STOP);
        worker.during = () -> when(upgrades.findActive(714)).thenReturn(new ServiceUpgradeAttemptEntity());
        scan(true);
        review("RESTART_OWNERSHIP_CONFLICT");
        assertThat(worker.calls).containsExactly(Step.STOP);
    }

    @Test
    void newerAttemptInvalidatesDelayedObservation() {
        begin(true, Step.CONFIGURE);
        worker.during = () -> db.update("UPDATE t_ddh_logical_command SET latest_attempt_id='newer' WHERE operation_type='CONFIGURE_SERVICE_ROLE'");
        scan(true);
        review("EVIDENCE_CONFLICT");
        assertThat(worker.calls).containsExactly(Step.STOP, Step.CONFIGURE);
        assertThat(db.queryForObject("SELECT status FROM t_ddh_logical_command WHERE latest_attempt_id='newer'", String.class)).isEqualTo("UNKNOWN");
    }

    @Test
    void lateSuccessCannotFinishAnOlderDagAfterANewerRestart() {
        begin(false, Step.START);
        worker.during = () -> {
            db.update("INSERT INTO t_ddh_dag_definition_entity (id,cluster_id,status) VALUES ('second',5,'PENDING')");
            db.update("INSERT INTO t_ddh_node_definition_entity (id,dag_id,status) VALUES ('C','second','PENDING')");
            var c = restartDefinition("C", false);
            when(dags.getNodesByDagId("second", true)).thenReturn(List.of(c));
            assertThat(runner(new CommandJournal(db, transactions)).start("second", false)).isTrue();
            assertThat(phase("C")).as("second restart").isEqualTo("SUCCESS");
        };
        scan(true);
        scan(true);
        review("RESTART_SUPERSEDED");
        assertThat(phase("C")).isEqualTo("SUCCESS");
        assertThat(worker.calls).containsExactly(Step.STOP, Step.START, Step.STOP, Step.START, Step.CHECK);
        commands.verify(() -> ServiceCommandUtils.handleCommandResult("hA", true, "CHECK"), org.mockito.Mockito.never());
        commands.verify(() -> ServiceCommandUtils.handleCommandResult("hC", true, "CHECK"));
    }

    @Test
    void claimedSuffixIsNeverClaimedTwiceAfterMasterDies() {
        begin(true, Step.STOP);
        var journal = new CommandJournal(db, transactions);
        var node = journal.candidates("d").getFirst();
        var evidence = runner(journal).restart(node);
        assertThat(evidence.recover()).isEqualTo(Step.CONFIGURE);
        scan(true);
        scan(true);
        review("STEP_UNCONFIRMED");
        assertThat(worker.calls).containsExactly(Step.STOP);
    }

    private static class Worker extends WorkerCommandServiceGrpc.WorkerCommandServiceImplBase {
        private boolean lockHeld;
        private String mode = "complete";
        private IntFunction<String> startMode = probe -> mode;
        private int startProbes;
        private int probes;
        private int direct;
        private Step lose;
        private Runnable during;
        private final List<Step> calls = new ArrayList<>();
        private final Map<Step, CommandReceiptRequest> ids = new EnumMap<>(Step.class);
        private static final CommandReceiptReply DONE = CommandReceiptReply.newBuilder().setStatus(CommandReceiptReply.Status.COMPLETED)
                .setSucceeded(true).build();

        @Override
        public void inspectRoleRestart(RestartInspectionRequest request, StreamObserver<RestartInspectionReply> observer) {
            probes++;
            String mode = request.hasStart() ? startMode.apply(++startProbes) : this.mode;
            if ("old".equals(mode)) {
                observer.onError(Status.UNIMPLEMENTED.asRuntimeException());
                return;
            }
            if ("timeout".equals(mode)) {
                observer.onError(Status.DEADLINE_EXCEEDED.asRuntimeException());
                return;
            }
            var reply = RestartInspectionReply.newBuilder().setIdentity(request).setSupported(true);
            if (!request.getPreflight()) {
                assertThat(request.getStop()).isEqualTo(ids.get(Step.STOP));
                var old = RestartProcess.newBuilder().setBootId("aea9787b-dac0-40b9-bec1-eddea94b16f1").setPid(5).setStartTicks(100)
                        .setOwnerDigest("a".repeat(64)).build();
                reply.setOriginal(old).setOriginalExited(!mode.equals("alive")).setStop(DONE).setConfigurationMatches(!mode.equals("drift"));
                if (request.hasConfiguration()) {
                    assertThat(request.getConfiguration()).isEqualTo(ids.get(Step.CONFIGURE));
                    reply.setConfiguration(DONE);
                }
                if (request.hasStart()) {
                    assertThat(request.getStart()).isEqualTo(ids.get(Step.START));
                    var started = old.toBuilder().setPid(6).setStartTicks(200).build();
                    var current = switch (mode) {
                        case "reused" -> old.toBuilder().setStartTicks(300).build();
                        case "ticks" -> started.toBuilder().clearStartTicks().build();
                        case "owner" -> started.toBuilder().setOwnerDigest("b".repeat(64)).build();
                        case "unchanged" -> old;
                        default -> started;
                    };
                    reply.setStarted(mode.equals("unchanged") ? old : started).setCurrent(current).setReady(!mode.equals("cold"));
                    reply.setStart(DONE);
                }
                if (during != null) {
                    var action = during;
                    during = null;
                    action.run();
                }
            }
            observer.onNext(reply.build());
            observer.onCompleted();
        }

        private void effect(Step step, ServiceRoleRequest request, StreamObserver<ExecResultPb> observer) {
            assertThat(lockHeld).isTrue();
            calls.add(step);
            try {
                assertThat(request.getPayloadDigest()).isEqualTo(ConfigurationPayloadDigest.sha256(request.getJsonPayload(), request.getConfigMapJson()));
            } catch (java.io.IOException malformed) {
                throw new AssertionError(malformed);
            }
            ids.put(step, CommandReceiptRequest.newBuilder().setLogicalCommandId(request.getLogicalCommandId()).setAttemptId(request.getAttemptId())
                    .setPayloadDigest(request.getPayloadDigest()).build());
            if (step == lose) {
                lose = null;
                observer.onError(Status.UNAVAILABLE.asRuntimeException());
            } else {
                success(observer);
            }
        }

        @Override
        public void stopServiceRole(ServiceRoleRequest request, StreamObserver<ExecResultPb> observer) {
            effect(Step.STOP, request, observer);
        }

        @Override
        public void configureServiceRole(ServiceRoleRequest request, StreamObserver<ExecResultPb> observer) {
            effect(Step.CONFIGURE, request, observer);
        }

        @Override
        public void startServiceRole(ServiceRoleRequest request, StreamObserver<ExecResultPb> observer) {
            effect(Step.START, request, observer);
        }

        @Override
        public void serviceRoleStatus(ServiceRoleRequest request, StreamObserver<ExecResultPb> observer) {
            calls.add(Step.CHECK);
            success(observer);
        }

        @Override
        public void restartServiceRole(ServiceRoleRequest request, StreamObserver<ExecResultPb> observer) {
            direct++;
            assertThat(request.hasLogicalCommandId()).isFalse();
            success(observer);
        }

        private void success(StreamObserver<ExecResultPb> observer) {
            observer.onNext(ExecResultPb.newBuilder().setExecResult(true).build());
            observer.onCompleted();
        }
    }
}
