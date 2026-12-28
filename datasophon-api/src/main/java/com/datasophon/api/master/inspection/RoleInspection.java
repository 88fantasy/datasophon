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

package com.datasophon.api.master.inspection;

import com.datasophon.api.grpc.RpcCallOutcome;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.ClusterAlertHistoryService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.frame.ServiceDefinitionResolver;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore;
import com.datasophon.common.Constants;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.utils.PkgInstallPathUtils;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.dao.enums.ServiceRoleState;
import com.datasophon.dao.enums.ServiceState;
import com.datasophon.dao.mapper.ClusterServiceRoleInstanceMapper;

import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.slf4j.Logger;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Single writer for generic statusRunner probes. Reserve an order before the RPC, then
 * commit the role and service together. Only a committed, still-current result can change alerts.
 */
public final class RoleInspection {

    private static final long STATUS_CHECK_DEADLINE_SECONDS = 30;

    private final Logger logger;
    private final ServiceDefinitionResolver definitionResolver;
    private final ClusterServiceInstanceService serviceInstanceService;
    private final ServiceUpgradeAttemptStore upgradeAttemptStore;
    private final WorkerCallAdapter workerCalls;
    private final ClusterServiceRoleInstanceMapper roles;
    private final TransactionTemplate transaction;
    private final SurvivalAlerts alerts;

    public RoleInspection(ServiceDefinitionResolver definitionResolver,
                          ClusterServiceInstanceService serviceInstanceService,
                          ServiceUpgradeAttemptStore upgradeAttemptStore,
                          WorkerCallAdapter workerCalls,
                          ClusterServiceRoleInstanceMapper roles,
                          ClusterAlertHistoryService alertHistoryService,
                          PlatformTransactionManager transactionManager,
                          Logger logger) {
        this.logger = logger;
        this.definitionResolver = definitionResolver;
        this.serviceInstanceService = serviceInstanceService;
        this.upgradeAttemptStore = upgradeAttemptStore;
        this.workerCalls = workerCalls;
        this.roles = roles;
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.alerts = new SurvivalAlerts(alertHistoryService);
    }

    private record Probe(long sequence, Integer frameServiceId, List<String> commands) {
    }

    /** Returns the number of accepted observations, including UNKNOWN. No lock spans the RPC. */
    public int inspect(ClusterServiceRoleInstanceEntity role) {
        if (role == null || role.getId() == null || role.getServiceId() == null) {
            return 0;
        }
        Probe probe = transaction.execute(tx -> prepareProbe(role));
        if (probe == null) {
            return 0;
        }
        RpcCallOutcome outcome;
        try {
            outcome = workerCalls.executeCmdOutcome(role.getHostname(), probe.commands(), STATUS_CHECK_DEADLINE_SECONDS);
        } catch (RuntimeException e) {
            logger.warn("Status probe failed for role {}: {}", role.getId(), e.getClass().getSimpleName());
            outcome = null;
        }

        ClusterServiceRoleInstanceEntity observation = RoleObservation.from(outcome).toUpdate(role, probe.sequence());
        int written = transaction.execute(tx -> persistObservation(observation, probe));
        if (written == 0) {
            return 0;
        }
        role.setObservationSeq(probe.sequence());
        role.setLastProbeStatus(observation.getLastProbeStatus());
        role.setLastProbeReason(observation.getLastProbeReason());
        if (observation.getServiceRoleState() != null) {
            role.setServiceRoleState(observation.getServiceRoleState());
            role.setLastReliableTime(observation.getLastReliableTime());
            updateAlertAfterCommit(observation, probe);
        }
        return written;
    }

