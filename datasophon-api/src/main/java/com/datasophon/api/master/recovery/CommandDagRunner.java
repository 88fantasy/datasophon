package com.datasophon.api.master.recovery;

import static com.datasophon.api.master.recovery.CommandOwnership.roles;

import com.datasophon.api.dag.model.NodeDefinition;
import com.datasophon.api.grpc.WorkerRegistry;
import com.datasophon.api.hook.ServiceHookDispatcher;
import com.datasophon.api.master.recovery.CommandJournal.Node;
import com.datasophon.api.master.recovery.CommandJournal.Plan;
import com.datasophon.api.master.recovery.CommandJournal.Reason;
import com.datasophon.api.master.recovery.CommandJournal.Required;
import com.datasophon.api.master.recovery.CommandJournal.Step;
import com.datasophon.api.master.strategy.ServiceLifecycleStrategy;
import com.datasophon.api.master.strategy.ServiceRoleExecutor;
import com.datasophon.api.master.strategy.ServiceRoleExecutor.RestartPlan;
import com.datasophon.api.master.strategy.StatefulFullStopUpgradeStrategy;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.security.ImportedClusterWriteGuard;
import com.datasophon.api.service.dag.DAGService;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore.ExecutionLockException;
import com.datasophon.common.cache.CacheUtils;
import com.datasophon.common.command.OtelInstall;
import com.datasophon.common.command.OtelRestart;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.enums.HookType;
import com.datasophon.common.enums.ServiceRoleType;
import com.datasophon.common.model.ServiceNode;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.utils.JacksonUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.Assert;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/** One claim path for normal execution, manual checks and startup recovery. */
@Service
@Slf4j
@RequiredArgsConstructor
public class CommandDagRunner {
    private final CommandJournal journal;
    private final DAGService dags;
    private final ServiceRoleExecutor executor;
    private final List<ServiceLifecycleStrategy> strategies;
    private final ServiceUpgradeAttemptStore upgrades;
    private final ServiceHookDispatcher hooks;
    private final WorkerRegistry registry;
    private final ImportedClusterWriteGuard writeGuard;
    private final WorkerCallAdapter client;
    private int readyTimeoutMs = 15_000;
    private int readyPollMs = 200;

    @Autowired
    void configureRestartReadiness(@Value("${datasophon.command.restart.ready-timeout-ms:15000}") int timeoutMs,
                                   @Value("${datasophon.command.restart.ready-poll-ms:200}") int pollMs) {
        Assert.isTrue(timeoutMs >= 0, "datasophon.command.restart.ready-timeout-ms must be non-negative");
        Assert.isTrue(pollMs > 0, "datasophon.command.restart.ready-poll-ms must be positive");
        readyTimeoutMs = timeoutMs;
        readyPollMs = pollMs;
    }

    private boolean protectedOperation(ServiceNode service) {
        if (service.getCommandType() == CommandType.UPGRADE_SERVICE
                || roles(service).stream().anyMatch(r -> r.getUpgradeId() != null || r.getCommandType() == CommandType.UPGRADE_SERVICE)
                || upgrades.findByCommandId(service.getCommandId()) != null) {
            return true;
        }
        var role = restartRole(service);
        if (role == null) {
            return strategies.stream().anyMatch(s -> s.supports(service));
        }
        // Only the pinned ordinary restart takes over the policy guard and its instance lock.
        Integer instanceId = role.getServiceInstanceId();
        return instanceId == null || upgrades.findActive(instanceId) != null
                || strategies.stream().anyMatch(s -> !(s instanceof StatefulFullStopUpgradeStrategy) && s.supports(service));
    }

    public boolean start(String dagId, boolean restart) {
        if (journal.enrolled(dagId)) {
            return true;
        }
        if (restart) {
            return false;
        }
        List<Plan> plans = new ArrayList<>();
        for (NodeDefinition definition : dags.getNodesByDagId(dagId, true)) {
            ServiceNode service = parse(definition);
            List<ServiceRoleInfo> roles = roles(service);
            // The existing strategy retains ownership of the whole graph, including cancellation, in mixed DAGs.
            if (roles.isEmpty() || protectedOperation(service)) {
                return false;
            }
            List<Required> steps = new ArrayList<>();
            for (ServiceRoleInfo role : roles) {
                Integer group = role.getCommandType() == CommandType.INSTALL_SERVICE
                        ? (Integer) CacheUtils.get("UseRoleGroup_" + role.getServiceInstanceId())
                        : null;
                steps.add(new Required(role.getHostCommandId(), Step.ROLE_RESULT, group, null));
            }
            if (service.getCommandType() == CommandType.INSTALL_SERVICE) {
                steps.add(new Required(service.getCommandId(), Step.POST_INSTALL, null, null));
            }
            plans.add(new Plan(definition.getId(), service.getCommandId(), steps));
        }
        if (journal.open(dagId, plans)) {
            drain(dagId, false);
        }
        return true;
    }

