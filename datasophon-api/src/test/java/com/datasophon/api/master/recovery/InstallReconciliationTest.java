package com.datasophon.api.master.recovery;

import static com.datasophon.common.command.OtelInstall.DIRECTORY;
import static com.datasophon.common.command.OtelInstall.LINK;
import static com.datasophon.common.command.OtelInstall.PACKAGE;
import static com.datasophon.common.command.OtelInstall.SERVICE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datasophon.api.dag.model.NodeDefinition;
import com.datasophon.api.grpc.CommandDispatchStore;
import com.datasophon.api.grpc.WorkerCommandClient;
import com.datasophon.api.grpc.WorkerEndpoint;
import com.datasophon.api.grpc.WorkerRegistry;
import com.datasophon.api.load.Application;
import com.datasophon.api.master.recovery.CommandJournal.Step;
import com.datasophon.api.master.strategy.ServiceRoleExecutor;
import com.datasophon.api.master.transport.GrpcWorkerCallAdapter;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.security.ImportedClusterWriteGuard;
import com.datasophon.api.service.ClusterServiceRoleGroupConfigService;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.service.cmd.ClusterServiceCommandHostCommandService;
import com.datasophon.api.service.dag.DAGService;
import com.datasophon.api.service.host.ClusterHostService;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore;
import com.datasophon.api.utils.ServiceCommandUtils;
import com.datasophon.api.utils.ServiceConfigUtils;
import com.datasophon.common.cache.CacheUtils;
import com.datasophon.common.command.InstallServiceRoleCommand;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.model.Generators;
import com.datasophon.common.model.ServiceInfo;
import com.datasophon.common.model.ServiceNode;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.utils.ConfigurationPayloadDigest;
import com.datasophon.common.utils.JacksonUtils;
import com.datasophon.common.utils.Sha256Utils;
import com.datasophon.dao.entity.ClusterHostDO;
import com.datasophon.dao.entity.ClusterServiceRoleGroupConfig;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.dao.entity.cmd.ClusterServiceCommandHostCommandEntity;
import com.datasophon.grpc.api.CommandReceiptReply;
import com.datasophon.grpc.api.CommandReceiptRequest;
import com.datasophon.grpc.api.ExecResultPb;
import com.datasophon.grpc.api.InstallInspectionReply;
import com.datasophon.grpc.api.InstallInspectionRequest;
import com.datasophon.grpc.api.ServiceRoleRequest;
import com.datasophon.grpc.api.WorkerCommandServiceGrpc;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.MockedStatic;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.grpc.Context;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;

class InstallReconciliationTest {
    private static final String HOST = "worker";
    private static final String GROUP = "UseRoleGroup_714";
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
    private String mode = "complete";
    private int successors;
    @TempDir
    Path root;

