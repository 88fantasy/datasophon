package com.datasophon.api.master.recovery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.datasophon.api.controller.v2.ClusterDagV2Controller;
import com.datasophon.api.dag.model.NodeDefinition;
import com.datasophon.api.grpc.CommandDispatchStore;
import com.datasophon.api.grpc.WorkerCommandClient;
import com.datasophon.api.grpc.WorkerEndpoint;
import com.datasophon.api.grpc.WorkerRegistry;
import com.datasophon.api.grpc.WorkerRegistryGrpcService;
import com.datasophon.api.master.recovery.CommandJournal.Node;
import com.datasophon.api.master.recovery.CommandJournal.Plan;
import com.datasophon.api.master.recovery.CommandJournal.Reason;
import com.datasophon.api.master.recovery.CommandJournal.Required;
import com.datasophon.api.master.recovery.CommandJournal.Step;
import com.datasophon.api.master.service.WorkerStartService;
import com.datasophon.api.master.strategy.ServiceRoleExecutor;
import com.datasophon.api.master.transport.GrpcWorkerCallAdapter;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.security.ClusterManagerGuard;
import com.datasophon.api.security.ImportedClusterWriteGuard;
import com.datasophon.api.service.ClusterRoleUserService;
import com.datasophon.api.service.dag.DAGService;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore;
import com.datasophon.common.Constants;
import com.datasophon.common.command.GenerateServiceConfigCommand;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.model.ServiceNode;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.common.utils.JacksonUtils;
import com.datasophon.dao.entity.UserInfoEntity;
import com.datasophon.grpc.api.CommandReceiptReply;
import com.datasophon.grpc.api.CommandReceiptReply.Status;
import com.datasophon.grpc.api.CommandReceiptRequest;
import com.datasophon.grpc.api.RegisterRequest;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.grpc.stub.StreamObserver;

class CommandReconciliationTest {
    private final DriverManagerDataSource source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID()
            + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
    private final JdbcTemplate db = new JdbcTemplate(source);
    private final CommandJournal original = journal();
    private final WorkerRegistry registry = new WorkerRegistry(event -> {
    });
    private final WorkerCallAdapter client = mock(WorkerCallAdapter.class);
    private final DAGService dags = mock(DAGService.class);
    private final ServiceRoleExecutor executor = mock(ServiceRoleExecutor.class);
    private final ImportedClusterWriteGuard guard = mock(ImportedClusterWriteGuard.class);
    private final AtomicInteger successors = new AtomicInteger();
    private static final String DIGEST = "a".repeat(64);

    private CommandJournal journal() {
        return new CommandJournal(db, new DataSourceTransactionManager(source));
    }

    private CommandDagRunner runner(CommandJournal journal) {
        return new CommandDagRunner(journal, dags, executor, List.of(), mock(ServiceUpgradeAttemptStore.class), null, registry, guard, client);
    }

    private CommandReconciliation restart(boolean enabled) {
        CommandJournal reopened = journal();
        return new CommandReconciliation(reopened, registry, client, runner(reopened), guard, Runnable::run, enabled, false, false, null, false);
    }

    @BeforeEach
    void setup() {
        new ResourceDatabasePopulator(new ClassPathResource("command-recovery-schema.sql"),
                new ClassPathResource("db/migration/2.3.3/V2.3.3__DDL.sql"),
                new ClassPathResource("db/migration/2.3.5/V2.3.5__DDL.sql"),
                new ClassPathResource("db/migration/2.3.6/V2.3.6__DDL.sql")).execute(source);
        db.update("INSERT INTO t_ddh_dag_definition_entity (id, cluster_id, status) VALUES ('d', 5, 'PENDING')");
        db.update("INSERT INTO t_ddh_node_definition_entity (id, dag_id, status) VALUES ('B', 'd', 'PENDING')");
        db.update("INSERT INTO t_ddh_cluster_service_instance VALUES (17,5,'S'),(18,5,'B')");
        db.update("INSERT INTO t_ddh_cluster_service_command VALUES ('B',5,18,'B',1,2)");
        var b = definition("B", CommandType.START_SERVICE);
        db.update("UPDATE t_ddh_node_definition_entity SET node_config=? WHERE id='B'", b.getNodeConfig());
        when(dags.getNodeById("B")).thenReturn(b);
        doAnswer(call -> {
            successors.incrementAndGet();
            CommandSteps.completed("hB", Step.ROLE_RESULT);
            return null;
        }).when(executor).execute(any(ServiceNode.class));
        registry.register(new WorkerEndpoint("worker", "localhost", 1, "arm", 5));
    }

