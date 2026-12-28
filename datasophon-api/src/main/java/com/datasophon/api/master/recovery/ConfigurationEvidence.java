package com.datasophon.api.master.recovery;

import com.datasophon.api.master.recovery.CommandJournal.Node;
import com.datasophon.api.master.recovery.CommandJournal.Step;
import com.datasophon.common.command.OtelInstall;
import com.datasophon.common.enums.CommandType;
import com.datasophon.dao.enums.CommandState;
import com.datasophon.grpc.api.CommandReceiptRequest;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;

import org.springframework.jdbc.core.JdbcTemplate;

/** The Worker checks the two IDs and digest. Bind them to the current business target as well.
 * Compare in Java so a case-insensitive database collation cannot broaden that target. */
record ConfigurationEvidence(String hostId, String hostname, String id, String attempt, String digest, String status, boolean matches,
                             Integer groupId, Integer configId, Integer instanceId) {
    private static final String QUERY = """
            SELECT s.host_command_id, s.command_id, s.attempt_id, s.payload_digest, s.role_group_id, s.config_id, h.hostname,
                   c.command_id AS logical_id, c.latest_attempt_id, c.payload_digest AS logical_digest, c.status,
                   c.cluster_id, c.service_name, c.service_instance_id, c.service_role_name, c.hostname AS target_host,
                   c.upgrade_id, c.owner_command_id, c.operation_type, c.host_command_id AS target_id,
                   a.attempt_id AS recorded_attempt, a.command_id AS attempt_owner, a.status AS attempt_status,
                   h.host_command_id AS role_id, h.service_role_name AS role_name, h.command_state AS role_state,
                   h.command_id AS role_owner, h.command_type AS role_type,
                   b.command_id AS service_id, b.service_name AS service, b.service_instance_id AS instance_id,
                   b.cluster_id AS service_cluster, b.command_state AS service_state, b.command_type AS service_type
            FROM t_ddh_command_step s
            LEFT JOIN t_ddh_logical_command c ON c.command_id=s.command_id
            LEFT JOIN t_ddh_command_attempt a ON a.command_id=c.command_id AND a.attempt_id=s.attempt_id
            LEFT JOIN t_ddh_cluster_service_command_host_command h ON h.host_command_id=s.host_command_id AND h.command_id=?
            LEFT JOIN t_ddh_cluster_service_command b ON b.command_id=h.command_id
            WHERE s.node_id=? AND s.step_type=? AND s.state=?
            ORDER BY s.evidence_time, s.host_command_id
            """;

    static List<ConfigurationEvidence> pending(JdbcTemplate jdbc, Node node, boolean lock) {
        return forStep(jdbc, node, Step.CONFIGURE, false, lock);
    }

    static List<ConfigurationEvidence> forStep(JdbcTemplate jdbc, Node node, Step step, boolean completed, boolean lock) {
        return jdbc.query(QUERY + (step == Step.CONFIGURE && !completed ? " LIMIT 1" : "") + (lock ? " FOR UPDATE" : ""),
                (rs, i) -> read(rs, node, step, completed), node.serviceCommandId(), node.nodeId(), step.name(), completed ? "SUCCESS" : "RUNNING");
    }

    CommandReceiptRequest identity() {
        return CommandReceiptRequest.newBuilder().setLogicalCommandId(id).setAttemptId(attempt).setPayloadDigest(digest).build();
    }

    static boolean confirmed(JdbcTemplate jdbc, Node node) {
        var configs = forStep(jdbc, node, Step.CONFIGURE, true, true);
        if (!configs.stream().allMatch(ConfigurationEvidence::succeeded)) {
            return false;
        }
        var installs = forStep(jdbc, node, Step.INSTALL, true, true);
        if (installs.stream().allMatch(row -> row.id() == null && row.attempt() == null && row.digest() == null)) {
            return jdbc.queryForList("""
                    SELECT c.command_id FROM t_ddh_logical_command c JOIN t_ddh_cluster_service_command_host_command h
                    ON h.host_command_id=c.host_command_id WHERE h.command_id=? AND c.operation_type='INSTALL_SERVICE_ROLE'
                    """, node.serviceCommandId()).isEmpty();
        }
        if (installs.size() != 1 || configs.size() != 1 || !installs.getFirst().succeeded()) {
            return false;
        }
        var install = installs.getFirst();
        return !jdbc.queryForList("""
                SELECT node_id FROM t_ddh_command_step WHERE node_id=? AND state='SUCCESS'
                  AND ((host_command_id=? AND step_type IN ('INSTALL','CONFIGURE','START','CHECK','ROLE_RESULT')
                         AND role_group_id=? AND config_id=?) OR (host_command_id=? AND step_type='POST_INSTALL'))
                GROUP BY node_id HAVING COUNT(*)=6
                """, node.nodeId(), install.hostId(), install.groupId(), install.configId(), node.serviceCommandId()).isEmpty();
    }

    boolean succeeded() {
        return matches && "SUCCEEDED".equals(status);
    }

    private static boolean validState(int state, boolean completed) {
        return state == CommandState.RUNNING.getValue() || completed && state == CommandState.SUCCESS.getValue();
    }

    private static boolean ordinary(Integer type) {
        return type != null && type != CommandType.UPGRADE_SERVICE.getValue();
    }

    private static boolean same(ResultSet rs, String expected, String actual) throws SQLException {
        String value = rs.getString(expected);
        return value != null && value.equals(rs.getString(actual));
    }

    private static ConfigurationEvidence read(ResultSet rs, Node node, Step step, boolean completed) throws SQLException {
        boolean matches = same(rs, "command_id", "logical_id") && same(rs, "command_id", "attempt_owner")
                && same(rs, "attempt_id", "latest_attempt_id") && same(rs, "attempt_id", "recorded_attempt")
                && same(rs, "payload_digest", "logical_digest") && same(rs, "status", "attempt_status")
                && same(rs, "host_command_id", "target_id") && same(rs, "host_command_id", "role_id")
                && same(rs, "hostname", "target_host") && same(rs, "service_role_name", "role_name")
                && same(rs, "service_name", "service") && same(rs, "service_instance_id", "instance_id")
                && node.serviceCommandId().equals(rs.getString("role_owner")) && node.serviceCommandId().equals(rs.getString("service_id"))
                && Objects.equals(rs.getObject("service_cluster", Integer.class), node.clusterId())
                && Objects.equals(rs.getObject("cluster_id", Integer.class), node.clusterId())
                && rs.getString("upgrade_id") == null && rs.getString("owner_command_id") == null
                && (step.name() + "_SERVICE_ROLE").equals(rs.getString("operation_type"))
                && ((step != Step.STOP && step != Step.START) || (OtelInstall.SERVICE.equals(rs.getString("service_name"))
                        && OtelInstall.ROLE.equals(rs.getString("service_role_name")) && same(rs, "role_type", "service_type")
                        && (rs.getInt("role_type") == CommandType.RESTART_SERVICE.getValue() || rs.getInt("role_type") == CommandType.RESTART_WITH_CONFIG.getValue())))
                && (step != Step.INSTALL || (OtelInstall.SERVICE.equals(rs.getString("service_name"))
                        && OtelInstall.ROLE.equals(rs.getString("service_role_name"))
                        && rs.getInt("role_type") == CommandType.INSTALL_SERVICE.getValue()
                        && rs.getInt("service_type") == CommandType.INSTALL_SERVICE.getValue()))
                && ordinary(rs.getObject("role_type", Integer.class)) && ordinary(rs.getObject("service_type", Integer.class))
                && validState(rs.getInt("role_state"), completed) && validState(rs.getInt("service_state"), completed);
        return new ConfigurationEvidence(rs.getString("host_command_id"), rs.getString("hostname"), rs.getString("command_id"),
                rs.getString("attempt_id"), rs.getString("payload_digest"), rs.getString("status"), matches, rs.getObject("role_group_id", Integer.class),
                rs.getObject("config_id", Integer.class), rs.getObject("instance_id", Integer.class));
    }
}
