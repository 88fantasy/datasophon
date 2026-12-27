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

package com.datasophon.api.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import com.datasophon.api.load.Application;
import com.datasophon.api.master.handler.service.ServiceConfigureHandler;
import com.datasophon.api.master.transport.DsCommandDispatchContext;
import com.datasophon.api.master.transport.GrpcWorkerCallAdapter;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.host.ClusterHostService;
import com.datasophon.common.command.GenerateServiceConfigCommand;
import com.datasophon.common.model.ArchInfo;
import com.datasophon.common.model.DsCommandIdentity;
import com.datasophon.common.model.Generators;
import com.datasophon.common.model.ServiceConfig;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.dao.entity.ClusterHostDO;
import com.datasophon.grpc.api.CommandReceiptReply;
import com.datasophon.grpc.api.CommandReceiptRequest;
import com.datasophon.grpc.api.ExecResultPb;
import com.datasophon.grpc.api.ServiceRoleRequest;
import com.datasophon.grpc.api.WorkerCommandServiceGrpc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.ObjectMapper;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;

class CommandIdentityPersistenceTest {

    private static final String HOST = "node";
    private static final String PASSWORD = UUID.randomUUID().toString();
    private static final String KEY = UUID.randomUUID().toString();
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String CURRENT = """
            SELECT a.status FROM t_ddh_command_attempt a JOIN t_ddh_logical_command c
            ON c.command_id = a.command_id AND c.latest_attempt_id = a.attempt_id AND c.status = a.status
            WHERE a.command_id = ? AND a.attempt_id = ?
            """;

    private final List<ServiceRoleRequest> calls = new CopyOnWriteArrayList<>();
    private final List<String> visibleAtRpc = new CopyOnWriteArrayList<>();
    private final WorkerRegistry registry = new WorkerRegistry(event -> {
    });
    private final String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
    private final DriverManagerDataSource dataSource = new DriverManagerDataSource(url, "sa", "");
    private final JdbcTemplate jdbc = new JdbcTemplate(dataSource);
    private final AtomicInteger commits = new AtomicInteger();
    private int failCommit;
    private boolean rollbackClaim;
    private CommandDispatchStore store;
    private Server server;
    private WorkerCommandClient client;
    private WorkerCallAdapter adapter;
    private ExecResultPb reply = ExecResultPb.newBuilder().setExecResult(true).build();

    @BeforeEach
    void start() throws Exception {
        migrate(dataSource);
        DataSourceTransactionManager manager = new DataSourceTransactionManager(dataSource) {
            @Override
            protected void prepareSynchronization(DefaultTransactionStatus status, TransactionDefinition definition) {
                super.prepareSynchronization(status, definition);
                if (rollbackClaim && commits.get() == 1) {
                    status.setRollbackOnly();
                }
            }

            @Override
            protected void doCommit(DefaultTransactionStatus status) {
                if (commits.incrementAndGet() == failCommit) {
                    throw new TransactionSystemException(PASSWORD);
                }
                super.doCommit(status);
            }
        };
        manager.setRollbackOnCommitFailure(true);
        store = new CommandDispatchStore(jdbc, manager, false);
        String name = InProcessServerBuilder.generateName();
        JdbcTemplate observer = new JdbcTemplate(new DriverManagerDataSource(url, "sa", ""));
        server = InProcessServerBuilder.forName(name).directExecutor().addService(new WorkerCommandServiceGrpc.WorkerCommandServiceImplBase() {
            @Override
            public void configureServiceRole(ServiceRoleRequest request, StreamObserver<ExecResultPb> response) {
                calls.add(request);
                visibleAtRpc.add(observer.queryForObject(CURRENT, String.class, request.getLogicalCommandId(), request.getAttemptId()));
                if (reply == null) {
                    response.onError(Status.UNAVAILABLE.withDescription(KEY).asRuntimeException());
                } else {
                    response.onNext(reply);
                    response.onCompleted();
                }
            }
        }).build().start();
        registry.preRegister(HOST, 1, 5, null);
        client = inProcessClient(registry, store, name);
        adapter = new GrpcWorkerCallAdapter(client);
    }

    private static void migrate(DriverManagerDataSource source) {
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/2.3.5/V2.3.5__DDL.sql")).execute(source);
    }

    private static WorkerCommandClient inProcessClient(WorkerRegistry workers, CommandDispatchStore store, String serverName) {
        return new WorkerCommandClient(workers, MAPPER, store) {
            @Override
            protected ManagedChannel buildChannel(String hostname, int port) {
                return InProcessChannelBuilder.forName(serverName).directExecutor().build();
            }
        };
    }