    @AfterEach
    void close() {
        db.execute("SHUTDOWN");
    }

    private static NodeDefinition definition(String id, CommandType type) {
        ServiceNode service = new ServiceNode();
        service.setCommandId(id);
        service.setServiceName(id.equals("B") ? "B" : "S");
        service.setCommandType(type);
        ServiceRoleInfo role = new ServiceRoleInfo();
        role.setHostname("worker");
        role.setClusterId(5);
        role.setServiceInstanceId(id.equals("B") ? 18 : 17);
        role.setHostCommandId("h" + id);
        role.setCommandType(type);
        service.setMasterRoles(List.of(role));
        NodeDefinition definition = new NodeDefinition();
        definition.setId(id);
        definition.setNodeConfig(JacksonUtils.write(service));
        return definition;
    }

    // Standalone configuration steps model the minimal contract; ordinary service operations also reserve ROLE_RESULT.
    private List<Node> crash(int predecessors, boolean fullRole) {
        List<Plan> plans = new ArrayList<>();
        plans.add(new Plan("B", "B", List.of(new Required("hB", Step.ROLE_RESULT, null, null))));
        for (int i = 1; i <= predecessors; i++) {
            String id = "A" + i;
            db.update("INSERT INTO t_ddh_node_definition_entity (id, dag_id, status,node_config) VALUES (?, 'd', 'PENDING',?)",
                    id, definition(id, CommandType.START_WITH_CONFIG).getNodeConfig());
            db.update("INSERT INTO t_ddh_edge_definition_entity VALUES ('d', ?, 'B')", id);
            db.update("INSERT INTO t_ddh_cluster_service_command VALUES (?, 5, 17, 'S', 1, 5)", id);
            db.update("INSERT INTO t_ddh_cluster_service_command_host_command VALUES (?, ?, 'role', 'worker', 1, 5)", "h" + id, id);
            plans.add(new Plan(id, id, List.of(new Required("h" + id, fullRole ? Step.ROLE_RESULT : Step.CONFIGURE, 32, 49))));
        }
        assertThat(original.open("d", plans)).isTrue();
        List<Node> roots = original.ready("d");
        assertThat(roots).hasSize(predecessors);
        for (Node node : roots) {
            assertThat(original.claim(node)).isTrue();
            String id = node.nodeId();
            db.update("""
                    INSERT INTO t_ddh_logical_command (command_id, host_command_id, cluster_id, service_instance_id,
                        service_name, service_role_name, hostname, operation_type, payload_digest, latest_attempt_id, status, create_time, update_time)
                    VALUES (?, ?, 5, 17, 'S', 'role', 'worker', 'CONFIGURE_SERVICE_ROLE', ?, ?, 'DISPATCHING', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                    """, id, "h" + id, DIGEST, "try" + id);
            db.update("INSERT INTO t_ddh_command_attempt VALUES (?, ?, 'DISPATCHING', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)", "try" + id, id);
            if (fullRole) {
                db.update("INSERT INTO t_ddh_command_step (node_id, host_command_id, step_type, state) VALUES (?, ?, 'CONFIGURE', 'WAITING')", id, "h" + id);
                db.update("UPDATE t_ddh_command_node SET required_steps=2 WHERE node_id=?", id);
            }
            db.update("""
                    UPDATE t_ddh_command_step SET state='RUNNING', command_id=?, attempt_id=?, payload_digest=?
                    WHERE node_id=? AND step_type='CONFIGURE'
                    """, id, "try" + id, DIGEST, id);
        }
        return roots;
    }

    private static CommandReceiptReply completed(boolean success) {
        return CommandReceiptReply.newBuilder().setStatus(Status.COMPLETED).setSucceeded(success).build();
    }

    private String dag() {
        return db.queryForObject("SELECT status FROM t_ddh_dag_definition_entity", String.class);
    }

    private String attempt() {
        return db.queryForObject("SELECT status FROM t_ddh_command_attempt WHERE command_id='A1' AND attempt_id='tryA1'", String.class);
    }

