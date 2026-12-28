package com.datasophon.api.master.recovery;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Durable physical DAG frontier. The DAG row is always locked first. No transaction spans a Worker call.
 * A claimed node is never put back on the queue, even when the claiming process disappears.
 */
@Component
public class CommandJournal {
    public enum Step {
        INSTALL, STOP, CONFIGURE, START, CHECK, ROLE_RESULT, POST_INSTALL
    }

    public enum Reason {
        WORKER_NOT_REGISTERED, TIMEOUT, UNCONFIRMED, UNSUPPORTED, NOT_FOUND, RUNNING, NOT_SENT,
        EVIDENCE_CONFLICT, STEP_UNCONFIRMED, CONFIG_MISSING, READY, FAILED,
        UPGRADE_REVIEW, UPGRADE_CONFLICT, UPGRADE_STALE, UPGRADE_REVOKED, UPGRADE_ROLLBACK,
        UPGRADE_OPERATOR_STOP, UPGRADE_LOCK_BUSY, UPGRADE_LOCK_LOST, UPGRADE_GRAPH_BLOCKED,
        INSTALL_RECOVERY_DISABLED, INSTALL_DIGEST_MISMATCH, INSTALL_INCOMPLETE, INSTALL_LINK_MISMATCH,
        POST_INSTALL_FAILED, INSTALL_CONFIG_CHANGED, INSTALL_OWNERSHIP_CONFLICT,
        RESTART_RECOVERY_DISABLED, RESTART_OWNERSHIP_CONFLICT, RESTART_ORIGINAL_ALIVE, RESTART_PROCESS_CHANGED,
        RESTART_NOT_READY, RESTART_CONFIG_CHANGED, RESTART_SUPERSEDED
    }

    public record Required(String hostId, Step step, Integer groupId, Integer configId) {
    }

    public record Plan(String nodeId, String serviceCommandId, List<Required> requirements) {
    }

    public record Node(String dagId, String nodeId, int clusterId, String serviceCommandId, long revision) {
    }

    public record Detail(String nodeId, Reason reasonCode, LocalDateTime evidenceTime) {
    }

    final JdbcTemplate jdbc;
    final CommandOwnership ownership;
    final String process = UUID.randomUUID().toString();
    private final CommandTransactions transactions;

    public CommandJournal(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        ownership = new CommandOwnership(jdbc);
        transactions = new CommandTransactions(manager);
    }

    static void requireOne(int rows) {
        if (rows != 1) {
            throw new IllegalStateException("Stale or inconsistent command evidence");
        }
    }

    public boolean enrolled(String dagId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM t_ddh_command_node WHERE dag_id=?", Integer.class, dagId) > 0;
    }

    public boolean open(String dagId, List<Plan> plans) {
        if (plans.isEmpty() || plans.stream().anyMatch(plan -> plan.requirements().isEmpty())) {
            throw new IllegalArgumentException("A recoverable DAG requires explicit steps for every node");
        }
        return transactions.committed(() -> {
            if (jdbc.update("""
                    UPDATE t_ddh_dag_definition_entity SET status='RUNNING', started_time=CURRENT_TIMESTAMP
                    WHERE id=? AND status='PENDING'
                    """, dagId) != 1) {
                return false;
            }
            if (jdbc.queryForObject("SELECT COUNT(*) FROM t_ddh_node_definition_entity WHERE dag_id=?", Integer.class, dagId) != plans.size()) {
                throw new IllegalStateException("DAG topology changed during admission");
            }
            for (Plan plan : plans) {
                requireOne(jdbc.update("""
                        INSERT INTO t_ddh_command_node (dag_id,node_id,service_command_id,phase,required_steps,owner_id)
                        SELECT dag_id,id,?,'WAITING',?,? FROM t_ddh_node_definition_entity
                        WHERE id=? AND dag_id=? AND status='PENDING'
                        """, plan.serviceCommandId(), plan.requirements().size(), process, plan.nodeId(), dagId));
                for (Required step : plan.requirements()) {
                    requireOne(jdbc.update("""
                            INSERT INTO t_ddh_command_step (node_id,host_command_id,step_type,state,role_group_id,config_id)
                            VALUES (?,?,?,'WAITING',?,?)
                            """, plan.nodeId(), step.hostId(), step.step().name(), step.groupId(), step.configId()));
                }
            }
            var collision = ownership.lockGraph(dagId);
            if (collision != null) {
                throw new CommandSteps.Pending(collision.reason());
            }
            releaseReady(dagId);
            return true;
        });
    }