    private Probe prepareProbe(ClusterServiceRoleInstanceEntity role) {
        ClusterServiceInstanceEntity instance = upgradeAttemptStore.lockServiceInstance(role.getServiceId());
        if (inspectionOwnedByUpgrade(role)) {
            return null;
        }
        ServiceRoleInfo info = definitionResolver.resolveRoleInfoForInstance(instance, role.getServiceRoleName());
        if (info == null || info.getStatusRunner() == null || StringUtils.isBlank(info.getStatusRunner().getProgram())) {
            return null;
        }
        List<String> commands = new ArrayList<>();
        commands.add(PkgInstallPathUtils.getLinkDirName(info) + Constants.SLASH + info.getStatusRunner().getProgram());
        if (info.getStatusRunner().getArgs() != null) {
            commands.addAll(info.getStatusRunner().getArgs());
        }
        // Allocate on the role row, not the manager clock. Concurrent managers and restarts share this order.
        if (roles.reserveProbe(role) != 1) {
            return null;
        }
        return new Probe(roles.probeSequence(role.getId()), instance.getFrameServiceId(), commands);
    }

    private int persistObservation(ClusterServiceRoleInstanceEntity observation, Probe probe) {
        // Admission takes this same row lock before creating the active attempt.
        ClusterServiceInstanceEntity instance = upgradeAttemptStore.lockServiceInstance(observation.getServiceId());
        if (inspectionOwnedByUpgrade(observation) || !Objects.equals(instance.getFrameServiceId(), probe.frameServiceId())) {
            return 0;
        }
        int written = roles.recordObservation(observation);
        if (written == 1 && observation.getServiceRoleState() != null) {
            refreshServiceState(instance, observation.getServiceRoleState());
        }
        return written;
    }

    private void refreshServiceState(ClusterServiceInstanceEntity instance, ServiceRoleState state) {
        ServiceState aggregate = ServiceState.EXISTS_EXCEPTION;
        if (state == ServiceRoleState.RUNNING) {
            Set<Integer> states = roles.serviceRoleStates(instance.getId());
            if (!states.contains(ServiceRoleState.STOP.getValue())) {
                aggregate = states.contains(ServiceRoleState.EXISTS_ALARM.getValue())
                        ? ServiceState.EXISTS_ALARM
                        : ServiceState.RUNNING;
            }
        }
        // Installation owns the transition out of WAIT_INSTALL, as in the service list aggregation.
        if (aggregate == ServiceState.RUNNING && instance.getServiceState() == ServiceState.WAIT_INSTALL) {
            return;
        }
        if (instance.getServiceState() != aggregate) {
            instance.setServiceState(aggregate);
            if (!serviceInstanceService.updateById(instance)) {
                throw new IllegalStateException("Failed to update service state for " + instance.getId());
            }
        }
    }

    /**
     * An upgrade can start during the 30s worker probe. Re-check the active attempt before writing.
     */
    private boolean inspectionOwnedByUpgrade(ClusterServiceRoleInstanceEntity roleInstanceEntity) {
        ServiceUpgradeAttemptEntity active = upgradeAttemptStore.findActive(roleInstanceEntity.getServiceId());
        if (active != null) {
            logger.debug(
                    "服务 {} 实例 {} 存在活动升级尝试 {}，阶段 {}，周期巡检交由升级生命周期负责",
                    roleInstanceEntity.getServiceName(),
                    roleInstanceEntity.getServiceId(),
                    active.getUpgradeId(),
                    active.getPhase());
            return true;
        }
        return false;
    }

    private void updateAlertAfterCommit(ClusterServiceRoleInstanceEntity observation, Probe probe) {
        // The alert service is transactional. A rollback (including a commit failure) must not undo the role or service.
        try {
            transaction.executeWithoutResult(tx -> {
                ClusterServiceInstanceEntity instance = upgradeAttemptStore.lockServiceInstance(observation.getServiceId());
                if (inspectionOwnedByUpgrade(observation) || !Objects.equals(instance.getFrameServiceId(), probe.frameServiceId())) {
                    return;
                }
                ClusterServiceRoleInstanceEntity current = roles.selectById(observation.getId());
                if (current != null && Objects.equals(current.getServiceId(), observation.getServiceId())
                        && Objects.equals(current.getObservationSeq(), probe.sequence())
                        && current.getServiceRoleState() == observation.getServiceRoleState()) {
                    alerts.sync(current);
                }
            });
        } catch (RuntimeException e) {
            logger.warn("Survival alert write failed for role {}, observation {}: {}",
                    observation.getId(), probe.sequence(), e.getClass().getSimpleName());
        }
    }
}