    @AfterEach
    void stop() throws Exception {
        client.destroy();
        server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        jdbc.execute("SHUTDOWN");
        assertThat(visibleAtRpc).hasSameSizeAs(calls).allMatch("DISPATCHING"::equals);
    }

    @Test
    void explicitResendsReuseIdentityButNewOperationDoesNot() {
        var first = command("ApiServer", "host-task-1");
        assertThat(adapter.configureServiceRole(HOST, first).isSuccess()).isTrue();
        var reordered = command("ApiServer", "host-task-1");
        var files = new LinkedHashMap<>(reordered.getCofigFileMap());
        files.values().forEach(list -> java.util.Collections.reverse(list));
        files.values().stream().flatMap(List::stream).filter(config -> "nested".equals(config.getName()))
                .forEach(config -> config.setValue(new LinkedHashMap<>(Map.of("z", KEY, "a", "value")).reversed()));
        reordered.setCofigFileMap(files.reversed());
        assertThat(resend(reordered, calls.getFirst()).isSuccess()).isTrue();
        assertThat(resend(first, calls.getLast()).isSuccess()).isTrue();
        assertThat(adapter.configureServiceRole(HOST, command("ApiServer", "host-task-2")).isSuccess()).isTrue();

        assertThat(calls).hasSize(4);
        assertThat(calls.subList(0, 3)).extracting(ServiceRoleRequest::getLogicalCommandId).containsOnly(calls.getFirst().getLogicalCommandId());
        assertThat(calls.getLast().getLogicalCommandId()).isNotEqualTo(calls.getFirst().getLogicalCommandId());
        assertThat(calls).extracting(ServiceRoleRequest::getAttemptId).doesNotHaveDuplicates();
        assertThat(calls).extracting(ServiceRoleRequest::getPayloadDigest).containsOnly(calls.getFirst().getPayloadDigest());
        assertThat(calls.getFirst().getPayloadDigest()).matches("[0-9a-f]{64}");
        assertThat(calls.getFirst().getConfigMapJson()).isNotEqualTo(calls.get(1).getConfigMapJson());
        for (var request : calls) {
            assertThat(jdbc.queryForObject("""
                    SELECT a.status FROM t_ddh_command_attempt a JOIN t_ddh_logical_command c ON a.command_id = c.command_id
                    WHERE c.command_id = ? AND a.attempt_id = ? AND c.hostname = 'node' AND c.cluster_id = 5
                      AND c.service_instance_id = 17 AND c.service_name = 'DS' AND c.service_role_name = 'ApiServer'
                      AND c.payload_digest = ? AND c.operation_type = 'CONFIGURE_SERVICE_ROLE'
                    """, String.class, request.getLogicalCommandId(), request.getAttemptId(), request.getPayloadDigest())).isEqualTo("SUCCEEDED");
        }
    }

    @Test
    void staleResendChangedTargetOrDifferentPayloadCannotDispatch() {
        var config = command("ApiServer", "subtask");
        adapter.configureServiceRole(HOST, config);
        var original = calls.getFirst();
        assertThat(resend(command("Worker", "subtask"), original).isSuccess()).isFalse();
        assertThat(resend(command("ApiServer", "another"), original).isSuccess()).isFalse();
        var edited = command("ApiServer", "subtask");
        edited.getCofigFileMap().values().iterator().next().getFirst().setValue("rotated");
        assertThat(resend(edited, original).isSuccess()).isFalse();
        assertThat(resend(config, original).isSuccess()).isTrue();
        assertThat(resend(config, original).isSuccess()).isFalse();
        assertThat(calls).hasSize(2);
        assertThat(jdbc.queryForList("SELECT * FROM t_ddh_command_attempt")).hasSize(2);
    }

    private ExecResult resend(GenerateServiceConfigCommand command, ServiceRoleRequest previous) {
        return adapter.resendServiceRoleConfiguration(HOST, command, previous.getLogicalCommandId(), previous.getAttemptId());
    }