    // A missing predecessor is never positive evidence. This also handles joins under two scanners.
    private static final String PREDECESSORS = """
            NOT EXISTS (SELECT 1 FROM t_ddh_edge_definition_entity e
                        LEFT JOIN t_ddh_node_definition_entity p ON p.id=e.from_node_id AND p.dag_id=e.dag_id
                        WHERE e.dag_id=t_ddh_command_node.dag_id AND e.to_node_id=t_ddh_command_node.node_id
                          AND (p.id IS NULL OR p.status IS NULL OR p.status<>'SUCCESS'))
            """;

    private void releaseReady(String dagId) {
        jdbc.update("""
                UPDATE t_ddh_command_node SET phase='READY',revision=revision+1,evidence_time=CURRENT_TIMESTAMP(3)
                WHERE dag_id=? AND phase='WAITING' AND
                """ + PREDECESSORS, dagId);
    }

    private static final String ACTIVE = """
            SELECT j.dag_id,j.node_id,d.cluster_id,j.service_command_id,j.revision FROM t_ddh_command_node j
            JOIN t_ddh_dag_definition_entity d ON d.id=j.dag_id AND d.status='RUNNING'
            JOIN t_ddh_node_definition_entity n ON n.dag_id=d.id AND n.id=j.node_id
            """;

    private static final RowMapper<Node> NODE =
            (rs, i) -> new Node(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getString(4), rs.getLong(5));

    public List<Node> ready(String dagId) {
        return jdbc.query(ACTIVE + " WHERE j.dag_id=? AND j.phase='READY' AND n.status='PENDING' ORDER BY j.node_id", NODE, dagId);
    }

    List<Node> candidates(String dagId) {
        String query = ACTIVE + """
                 WHERE (j.phase='REVIEW' AND n.status IN ('RUNNING','PENDING')
                        OR j.phase='RUNNING' AND j.owner_id<>? AND n.status='RUNNING'
                        OR j.phase='READY' AND n.status='PENDING' AND (j.owner_id<>? OR j.reason_code IS NOT NULL))
                """;
        String order = " ORDER BY j.evidence_time,j.node_id LIMIT 128";
        return dagId == null ? jdbc.query(query + order, NODE, process, process)
                : jdbc.query(query + " AND j.dag_id=?" + order, NODE, process, process, dagId);
    }

    public boolean claim(Node node) {
        return transactions.committed(() -> {
            if (!lockDag(node) || protectedGraph(node)) {
                return false;
            }
            if (jdbc.update("""
                    UPDATE t_ddh_command_node SET phase='RUNNING',owner_id=?,revision=revision+1,reason_code=NULL,
                    evidence_time=CURRENT_TIMESTAMP(3) WHERE node_id=? AND dag_id=? AND service_command_id=? AND revision=? AND phase='READY' AND
                    """ + PREDECESSORS, process, node.nodeId(), node.dagId(), node.serviceCommandId(), node.revision()) == 0) {
                return false;
            }
            requireOne(jdbc.update("""
                    UPDATE t_ddh_node_definition_entity SET status='RUNNING', started_time=CURRENT_TIMESTAMP
                    WHERE dag_id=? AND id=? AND status='PENDING'
                    """, node.dagId(), node.nodeId()));
            return true;
        });
    }

    private boolean lockDag(Node node) {
        return !jdbc.queryForList("""
                SELECT id FROM t_ddh_dag_definition_entity WHERE id=? AND cluster_id=? AND status='RUNNING' FOR UPDATE
                """, node.dagId(), node.clusterId()).isEmpty();
    }

    private void lockLive(Node node) {
        if (!lockDag(node) || jdbc.queryForList(ACTIVE + """
                 WHERE j.node_id=? AND j.dag_id=? AND j.service_command_id=? AND j.phase='RUNNING' AND j.owner_id=? AND n.status='RUNNING' AND j.revision=? FOR UPDATE
                """, node.nodeId(), node.dagId(), node.serviceCommandId(), process, node.revision() + 1).isEmpty()) {
            throw new CommandSteps.Pending(Reason.STEP_UNCONFIRMED);
        }
    }

    // Called inside dispatch prepare/claim/finish as well as step transitions.
    void requireLive(Node node) {
        lockLive(node);
        var collision = ownership.lockStep(node);
        if (collision != null) {
            throw new CommandSteps.Pending(collision.reason());
        }
    }