    @Test
    void lostResponseAndSecondCrashAfterDecisionBeforeDispatch() {
        crash(1, false);
        when(client.probeReceipt(anyString(), any())).thenAnswer(call -> {
            CommandReceiptRequest request = call.getArgument(1);
            assertThat(request.getLogicalCommandId()).isEqualTo("A1");
            assertThat(request.getAttemptId()).isEqualTo("tryA1");
            assertThat(request.getPayloadDigest()).isEqualTo(DIGEST);
            return completed(true);
        });
        restart(true).check(journal().candidates("d").getFirst());
        assertThat(attempt()).isEqualTo("SUCCEEDED");
        assertThat(original.ready("d")).extracting(Node::nodeId).containsExactly("B");
        assertThat(successors).hasValue(0);
        restart(true).scan();
        restart(true).scan();
        assertThat(dag()).isEqualTo("SUCCESS");
        assertThat(successors).hasValue(1);
    }

    @Test
    void twoScannersCompeteForSameJoinAfterBothConfirmed() throws Exception {
        crash(2, false);
        when(client.probeReceipt(anyString(), any())).thenReturn(completed(true));
        restart(true).check(journal().candidates("d").getFirst());
        assertThat(original.ready("d")).isEmpty();
        assertThat(successors).hasValue(0);
        CyclicBarrier barrier = new CyclicBarrier(2);
        when(client.probeReceipt(anyString(), any())).thenAnswer(call -> {
            barrier.await(5, TimeUnit.SECONDS);
            return completed(true);
        });
        try (var threads = Executors.newFixedThreadPool(2)) {
            var first = threads.submit(restart(true)::scan);
            var second = threads.submit(restart(true)::scan);
            first.get(8, TimeUnit.SECONDS);
            second.get(8, TimeUnit.SECONDS);
        }
        assertThat(successors).hasValue(1);
        assertThat(dag()).isEqualTo("SUCCESS");
        assertThat(db.queryForList("SELECT status FROM t_ddh_node_definition_entity", String.class))
                .containsExactly("SUCCESS", "SUCCESS", "SUCCESS");
    }

    @Test
    void lateReplyCannotOverwriteCancelledDag() {
        Node node = crash(1, false).getFirst();
        when(client.probeReceipt(anyString(), any())).thenAnswer(call -> {
            assertThat(original.cancel(node)).isTrue();
            return completed(true);
        });
        restart(true).scan();
        assertThat(dag()).isEqualTo("CANCEL");
        assertThat(attempt()).isEqualTo("DISPATCHING");
        assertThat(successors).hasValue(0);
    }

    @Test
    void newerAttemptFencesDelayedOldSuccess() {
        crash(1, false);
        when(client.probeReceipt(anyString(), any())).thenAnswer(call -> {
            db.update("UPDATE t_ddh_logical_command SET latest_attempt_id='next', status='FAILED'");
            db.update("INSERT INTO t_ddh_command_attempt VALUES ('next', 'A1', 'FAILED', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)");
            return completed(true);
        });
        restart(true).scan();
        assertThat(db.queryForObject("SELECT status FROM t_ddh_logical_command", String.class)).isEqualTo("FAILED");
        assertThat(attempt()).isEqualTo("DISPATCHING");
        assertThat(successors).hasValue(0);
    }

    @Test
    void roleCompletionRemainsRequiredAfterConfigurationSuccess() {
        crash(1, true);
        when(client.probeReceipt(anyString(), any())).thenReturn(completed(true));
        restart(true).scan();
        assertThat(attempt()).isEqualTo("SUCCEEDED");
        assertReason(Reason.STEP_UNCONFIRMED);
    }

    @Test
    void confirmedFailureCancelsSuccessors() {
        crash(1, false);
        when(client.probeReceipt(anyString(), any())).thenReturn(completed(false));
        restart(true).scan();
        assertThat(dag()).isEqualTo("FAILED");
        assertThat(attempt()).isEqualTo("FAILED");
        assertThat(db.queryForObject("SELECT status FROM t_ddh_node_definition_entity WHERE id='B'", String.class)).isEqualTo("CANCEL");
        assertThat(successors).hasValue(0);
    }

    private void assertReason(Reason reason) {
        var details = restart(false).details(5, "d");
        assertThat(details).hasSize(1);
        assertThat(details.getFirst().reasonCode()).isEqualTo(reason);
        assertThat(details.getFirst().evidenceTime()).isNotNull();
        assertThat(successors).hasValue(0);
        assertThat(dag()).isEqualTo("RUNNING");
        verify(client, never()).configureServiceRole(anyString(), any());
    }

