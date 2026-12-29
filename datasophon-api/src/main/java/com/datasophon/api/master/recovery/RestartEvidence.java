package com.datasophon.api.master.recovery;

import static com.datasophon.api.master.recovery.CommandSteps.Pending;

import com.datasophon.api.grpc.WorkerRegistry;
import com.datasophon.api.master.recovery.CommandJournal.Node;
import com.datasophon.api.master.recovery.CommandJournal.Reason;
import com.datasophon.api.master.recovery.CommandJournal.Step;
import com.datasophon.api.master.strategy.ServiceRoleExecutor.RestartPlan;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.common.command.OtelRestart;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.utils.Sha256Utils;
import com.datasophon.grpc.api.CommandReceiptReply;
import com.datasophon.grpc.api.RestartInspectionReply;
import com.datasophon.grpc.api.RestartInspectionRequest;
import com.datasophon.grpc.api.RestartProcess;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import io.grpc.Status;
import lombok.RequiredArgsConstructor;

/** A single frozen physical role. Only one unresolved mutation followed by an untouched suffix can advance. */
@RequiredArgsConstructor
final class RestartEvidence {
    private final CommandJournal journal;
    private final Node node;
    private final ServiceRoleInfo role;
    private final RestartPlan plan;
    private final Supplier<RestartPlan> reload;
    private final WorkerCallAdapter client;
    private final WorkerRegistry registry;
    private final int readyTimeoutMs;
    private final int readyPollMs;

    ServiceRoleInfo role() {
        return role;
    }

    RestartPlan plan() {
        return plan;
    }

    private List<Step> steps() {
        return plan.configure() ? List.of(Step.STOP, Step.CONFIGURE, Step.START, Step.CHECK, Step.ROLE_RESULT) : List.of(Step.STOP, Step.START, Step.CHECK, Step.ROLE_RESULT);
    }

    static boolean enrolled(CommandJournal journal, Node node) {
        return !journal.jdbc.queryForList("""
                SELECT node_id FROM t_ddh_command_step WHERE node_id=?
                  AND ((step_type='ROLE_RESULT' AND payload_digest IS NOT NULL) OR (step_type='STOP' AND command_id IS NOT NULL))
                """, node.nodeId()).isEmpty();
    }

    void open() {
        journal.live(node, () -> {
            CommandJournal.requireOne(journal.jdbc.update("""
                    UPDATE t_ddh_command_node SET required_steps=? WHERE node_id=? AND required_steps=1
                    """, steps().size(), node.nodeId()));
            CommandJournal.requireOne(journal.jdbc.update("""
                    UPDATE t_ddh_command_step SET role_group_id=?,config_id=?,payload_digest=?
                    WHERE node_id=? AND host_command_id=? AND step_type='ROLE_RESULT' AND state='WAITING' AND payload_digest IS NULL
                    """, plan.group(), plan.config(), plan.digest(), node.nodeId(), role.getHostCommandId()));
            for (Step step : steps()) {
                if (step != Step.ROLE_RESULT) {
                    CommandJournal.requireOne(journal.jdbc.update("""
                            INSERT INTO t_ddh_command_step (node_id,host_command_id,step_type,state,role_group_id,config_id)
                            VALUES (?,?,?,'WAITING',?,?)
                            """, node.nodeId(), role.getHostCommandId(), step.name(), plan.group(), plan.config()));
                }
            }
        });
        request(RestartInspectionRequest.newBuilder().setPreflight(true).build());
    }

    OtelRestart target(Step step) {
        var target = new OtelRestart(role.getServiceInstanceId(), role.getHostname(), role.getHostCommandId(), plan.digest(), plan.configure(), null);
        if (step == Step.STOP) {
            return target;
        }
        var stop = fact(Step.STOP, true, false);
        return target.afterStop(stop.id());
    }

    private static void require(boolean condition, Reason reason) {
        if (!condition) {
            throw new Pending(reason);
        }
    }