    @Test
    void concurrentRolesHaveIndependentTargetsAndAttempts() throws Exception {
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> adapter.configureServiceRole(HOST, command("ApiServer", "a")));
            var b = pool.submit(() -> adapter.configureServiceRole(HOST, command("Worker", "b")));
            assertThat(a.get().isSuccess() && b.get().isSuccess()).isTrue();
        }
        assertThat(calls).hasSize(2).extracting(ServiceRoleRequest::getLogicalCommandId).doesNotHaveDuplicates();
        assertThat(calls).extracting(ServiceRoleRequest::getAttemptId).doesNotHaveDuplicates();
        assertThat(calls).extracting(ServiceRoleRequest::getServiceRoleName).containsExactlyInAnyOrder("ApiServer", "Worker");
        for (var request : calls) {
            assertThat(jdbc.queryForObject("""
                    SELECT service_role_name FROM t_ddh_logical_command
                    WHERE command_id = ? AND latest_attempt_id = ? AND payload_digest = ?
                    """, String.class, request.getLogicalCommandId(), request.getAttemptId(), request.getPayloadDigest()))
                    .isEqualTo(request.getServiceRoleName());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3})
    void commitFailureBeforeSendOrWhileRecordingTheResult(int commit) {
        failCommit = commit;
        assertThat(adapter.configureServiceRole(HOST, command("Worker", "task")).isSuccess()).isFalse();
        assertThat(commits).hasValue(commit);
        assertThat(calls).hasSize(commit == 3 ? 1 : 0);
        List<String> states = switch (commit) {
            case 1 -> List.of();
            case 2 -> List.of("PENDING");
            default -> List.of("DISPATCHING");
        };
        assertThat(jdbc.queryForList("SELECT status FROM t_ddh_logical_command", String.class)).isEqualTo(states);
        assertThat(jdbc.queryForList("SELECT status FROM t_ddh_command_attempt", String.class)).isEqualTo(states);
    }

    @Test
    void rollbackOnlyClaimCannotAuthorizeTheRpcEvenWhenCommitReturnsNormally() {
        rollbackClaim = true;
        assertThat(adapter.configureServiceRole(HOST, command("Worker", "task")).isSuccess()).isFalse();
        assertThat(calls.size()).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM t_ddh_command_attempt", String.class)).isEqualTo("PENDING");
    }

    @Test
    void outerTransactionRollbackDoesNotLoseDispatchFacts() {
        new TransactionTemplate(new DataSourceTransactionManager(dataSource)).executeWithoutResult(tx -> {
            assertThat(adapter.configureServiceRole(HOST, command("Worker", "task")).isSuccess()).isTrue();
            tx.setRollbackOnly();
        });
        assertThat(jdbc.queryForObject("SELECT status FROM t_ddh_command_attempt", String.class)).isEqualTo("SUCCEEDED");
    }

    @Test
    void concurrentClaimantsDispatchOnlyOnceAndUseTheFrozenPayload() throws Exception {
        var config = command("ApiServer", null);
        var pending = store.prepare(ConfigurationCommand.snapshot(MAPPER, HOST, config), null);
        config.getCofigFileMap().clear();
        var start = new CountDownLatch(1);
        var ready = new CountDownLatch(12);
        try (var pool = Executors.newFixedThreadPool(12)) {
            var results = new ArrayList<java.util.concurrent.Future<ExecResult>>();
            for (int i = 0; i < 12; i++) {
                results.add(pool.submit(() -> {
                    ready.countDown();
                    start.await(10, TimeUnit.SECONDS);
                    return client.dispatchConfiguration(pending);
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            int succeeded = 0;
            for (var result : results) {
                if (result.get(10, TimeUnit.SECONDS).isSuccess()) {
                    succeeded++;
                }
            }
            assertThat(succeeded).isOne();
        }
        assertThat(calls).hasSize(1);
        assertThat(calls.getFirst().getConfigMapJson()).contains(PASSWORD);
        assertThat(ConfigurationCommand.digest(calls.getFirst())).isEqualTo(calls.getFirst().getPayloadDigest());
        assertThat(jdbc.queryForObject(CURRENT, String.class, pending.attempt().commandId(), pending.attempt().attemptId())).isEqualTo("SUCCEEDED");
    }

    @Test
    void legacyUnknownDoesNotReplayOrLeakSensitiveData() {
        var events = new ListAppender<ILoggingEvent>();
        var logger = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        events.start();
        logger.addAppender(events);
        try {
            reply = null;
            var command = command("ApiServer", "task");
            var result = adapter.configureServiceRole(HOST, command);
            assertThat(result.isSuccess()).isFalse();
            assertThat(result.getExecOut()).contains("UNAVAILABLE").doesNotContain(KEY);
            var request = calls.getFirst();
            var query = CommandReceiptRequest.newBuilder().setLogicalCommandId(request.getLogicalCommandId())
                    .setAttemptId(request.getAttemptId()).setPayloadDigest(request.getPayloadDigest()).build();
            assertThat(client.queryCommandReceipt(HOST, query).getStatus()).isEqualTo(CommandReceiptReply.Status.UNSUPPORTED);
            assertThat(client.queryCommandReceipt("offline", query).getStatus()).isEqualTo(CommandReceiptReply.Status.UNCONFIRMED);
            assertThat(adapter.configureServiceRole(HOST, command).isSuccess()).isFalse();
            assertThat(jdbc.queryForObject(CURRENT, String.class, request.getLogicalCommandId(), request.getAttemptId())).isEqualTo("UNKNOWN");
            assertThat(calls).hasSize(1);
            assertThat(events.list).isNotEmpty().allSatisfy(event -> {
                assertThat(event.getFormattedMessage()).doesNotContain(KEY, PASSWORD);
                assertThat(event.getThrowableProxy()).isNull();
            });
            for (String table : List.of("t_ddh_logical_command", "t_ddh_command_attempt")) {
                assertThat(jdbc.queryForList("SELECT * FROM " + table)).hasSize(1).asString().doesNotContain(KEY, PASSWORD, "config.yaml");
            }
        } finally {
            logger.detachAppender(events);
            events.stop();
        }
    }

    @Test
    void distinguishesRefusalReportedFailureAndNoSend() {
        reply = ExecResultPb.newBuilder().setExecutionStatus(ExecResultPb.ExecutionStatus.REJECTED).setExecOut(KEY).build();
        assertThat(adapter.configureServiceRole(HOST, command("Worker", null)).getExecOut()).doesNotContain(KEY);
        reply = ExecResultPb.newBuilder().setExecErrOut(PASSWORD).build();
        assertThat(adapter.configureServiceRole(HOST, command("Worker", null)).isSuccess()).isFalse();
        assertThat(adapter.configureServiceRole("offline", command("Worker", null)).isSuccess()).isFalse();
        assertThat(calls).hasSize(2);
        assertThat(jdbc.queryForList("SELECT status FROM t_ddh_command_attempt", String.class))
                .containsExactlyInAnyOrder("REJECTED", "FAILED", "NOT_SENT");
    }

    @Test
    void contradictorySuccessAndRejectionRemainUnknown() {
        reply = ExecResultPb.newBuilder().setExecutionStatus(ExecResultPb.ExecutionStatus.REJECTED).setExecResult(true).build();
        assertThat(adapter.configureServiceRole(HOST, command("Worker", "task")).isSuccess()).isFalse();
        assertThat(jdbc.queryForObject("SELECT status FROM t_ddh_command_attempt", String.class)).isEqualTo("UNKNOWN");
        assertThat(calls).hasSize(1);
    }

    @Test
    void handlerCarriesTheHostSubtaskAndNeverWritesUpgradeState() throws Exception {
        jdbc.execute("CREATE TABLE t_ddh_service_upgrade_attempt (upgrade_id VARCHAR(64), command_id VARCHAR(64), phase VARCHAR(64))");
        jdbc.update("INSERT INTO t_ddh_service_upgrade_attempt VALUES ('upgrade', 'owner', 'IN_PROGRESS')");
        var owner = new DsCommandIdentity(5, 17, "upgrade", "owner");
        var host = new ClusterHostDO();
        host.setCpuArchitecture("amd64");
        var hosts = mock(ClusterHostService.class);
        when(hosts.getClusterHostByHostname(HOST)).thenReturn(host);
        var role = new ServiceRoleInfo();
        role.setClusterId(5);
        role.setServiceInstanceId(17);
        role.setParentName("DS");
        role.setName("ApiServer");
        role.setHostname(HOST);
        role.setHostCommandId("task");
        role.setUpgradeId("upgrade");
        var arch = new ArchInfo();
        arch.setPackageName("ds.tar.gz");
        arch.setDecompressPackageName("ds");
        role.setArchInfoMap(Map.of("amd64", arch));
        try (var app = mockStatic(Application.class)) {
            app.when(() -> Application.getBean(ClusterHostService.class)).thenReturn(hosts);
            app.when(() -> Application.getBean(WorkerCallAdapter.class)).thenReturn(adapter);
            DsCommandDispatchContext.run(owner, () -> org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> assertThat(new ServiceConfigureHandler().handlerRequest(role).isSuccess()).isTrue()));
        }
        var request = calls.getFirst();
        assertThat(request.getLogicalCommandId()).isNotIn("task", "upgrade", "owner");
        var stale = MAPPER.readValue(request.getJsonPayload(), GenerateServiceConfigCommand.class);
        stale.setHostCommandId("task");
        assertThat(resend(stale, request).isSuccess()).isFalse();
        assertThat(calls).hasSize(1);
        assertThat(request.getJsonPayload()).doesNotContain("hostCommandId", "task");
        assertThat(MAPPER.readValue(request.getJsonPayload(), GenerateServiceConfigCommand.class).getDsCommandIdentity()).isEqualTo(owner);
        assertThat(jdbc.queryForObject("""
                SELECT host_command_id FROM t_ddh_logical_command
                WHERE command_id = ? AND owner_command_id = 'owner' AND upgrade_id = 'upgrade'
                """, String.class, request.getLogicalCommandId())).isEqualTo("task");
        assertThat(jdbc.queryForList("SELECT phase FROM t_ddh_service_upgrade_attempt WHERE command_id = 'owner'", String.class))
                .containsExactly("IN_PROGRESS");
    }

    @ParameterizedTest
    @ValueSource(strings = {"before-send", "before-reply"})
    void processLossLeavesAnExactNonSuccessfulAttempt(String point, @TempDir Path directory) throws Exception {
        String fileUrl = "jdbc:h2:file:" + directory.resolve("db") + ";MODE=MySQL";
        Path marker = directory.resolve("checkpoint");
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx128m", "-cp", System.getProperty("java.class.path"), InterruptedDispatch.class.getName(),
                fileUrl, point, marker.toString()).redirectErrorStream(true).redirectOutput(directory.resolve("dispatch.log").toFile()).start();
        try {
            await().atMost(20, TimeUnit.SECONDS).until(() -> Files.exists(marker) || !process.isAlive());
            assertThat(process.isAlive()).as("dispatch reached " + point).isTrue();
        } finally {
            process.destroyForcibly();
            assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
        }
        var ids = Files.readAllLines(marker);
        assertThat(ids).hasSize(2);
        var reopened = new DriverManagerDataSource(fileUrl, "sa", "");
        var database = new JdbcTemplate(reopened);
        var restarted = new CommandDispatchStore(database, new DataSourceTransactionManager(reopened), false);
        assertThat(database.queryForObject(CURRENT, String.class, ids.getFirst(), ids.getLast())).isEqualTo("DISPATCHING");
        assertThat(restarted.claim(new CommandDispatchStore.Attempt(ids.getFirst(), ids.getLast()))).isFalse();
        assertThat(database.queryForList("SELECT status FROM t_ddh_command_attempt", String.class)).containsExactly("DISPATCHING");
    }

    /** A separate JVM is killed at the checkpoint. No catch/finally in the client can record an outcome. */
    public static class InterruptedDispatch {
        public static void main(String[] args) throws Exception {
            var source = new DriverManagerDataSource(args[0], "sa", "");
            migrate(source);
            var store = new CommandDispatchStore(new JdbcTemplate(source), new DataSourceTransactionManager(source), false);
            var pending = store.prepare(ConfigurationCommand.snapshot(MAPPER, HOST, command("Worker", "task")), null);
            Path marker = Path.of(args[2]);
            if ("before-send".equals(args[1])) {
                if (store.claim(pending.attempt())) {
                    pause(marker, pending.attempt().commandId(), pending.attempt().attemptId());
                }
                return;
            }
            var registry = new WorkerRegistry(event -> {
            });
            registry.preRegister(HOST, 1, 5, null);
            String name = InProcessServerBuilder.generateName();
            var server = InProcessServerBuilder.forName(name).directExecutor().addService(new WorkerCommandServiceGrpc.WorkerCommandServiceImplBase() {
                @Override
                public void configureServiceRole(ServiceRoleRequest request, StreamObserver<ExecResultPb> response) {
                    pause(marker, request.getLogicalCommandId(), request.getAttemptId());
                }
            }).build().start();
            var client = inProcessClient(registry, store, name);
            try {
                client.dispatchConfiguration(pending);
            } finally {
                client.destroy();
                server.shutdownNow();
            }
        }

        private static void pause(Path marker, String commandId, String attemptId) {
            try {
                Path ready = Files.write(marker.resolveSibling("ready"), List.of(commandId, attemptId));
                Files.move(ready, marker);
                new CountDownLatch(1).await(60, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }

    static GenerateServiceConfigCommand command(String role, String hostTask) {
        var command = new GenerateServiceConfigCommand();
        command.setClusterId(5);
        command.setServiceInstanceId(17);
        command.setServiceName("DS");
        command.setServiceRoleName(role);
        command.setHostCommandId(hostTask);
        var files = new LinkedHashMap<Generators, List<ServiceConfig>>();
        for (String name : List.of("config.yaml", "second.yaml")) {
            var generator = new Generators();
            generator.setFilename(name);
            var password = new ServiceConfig();
            password.setName("password");
            password.setValue(PASSWORD);
            var nested = new ServiceConfig();
            nested.setName("nested");
            nested.setValue(Map.of("a", "value", "z", KEY));
            files.put(generator, new ArrayList<>(List.of(password, nested)));
        }
        command.setCofigFileMap(files);
        return command;
    }
}