    private boolean protectedGraph(Node node) {
        var collision = ownership.lockGraph(node.dagId());
        if (collision == null) {
            return false;
        }
        hold(node, collision.reasonFor(node));
        return true;
    }

    // The named lock has been released. Recheck the hint and journal revision before publishing a diagnosis.
    void reviewCollision(Node node, CommandOwnership.Collision observed, Reason reason) {
        transactions.committed(() -> {
            if (lockDag(node)) {
                hold(node, observed.equals(ownership.lockStep(node)) ? reason : Reason.UPGRADE_STALE);
            }
            return null;
        });
    }

    private void hold(Node node, Reason reason) {
        jdbc.update("""
                UPDATE t_ddh_command_node SET phase='REVIEW',reason_code=?,evidence_time=CURRENT_TIMESTAMP(3),revision=revision+1
                WHERE dag_id=? AND node_id=? AND service_command_id=? AND revision=?
                  AND (phase IN ('READY','REVIEW') OR (phase='RUNNING' AND owner_id<>?))
                """, reason.name(), node.dagId(), node.nodeId(), node.serviceCommandId(), node.revision(), process);
    }

    void live(Node node, Runnable action) {
        transactions.committed(() -> {
            requireLive(node);
            action.run();
            return null;
        });
    }

    public void deferReady(Node node, Reason reason) {
        transactions.committed(() -> {
            if (lockDag(node) && !protectedGraph(node)) {
                jdbc.update("""
                        UPDATE t_ddh_command_node SET reason_code=?,evidence_time=CURRENT_TIMESTAMP(3),revision=revision+1
                        WHERE node_id=? AND dag_id=? AND service_command_id=? AND phase='READY' AND revision=?
                        """, reason.name(), node.nodeId(), node.dagId(), node.serviceCommandId(), node.revision());
            }
            return null;
        });
    }

    public void pause(Node node, Reason reason) {
        finishLive(node, () -> review(node, reason));
    }

    private void review(Node node, Reason reason) {
        requireOne(jdbc.update("""
                UPDATE t_ddh_command_node SET phase='REVIEW',
                  reason_code=CASE WHEN reason_code='CONFIG_MISSING' THEN reason_code ELSE ? END,evidence_time=CURRENT_TIMESTAMP(3),revision=revision+1
                WHERE node_id=? AND phase IN ('RUNNING','REVIEW')
                """, reason.name(), node.nodeId()));
    }

    public void complete(Node node) {
        finishLive(node, () -> decide(node));
    }

    /** Reject observations from a previous scan, including after a concurrent cancellation or new attempt. */
    boolean reconcile(Node node, Supplier<Reason> apply) {
        return transactions.committed(() -> {
            if (!lockCandidate(node)) {
                return false;
            }
            Reason reason = apply.get();
            if (reason == Reason.FAILED) {
                failLocked(node);
            } else if (reason != null) {
                review(node, reason);
            } else {
                decide(node);
            }
            return true;
        });
    }

    private boolean lockCandidate(Node node) {
        return lockDag(node) && !jdbc.queryForList(ACTIVE + """
                 WHERE j.node_id=? AND j.dag_id=? AND j.service_command_id=? AND j.revision=? AND n.status='RUNNING'
                   AND (j.phase='REVIEW' OR (j.phase='RUNNING' AND j.owner_id<>?)) FOR UPDATE
                """, node.nodeId(), node.dagId(), node.serviceCommandId(), node.revision(), process).isEmpty() && !protectedGraph(node);
    }

    /** INSTALL becomes SUCCESS in the same commit as the one-shot claim. No later scan can claim this suffix again. */
    boolean claimContinuation(Node node, Supplier<Reason> confirm) {
        return claimContinuation(node, 3, confirm);
    }

    boolean claimContinuation(Node node, int requiredSteps, Supplier<Reason> confirm) {
        return transactions.committed(() -> {
            if (!lockCandidate(node)) {
                return false;
            }
            Reason reason = confirm.get();
            if (reason != null) {
                review(node, reason);
                return false;
            }
            requireOne(jdbc.update("""
                    UPDATE t_ddh_command_node SET phase='RUNNING',owner_id=?,revision=revision+1,reason_code=NULL,evidence_time=CURRENT_TIMESTAMP(3)
                    WHERE node_id=? AND revision=? AND required_steps=?
                    """, process, node.nodeId(), node.revision(), requiredSteps));
            return true;
        });
    }

    void completeRestart(Node node, Runnable finishRole) {
        finishLive(node, () -> {
            finishRole.run();
            decide(node);
        });
    }