    private ConfigurationEvidence fact(Step step, boolean completed, boolean lock) {
        var rows = ConfigurationEvidence.forStep(journal.jdbc, node, step, completed, lock);
        require(rows.size() == 1, Reason.STEP_UNCONFIRMED);
        var fact = rows.getFirst();
        require(fact.id() != null, Reason.NOT_SENT);
        require(fact.matches() && role.getHostname().equals(fact.hostname()) && role.getHostCommandId().equals(fact.hostId()) && role.getServiceInstanceId().equals(fact.instanceId())
                && Sha256Utils.isValidHex(fact.digest()) && Objects.equals(plan.group(), fact.groupId()) && Objects.equals(plan.config(), fact.configId()), Reason.EVIDENCE_CONFLICT);
        require(completed ? fact.succeeded() : Set.of("DISPATCHING", "UNKNOWN", "SUCCEEDED").contains(fact.status()), Reason.UNCONFIRMED);
        return fact;
    }

    private record State(String host, Step step, String state, Integer group, Integer config, String command, String attempt, String digest) {
    }

    private record Progress(Step running, Step next, Map<Step, ConfigurationEvidence> actions) {
    }

    private Progress read(boolean lock) {
        require(plan.equals(reload.get()), Reason.RESTART_CONFIG_CHANGED);
        // Verify the business target even before the first STOP. Empty/mixed host lists cannot establish ownership.
        var targets = journal.jdbc.queryForList("""
                SELECT h.host_command_id FROM t_ddh_cluster_service_command_host_command h
                JOIN t_ddh_cluster_service_command c ON c.command_id=h.command_id
                WHERE c.command_id=? AND c.cluster_id=? AND c.service_instance_id=? AND c.service_name=?
                AND c.command_type=? AND c.command_state=1 AND h.command_state=1 AND h.command_type=c.command_type
                AND h.hostname=? AND h.service_role_name=? AND NOT EXISTS (
                    SELECT 1 FROM t_ddh_cluster_service_command_host_command other
                    WHERE other.command_id=h.command_id AND other.host_command_id<>h.host_command_id)
                """ + (lock ? " FOR UPDATE" : ""), String.class, node.serviceCommandId(), node.clusterId(), role.getServiceInstanceId(), role.getParentName(), role.getCommandType().getValue(),
                role.getHostname(), role.getName());
        require(targets.equals(List.of(role.getHostCommandId())), Reason.RESTART_OWNERSHIP_CONFLICT);
        var states = journal.jdbc.query("""
                SELECT host_command_id,step_type,state,role_group_id,config_id,command_id,attempt_id,payload_digest
                FROM t_ddh_command_step WHERE node_id=?
                """ + (lock ? " FOR UPDATE" : ""), (rs, n) -> new State(rs.getString(1), Step.valueOf(rs.getString(2)), rs.getString(3), rs.getObject(4, Integer.class), rs.getObject(5, Integer.class),
                rs.getString(6), rs.getString(7), rs.getString(8)), node.nodeId());
        require(states.size() == steps().size() && journal.jdbc.queryForObject(
                "SELECT required_steps FROM t_ddh_command_node WHERE node_id=?", Integer.class, node.nodeId()) == states.size(), Reason.STEP_UNCONFIRMED);
        var actions = new EnumMap<Step, ConfigurationEvidence>(Step.class);
        Step next = null;
        Step running = null;
        for (Step step : steps()) {
            var row = states.stream().filter(s -> s.step() == step).findFirst().orElseThrow(() -> new Pending(Reason.STEP_UNCONFIRMED));
            require(role.getHostCommandId().equals(row.host()) && Objects.equals(plan.group(), row.group()) && Objects.equals(plan.config(), row.config()), Reason.RESTART_CONFIG_CHANGED);
            boolean waiting = "WAITING".equals(row.state());
            boolean mutation = step != Step.ROLE_RESULT && step != Step.CHECK;
            if (step == Step.ROLE_RESULT) {
                require(waiting && plan.digest().equals(row.digest()), Reason.RESTART_CONFIG_CHANGED);
            }
            if (waiting || !mutation) {
                require(row.command() == null && row.attempt() == null && (step == Step.ROLE_RESULT || row.digest() == null), Reason.EVIDENCE_CONFLICT);
            }
            if (waiting) {
                if (next == null) {
                    next = step;
                }
                continue;
            }
            require(next == null && running == null, Reason.STEP_UNCONFIRMED);
            boolean success = "SUCCESS".equals(row.state());
            if (!success) {
                require("RUNNING".equals(row.state()), Reason.STEP_UNCONFIRMED);
                running = step;
            }
            if (mutation) {
                actions.put(step, fact(step, success, lock));
            }
        }
        // A missing step binding must not make a previously prepared suffix eligible for dispatch.
        var dispatched = journal.jdbc.queryForList("""
                SELECT command_id FROM t_ddh_logical_command WHERE host_command_id=?
                """ + (lock ? " FOR UPDATE" : ""), String.class, role.getHostCommandId());
        require(dispatched.size() == actions.size() && actions.values().stream().allMatch(f -> dispatched.contains(f.id())), Reason.EVIDENCE_CONFLICT);
        if (actions.containsKey(Step.STOP)) {
            require(journal.jdbc.queryForList("""
                    SELECT newer.command_id FROM t_ddh_logical_command previous JOIN t_ddh_logical_command newer
                      ON newer.cluster_id=previous.cluster_id AND newer.service_instance_id=previous.service_instance_id
                      AND newer.hostname=previous.hostname AND newer.service_role_name=previous.service_role_name
                      AND newer.operation_type=previous.operation_type AND newer.command_id<>previous.command_id
                      AND newer.create_time>=previous.create_time WHERE previous.command_id=?
                    """ + (lock ? " FOR UPDATE" : ""), actions.get(Step.STOP).id()).isEmpty(), Reason.RESTART_SUPERSEDED);
        }
        return new Progress(running, next, actions);
    }