    @ParameterizedTest
    @EnumSource(value = Status.class, names = {"NOT_FOUND", "RUNNING", "UNCONFIRMED", "UNSUPPORTED"})
    void unconfirmedIncludingBeforeSendAndMissingDurableResultNeverReplays(Status status) {
        crash(1, false);
        when(client.probeReceipt(anyString(), any())).thenReturn(CommandReceiptReply.newBuilder().setStatus(status).build());
        restart(true).scan();
        assertReason(Reason.valueOf(status.name()));
    }

    @Test
    void rejectsPrewarmUntilRealRegistration() {
        crash(1, false);
        registry.unregister("worker");
        registry.preRegister("worker", 1, 5, "localhost");
        assertThat(registry.heartbeat("worker")).isFalse();
        restart(true).scan();
        verify(client, never()).probeReceipt(anyString(), any());
        assertReason(Reason.WORKER_NOT_REGISTERED);
        var startup = mock(WorkerStartService.class);
        new WorkerRegistryGrpcService(registry, startup).register(RegisterRequest.newBuilder()
                .setHostname("worker").setIp("localhost").setGrpcPort(1).setClusterId(5).build(), mock(StreamObserver.class));
        verify(startup, never()).handleWorkerRegistration(any());
        assertThat(registry.getEndpoint("worker").orElseThrow().isPrewarmed()).isFalse();
        when(client.probeReceipt(anyString(), any())).thenReturn(completed(true));
        restart(true).scan();
        assertThat(successors).hasValue(1);
    }

    @Test
    void timeoutContradictoryReplyAndWrongDigestAreDistinct() {
        crash(1, false);
        when(client.probeReceipt(anyString(), any())).thenThrow(io.grpc.Status.DEADLINE_EXCEEDED.asRuntimeException())
                .thenReturn(CommandReceiptReply.newBuilder().setStatus(Status.COMPLETED).build());
        restart(true).scan();
        assertReason(Reason.TIMEOUT);
        restart(true).scan();
        assertReason(Reason.EVIDENCE_CONFLICT);
        db.update("UPDATE t_ddh_logical_command SET payload_digest=?", "b".repeat(64));
        restart(true).scan();
        assertReason(Reason.EVIDENCE_CONFLICT);
        verify(client, times(2)).probeReceipt(anyString(), any());
    }

    @Test
    void ordinaryServiceAdmitsEveryRoleAndRecordsCommittedIdentityBeforeDispatch() {
        NodeDefinition definition = definition("B", CommandType.START_WITH_CONFIG);
        ServiceNode service = JacksonUtils.read((String) definition.getNodeConfig(), ServiceNode.class);
        ServiceRoleInfo second = new ServiceRoleInfo();
        second.setHostCommandId("second");
        second.setClusterId(5);
        second.setServiceInstanceId(18);
        second.setHostname("worker");
        second.setCommandType(CommandType.START_WITH_CONFIG);
        service.setWorkerRoles(List.of(second));
        definition.setNodeConfig(JacksonUtils.write(service));
        db.update("UPDATE t_ddh_node_definition_entity SET node_config=? WHERE id='B'", definition.getNodeConfig());
        db.update("UPDATE t_ddh_cluster_service_command SET command_type=5 WHERE command_id='B'");
        when(dags.getNodeById("B")).thenReturn(definition);
        when(dags.getNodesByDagId("d", true)).thenReturn(List.of(definition));
        var dispatch = new CommandDispatchStore(db, new DataSourceTransactionManager(source));
        var rpc = new WorkerCommandClient(registry, new ObjectMapper(), dispatch);
        var adapter = new GrpcWorkerCallAdapter(rpc);
        registry.unregister("worker");
        try {
            doAnswer(call -> {
                ServiceRoleInfo first = ((ServiceNode) call.getArgument(0)).getMasterRoles().getFirst();
                CommandSteps.configuration(first, 32, 49);
                CommandSteps.requireConfiguration(first, null);
                var config = new GenerateServiceConfigCommand();
                config.setHostCommandId(first.getHostCommandId());
                config.setClusterId(5);
                config.setServiceInstanceId(17);
                config.setServiceName("S");
                config.setServiceRoleName("role");
                config.setCofigFileMap(Map.of());
                ExecResult result = CommandSteps.rpc(first, Step.CONFIGURE, () -> adapter.configureServiceRole("worker", config));
                assertThat(result.isSuccess()).isFalse();
                throw new ServiceRoleExecutor.ServiceRoleExecException("not sent");
            }).when(executor).execute(any(ServiceNode.class));
            assertThat(runner(original).start("d", false)).isTrue();
            assertThat(dag()).isEqualTo("FAILED");
            assertThat(db.queryForList("SELECT host_command_id FROM t_ddh_command_step WHERE step_type='ROLE_RESULT' AND state='WAITING'", String.class))
                    .containsExactlyInAnyOrder("hB", "second");
            assertThat(db.queryForObject("""
                    SELECT COUNT(*) FROM t_ddh_command_step s JOIN t_ddh_logical_command c ON c.command_id=s.command_id
                    JOIN t_ddh_command_attempt a ON a.command_id=c.command_id AND a.attempt_id=s.attempt_id
                    WHERE c.latest_attempt_id=s.attempt_id AND c.payload_digest=s.payload_digest AND a.status='NOT_SENT'
                      AND s.state='FAILED' AND s.role_group_id=32 AND s.config_id=49 AND s.step_type='CONFIGURE'
                    """, Integer.class)).isEqualTo(1);
            assertThat(runner(original).start("d", true)).isTrue();
            verify(executor, times(1)).execute(any(ServiceNode.class));
        } finally {
            rpc.destroy();
        }
    }