    private static ServiceNode parse(NodeDefinition definition) {
        return JacksonUtils.read((String) definition.getNodeConfig(), ServiceNode.class);
    }

    void drain(String dagId, boolean recovery) {
        boolean advanced;
        do {
            advanced = false;
            for (Node node : journal.ready(dagId)) {
                ServiceNode service = parse(dags.getNodeById(node.nodeId()));
                if (!node.serviceCommandId().equals(service.getCommandId()) || protectedOperation(service)
                        || roles(service).stream().anyMatch(role -> !Objects.equals(role.getClusterId(), node.clusterId()))) {
                    journal.deferReady(node, Reason.EVIDENCE_CONFLICT);
                    continue;
                }
                if (recovery) {
                    writeGuard.requireWritable(node.clusterId(), "恢复任务");
                    if (roles(service).stream().anyMatch(role -> registry.getEndpoint(role.getHostname())
                            .filter(ep -> !ep.isPrewarmed() && ep.getClusterId() == node.clusterId()).isEmpty())) {
                        journal.deferReady(node, Reason.WORKER_NOT_REGISTERED);
                        continue;
                    }
                }
                if (!journal.claim(node)) {
                    continue;
                }
                advanced = true;
                if (restartRole(service) != null) {
                    executeRestart(node, null, Step.STOP);
                    continue;
                }
                var role = pilot(service);
                var evidence = role == null ? null : new InstallEvidence(journal, node, service, role, client, registry, upgrades, false);
                if (!execute(node, service, evidence)) {
                    return;
                }
            }
        } while (advanced);
    }

    private static ServiceRoleInfo restartRole(ServiceNode service) {
        var type = service.getCommandType();
        var roles = roles(service);
        if ((type != CommandType.RESTART_SERVICE && type != CommandType.RESTART_WITH_CONFIG)
                || !OtelInstall.SERVICE.equals(service.getServiceName()) || roles.size() != 1
                || (service.getServiceHooks() != null && !service.getServiceHooks().isEmpty())) {
            return null;
        }
        var role = roles.getFirst();
        var arch = role.getArchInfoMap() == null ? null : role.getArchInfoMap().get("x86_64");
        return arch != null && OtelInstall.PACKAGE.equals(arch.getPackageName()) && OtelInstall.DIRECTORY.equals(arch.getDecompressPackageName())
                && role.getCommandType() == type && role.getRoleType() == ServiceRoleType.WORKER && OtelInstall.ROLE.equals(role.getName())
                && OtelInstall.SERVICE.equals(role.getParentName()) && role.getUpgradeId() == null ? role : null;
    }

    private ServiceRoleInfo currentRestart(Node node) {
        var service = parse(dags.getNodeById(node.nodeId()));
        var role = restartRole(service);
        if (role == null || !node.serviceCommandId().equals(service.getCommandId()) || !Objects.equals(node.clusterId(), role.getClusterId())
                || role.getServiceInstanceId() == null || !OtelInstall.hasControlHook(role.getHooks()) || !Boolean.TRUE.equals(role.getCreateDecompressDir())
                || !OtelRestart.runner(role.getStopRunner(), "stop") || !OtelRestart.runner(role.getStartRunner(), "start")
                || !OtelRestart.runner(role.getStatusRunner(), "status") || protectedOperation(service)) {
            throw new CommandSteps.Pending(Reason.RESTART_OWNERSHIP_CONFLICT);
        }
        // Live steps reload before each RPC. A read-only recovery probe precedes the continuation claim.
        if (CommandSteps.isRestartPilot()) {
            upgrades.assertExecutionLockHeld(role.getServiceInstanceId());
        }
        return role;
    }

    RestartEvidence restart(Node node) {
        var role = currentRestart(node);
        RestartPlan plan = executor.prepareRestart(role);
        return new RestartEvidence(journal, node, role, plan, () -> executor.prepareRestart(currentRestart(node)), client, registry, readyTimeoutMs, readyPollMs);
    }

