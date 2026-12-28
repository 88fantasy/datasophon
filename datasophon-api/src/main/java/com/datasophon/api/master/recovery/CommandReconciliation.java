package com.datasophon.api.master.recovery;

import com.datasophon.api.grpc.WorkerEndpoint;
import com.datasophon.api.grpc.WorkerRegistry;
import com.datasophon.api.master.recovery.CommandJournal.Detail;
import com.datasophon.api.master.recovery.CommandJournal.Node;
import com.datasophon.api.master.recovery.CommandJournal.Reason;
import com.datasophon.api.master.recovery.CommandJournal.Step;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.security.ImportedClusterWriteGuard;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore;
import com.datasophon.api.service.upgrade.ServiceUpgradeRecoveryService;
import com.datasophon.grpc.api.CommandReceiptReply;
import com.datasophon.grpc.api.CommandReceiptRequest;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import io.grpc.Status;
import lombok.extern.slf4j.Slf4j;

@Service
@Slf4j
public class CommandReconciliation {
    private final CommandJournal journal;
    private final WorkerRegistry registry;
    private final WorkerCallAdapter client;
    private final CommandDagRunner runner;
    private final ImportedClusterWriteGuard guard;
    private final Executor pool;
    private final boolean enabled;
    private final boolean installEnabled;
    private final boolean restartEnabled;
    private final ServiceUpgradeRecoveryService upgrades;
    private final boolean bridgeEnabled;
    private final Set<String> queued = ConcurrentHashMap.newKeySet();
    private final Map<String, Long> hosts = new ConcurrentHashMap<>();

    public CommandReconciliation(CommandJournal journal, WorkerRegistry registry, WorkerCallAdapter client,
                                 CommandDagRunner runner, ImportedClusterWriteGuard guard,
                                 @Qualifier("commandRecoveryExecutor") Executor pool,
                                 @Value("${datasophon.command.recovery.enabled:false}") boolean enabled,
                                 @Value("${datasophon.command.recovery.install.enabled:false}") boolean installEnabled,
                                 @Value("${datasophon.command.recovery.restart.enabled:false}") boolean restartEnabled,
                                 @Lazy ServiceUpgradeRecoveryService upgrades,
                                 @Value("${datasophon.command.recovery.upgrade-bridge.enabled:false}") boolean bridgeEnabled) {
        this.journal = journal;
        this.registry = registry;
        this.client = client;
        this.runner = runner;
        this.guard = guard;
        this.pool = pool;
        this.enabled = enabled;
        this.installEnabled = installEnabled;
        this.restartEnabled = restartEnabled;
        this.upgrades = upgrades;
        this.bridgeEnabled = bridgeEnabled;
    }

    @Scheduled(fixedDelay = 5000, initialDelay = 5000)
    public void scan() {
        if (enabled) {
            submit(null);
        }
    }

