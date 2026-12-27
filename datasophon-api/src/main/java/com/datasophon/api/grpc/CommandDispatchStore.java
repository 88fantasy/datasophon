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

import com.datasophon.api.grpc.ConfigurationCommand.Target;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Owns only configuration dispatch facts. The service upgrade state machine retains its own terminal writes. */
@Component
public class CommandDispatchStore {

    enum Outcome {
        SUCCEEDED, FAILED, REJECTED, NOT_SENT, UNKNOWN
    }

    record Attempt(String commandId, String attemptId) {
    }

    record Pending(Attempt attempt, ConfigurationCommand command) {
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    public CommandDispatchStore(JdbcTemplate jdbc, PlatformTransactionManager manager,
                                @Value("${datasophon.command.recovery.enabled:false}") boolean recoveryEnabled) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        if (recoveryEnabled) {
            LoggerFactory.getLogger(CommandDispatchStore.class).warn("Command recovery is unavailable. Automatic replay remains disabled.");
        }
    }

    // A rollback-only transaction can return normally. Publish no result until the independent commit is confirmed.
    private <T> T committed(Supplier<T> work) {
        var confirmed = new AtomicBoolean();
        T result = transaction.execute(tx -> {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    confirmed.set(true);
                }
            });
            return work.get();
        });
        if (!confirmed.get()) {
            throw new IllegalStateException("Command transaction was not committed");
        }
        return result;
    }

    /** Only an explicit resend carries a predecessor. An ordinary DAG re-entry cannot create a second attempt. */
    Pending prepare(ConfigurationCommand command, Attempt previous) {
        Attempt next = new Attempt(previous == null ? UUID.randomUUID().toString() : previous.commandId(), UUID.randomUUID().toString());
        Target target = command.target();
        return committed(() -> {
            if (previous == null) {
                requireOne(jdbc.update("""
                        INSERT INTO t_ddh_logical_command
                            (command_id, host_command_id, upgrade_id, owner_command_id, cluster_id, service_instance_id,
                             service_name, service_role_name, hostname, operation_type, payload_digest,
                             latest_attempt_id, status, create_time, update_time)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'CONFIGURE_SERVICE_ROLE', ?, ?, 'PENDING', CURRENT_TIMESTAMP(3), CURRENT_TIMESTAMP(3))
                        """, next.commandId(), target.hostCommandId(), target.upgradeId(), target.ownerCommandId(), target.clusterId(),
                        target.serviceInstanceId(), target.service(), target.role(), target.hostname(), target.digest(), next.attemptId()));
            } else {
                prepareResend(previous, target, next.attemptId());
            }
            requireOne(jdbc.update("""
                    INSERT INTO t_ddh_command_attempt (command_id, attempt_id, status, create_time, update_time)
                    VALUES (?, ?, 'PENDING', CURRENT_TIMESTAMP(3), CURRENT_TIMESTAMP(3))
                    """, next.commandId(), next.attemptId()));
            return new Pending(next, command);
        });
    }

    private void prepareResend(Attempt previous, Target target, String nextAttemptId) {
        if (!UUID.fromString(previous.commandId()).toString().equals(previous.commandId())
                || !UUID.fromString(previous.attemptId()).toString().equals(previous.attemptId())) {
            throw new IllegalArgumentException("Invalid predecessor identity");
        }
        // Compare the entire scope in Java to avoid case-insensitive database collations and nullable-key ambiguity.
        Target original = jdbc.queryForObject("""
                SELECT * FROM t_ddh_logical_command
                WHERE command_id = ? AND latest_attempt_id = ? AND operation_type = 'CONFIGURE_SERVICE_ROLE'
                  AND status IN ('SUCCEEDED', 'FAILED', 'REJECTED', 'NOT_SENT', 'UNKNOWN')
                FOR UPDATE
                """, (rs, row) -> new Target(rs.getInt("cluster_id"), rs.getInt("service_instance_id"),
                rs.getString("service_name"), rs.getString("service_role_name"), rs.getString("hostname"),
                rs.getString("host_command_id"), rs.getString("upgrade_id"), rs.getString("owner_command_id"),
                rs.getString("payload_digest")), previous.commandId(), previous.attemptId());
        if (!target.equals(original)) {
            throw new IllegalArgumentException("Configuration resend does not match its original target and payload");
        }
        requireOne(jdbc.update("""
                UPDATE t_ddh_logical_command SET latest_attempt_id = ?, status = 'PENDING', update_time = CURRENT_TIMESTAMP(3)
                WHERE command_id = ? AND latest_attempt_id = ?
                """, nextAttemptId, previous.commandId(), previous.attemptId()));
    }

    boolean claim(Attempt attempt) {
        return committed(() -> transition(attempt, "PENDING", "DISPATCHING"));
    }

    void finish(Attempt attempt, Outcome outcome) {
        if (!committed(() -> transition(attempt, "DISPATCHING", outcome.name()))) {
            throw new IllegalStateException("Attempt is no longer dispatching");
        }
    }

    private boolean transition(Attempt attempt, String expected, String status) {
        int count = jdbc.update("""
                UPDATE t_ddh_command_attempt SET status = ?, update_time = CURRENT_TIMESTAMP(3)
                WHERE command_id = ? AND attempt_id = ? AND status = ?
                """, status, attempt.commandId(), attempt.attemptId(), expected);
        if (count == 0) {
            return false;
        }
        requireOne(jdbc.update("""
                UPDATE t_ddh_logical_command SET status = ?, update_time = CURRENT_TIMESTAMP(3)
                WHERE command_id = ? AND latest_attempt_id = ? AND status = ?
                """, status, attempt.commandId(), attempt.attemptId(), expected));
        return true;
    }

    private static void requireOne(int count) {
        if (count != 1) {
            throw new IllegalStateException("Expected one command dispatch row");
        }
    }
}
