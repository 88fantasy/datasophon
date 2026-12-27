package com.datasophon.api.master.recovery;

import com.datasophon.api.master.recovery.CommandJournal.Node;
import com.datasophon.common.enums.CommandType;
import com.datasophon.dao.enums.CommandState;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;

import org.springframework.jdbc.core.JdbcTemplate;

/** The Worker checks the two IDs and digest. Bind them to the current business target as well.
 * Compare in Java so a case-insensitive database collation cannot broaden that target. */
record ConfigurationEvidence(String hostId, String hostname, String id, String attempt, String digest, String status, boolean matches) {
    private static final String QUERY = """
            SELECT s.host_command_id, s.command_id, s.attempt_id, s.payload_digest, h.hostname,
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
            WHERE s.node_id=? AND s.step_type='CONFIGURE' AND s.state=?
            ORDER BY s.evidence_time, s.host_command_id
            """;

    static List<ConfigurationEvidence> pending(JdbcTemplate jdbc, Node node, boolean lock) {
        return jdbc.query(QUERY + " LIMIT 1" + (lock ? " FOR UPDATE" : ""),
                (rs, i) -> read(rs, node, false), node.serviceCommandId(), node.nodeId(), "RUNNING");
    }

    static boolean confirmed(JdbcTemplate jdbc, Node node) {
        return jdbc.query(QUERY + " FOR UPDATE", (rs, i) -> read(rs, node, true),
                node.serviceCommandId(), node.nodeId(), "SUCCESS").stream()
                .allMatch(row -> row.matches() && "SUCCEEDED".equals(row.status()));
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

    private static ConfigurationEvidence read(ResultSet rs, Node node, boolean completed) throws SQLException {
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
                && "CONFIGURE_SERVICE_ROLE".equals(rs.getString("operation_type"))
                && ordinary(rs.getObject("role_type", Integer.class)) && ordinary(rs.getObject("service_type", Integer.class))
                && validState(rs.getInt("role_state"), completed) && validState(rs.getInt("service_state"), completed);
        return new ConfigurationEvidence(rs.getString("host_command_id"), rs.getString("hostname"), rs.getString("command_id"),
                rs.getString("attempt_id"), rs.getString("payload_digest"), rs.getString("status"), matches);
    }
}
