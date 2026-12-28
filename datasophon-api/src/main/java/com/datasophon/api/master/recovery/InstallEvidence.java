package com.datasophon.api.master.recovery;

import static com.datasophon.api.master.recovery.CommandSteps.Pending;

import com.datasophon.api.grpc.WorkerRegistry;
import com.datasophon.api.master.handler.service.ServiceUpgradeHandler;
import com.datasophon.api.master.recovery.CommandJournal.Node;
import com.datasophon.api.master.recovery.CommandJournal.Reason;
import com.datasophon.api.master.recovery.CommandJournal.Step;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore;
import com.datasophon.common.command.OtelInstall;
import com.datasophon.common.model.ServiceNode;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.utils.ConfigurationPayloadDigest;
import com.datasophon.common.utils.JacksonUtils;
import com.datasophon.common.utils.Sha256Utils;
import com.datasophon.grpc.api.CommandReceiptReply;
import com.datasophon.grpc.api.InstallInspectionReply;
import com.datasophon.grpc.api.InstallInspectionRequest;

import java.util.List;
import java.util.Objects;

import io.grpc.Status;

/** One ordinary role. The same read-only checks guard a live response and a recovered response. */
record InstallEvidence(CommandJournal journal, Node node, ServiceNode service, ServiceRoleInfo role,
                       WorkerCallAdapter client, WorkerRegistry registry, ServiceUpgradeAttemptStore upgrades, boolean continuation) {

    void requireSnapshot(ConfigurationEvidence fact) {
        try {
            var command = new ServiceUpgradeHandler().snapshotInstall(role);
            if (!fact.digest().equals(ConfigurationPayloadDigest.sha256(JacksonUtils.write(command), "[]"))) {
                throw new Pending(Reason.INSTALL_CONFIG_CHANGED);
            }
        } catch (Pending pending) {
            throw pending;
        } catch (Exception missing) {
            throw new Pending(Reason.CONFIG_MISSING);
        }
    }

    void requireOrdinaryOwner() {
        if (role.getServiceInstanceId() == null || !Sha256Utils.isValidHex(role.getExpectedPackageSha256()) || !OtelInstall.hasControlHook(role.getHooks())) {
            throw new Pending(Reason.UNCONFIRMED);
        }
        if (upgrades.findActive(role.getServiceInstanceId()) != null || upgrades.findByCommandId(node.serviceCommandId()) != null) {
            throw new Pending(Reason.INSTALL_OWNERSHIP_CONFLICT);
        }
    }

    /** Probe outside the transaction and revalidate these exact observations under the step completion lock. */
    Runnable verifyLive(Step step, boolean success) {
        boolean configured = step == Step.CONFIGURE;
        var facts = ConfigurationEvidence.forStep(journal.jdbc, node, Step.INSTALL, configured, false);
        if (facts.size() != 1 || (success && !facts.getFirst().succeeded())) {
            throw new Pending(Reason.EVIDENCE_CONFLICT);
        }
        var fact = facts.getFirst();
        requireSnapshot(fact);
        var config = configured ? configuration(false) : null;
        inspect(fact, config);
        if (!success) {
            throw new Pending(Reason.EVIDENCE_CONFLICT);
        }
        return () -> {
            requireOrdinaryOwner();
            if (!ConfigurationEvidence.forStep(journal.jdbc, node, Step.INSTALL, configured, true).equals(facts)
                    || configured && !ConfigurationEvidence.forStep(journal.jdbc, node, Step.CONFIGURE, false, true).equals(List.of(config))) {
                throw new Pending(Reason.EVIDENCE_CONFLICT);
            }
        };
    }

    ConfigurationEvidence configuration(boolean completed) {
        var configs = ConfigurationEvidence.forStep(journal.jdbc, node, Step.CONFIGURE, completed, false);
        if (configs.isEmpty()) {
            throw new Pending(Reason.STEP_UNCONFIRMED);
        }
        if (configs.size() != 1 || !configs.getFirst().succeeded()) {
            throw new Pending(Reason.INSTALL_CONFIG_CHANGED);
        }
        return configs.getFirst();
    }

    void inspect(ConfigurationEvidence fact, ConfigurationEvidence configuration) {
        if (!fact.matches() || fact.configId() == null || fact.groupId() == null || !Objects.equals(fact.instanceId(), role.getServiceInstanceId())
                || !Objects.equals(fact.hostId(), role.getHostCommandId()) || !Objects.equals(fact.hostname(), role.getHostname())
                || !Sha256Utils.isValidHex(fact.digest())) {
            throw new Pending(Reason.EVIDENCE_CONFLICT);
        }
        var endpoint = registry.getEndpoint(fact.hostname()).orElse(null);
        if (endpoint == null || endpoint.isPrewarmed()) {
            throw new Pending(Reason.WORKER_NOT_REGISTERED);
        }
        if (endpoint.getClusterId() != node.clusterId()) {
            throw new Pending(Reason.EVIDENCE_CONFLICT);
        }
        var builder = InstallInspectionRequest.newBuilder().setInstall(fact.identity());
        if (configuration != null) {
            if (!fact.hostId().equals(configuration.hostId()) || !Objects.equals(fact.groupId(), configuration.groupId())
                    || !Objects.equals(fact.configId(), configuration.configId())) {
                throw new Pending(Reason.INSTALL_CONFIG_CHANGED);
            }
            builder.setConfiguration(configuration.identity());
        }
        var request = builder.build();
        InstallInspectionReply reply;
        try {
            reply = client.inspectRoleInstall(fact.hostname(), request);
        } catch (RuntimeException failure) {
            throw new Pending(switch (Status.fromThrowable(failure).getCode()) {
                case UNIMPLEMENTED -> Reason.UNSUPPORTED;
                case DEADLINE_EXCEEDED -> Reason.TIMEOUT;
                default -> Reason.UNCONFIRMED;
            });
        }
        if (registry.getEndpoint(fact.hostname()).orElse(null) != endpoint) {
            throw new Pending(Reason.EVIDENCE_CONFLICT);
        }
        if (reply == null || !reply.hasIdentity() || !reply.hasReceipt()) {
            throw new Pending(Reason.UNCONFIRMED);
        }
        var receipt = reply.getReceipt();
        if (!request.equals(reply.getIdentity()) || receipt.hasSucceeded() != (receipt.getStatus() == CommandReceiptReply.Status.COMPLETED)) {
            throw new Pending(Reason.EVIDENCE_CONFLICT);
        }
        if (!receipt.hasSucceeded()) {
            throw new Pending(switch (receipt.getStatus()) {
                case NOT_FOUND -> Reason.NOT_FOUND;
                case RUNNING -> Reason.RUNNING;
                case UNSUPPORTED -> Reason.UNSUPPORTED;
                default -> Reason.UNCONFIRMED;
            });
        }
        if (!reply.hasFilesMatch() || !reply.hasPostInstallSucceeded() || !Sha256Utils.isValidHex(reply.getPackageSha256())) {
            throw new Pending(Reason.UNCONFIRMED);
        }
        if (!Sha256Utils.constantTimeEquals(role.getExpectedPackageSha256(), reply.getPackageSha256())) {
            throw new Pending(Reason.INSTALL_DIGEST_MISMATCH);
        }
        if (!OtelInstall.DIRECTORY.equals(reply.getInstallDirectory()) || !reply.getFilesMatch()) {
            throw new Pending(Reason.INSTALL_INCOMPLETE);
        }
        if (!OtelInstall.DIRECTORY.equals(reply.getLinkTarget())) {
            throw new Pending(Reason.INSTALL_LINK_MISMATCH);
        }
        if (!reply.getPostInstallSucceeded()) {
            throw new Pending(Reason.POST_INSTALL_FAILED);
        }
        if (!receipt.getSucceeded() || "FAILED".equals(fact.status()) || request.hasConfiguration() != reply.hasConfigurationMatches()) {
            throw new Pending(Reason.EVIDENCE_CONFLICT);
        }
        if (configuration != null && !reply.getConfigurationMatches()) {
            throw new Pending(Reason.INSTALL_CONFIG_CHANGED);
        }
    }

    /** Caller holds the DAG and node locks. Only the initial, untouched suffix is eligible. */
    Reason claim(ConfigurationEvidence fact) {
        if (!ConfigurationEvidence.forStep(journal.jdbc, node, Step.INSTALL, false, true).equals(List.of(fact))) {
            return Reason.EVIDENCE_CONFLICT;
        }
        if (journal.jdbc.queryForList("""
                SELECT j.node_id FROM t_ddh_command_node j WHERE j.node_id=? AND j.required_steps=3
                AND (SELECT COUNT(*) FROM t_ddh_command_step WHERE node_id=j.node_id)=3
                AND EXISTS (SELECT 1 FROM t_ddh_command_step WHERE node_id=j.node_id AND step_type='ROLE_RESULT'
                  AND host_command_id=? AND state='WAITING' AND role_group_id=? AND config_id=? AND command_id IS NULL AND attempt_id IS NULL)
                AND EXISTS (SELECT 1 FROM t_ddh_command_step WHERE node_id=j.node_id AND step_type='POST_INSTALL'
                  AND host_command_id=j.service_command_id AND state='WAITING' AND command_id IS NULL AND attempt_id IS NULL)
                AND NOT EXISTS (SELECT 1 FROM t_ddh_logical_command WHERE host_command_id=? AND operation_type='CONFIGURE_SERVICE_ROLE')
                """, node.nodeId(), fact.hostId(), fact.groupId(), fact.configId(), fact.hostId()).isEmpty()) {
            return Reason.STEP_UNCONFIRMED;
        }
        CommandReconciliation.confirm(journal, node, fact, Step.INSTALL, true);
        return null;
    }
}