    @Test
    void scannerThrottlesSameHostEvenWhenManualAndAutomaticChecksOverlap() {
        crash(2, false);
        when(client.probeReceipt(anyString(), any())).thenReturn(CommandReceiptReply.newBuilder().setStatus(Status.RUNNING).build());
        var scanner = restart(true);
        scanner.scan();
        scanner.manual(5, "d");
        verify(client, times(1)).probeReceipt(anyString(), any());
        assertThat(successors).hasValue(0);
        assertThat(dag()).isEqualTo("RUNNING");
    }

    @Test
    void alreadyRecordedSuccessMustStillBelongToCurrentAttemptAtDecision() {
        crash(1, true);
        db.update("UPDATE t_ddh_command_step SET state='SUCCESS' WHERE node_id='A1'");
        db.update("UPDATE t_ddh_command_attempt SET status='SUCCEEDED'");
        db.update("UPDATE t_ddh_logical_command SET latest_attempt_id='new', status='FAILED'");
        restart(true).scan();
        assertReason(Reason.EVIDENCE_CONFLICT);
        verify(client, never()).probeReceipt(anyString(), any());
    }

    @Test
    void completedRoleAndAllStepsRecoverWithoutReexecutingRole() {
        Node node = crash(1, true).getFirst();
        db.update("UPDATE t_ddh_command_step SET state='SUCCESS' WHERE node_id='A1' AND step_type='CONFIGURE'");
        db.update("UPDATE t_ddh_command_attempt SET status='SUCCEEDED'");
        db.update("UPDATE t_ddh_logical_command SET status='SUCCEEDED'");
        original.live(node, () -> db.update("UPDATE t_ddh_command_step SET state='SUCCESS' WHERE node_id='A1' AND step_type='ROLE_RESULT'"));
        restart(true).scan();
        restart(true).scan();
        assertThat(successors).hasValue(1);
        assertThat(dag()).isEqualTo("SUCCESS");
        verify(client, never()).probeReceipt(anyString(), any());
    }

    @Test
    void upgradeClaimBetweenProbeAndDecisionCannotConfirmOrCancel() {
        crash(1, false);
        when(client.probeReceipt(anyString(), any())).thenAnswer(call -> {
            takeOwnership(db, 17);
            return completed(false);
        });
        restart(true).scan();
        verify(client).probeReceipt(anyString(), any());
        assertThat(attempt()).isEqualTo("DISPATCHING");
        assertThat(dag()).isEqualTo("RUNNING");
        assertThat(original.cancel(original.candidates("d").getFirst())).isFalse();
        assertThat(successors).hasValue(0);
    }