    void executeRestart(Node node, RestartEvidence resumed, Step first) {
        var finished = new AtomicBoolean();
        try {
            writeGuard.requireWritable(node.clusterId(), "执行重启任务");
            var evidence = resumed == null ? restart(node) : resumed;
            Integer instanceId = evidence.role().getServiceInstanceId();
            // Both claim and claimContinuation have committed before acquiring the named lock.
            upgrades.withExecutionLock(instanceId, () -> {
                if (upgrades.findActive(instanceId) != null) {
                    throw new CommandSteps.Pending(Reason.RESTART_OWNERSHIP_CONFLICT);
                }
                upgrades.assertExecutionLockHeld(instanceId);
                if (resumed == null) {
                    evidence.open();
                }
                try {
                    CommandSteps.execute(journal, node, null, evidence, () -> {
                        executor.executeRestart(evidence.role(), first, evidence.plan().configure());
                        evidence.finish(() -> executor.finishRestart(evidence.role()));
                    });
                } catch (RuntimeException failure) {
                    throw failure;
                } catch (Exception failure) {
                    throw new IllegalStateException(failure);
                }
                finished.set(true);
                return null;
            });
        } catch (CommandSteps.Pending pending) {
            journal.pause(node, pending.reason());
        } catch (ExecutionLockException unavailable) {
            if (finished.get()) {
                log.warn("Restart result committed before lock release failed for node {} ({})", node.nodeId(), unavailable.getClass().getSimpleName());
            } else {
                journal.pause(node, Reason.RESTART_OWNERSHIP_CONFLICT);
            }
        } catch (Exception unavailable) {
            log.warn("Restart evidence unavailable for node {} ({})", node.nodeId(), unavailable.getClass().getSimpleName());
            journal.pause(node, Reason.UNCONFIRMED);
        }
    }

    private static ServiceRoleInfo pilot(ServiceNode service) {
        var roles = roles(service);
        if (service.getCommandType() != CommandType.INSTALL_SERVICE || !OtelInstall.SERVICE.equals(service.getServiceName())
                || roles.size() != 1 || (service.getServiceHooks() != null && !service.getServiceHooks().isEmpty())) {
            return null;
        }
        var role = roles.getFirst();
        // Recognise the target independently of the evidence. Missing pins must not select the legacy path.
        var arch = role.getArchInfoMap() == null ? null : role.getArchInfoMap().get("x86_64");
        return role.getCommandType() == CommandType.INSTALL_SERVICE && OtelInstall.ROLE.equals(role.getName())
                && OtelInstall.SERVICE.equals(role.getParentName()) && role.getUpgradeId() == null
                && (role.getExpectedPackageSha256() != null || arch != null && OtelInstall.PACKAGE.equals(arch.getPackageName())) ? role : null;
    }

    InstallEvidence install(Node node, boolean continuation) {
        ServiceNode service = parse(dags.getNodeById(node.nodeId()));
        ServiceRoleInfo role = pilot(service);
        if (role == null || !node.serviceCommandId().equals(service.getCommandId()) || !Objects.equals(node.clusterId(), role.getClusterId())) {
            throw new CommandSteps.Pending(Reason.EVIDENCE_CONFLICT);
        }
        if (protectedOperation(service)) {
            throw new CommandSteps.Pending(Reason.INSTALL_OWNERSHIP_CONFLICT);
        }
        var evidence = new InstallEvidence(journal, node, service, role, client, registry, upgrades, continuation);
        evidence.requireOrdinaryOwner();
        return evidence;
    }

    void resume(InstallEvidence evidence) {
        execute(evidence.node(), evidence.service(), evidence);
    }

    private boolean execute(Node node, ServiceNode service, InstallEvidence evidence) {
        try {
            if (evidence != null) {
                writeGuard.requireWritable(node.clusterId(), "执行安装任务");
                evidence.requireOrdinaryOwner();
            }
            CommandSteps.execute(journal, node, evidence, null, () -> {
                executor.execute(service);
                if (evidence != null) {
                    evidence.requireOrdinaryOwner();
                }
                if (service.getCommandType() == CommandType.INSTALL_SERVICE) {
                    if (evidence == null) {
                        hooks.dispatch(service, HookType.POST_INSTALL);
                    }
                    CommandSteps.completed(service.getCommandId(), Step.POST_INSTALL);
                }
            });
            journal.complete(node);
        } catch (CommandSteps.Pending pending) {
            journal.pause(node, pending.reason());
        } catch (Exception ex) {
            log.warn("Physical node {} stopped ({})", node.nodeId(), ex.getClass().getSimpleName());
            journal.fail(node);
            return false;
        }
        return true;
    }

    void restoreConfiguration(InstallEvidence evidence, ConfigurationEvidence fact) {
        executor.prepareInstallContinuation(evidence.role(), fact.groupId(), fact.configId());
        evidence.requireSnapshot(fact);
    }
}