    void before(Step step) {
        var progress = read(false);
        require(progress.running() == null && progress.next() == step, Reason.STEP_UNCONFIRMED);
    }

    /** A live boolean does not confirm process exit, configuration on disk or readiness. */
    Runnable verifyLive(Step step) {
        Progress observed = read(false);
        require(observed.running() == step && observed.actions().values().stream().allMatch(ConfigurationEvidence::succeeded), Reason.EVIDENCE_CONFLICT);
        if (step == Step.START) {
            awaitReady(observed);
        } else {
            inspect(observed);
        }
        return () -> require(observed.equals(read(true)), Reason.EVIDENCE_CONFLICT);
    }

    // The launcher can return before the new Collector has bound its metrics port.
    private void awaitReady(Progress observed) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(readyTimeoutMs);
        long interval = TimeUnit.MILLISECONDS.toNanos(readyPollMs);
        while (true) {
            try {
                inspect(observed);
                return;
            } catch (Pending pending) {
                long remaining = deadline - System.nanoTime();
                if (pending.reason() != Reason.RESTART_NOT_READY || remaining <= 0) {
                    throw pending;
                }
                try {
                    TimeUnit.NANOSECONDS.sleep(Math.min(remaining, interval));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw pending;
                }
                require(observed.equals(read(false)), Reason.EVIDENCE_CONFLICT);
                if (deadline - System.nanoTime() <= 0) {
                    throw pending;
                }
            }
        }
    }

    Step recover() {
        Progress observed = read(false);
        Step step = observed.running();
        if (step == null && observed.next() == Step.STOP) {
            // Keep reporting an old Worker accurately without ever initiating a stop from recovery.
            request(RestartInspectionRequest.newBuilder().setPreflight(true).build());
            throw new Pending(Reason.NOT_SENT);
        }
        require(step != null && observed.actions().containsKey(step), Reason.STEP_UNCONFIRMED);
        inspect(observed);
        boolean claimed = journal.claimContinuation(node, steps().size(), () -> {
            require(observed.equals(read(true)), Reason.EVIDENCE_CONFLICT);
            CommandReconciliation.confirm(journal, node, observed.actions().get(step), step, true);
            return null;
        });
        return claimed ? observed.next() : null;
    }

    void finish(Runnable result) {
        journal.completeRestart(node, () -> {
            var progress = read(true);
            require(progress.running() == null && progress.next() == Step.ROLE_RESULT, Reason.STEP_UNCONFIRMED);
            result.run();
            CommandJournal.requireOne(journal.jdbc.update("""
                    UPDATE t_ddh_command_step SET state='SUCCESS',evidence_time=CURRENT_TIMESTAMP(3)
                    WHERE node_id=? AND host_command_id=? AND step_type='ROLE_RESULT' AND state='WAITING' AND payload_digest=?
                    """, node.nodeId(), role.getHostCommandId(), plan.digest()));
        });
    }

    private RestartInspectionReply request(RestartInspectionRequest request) {
        String host = role.getHostname();
        var endpoint = registry.getEndpoint(host).orElse(null);
        require(endpoint != null && !endpoint.isPrewarmed(), Reason.WORKER_NOT_REGISTERED);
        require(endpoint.getClusterId() == node.clusterId() && "x86_64".equals(endpoint.getCpuArchitecture()), Reason.EVIDENCE_CONFLICT);
        RestartInspectionReply reply;
        try {
            reply = client.inspectRoleRestart(host, request);
        } catch (RuntimeException failure) {
            throw new Pending(switch (Status.fromThrowable(failure).getCode()) {
                case UNIMPLEMENTED -> Reason.UNSUPPORTED;
                case DEADLINE_EXCEEDED -> Reason.TIMEOUT;
                default -> Reason.UNCONFIRMED;
            });
        }
        require(reply != null && reply.hasIdentity(), Reason.UNCONFIRMED);
        require(registry.getEndpoint(host).orElse(null) == endpoint && request.equals(reply.getIdentity()), Reason.EVIDENCE_CONFLICT);
        require(reply.getSupported(), Reason.UNSUPPORTED);
        return reply;
    }

    private static void completed(CommandReceiptReply receipt) {
        require(receipt.hasSucceeded() == (receipt.getStatus() == CommandReceiptReply.Status.COMPLETED), Reason.EVIDENCE_CONFLICT);
        if (!receipt.hasSucceeded() || !receipt.getSucceeded()) {
            throw new Pending(switch (receipt.getStatus()) {
                case NOT_FOUND -> Reason.NOT_FOUND;
                case RUNNING -> Reason.RUNNING;
                case UNSUPPORTED -> Reason.UNSUPPORTED;
                default -> Reason.UNCONFIRMED;
            });
        }
    }

    private static boolean valid(RestartProcess process) {
        try {
            return process.getPid() > 1 && process.getPid() <= Integer.MAX_VALUE && process.getStartTicks() > 0 && Sha256Utils.isValidHex(process.getOwnerDigest())
                    && UUID.fromString(process.getBootId()).toString().equals(process.getBootId());
        } catch (IllegalArgumentException malformed) {
            return false;
        }
    }

    private void inspect(Progress progress) {
        var actions = progress.actions();
        var builder = RestartInspectionRequest.newBuilder().setPlanDigest(plan.digest()).setStop(actions.get(Step.STOP).identity());
        if (actions.containsKey(Step.CONFIGURE)) {
            builder.setConfiguration(actions.get(Step.CONFIGURE).identity());
        }
        if (actions.containsKey(Step.START)) {
            builder.setStart(actions.get(Step.START).identity());
        }
        var request = builder.build();
        var reply = request(request);
        completed(reply.getStop());
        require(request.hasConfiguration() == reply.hasConfiguration() && request.hasStart() == reply.hasStart(), Reason.EVIDENCE_CONFLICT);
        require(valid(reply.getOriginal()) && reply.hasOriginalExited(), Reason.UNCONFIRMED);
        require(reply.getOriginalExited(), Reason.RESTART_ORIGINAL_ALIVE);
        if (request.hasConfiguration()) {
            completed(reply.getConfiguration());
        }
        require(reply.hasConfigurationMatches(), Reason.UNCONFIRMED);
        require(reply.getConfigurationMatches(), Reason.RESTART_CONFIG_CHANGED);
        if (request.hasStart()) {
            completed(reply.getStart());
            var old = reply.getOriginal();
            var started = reply.getStarted();
            require(valid(started) && valid(reply.getCurrent()) && reply.hasReady(), Reason.UNCONFIRMED);
            require(started.equals(reply.getCurrent()) && started.getBootId().equals(old.getBootId()) && started.getStartTicks() > old.getStartTicks()
                    && started.getOwnerDigest().equals(old.getOwnerDigest()), Reason.RESTART_PROCESS_CHANGED);
            require(reply.getReady(), Reason.RESTART_NOT_READY);
        } else {
            require(!reply.hasStarted() && !reply.hasCurrent() && !reply.hasReady(), Reason.EVIDENCE_CONFLICT);
        }
    }
}