    @Test
    void noPendingEvidenceCannotCompleteAfterUpgradeTakesOverOrReleasesTheInstance() {
        crash(1, true);
        db.update("UPDATE t_ddh_command_step SET state='SUCCESS' WHERE node_id='A1'");
        db.update("UPDATE t_ddh_command_attempt SET status='SUCCEEDED'");
        db.update("UPDATE t_ddh_logical_command SET status='SUCCEEDED'");
        takeOwnership(db, 17);
        restart(true).scan();
        assertReason(Reason.UPGRADE_CONFLICT);
        db.update("UPDATE t_ddh_service_upgrade_attempt SET phase='CANCELLED',active_service_instance_id=NULL,lock_version=1");
        restart(true).manual(5, "d");
        assertReason(Reason.UPGRADE_STALE);
        assertThat(original.ready("d")).isEmpty();
        verify(client, never()).probeReceipt(anyString(), any());
    }

    @Test
    void liveOwnerCannotFailOrDispatchAfterUpgradeAdmission() {
        var root = crash(1, false).getFirst();
        takeOwnership(db, 17);
        assertThatThrownBy(() -> original.live(root, successors::incrementAndGet))
                .isInstanceOf(CommandSteps.Pending.class);
        original.fail(root);
        assertReason(Reason.UPGRADE_CONFLICT);
        assertThat(attempt()).isEqualTo("DISPATCHING");
    }

    @Test
    void failedSiblingCannotCancelProtectedSuccessor() {
        var root = crash(1, false).getFirst();
        takeOwnership(db, 18);
        when(client.probeReceipt(anyString(), any())).thenReturn(completed(false));
        assertThat(original.cancel(root)).isFalse();
        restart(true).scan();
        assertReason(Reason.UPGRADE_GRAPH_BLOCKED);
        assertThat(dag()).isEqualTo("RUNNING");
        assertThat(db.queryForObject("SELECT status FROM t_ddh_node_definition_entity WHERE id='B'", String.class)).isEqualTo("PENDING");
        assertThat(db.queryForObject("SELECT command_state FROM t_ddh_cluster_service_command WHERE command_id='B'", Integer.class)).isOne();
        assertThat(successors).hasValue(0);
    }

    static void takeOwnership(JdbcTemplate db, int instance) {
        db.update("""
                INSERT INTO t_ddh_service_upgrade_attempt (upgrade_id,cluster_id,service_instance_id,active_service_instance_id,service_name,
                upgrade_mode,operation_kind,target_frame_service_id,target_program_version,target_ddl_md5,target_package_sha256,
                target_install_dir,stable_link,prepared_by,prepared_time,phase,create_time,update_time)
                SELECT 'new',5,id,id,service_name,'STATEFUL_FULL_STOP','UPGRADE',1,'2','ddl',?,'dir','link','operator',
                CURRENT_TIMESTAMP,'PREPARED',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP FROM t_ddh_cluster_service_instance WHERE id=?
                """, DIGEST, instance);
    }

    @Test
    void upgradeGraphIsNeverAdmitted() {
        when(dags.getNodesByDagId("d", true)).thenReturn(List.of(definition("B", CommandType.UPGRADE_SERVICE)));
        assertThat(runner(original).start("d", false)).isFalse();
        assertThat(original.enrolled("d")).isFalse();
        assertThat(dag()).isEqualTo("PENDING");
    }

    @Test
    void disabledScannerStillAllowsOnlyActualClusterManagerToCheck() throws Exception {
        crash(1, false);
        var roles = mock(ClusterRoleUserService.class);
        var user = new UserInfoEntity();
        user.setId(7);
        when(roles.isClusterManager(7, "9")).thenReturn(true);
        var recovery = restart(false);
        var mvc = MockMvcBuilders.standaloneSetup(new ClusterDagV2Controller(dags, null, recovery, original, new ClusterManagerGuard(roles))).build();
        String url = "/v2/cluster/{clusterId}/dag/d/reconciliation";
        recovery.scan();
        mvc.perform(post(url, 5)).andExpect(status().isForbidden());
        mvc.perform(post(url, 5).param("clusterId", "9").requestAttr(Constants.SESSION_USER, user)).andExpect(status().isForbidden());
        mvc.perform(post(url, 9).requestAttr(Constants.SESSION_USER, user)).andExpect(status().isNotFound());
        when(roles.isClusterManager(7, "5")).thenReturn(true);
        mvc.perform(get(url, 5).requestAttr(Constants.SESSION_USER, user)).andExpect(status().isOk());
        verify(client, never()).probeReceipt(anyString(), any());
        when(client.probeReceipt(anyString(), any())).thenReturn(completed(true));
        mvc.perform(post(url, 5).requestAttr(Constants.SESSION_USER, user)).andExpect(status().isOk());
        assertThat(successors).hasValue(1);
    }
}