    public void requireOwner(int clusterId, String dagId) {
        if (journal.jdbc.queryForList("SELECT id FROM t_ddh_dag_definition_entity WHERE id=? AND cluster_id=?", dagId, clusterId).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
    }

    public List<Detail> details(int clusterId, String dagId) {
        requireOwner(clusterId, dagId);
        return byDag(clusterId, List.of(dagId)).getOrDefault(dagId, List.of());
    }

    public Map<String, List<Detail>> byDag(int clusterId, List<String> dagIds) {
        Map<String, List<Detail>> results = new HashMap<>();
        if (!dagIds.isEmpty()) {
            new NamedParameterJdbcTemplate(journal.jdbc).query("""
                    SELECT j.dag_id,j.node_id,j.reason_code,j.evidence_time,j.phase FROM t_ddh_command_node j
                    JOIN t_ddh_dag_definition_entity d ON j.dag_id=d.id AND d.cluster_id=:cluster AND d.status='RUNNING'
                    WHERE j.dag_id IN (:ids) AND (j.phase='REVIEW' OR (j.phase IN ('READY','RUNNING')
                       AND (j.owner_id<>:process OR j.reason_code IS NOT NULL))) ORDER BY j.evidence_time DESC
                    """, Map.of("cluster", clusterId, "ids", dagIds, "process", journal.process), rs -> {
                results.computeIfAbsent(rs.getString(1), key -> new ArrayList<>()).add(
                        new Detail(rs.getString(2), reason(rs.getString(3), rs.getString(5)), rs.getObject(4, LocalDateTime.class)));
            });
        }
        return results;
    }

    private static Reason reason(String code, String phase) {
        if (code == null) {
            return "READY".equals(phase) ? Reason.READY : Reason.STEP_UNCONFIRMED;
        }
        try {
            return Reason.valueOf(code);
        } catch (IllegalArgumentException unknown) {
            return Reason.UNCONFIRMED;
        }
    }

    public void manual(int clusterId, String dagId) {
        requireOwner(clusterId, dagId);
        guard.requireWritable(clusterId, "重新核查命令");
        submit(dagId);
    }

    private void submit(String dagId) {
        for (Node node : journal.candidates(dagId)) {
            if (!queued.add(node.nodeId())) {
                continue;
            }
            try {
                pool.execute(() -> {
                    try {
                        guard.requireWritable(node.clusterId(), "核查命令");
                        if (check(node)) {
                            runner.drain(node.dagId(), true);
                        }
                    } catch (RuntimeException ex) {
                        log.warn("Command check deferred for node {} ({})", node.nodeId(), ex.getClass().getSimpleName());
                    } finally {
                        queued.remove(node.nodeId());
                    }
                });
            } catch (RejectedExecutionException full) {
                queued.remove(node.nodeId());
                if (dagId != null) {
                    throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
                }
                return;
            }
        }
    }

    boolean check(Node node) {
        var collision = journal.ownership.observe(node);
        if (collision != null) {
            journal.reviewCollision(node, collision, inspect(collision));
            return false;
        }
        checkOrdinary(node);
        return true;
    }

    private Reason inspect(CommandOwnership.Collision collision) {
        if (!bridgeEnabled || collision.hint() == null) {
            return collision.reason();
        }
        try {
            return switch (upgrades.inspectCommandHint(collision.hint())) {
                case MANUAL_REVIEW -> Reason.UPGRADE_REVIEW;
                case CONFLICT -> Reason.UPGRADE_CONFLICT;
                case STALE -> Reason.UPGRADE_STALE;
                case REVOKED -> Reason.UPGRADE_REVOKED;
                case OPERATOR_STOP -> Reason.UPGRADE_OPERATOR_STOP;
                case ROLLBACK -> Reason.UPGRADE_ROLLBACK;
            };
        } catch (ServiceUpgradeAttemptStore.ExecutionLockBusyException busy) {
            return Reason.UPGRADE_LOCK_BUSY;
        } catch (ServiceUpgradeAttemptStore.ExecutionLockException lost) {
            return Reason.UPGRADE_LOCK_LOST;
        } catch (RuntimeException inconsistent) {
            return Reason.UPGRADE_CONFLICT;
        }
    }

    private void checkOrdinary(Node node) {
        if (RestartEvidence.enrolled(journal, node)) {
            checkRestart(node);
            return;
        }
        var installs = ConfigurationEvidence.forStep(journal.jdbc, node, Step.INSTALL, false, false);
        if (installs.stream().anyMatch(fact -> fact.id() != null)) {
            checkInstall(node, installs, false);
            return;
        }
        List<ConfigurationEvidence> facts = ConfigurationEvidence.pending(journal.jdbc, node, false);
        if (facts.isEmpty()) {
            var completed = ConfigurationEvidence.forStep(journal.jdbc, node, Step.INSTALL, true, false);
            if (completed.stream().anyMatch(fact -> fact.id() != null)) {
                checkInstall(node, completed, true);
                return;
            }
            journal.reconcile(node, () -> journal.jdbc.queryForList("""
                    SELECT node_id FROM t_ddh_command_step WHERE node_id=? AND state='FAILED'
                    """, node.nodeId()).isEmpty() ? null : Reason.FAILED);
            return;
        }
        ConfigurationEvidence fact = facts.getFirst();
        Reason result;
        if (!fact.matches()) {
            result = fact.id() == null ? Reason.NOT_SENT : Reason.EVIDENCE_CONFLICT;
        } else if ("SUCCEEDED".equals(fact.status())) {
            result = null;
        } else if (Set.of("REJECTED", "FAILED", "NOT_SENT").contains(fact.status())) {
            result = Reason.FAILED;
        } else if ("PENDING".equals(fact.status())) {
            result = Reason.NOT_SENT;
        } else if (!Set.of("DISPATCHING", "UNKNOWN").contains(fact.status())) {
            result = Reason.EVIDENCE_CONFLICT;
        } else {
            if (!acquire(fact.hostname())) {
                return;
            }
            try {
                result = probe(node, fact);
            } finally {
                hosts.put(fact.hostname(), System.nanoTime() + TimeUnit.SECONDS.toNanos(1));
            }
        }
        journal.reconcile(node, () -> apply(node, fact, result));
    }

    private boolean acquire(String hostname) {
        long now = System.nanoTime();
        hosts.entrySet().removeIf(entry -> entry.getValue() != Long.MAX_VALUE && now - entry.getValue() >= 0);
        return hosts.putIfAbsent(hostname, Long.MAX_VALUE) == null;
    }

    private void checkRestart(Node node) {
        if (!restartEnabled) {
            journal.reconcile(node, () -> Reason.RESTART_RECOVERY_DISABLED);
            return;
        }
        try {
            var evidence = runner.restart(node);
            String host = evidence.role().getHostname();
            if (!acquire(host)) {
                return;
            }
            try {
                var next = evidence.recover();
                if (next != null) {
                    runner.executeRestart(node, evidence, next);
                }
            } finally {
                hosts.put(host, System.nanoTime() + TimeUnit.SECONDS.toNanos(1));
            }
        } catch (CommandSteps.Pending pending) {
            journal.reconcile(node, pending::reason);
        } catch (RuntimeException unavailable) {
            journal.reconcile(node, () -> Reason.UNCONFIRMED);
        }
    }

    private void checkInstall(Node node, List<ConfigurationEvidence> installs, boolean completed) {
        if (!installEnabled) {
            journal.reconcile(node, () -> Reason.INSTALL_RECOVERY_DISABLED);
            return;
        }
        var fact = installs.getFirst();
        if (installs.size() != 1 || !fact.matches() || (completed && !fact.succeeded())) {
            journal.reconcile(node, () -> Reason.EVIDENCE_CONFLICT);
            return;
        }
        if (!Set.of("DISPATCHING", "UNKNOWN", "SUCCEEDED", "FAILED").contains(fact.status())) {
            journal.reconcile(node, () -> Reason.NOT_SENT);
            return;
        }
        if (!acquire(fact.hostname())) {
            return;
        }
        try {
            var evidence = runner.install(node, !completed);
            var config = completed ? evidence.configuration(true) : null;
            evidence.inspect(fact, config);
            // Re-read ownership, the persisted DAG and the exact configuration after the network call.
            var current = runner.install(node, !completed);
            if (completed) {
                journal.reconcile(node, () -> {
                    runner.restoreConfiguration(current, fact);
                    return ConfigurationEvidence.forStep(journal.jdbc, node, Step.INSTALL, true, true).equals(installs)
                            && ConfigurationEvidence.forStep(journal.jdbc, node, Step.CONFIGURE, true, true).equals(List.of(config))
                                    ? null
                                    : Reason.EVIDENCE_CONFLICT;
                });
            } else if (journal.claimContinuation(node, () -> {
                runner.restoreConfiguration(current, fact);
                return current.claim(fact);
            })) {
                runner.resume(current);
            }
        } catch (CommandSteps.Pending pending) {
            journal.reconcile(node, pending::reason);
        } catch (RuntimeException unavailable) {
            journal.reconcile(node, () -> Reason.UNCONFIRMED);
        } finally {
            hosts.put(fact.hostname(), System.nanoTime() + TimeUnit.SECONDS.toNanos(1));
        }
    }

    private Reason probe(Node node, ConfigurationEvidence fact) {
        WorkerEndpoint endpoint = registry.getEndpoint(fact.hostname()).orElse(null);
        if (endpoint == null || endpoint.isPrewarmed()) {
            return Reason.WORKER_NOT_REGISTERED;
        }
        if (endpoint.getClusterId() != node.clusterId()) {
            return Reason.EVIDENCE_CONFLICT;
        }
        try {
            CommandReceiptReply reply = client.probeReceipt(fact.hostname(), CommandReceiptRequest.newBuilder()
                    .setLogicalCommandId(fact.id()).setAttemptId(fact.attempt()).setPayloadDigest(fact.digest()).build());
            if (registry.getEndpoint(fact.hostname()).orElse(null) != endpoint
                    || reply.hasSucceeded() != (reply.getStatus() == CommandReceiptReply.Status.COMPLETED)) {
                return Reason.EVIDENCE_CONFLICT;
            }
            return switch (reply.getStatus()) {
                case COMPLETED -> reply.getSucceeded() ? null : Reason.FAILED;
                case NOT_FOUND -> Reason.NOT_FOUND;
                case RUNNING -> Reason.RUNNING;
                case UNSUPPORTED -> Reason.UNSUPPORTED;
                default -> Reason.UNCONFIRMED;
            };
        } catch (RuntimeException ex) {
            return switch (Status.fromThrowable(ex).getCode()) {
                case DEADLINE_EXCEEDED -> Reason.TIMEOUT;
                case UNIMPLEMENTED -> Reason.UNSUPPORTED;
                default -> Reason.UNCONFIRMED;
            };
        }
    }

    private Reason apply(Node node, ConfigurationEvidence fact, Reason result) {
        if (!ConfigurationEvidence.pending(journal.jdbc, node, true).equals(List.of(fact))) {
            return Reason.EVIDENCE_CONFLICT;
        }
        if (result != null && result != Reason.FAILED) {
            return result;
        }
        confirm(journal, node, fact, Step.CONFIGURE, result == null);
        // A configuration receipt alone can never decide an identified installation, even when recovery is off.
        if (result == null && ConfigurationEvidence.forStep(journal.jdbc, node, Step.INSTALL, true, true).stream().anyMatch(row -> row.id() != null)) {
            return installEnabled ? Reason.STEP_UNCONFIRMED : Reason.INSTALL_RECOVERY_DISABLED;
        }
        return result;
    }

    static void confirm(CommandJournal journal, Node node, ConfigurationEvidence fact, Step step, boolean success) {
        if (Set.of("DISPATCHING", "UNKNOWN").contains(fact.status())) {
            String next = success ? "SUCCEEDED" : "FAILED";
            CommandJournal.requireOne(journal.jdbc.update("""
                    UPDATE t_ddh_command_attempt SET status=?,update_time=CURRENT_TIMESTAMP(3)
                    WHERE command_id=? AND attempt_id=? AND status=?
                    """, next, fact.id(), fact.attempt(), fact.status()));
            CommandJournal.requireOne(journal.jdbc.update("""
                    UPDATE t_ddh_logical_command SET status=?,update_time=CURRENT_TIMESTAMP(3)
                    WHERE command_id=? AND latest_attempt_id=? AND status=? AND payload_digest=?
                      AND upgrade_id IS NULL AND owner_command_id IS NULL
                    """, next, fact.id(), fact.attempt(), fact.status(), fact.digest()));
        }
        CommandJournal.requireOne(journal.jdbc.update("""
                UPDATE t_ddh_command_step SET state=?,evidence_time=CURRENT_TIMESTAMP(3)
                WHERE node_id=? AND host_command_id=? AND step_type=? AND attempt_id=? AND state='RUNNING'
                """, success ? "SUCCESS" : "FAILED", node.nodeId(), fact.hostId(), step.name(), fact.attempt()));
    }
}
