package com.datasophon.api.master.recovery;

import com.datasophon.api.master.recovery.CommandJournal.Node;
import com.datasophon.api.master.recovery.CommandJournal.Reason;
import com.datasophon.api.service.upgrade.ServiceUpgradeRecoveryService.CommandHint;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.model.ServiceNode;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.utils.JacksonUtils;
import com.datasophon.dao.enums.CommandState;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;

/** A failure can cancel other nodes. Check the unfinished graph before any decision affecting successors. */
final class CommandOwnership {
    record Collision(String nodeId, Reason reason, CommandHint hint) {
        Reason reasonFor(Node node) {
            return nodeId.equals(node.nodeId()) ? reason : Reason.UPGRADE_GRAPH_BLOCKED;
        }
    }

    private final JdbcTemplate jdbc;

    CommandOwnership(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    static List<ServiceRoleInfo> roles(ServiceNode service) {
        return Stream.of(service.getMasterRoles(), service.getWorkerRoles(), service.getClientRoles())
                .filter(Objects::nonNull).flatMap(List::stream).toList();
    }

    Collision observe(Node node) {
        return find(node.dagId(), node.nodeId(), false);
    }

    Collision lockGraph(String dagId) {
        return find(dagId, null, true);
    }

    Collision lockStep(Node node) {
        return find(node.dagId(), node.nodeId(), true);
    }

    // Acquire the same service rows as upgrade admission and use current reads under REPEATABLE READ.
    // The caller locks the DAG first. No named execution lock or Worker call is allowed in this transaction.
    private Collision find(String dagId, String nodeId, boolean lock) {
        String scope = " WHERE j.dag_id=? AND j.phase IN ('WAITING','READY','RUNNING','REVIEW')"
                + (nodeId == null ? "" : " AND j.node_id=?");
        Object[] args = nodeId == null ? new Object[]{dagId} : new Object[]{dagId, nodeId};
        if (lock) {
            jdbc.queryForList("""
                    SELECT i.id FROM t_ddh_cluster_service_instance i
                    JOIN t_ddh_cluster_service_command c ON c.service_instance_id=i.id
                    JOIN t_ddh_command_node j ON j.service_command_id=c.command_id
                    """ + scope + " ORDER BY i.id FOR UPDATE", Integer.class, args);
        }
        String suffix = lock ? " FOR UPDATE" : "";
        Set<String> receipts = new HashSet<>();
        Set<String> protectedSteps = new HashSet<>();
        jdbc.query("""
                SELECT j.node_id,l.command_id,l.upgrade_id,l.owner_command_id,h.command_type,c.command_type AS service_type,b.command_id AS bound
                FROM t_ddh_command_node j
                JOIN t_ddh_command_step s ON s.node_id=j.node_id
                JOIN t_ddh_cluster_service_command c ON c.command_id=j.service_command_id
                LEFT JOIN t_ddh_cluster_service_command_host_command h ON h.host_command_id=s.host_command_id
                LEFT JOIN t_ddh_logical_command l ON l.command_id=s.command_id
                LEFT JOIN t_ddh_logical_command b ON b.host_command_id=s.host_command_id
                    AND (b.upgrade_id IS NOT NULL OR b.owner_command_id IS NOT NULL)
                """ + scope + suffix, (RowCallbackHandler) rs -> {
            String id = rs.getString("node_id");
            if (rs.getString("command_id") != null) {
                receipts.add(id);
            }
            if (rs.getString("bound") != null || rs.getString("upgrade_id") != null || rs.getString("owner_command_id") != null
                    || rs.getInt("command_type") == CommandType.UPGRADE_SERVICE.getValue()
                            && rs.getInt("service_type") != CommandType.UPGRADE_SERVICE.getValue()) {
                protectedSteps.add(id);
            }
        }, args);
        return jdbc.query("""
                SELECT j.node_id,j.service_command_id,j.reason_code,d.cluster_id,n.node_config,n.status AS node_status,
                       c.command_id,c.command_type,c.service_name,c.command_state,i.id AS instance_id,
                       u.upgrade_id,u.phase,u.lock_version,other.upgrade_id AS foreign_owner,stop_owner.upgrade_id AS foreign_stop
                FROM t_ddh_command_node j
                JOIN t_ddh_dag_definition_entity d ON d.id=j.dag_id
                LEFT JOIN t_ddh_node_definition_entity n ON n.dag_id=d.id AND n.id=j.node_id
                LEFT JOIN t_ddh_cluster_service_command c ON c.command_id=j.service_command_id AND c.cluster_id=d.cluster_id
                LEFT JOIN t_ddh_cluster_service_instance i ON i.id=c.service_instance_id AND i.cluster_id=d.cluster_id AND i.service_name=c.service_name
                LEFT JOIN t_ddh_service_upgrade_attempt u ON u.service_instance_id=c.service_instance_id
                    AND (u.active_service_instance_id=c.service_instance_id OR u.command_id=j.service_command_id
                         OR u.operator_stop_command_id=j.service_command_id OR u.recovery_command_id=j.service_command_id)
                LEFT JOIN t_ddh_service_upgrade_attempt other ON other.command_id=j.service_command_id AND other.service_instance_id<>c.service_instance_id
                LEFT JOIN t_ddh_service_upgrade_attempt stop_owner ON stop_owner.operator_stop_command_id=j.service_command_id AND stop_owner.service_instance_id<>c.service_instance_id
                """ + scope + " ORDER BY j.node_id,u.id" + suffix, (rs, row) -> {
            String id = rs.getString("node_id");
            return collision(rs, id, receipts.contains(id), protectedSteps.contains(id));
        }, args).stream().filter(Objects::nonNull).findFirst().orElse(null);
    }

    private static Collision collision(ResultSet rs, String node, boolean receipt, boolean protectedStep) throws SQLException {
        String command = rs.getString("service_command_id");
        Integer instance = rs.getObject("instance_id", Integer.class);
        Integer type = rs.getObject("command_type", Integer.class);
        int cluster = rs.getInt("cluster_id");
        String upgrade = rs.getString("upgrade_id");
        if (instance == null || type == null || !command.equals(rs.getString("command_id"))) {
            return new Collision(node, Reason.UPGRADE_CONFLICT, null);
        }
        String serviceName = rs.getString("service_name");
        boolean invalid = rs.getString("foreign_owner") != null || rs.getString("foreign_stop") != null
                || !matches(rs.getString("node_config"), command, serviceName, cluster, instance, type, upgrade);
        if (upgrade != null) {
            // #54 dispatch never runs inside CommandSteps. Its authority cannot come from an ordinary receipt.
            boolean conflict = invalid || receipt || protectedStep;
            var hint = new CommandHint(cluster, instance, serviceName, command, type, upgrade,
                    rs.getString("phase"), rs.getInt("lock_version"), conflict);
            return new Collision(node, conflict ? Reason.UPGRADE_CONFLICT : Reason.UPGRADE_REVIEW, hint);
        }
        if (invalid || type == CommandType.UPGRADE_SERVICE.getValue()) {
            return new Collision(node, Reason.UPGRADE_CONFLICT, null);
        }
        String code = rs.getString("reason_code");
        if (Reason.UPGRADE_GRAPH_BLOCKED.name().equals(code)) {
            return new Collision(node, Reason.UPGRADE_GRAPH_BLOCKED, null);
        }
        if (code != null && code.startsWith("UPGRADE_")) {
            // Release of an instance does not authorize replay of a quarantined command.
            return new Collision(node, Reason.UPGRADE_STALE, null);
        }
        Integer state = rs.getObject("command_state", Integer.class);
        if (protectedStep || state == null || state == CommandState.CANCEL.getValue()
                || ("PENDING".equals(rs.getString("node_status")) && state != CommandState.WAIT.getValue() && state != CommandState.RUNNING.getValue())) {
            return new Collision(node, Reason.EVIDENCE_CONFLICT, null);
        }
        return null;
    }

    private static boolean matches(String json, String command, String serviceName, int cluster, int instance, int type, String upgrade) {
        try {
            var service = JacksonUtils.read(json, ServiceNode.class);
            if (service == null || !command.equals(service.getCommandId()) || !Objects.equals(serviceName, service.getServiceName()) || service.getCommandType() == null
                    || service.getCommandType().getValue() != type) {
                return false;
            }
            var roles = roles(service);
            return !roles.isEmpty() && roles.stream().allMatch(role -> Objects.equals(role.getClusterId(), cluster) && Objects.equals(role.getServiceInstanceId(), instance)
                    && (role.getUpgradeId() == null || role.getUpgradeId().equals(upgrade))
                    && (role.getCommandType() != CommandType.UPGRADE_SERVICE || type == CommandType.UPGRADE_SERVICE.getValue()));
        } catch (RuntimeException malformed) {
            return false;
        }
    }
}