    private void finishLive(Node node, Runnable action) {
        transactions.committed(() -> {
            lockLive(node);
            var collision = ownership.lockGraph(node.dagId());
            if (collision != null) {
                review(node, collision.reasonFor(node));
            } else {
                action.run();
            }
            return null;
        });
    }

    private void decide(Node node) {
        if (jdbc.queryForList("""
                SELECT node_id FROM t_ddh_command_node j WHERE j.node_id=? AND j.required_steps>0
                  AND j.required_steps=(SELECT COUNT(*) FROM t_ddh_command_step s WHERE s.node_id=j.node_id)
                  AND NOT EXISTS (SELECT 1 FROM t_ddh_command_step s WHERE s.node_id=j.node_id AND s.state<>'SUCCESS')
                """, node.nodeId()).isEmpty()) {
            review(node, Reason.STEP_UNCONFIRMED);
            return;
        }
        // Reject a replaced attempt even if the configuration step itself was committed earlier.
        if (!ConfigurationEvidence.confirmed(jdbc, node)) {
            review(node, Reason.EVIDENCE_CONFLICT);
            return;
        }
        terminal(node, "SUCCESS");
        releaseReady(node.dagId());
        jdbc.update("""
                UPDATE t_ddh_dag_definition_entity SET status='SUCCESS',completed_time=CURRENT_TIMESTAMP
                WHERE id=? AND status='RUNNING' AND NOT EXISTS
                    (SELECT 1 FROM t_ddh_node_definition_entity WHERE dag_id=? AND status<>'SUCCESS')
                """, node.dagId(), node.dagId());
    }

    private void terminal(Node node, String state) {
        requireOne(jdbc.update("""
                UPDATE t_ddh_command_node SET phase=?,reason_code=NULL,evidence_time=CURRENT_TIMESTAMP(3),revision=revision+1
                WHERE node_id=? AND phase IN ('RUNNING','REVIEW')
                """, state, node.nodeId()));
        requireOne(jdbc.update("""
                UPDATE t_ddh_node_definition_entity SET status=?,completed_time=CURRENT_TIMESTAMP
                WHERE id=? AND dag_id=? AND status='RUNNING'
                """, state, node.nodeId(), node.dagId()));
    }

    public void fail(Node node) {
        finishLive(node, () -> failLocked(node));
    }

    private void failLocked(Node node) {
        terminal(node, "FAILED");
        cancelRemaining(node.dagId(), node.serviceCommandId());
    }

    public boolean cancel(Node node) {
        return transactions.committed(() -> {
            if (!lockDag(node) || !enrolled(node.dagId()) || ownership.lockGraph(node.dagId()) != null) {
                return false;
            }
            cancelRemaining(node.dagId(), null);
            return true;
        });
    }

    private void cancelRemaining(String dagId, String failedCommand) {
        requireOne(jdbc.update("""
                UPDATE t_ddh_dag_definition_entity SET status=?,completed_time=CURRENT_TIMESTAMP
                WHERE id=? AND status='RUNNING'
                """, failedCommand == null ? "CANCEL" : "FAILED", dagId));
        // Only the failing command and the unfinished rows checked under the DAG lock belong to this decision.
        for (String table : List.of("t_ddh_cluster_service_command_host_command", "t_ddh_cluster_service_command_host", "t_ddh_cluster_service_command")) {
            if (failedCommand != null) {
                jdbc.update("UPDATE " + table + " SET command_state=3 WHERE command_state IN (0,1) AND command_id=?", failedCommand);
            }
            jdbc.update("UPDATE " + table + " SET command_state=4 WHERE command_state IN (0,1) AND command_id IN "
                    + "(SELECT service_command_id FROM t_ddh_command_node WHERE dag_id=? AND phase IN ('WAITING','READY','RUNNING','REVIEW'))", dagId);
        }
        jdbc.update("""
                UPDATE t_ddh_node_definition_entity SET status='CANCEL',completed_time=CURRENT_TIMESTAMP
                WHERE dag_id=? AND status IN ('PENDING','RUNNING')
                  AND id IN (SELECT node_id FROM t_ddh_command_node WHERE dag_id=? AND phase IN ('WAITING','READY','RUNNING','REVIEW'))
                """, dagId, dagId);
        jdbc.update("""
                UPDATE t_ddh_command_node SET phase='CANCEL',revision=revision+1,reason_code=NULL
                WHERE dag_id=? AND phase IN ('WAITING','READY','RUNNING','REVIEW')
                """, dagId);
    }
}
