package com.datasophon.api.master.recovery;

import com.datasophon.api.master.recovery.CommandJournal.Node;
import com.datasophon.api.master.recovery.CommandJournal.Reason;
import com.datasophon.api.master.recovery.CommandJournal.Step;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.utils.ExecResult;

import java.util.function.Supplier;

/** Scope of one synchronous physical NodeTask. Never propagated to async hooks, upgrades or direct calls. */
public final class CommandSteps {
    private static final ThreadLocal<CommandSteps> ACTIVE = new ThreadLocal<>();

    public static final class Pending extends RuntimeException {
        private final Reason reason;

        public Pending(Reason reason) {
            super(reason.name());
            this.reason = reason;
        }

        public Reason reason() {
            return reason;
        }
    }

    private final CommandJournal journal;
    private final Node node;

    private CommandSteps(CommandJournal journal, Node node) {
        this.journal = journal;
        this.node = node;
    }

    @FunctionalInterface
    public interface Work {
        void run() throws Exception;
    }

    public static void execute(CommandJournal journal, Node node, Work task) throws Exception {
        CommandSteps previous = ACTIVE.get();
        ACTIVE.set(new CommandSteps(journal, node));
        try {
            task.run();
        } finally {
            if (previous == null) {
                ACTIVE.remove();
            } else {
                ACTIVE.set(previous);
            }
        }
    }

    /** Used only inside the same transaction as the AO-06 prepare. */
    public static void bind(String host, String command, String attempt, String digest) {
        CommandSteps scope = ACTIVE.get();
        if (scope != null) {
            scope.journal.requireLive(scope.node);
            CommandJournal.requireOne(scope.journal.jdbc.update("""
                    UPDATE t_ddh_command_step SET command_id=?,attempt_id=?,payload_digest=?
                    WHERE node_id=? AND host_command_id=? AND step_type='CONFIGURE' AND state='RUNNING' AND command_id IS NULL
                    """, command, attempt, digest, scope.node.nodeId(), host));
        }
    }

    public static void checkDispatch() {
        CommandSteps scope = ACTIVE.get();
        if (scope != null) {
            scope.journal.requireLive(scope.node);
        }
    }

    public static ExecResult uncertain(String fallback) {
        if (ACTIVE.get() != null) {
            throw new Pending(Reason.UNCONFIRMED);
        }
        return ExecResult.error(fallback);
    }

    public static Integer installGroup(ServiceRoleInfo role, Integer fallback) {
        CommandSteps scope = ACTIVE.get();
        if (scope == null) {
            return fallback;
        }
        Integer group = scope.journal.jdbc.queryForObject("""
                SELECT role_group_id FROM t_ddh_command_step WHERE node_id=? AND host_command_id=? AND step_type='ROLE_RESULT'
                """, Integer.class, scope.node.nodeId(), role.getHostCommandId());
        if (group == null) {
            throw new Pending(Reason.CONFIG_MISSING);
        }
        return group;
    }

    public static boolean tracking() {
        return ACTIVE.get() != null;
    }

    public static void requireConfiguration(ServiceRoleInfo role, Integer myId) {
        CommandSteps scope = ACTIVE.get();
        if (scope != null && (("zkserver".equalsIgnoreCase(role.getName()) && myId == null)
                || scope.journal.jdbc.queryForList("""
                        SELECT host_command_id FROM t_ddh_command_step
                        WHERE node_id=? AND host_command_id=? AND step_type='ROLE_RESULT'
                          AND role_group_id IS NOT NULL AND config_id IS NOT NULL
                        """, scope.node.nodeId(), role.getHostCommandId()).isEmpty())) {
            throw new Pending(Reason.CONFIG_MISSING);
        }
    }

    public static void configuration(ServiceRoleInfo role, Integer groupId, Integer configId) {
        CommandSteps scope = ACTIVE.get();
        if (scope != null) {
            scope.journal.live(scope.node, () -> CommandJournal.requireOne(scope.journal.jdbc.update("""
                    UPDATE t_ddh_command_step SET role_group_id=?,config_id=?
                    WHERE node_id=? AND host_command_id=? AND step_type='ROLE_RESULT' AND state='WAITING'
                    AND (role_group_id IS NULL OR role_group_id=?) AND (config_id IS NULL OR config_id=?)
                    """, groupId, configId, scope.node.nodeId(), role.getHostCommandId(), groupId, configId)));
        }
    }

    private void begin(String host, Step step) {
        journal.live(node, () -> {
            int waiting = journal.jdbc.update("""
                    UPDATE t_ddh_command_step SET state='RUNNING',evidence_time=CURRENT_TIMESTAMP(3)
                    WHERE node_id=? AND host_command_id=? AND step_type=? AND state='WAITING'
                    """, node.nodeId(), host, step.name());
            if (waiting == 0) {
                // ROLE_RESULT is always reserved before execution, even for roles not reached yet.
                CommandJournal.requireOne(journal.jdbc.update("""
                        INSERT INTO t_ddh_command_step (node_id,host_command_id,step_type,state,role_group_id,config_id,evidence_time)
                        SELECT node_id,host_command_id,?,'RUNNING',role_group_id,config_id,CURRENT_TIMESTAMP(3)
                        FROM t_ddh_command_step WHERE node_id=? AND host_command_id=? AND step_type='ROLE_RESULT' AND state='WAITING'
                        """, step.name(), node.nodeId(), host));
                CommandJournal.requireOne(journal.jdbc.update("""
                        UPDATE t_ddh_command_node SET required_steps=required_steps+1 WHERE node_id=? AND phase='RUNNING'
                        """, node.nodeId()));
            }
        });
    }

    public static ExecResult rpc(ServiceRoleInfo role, Step step, Supplier<ExecResult> send) {
        CommandSteps scope = ACTIVE.get();
        if (scope == null) {
            return send.get();
        }
        String host = role.getHostCommandId();
        scope.begin(host, step);
        ExecResult result = send.get();
        if (result == null) {
            throw new Pending(Reason.UNCONFIRMED);
        }
        scope.finish(host, step, result.isSuccess());
        // Never propagate free-form Worker output to the role log or persisted host command.
        return result.isSuccess() ? ExecResult.success(step.name()) : ExecResult.error(step.name() + " failed");
    }

    private void finish(String host, Step step, boolean success) {
        journal.live(node, () -> CommandJournal.requireOne(journal.jdbc.update("""
                UPDATE t_ddh_command_step SET state=?,evidence_time=CURRENT_TIMESTAMP(3)
                WHERE node_id=? AND host_command_id=? AND step_type=? AND state IN ('RUNNING','WAITING')
                """, success ? "SUCCESS" : "FAILED", node.nodeId(), host, step.name())));
    }

    public static void completed(String host, Step step) {
        CommandSteps scope = ACTIVE.get();
        if (scope != null) {
            scope.finish(host, step, true);
        }
    }
}