    @BeforeEach
    void setup() throws Exception {
        new ResourceDatabasePopulator(new ClassPathResource("command-recovery-schema.sql"),
                new ClassPathResource("db/migration/2.3.3/V2.3.3__DDL.sql"),
                new ClassPathResource("db/migration/2.3.5/V2.3.5__DDL.sql"),
                new ClassPathResource("db/migration/2.3.6/V2.3.6__DDL.sql")).execute(source);
        db.update("INSERT INTO t_ddh_dag_definition_entity (id,cluster_id,status) VALUES ('d',5,'PENDING')");
        db.update("INSERT INTO t_ddh_node_definition_entity (id,dag_id,status) VALUES ('A','d','PENDING'),('B','d','PENDING')");
        db.update("INSERT INTO t_ddh_edge_definition_entity VALUES ('d','A','B')");
        db.update("INSERT INTO t_ddh_cluster_service_command VALUES ('A',5,714,'OTELCOLLECTOR',1,1)");
        db.update("INSERT INTO t_ddh_cluster_service_command VALUES ('B',5,714,'OTELCOLLECTOR',1,2)");
        db.update("INSERT INTO t_ddh_cluster_service_instance VALUES (714,5,'OTELCOLLECTOR')");
        db.update("INSERT INTO t_ddh_cluster_service_command_host_command VALUES ('hA','A','OtelCollector','worker',1,1)");
        registry.register(new WorkerEndpoint(HOST, "localhost", 1, "x86_64", 5));
        server = InProcessServerBuilder.forName(channel).directExecutor().addService(worker).build().start();
        Files.writeString(root.resolve("otelcol-contrib"), "complete collector binary");
        assertThat(run("tar -czf " + PACKAGE + " otelcol-contrib")).isZero();
        Files.writeString(root.resolve("install.sh"), "set -e\necho install >> calls\nmkdir " + DIRECTORY
                + "\ntar -xzf " + PACKAGE + " -C " + DIRECTORY + "\nln -s " + DIRECTORY + " " + LINK);
        Files.writeString(root.resolve("post.sh"), "echo post >> calls\ntest ! -f fail-post || exit 1\necho control > " + DIRECTORY + "/control.sh");

        var info = JacksonUtils.read(Files.readString(Path.of("..", "package/raw/meta/datacluster-physical/OTELCOLLECTOR/0.157.0/service_ddl.json")), ServiceInfo.class);
        ServiceRoleInfo role = info.getRoles().getFirst();
        role.setParentName(info.getName());
        role.setFrameServiceId(10);
        role.setClusterId(5);
        role.setHostCommandId("hA");
        role.setServiceInstanceId(714);
        role.setHostname(HOST);
        role.setCommandType(CommandType.INSTALL_SERVICE);
        role.setArchInfoMap(info.getArch());
        role.setCreateDecompressDir(info.getCreateDecompressDir());
        role.setExpectedPackageSha256(Sha256Utils.sha256Hex(root.resolve(PACKAGE)));
        var a = definition("A", role);
        role.setCommandType(CommandType.START_SERVICE);
        role.setHostCommandId("hB");
        var b = definition("B", role);
        db.update("UPDATE t_ddh_node_definition_entity SET node_config=? WHERE id='A'", a.getNodeConfig());
        db.update("UPDATE t_ddh_node_definition_entity SET node_config=? WHERE id='B'", b.getNodeConfig());
        when(dags.getNodeById("A")).thenReturn(a);
        when(dags.getNodeById("B")).thenReturn(b);
        when(dags.getNodesByDagId("d", true)).thenReturn(List.of(a, b));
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
        CacheUtils.put(GROUP, 32);
        var results = mock(ClusterServiceCommandHostCommandService.class);
        when(results.getByHostCommandId("hA")).thenReturn(new ClusterServiceCommandHostCommandEntity());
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
        CacheUtils.removeKey(GROUP);
        client.destroy();
        if (server != null) {
            server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
        db.execute("SHUTDOWN");
    }

    private int run(String script) throws Exception {
        Process process = new ProcessBuilder("sh", "-c", script).directory(root.toFile()).start();
        try {
            assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
            return process.exitValue();
        } finally {
            process.destroyForcibly();
        }
    }

    private CommandDagRunner runner(CommandJournal journal) {
        return new CommandDagRunner(journal, dags, executor, List.of(), upgrades, null, registry, guard, adapter);
    }

    private void loseResponse() throws Exception {
        var journal = new CommandJournal(db, transactions);
        assertThat(runner(journal).start("d", false)).isTrue();
        CacheUtils.removeKey(GROUP);
        assertThat(Files.readAllLines(root.resolve("calls"))).containsExactly("install", "post");
        assertThat(db.queryForObject("SELECT status FROM t_ddh_logical_command WHERE operation_type='INSTALL_SERVICE_ROLE'", String.class)).isEqualTo("UNKNOWN");
        assertThat(phase("B")).isEqualTo("WAITING");
    }

    private void restart(boolean enabled) {
        var journal = new CommandJournal(db, transactions);
        new CommandReconciliation(journal, registry, adapter, runner(journal), guard, Runnable::run, true, enabled, false, null, false).scan();
    }

    private String phase(String id) {
        return db.queryForObject("SELECT phase FROM t_ddh_command_node WHERE node_id=?", String.class, id);
    }

    private void review(String reason) throws IOException {
        assertThat(phase("A")).isEqualTo("REVIEW");
        assertThat(db.queryForObject("SELECT reason_code FROM t_ddh_command_node WHERE node_id='A'", String.class)).isEqualTo(reason);
        assertThat(phase("B")).isEqualTo("WAITING");
        assertThat(successors).isZero();
        assertThat(Files.readAllLines(root.resolve("calls"))).containsExactly("install", "post");
    }

    @Test
    void admissionDuringInstallInspectionFencesTheSuffixInsideTheClaimTransaction() throws Exception {
        loseResponse();
        mode = "admitted";
        restart(true);
        restart(true);
        review("UPGRADE_CONFLICT");
        assertThat(worker.probes).isOne();
        assertThat(worker.configuration).isZero();
        assertThat(worker.starts).isZero();
        assertThat(db.queryForObject("SELECT status FROM t_ddh_logical_command", String.class)).isEqualTo("UNKNOWN");
    }

    @Test
    void crashAfterClaimDoesNotMakeTheSuffixEligibleAgain() throws Exception {
        loseResponse();
        var journal = new CommandJournal(db, transactions);
        var node = journal.candidates("d").getFirst();
        var fact = ConfigurationEvidence.forStep(db, node, Step.INSTALL, false, false).getFirst();
        var runner = runner(journal);
        var evidence = runner.install(node, true);
        evidence.inspect(fact, null);
        runner.restoreConfiguration(evidence, fact);
        assertThat(journal.claimContinuation(node, () -> evidence.claim(fact))).isTrue();
        assertThat(journal.claimContinuation(node, () -> evidence.claim(fact))).isFalse();
        restart(true);
        restart(true);
        review("STEP_UNCONFIRMED");
        assertThat(worker.configuration).isZero();
        assertThat(worker.starts).isZero();
    }

    @Test
    void knownPackageWithoutPinnedDigestCannotFallBackToUnidentifiedInstall() {
        var definition = dags.getNodeById("A");
        var service = JacksonUtils.read((String) definition.getNodeConfig(), ServiceNode.class);
        service.getWorkerRoles().getFirst().setExpectedPackageSha256(null);
        definition.setNodeConfig(JacksonUtils.write(service));
        assertThat(runner(new CommandJournal(db, transactions)).start("d", false)).isTrue();
        assertThat(phase("A")).isEqualTo("REVIEW");
        assertThat(phase("B")).isEqualTo("WAITING");
        assertThat(root.resolve("calls")).doesNotExist();
        assertThat(worker.configuration).isZero();
        assertThat(successors).isZero();
    }

    @Test
    void liveResponseRequiresInspectionAndAllSixSteps() {
        mode = "live";
        assertThat(runner(new CommandJournal(db, transactions)).start("d", false)).isTrue();
        assertThat(phase("A")).isEqualTo("SUCCESS");
        assertThat(worker.probes).isEqualTo(2);
        assertThat(worker.starts).isOne();
        assertThat(successors).isOne();
    }

    @Test
    void liveInstallDoesNotAdvanceWhenAnUpgradeTakesOwnershipDuringInspection() throws Exception {
        mode = "liveOwner";
        assertThat(runner(new CommandJournal(db, transactions)).start("d", false)).isTrue();
        review("INSTALL_OWNERSHIP_CONFLICT");
        assertThat(worker.configuration).isZero();
        verify(upgrades, never()).withExecutionLock(any(), any());
        verify(upgrades, never()).claimDagExecution(any(), any(), any());
    }

    @Test
    void liveConfigurationRechecksItsAttemptBeforeStarting() throws Exception {
        mode = "liveLate";
        assertThat(runner(new CommandJournal(db, transactions)).start("d", false)).isTrue();
        review("EVIDENCE_CONFLICT");
        assertThat(worker.configuration).isOne();
        assertThat(worker.starts).isZero();
    }

    @Test
    void successfulBooleanFromOlderWorkerDoesNotReleaseConfiguration() throws Exception {
        mode = "oldLive";
        assertThat(runner(new CommandJournal(db, transactions)).start("d", false)).isTrue();
        review("UNSUPPORTED");
        assertThat(worker.configuration).isZero();
    }

    @Test
    void lostResponseRestartAndRepeatedScansRunEachActionOnce() throws Exception {
        loseResponse();
        restart(true);
        restart(true);
        assertThat(phase("A")).isEqualTo("SUCCESS");
        assertThat(phase("B")).isEqualTo("SUCCESS");
        assertThat(successors).isOne();
        assertThat(worker.configuration).isOne();
        assertThat(worker.starts).isOne();
        assertThat(worker.checks).isOne();
        assertThat(worker.installDeadline).isEqualTo(900);
        assertThat(worker.probeDeadline).isEqualTo(5);
        assertThat(Files.readAllLines(root.resolve("calls"))).containsExactly("install", "post");
        assertThat(db.queryForList("SELECT step_type FROM t_ddh_command_step WHERE node_id='A' AND state='SUCCESS'", String.class))
                .containsExactlyInAnyOrder("INSTALL", "CONFIGURE", "START", "CHECK", "ROLE_RESULT", "POST_INSTALL");
        assertThat(db.queryForList("SELECT status FROM t_ddh_command_attempt", String.class)).containsExactly("SUCCEEDED", "SUCCEEDED");
        commands.verify(() -> ServiceCommandUtils.saveServiceInstallInfo(any()));
    }

    @ParameterizedTest
    @CsvSource({"digest,INSTALL_DIGEST_MISMATCH", "partial,INSTALL_INCOMPLETE", "old,INSTALL_LINK_MISMATCH",
            "post,POST_INSTALL_FAILED", "identity,EVIDENCE_CONFLICT", "contradiction,EVIDENCE_CONFLICT",
            "legacy,UNSUPPORTED", "missing,UNCONFIRMED", "changed,INSTALL_CONFIG_CHANGED", "tamper,EVIDENCE_CONFLICT",
            "owner,INSTALL_OWNERSHIP_CONFLICT", "claimed,STEP_UNCONFIRMED", "late,EVIDENCE_CONFLICT",
            "timeout,TIMEOUT", "replaced,CONFIG_MISSING", "duringProbe,INSTALL_OWNERSHIP_CONFLICT"})
    void incompleteOrConflictingEvidenceCannotReleaseSuccessor(String scenario, String reason) throws Exception {
        mode = scenario;
        if ("post".equals(mode)) {
            Files.createFile(root.resolve("fail-post"));
        }
        loseResponse();
        switch (mode) {
            case "digest" -> Files.writeString(root.resolve(PACKAGE), "wrong package");
            case "partial" -> Files.writeString(root.resolve(DIRECTORY).resolve("otelcol-contrib"), "half");
            case "old" -> {
                Files.delete(root.resolve(LINK));
                Files.createSymbolicLink(root.resolve(LINK), Files.createDirectory(root.resolve("old")));
            }
            case "changed" -> config.setId(50);
            case "replaced" -> config.setConfigFileJson(config.getConfigFileJson().replace("otelcol.yaml", "changed.yaml"));
            case "tamper" -> db.update("UPDATE t_ddh_logical_command SET owner_command_id='protected'");
            case "claimed" -> db.update("UPDATE t_ddh_command_step SET state='RUNNING' WHERE step_type='POST_INSTALL'");
            case "owner" -> when(upgrades.findActive(714)).thenReturn(new ServiceUpgradeAttemptEntity());
            default -> {
            }
        }
        restart(true);
        review(reason);
        if (!"late".equals(mode)) {
            restart(true);
            review(reason);
        }
        assertThat(worker.configuration).isZero();
        verify(upgrades, never()).withExecutionLock(any(), any());
        verify(upgrades, never()).claimDagExecution(any(), any(), any());
    }

    @Test
    void disablingInstallDoesNotConsumeTheEvidence() throws Exception {
        loseResponse();
        restart(false);
        review("INSTALL_RECOVERY_DISABLED");
        assertThat(worker.probes).isZero();
        assertThat(worker.configuration).isZero();
        restart(true);
        assertThat(successors).isOne();
    }

    @Test
    void lostConfigurationResponseAfterClaimNeverReplaysTheSuffix() throws Exception {
        mode = "configuration";
        loseResponse();
        restart(true);
        restart(false);
        assertThat(db.queryForObject("SELECT state FROM t_ddh_command_step WHERE step_type='CONFIGURE'", String.class)).isEqualTo("SUCCESS");
        restart(true);
        assertThat(worker.configuration).isOne();
        assertThat(worker.starts).isZero();
        assertThat(phase("B")).isEqualTo("WAITING");
        assertThat(successors).isZero();
    }

    @Test
    void configurationFilesMustMatchBeforeStarting() throws Exception {
        mode = "configFiles";
        loseResponse();
        restart(true);
        review("INSTALL_CONFIG_CHANGED");
        assertThat(worker.configuration).isOne();
        assertThat(worker.starts).isZero();
    }

    private class Worker extends WorkerCommandServiceGrpc.WorkerCommandServiceImplBase {
        int configuration;
        int starts;
        int checks;
        int probes;
        long installDeadline;
        long probeDeadline;
        CommandReceiptRequest installed;
        boolean post;

        @Override
        public void installServiceRole(ServiceRoleRequest request, StreamObserver<ExecResultPb> observer) {
            installDeadline = deadline();
            try {
                var cmd = JacksonUtils.read(request.getJsonPayload(), InstallServiceRoleCommand.class);
                assertThat(cmd.getInstallTarget().accepts(cmd)).isTrue();
                assertThat(request.getPayloadDigest()).isEqualTo(ConfigurationPayloadDigest.sha256(request.getJsonPayload(), request.getConfigMapJson()));
                installed = CommandReceiptRequest.newBuilder().setLogicalCommandId(request.getLogicalCommandId())
                        .setAttemptId(request.getAttemptId()).setPayloadDigest(request.getPayloadDigest()).build();
                assertThat(run("sh install.sh")).isZero();
                post = run("sh post.sh") == 0;
                if ("live".equals(mode) || "oldLive".equals(mode) || "liveOwner".equals(mode) || "liveLate".equals(mode)) {
                    success(observer);
                } else {
                    observer.onError(Status.UNAVAILABLE.asRuntimeException());
                }
            } catch (Exception failure) {
                throw new AssertionError(failure);
            }
        }

        private long deadline() {
            return Math.ceilDiv(Context.current().getDeadline().timeRemaining(TimeUnit.NANOSECONDS), TimeUnit.SECONDS.toNanos(1));
        }

        @Override
        public void inspectRoleInstall(InstallInspectionRequest request, StreamObserver<InstallInspectionReply> observer) {
            probes++;
            probeDeadline = deadline();
            if ("timeout".equals(mode)) {
                observer.onError(Status.DEADLINE_EXCEEDED.asRuntimeException());
                return;
            }
            if ("duringProbe".equals(mode) || "liveOwner".equals(mode)) {
                when(upgrades.findActive(714)).thenReturn(new ServiceUpgradeAttemptEntity());
            }
            if ("admitted".equals(mode)) {
                CommandReconciliationTest.takeOwnership(db, 714);
            }
            if ("legacy".equals(mode) || "oldLive".equals(mode)) {
                observer.onError(Status.UNIMPLEMENTED.asRuntimeException());
                return;
            }
            assertThat(request.getInstall()).isEqualTo(installed);
            try {
                var reply = InstallInspectionReply.newBuilder().setIdentity(request)
                        .setReceipt(CommandReceiptReply.newBuilder().setStatus(CommandReceiptReply.Status.COMPLETED)
                                .setSucceeded(post && !"contradiction".equals(mode)))
                        .setPackageSha256(Sha256Utils.sha256Hex(root.resolve(PACKAGE))).setInstallDirectory(DIRECTORY)
                        .setFilesMatch(Files.mismatch(root.resolve("otelcol-contrib"), root.resolve(DIRECTORY).resolve("otelcol-contrib")) == -1)
                        .setLinkTarget(Files.readSymbolicLink(root.resolve(LINK)).toString()).setPostInstallSucceeded(post);
                if ("identity".equals(mode)) {
                    reply.setIdentity(request.toBuilder().clearInstall());
                }
                if ("missing".equals(mode)) {
                    reply.clearFilesMatch();
                }
                if ("late".equals(mode)) {
                    db.update("UPDATE t_ddh_logical_command SET latest_attempt_id='replacement'");
                }
                if (request.hasConfiguration()) {
                    if ("liveLate".equals(mode)) {
                        db.update("UPDATE t_ddh_logical_command SET latest_attempt_id='replacement' WHERE operation_type='CONFIGURE_SERVICE_ROLE'");
                    }
                    reply.setConfigurationMatches(!"configFiles".equals(mode));
                }
                observer.onNext(reply.build());
                observer.onCompleted();
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        }

        @Override
        public void configureServiceRole(ServiceRoleRequest request, StreamObserver<ExecResultPb> observer) {
            configuration++;
            assertThat(JacksonUtils.readMap(request.getJsonPayload()).get("installCommandId")).isEqualTo(installed.getLogicalCommandId());
            if ("configuration".equals(mode)) {
                observer.onError(Status.UNAVAILABLE.asRuntimeException());
                return;
            }
            success(observer);
        }

        @Override
        public void queryCommandReceipt(CommandReceiptRequest request, StreamObserver<CommandReceiptReply> observer) {
            observer.onNext(CommandReceiptReply.newBuilder().setStatus(CommandReceiptReply.Status.COMPLETED).setSucceeded(true).build());
            observer.onCompleted();
        }

        @Override
        public void startServiceRole(ServiceRoleRequest request, StreamObserver<ExecResultPb> observer) {
            starts++;
            success(observer);
        }

        @Override
        public void serviceRoleStatus(ServiceRoleRequest request, StreamObserver<ExecResultPb> observer) {
            checks++;
            success(observer);
        }

        private void success(StreamObserver<ExecResultPb> observer) {
            observer.onNext(ExecResultPb.newBuilder().setExecResult(true).build());
            observer.onCompleted();
        }
    }
}
