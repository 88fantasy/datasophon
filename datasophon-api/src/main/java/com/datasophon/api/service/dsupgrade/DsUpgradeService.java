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

package com.datasophon.api.service.dsupgrade;

import com.datasophon.api.dto.dsupgrade.DsUpgradePrepareRequest;
import com.datasophon.api.dto.dsupgrade.DsUpgradeReconcileResponse;
import com.datasophon.api.dto.dsupgrade.DsUpgradeReconcileResponse.Check;
import com.datasophon.api.dto.dsupgrade.DsUpgradeStatusResponse;
import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.load.GlobalVariables;
import com.datasophon.api.master.handler.service.ServiceStatusHandler;
import com.datasophon.api.master.transport.DsCommandDispatchContext;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.ClusterInfoService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.service.ClusterServiceRoleInstanceWebuisService;
import com.datasophon.api.service.FrameServiceRoleService;
import com.datasophon.api.service.FrameServiceService;
import com.datasophon.api.service.host.ClusterHostService;
import com.datasophon.api.utils.ServiceCommandUtils;
import com.datasophon.api.utils.ServiceConfigUtils;
import com.datasophon.api.utils.ServiceLifecycleUtils;
import com.datasophon.api.utils.ServicePkgNameUtils;
import com.datasophon.common.Constants;
import com.datasophon.common.command.ServiceRoleResource;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.model.ArchInfo;
import com.datasophon.common.model.DsCommandIdentity;
import com.datasophon.common.model.DsSchemaUpgradePolicy;
import com.datasophon.common.model.Generators;
import com.datasophon.common.model.ServiceConfig;
import com.datasophon.common.model.ServiceInfo;
import com.datasophon.common.model.ServiceNode;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.common.utils.PkgInstallPathUtils;
import com.datasophon.common.utils.PlaceholderUtils;
import com.datasophon.dao.entity.ClusterHostDO;
import com.datasophon.dao.entity.ClusterInfoEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceRoleGroupConfig;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceWebuis;
import com.datasophon.dao.entity.DsUpgradeAttemptEntity;
import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.dao.entity.FrameServiceRoleEntity;
import com.datasophon.dao.enums.ClusterArchType;
import com.datasophon.dao.enums.ServiceRoleState;
import com.datasophon.grpc.api.DsNodeKind;
import com.datasophon.grpc.api.DsUpgradeOperation;
import com.datasophon.grpc.api.DsUpgradeReply;
import com.datasophon.grpc.api.DsUpgradeRequest;
import com.datasophon.grpc.api.DsUpgradeResult;

import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.TreeSet;

import org.springframework.stereotype.Service;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONException;
import com.alibaba.fastjson2.JSONObject;

import cn.hutool.core.util.IdUtil;
import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class DsUpgradeService {

    private static final String DS_SERVICE_NAME = "DS";
    private static final String MASTER_ROLE_NAME = "MasterServer";

    private final DsUpgradeAttemptStore attempts;
    private final ClusterServiceInstanceService serviceInstances;
    private final ClusterServiceRoleInstanceService roleInstances;
    private final ClusterInfoService clusters;
    private final FrameServiceService frameServices;
    private final FrameServiceRoleService frameServiceRoles;
    private final ClusterHostService hosts;
    private final WorkerCallAdapter workerCalls;
    private final ClusterServiceRoleInstanceWebuisService roleWebuis;

    public DsUpgradeStatusResponse prepare(Integer clusterId, DsUpgradePrepareRequest request, String username) {
        if (request == null || request.getServiceInstanceId() == null || request.getTargetFrameServiceId() == null
                || !Boolean.TRUE.equals(request.getSchedulingDrained())
                || !Boolean.TRUE.equals(request.getBackupRecoverabilityConfirmed())
                || StringUtils.isBlank(request.getBackupReference()) || StringUtils.isBlank(username)) {
            throw new BusinessException("升级前必须确认调度已排空、备份可恢复，并提供备份引用");
        }

        ClusterServiceInstanceEntity instance = serviceInstances.getById(request.getServiceInstanceId());
        if (instance == null || !Objects.equals(instance.getClusterId(), clusterId)
                || !isDs(instance.getServiceName())) {
            throw new BusinessException("DS 服务实例不存在或不属于指定集群");
        }
        if (instance.getFrameServiceId() == null) {
            throw new BusinessException("DS 服务实例缺少当前版本定义，不能推断旧程序目录");
        }

        ClusterInfoEntity cluster = requirePhysicalCluster(clusterId);
        FrameServiceEntity source = frameServices.getById(instance.getFrameServiceId());
        FrameServiceEntity target = frameServices.getById(request.getTargetFrameServiceId());
        validateDefinitions(cluster, source, target);

        ServiceInfo sourceInfo = parseServiceInfo(source);
        ServiceInfo targetInfo = parseServiceInfo(target);
        DsSchemaUpgradePolicy policy = targetInfo.getSchemaUpgrade();
        String sourceVersion = sourceInfo.getVersion();
        String targetVersion = targetInfo.getVersion();
        validateDdlDigests(source, target);

        List<ClusterServiceRoleInstanceEntity> installedRoles = roleInstances
                .getServiceRoleInstanceListByServiceId(instance.getId());
        if (installedRoles == null || installedRoles.isEmpty()) {
            throw new BusinessException("DS 服务实例没有可核对的已安装角色");
        }

        Map<String, FrameServiceRoleEntity> oldRoleDefinitions = roleDefinitions(source.getId());
        List<Map<String, Object>> oldRoleSnapshot = new ArrayList<>();
        ClusterServiceRoleInstanceEntity master = installedRoles.stream()
                .filter(role -> MASTER_ROLE_NAME.equalsIgnoreCase(role.getServiceRoleName()))
                .filter(role -> StringUtils.isNotBlank(role.getHostname()))
                .min(Comparator.comparing(ClusterServiceRoleInstanceEntity::getHostname))
                .orElseThrow(() -> new BusinessException("DS 服务实例没有已安装的 MasterServer"));

        String currentInstallDir = null;
        String targetInstallDir = null;
        String stableLink = null;
        for (ClusterServiceRoleInstanceEntity installedRole : installedRoles) {
            ServiceRoleInfo oldRole = sourceRoleInfo(source, oldRoleDefinitions, installedRole, clusterId, instance.getId());
            PackageRef sourcePackage = packageFor(source, oldRole, installedRole.getHostname());
            oldRoleSnapshot.add(roleIdentity(installedRole, PkgInstallPathUtils.getInstallHomeName(sourcePackage)));
            if (installedRole.getId().equals(master.getId())) {
                PackageRef targetPackage = packageFor(target, oldRole, installedRole.getHostname());
                currentInstallDir = PkgInstallPathUtils.getInstallHomeName(sourcePackage);
                targetInstallDir = PkgInstallPathUtils.getInstallHomeName(targetPackage);
                stableLink = PkgInstallPathUtils.getLinkDirName(targetPackage);
            }
        }

        if (StringUtils.isBlank(currentInstallDir) || StringUtils.isBlank(targetInstallDir)
                || StringUtils.isBlank(stableLink)) {
            throw new BusinessException("无法按 MasterServer 主机架构解析 DS 当前或目标安装目录");
        }
        DsVersionPolicy.validate(sourceVersion, targetVersion, policy);

        String upgradeId = IdUtil.fastSimpleUUID();
        DsUpgradeRequest inspect = DsUpgradeRequest.newBuilder()
                .setOperation(DsUpgradeOperation.INSPECT_SCHEMA)
                .setUpgradeId(upgradeId)
                .setClusterId(clusterId)
                .setServiceInstanceId(instance.getId())
                .setCurrentInstallDir(currentInstallDir)
                .setSourceProgramVersion(sourceVersion)
                .build();
        DsUpgradeReply reply = workerCalls.executeDsUpgrade(master.getHostname(), inspect, 60);
        requireSchemaReadback(reply, upgradeId);
        if (!sourceVersion.equals(reply.getSchemaVersion())) {
            throw new BusinessException("DS 实际 Schema 版本与当前安装定义不一致，拒绝开工");
        }
        DsVersionPolicy.validate(reply.getSchemaVersion(), targetVersion, policy);

        Date preparedAt = new Date();
        JSONObject snapshot = new JSONObject();
        snapshot.put("source", oldRoleSnapshot);
        snapshot.put("target", List.of());
        JSONObject receipt = schemaReceipt("INSPECT_SCHEMA", reply, preparedAt);
        JSONObject event = new JSONObject();
        event.put("operation", "INSPECT_SCHEMA");
        event.put("result", reply.getResult().name());
        event.put("schemaVersion", reply.getSchemaVersion());
        event.put("schemaFingerprint", reply.getSchemaFingerprint());
        event.put("recordedAt", preparedAt);

        DsUpgradeAttemptEntity attempt = new DsUpgradeAttemptEntity();
        attempt.setUpgradeId(upgradeId);
        attempt.setClusterId(clusterId);
        attempt.setServiceInstanceId(instance.getId());
        attempt.setServiceName(instance.getServiceName());
        attempt.setOperationKind("UPGRADE");
        attempt.setSourceFrameServiceId(source.getId());
        attempt.setSourceDdlMd5(source.getServiceJsonMd5());
        attempt.setTargetFrameServiceId(target.getId());
        attempt.setSourceProgramVersion(sourceVersion);
        attempt.setSourceSchemaVersion(reply.getSchemaVersion());
        attempt.setObservedSchemaVersion(reply.getSchemaVersion());
        attempt.setTargetProgramVersion(targetVersion);
        attempt.setTargetDdlMd5(target.getServiceJsonMd5());
        attempt.setTargetPackageSha256(policy.getPackageSha256());
        attempt.setCurrentInstallDir(currentInstallDir);
        attempt.setTargetInstallDir(targetInstallDir);
        attempt.setStableLink(stableLink);
        attempt.setSchemaFingerprint(reply.getSchemaFingerprint());
        attempt.setBackupReference(request.getBackupReference().trim());
        attempt.setBackupRecoverabilityConfirmed(true);
        attempt.setBackupConfirmedBy(username.trim());
        attempt.setBackupConfirmedTime(preparedAt);
        attempt.setDrainConfirmed(true);
        attempt.setPreparedBy(username);
        attempt.setPreparedTime(preparedAt);
        attempt.setLastOperation("INSPECT_SCHEMA");
        attempt.setLastResult(reply.getResult().name());
        attempt.setLastReceiptJson(JSON.toJSONString(receipt));
        attempt.setRoleSnapshotJson(JSON.toJSONString(snapshot));
        attempt.setNodeStateJson("{}");
        attempt.setOperationHistoryJson(JSON.toJSONString(List.of(event)));
        return DsUpgradeStatusResponse.from(attempts.createAfterAdmission(attempt));
    }

    public DsUpgradeStatusResponse current(Integer clusterId, Integer serviceInstanceId) {
        ClusterServiceInstanceEntity instance = serviceInstances.getById(serviceInstanceId);
        if (instance == null || !Objects.equals(instance.getClusterId(), clusterId)
                || !isDs(instance.getServiceName())) {
            throw new BusinessException("DS 服务实例不存在或不属于指定集群");
        }
        requirePhysicalCluster(clusterId);
        DsUpgradeAttemptEntity attempt = attempts.findCurrentByInstance(clusterId, serviceInstanceId);
        return attempt == null ? null : DsUpgradeStatusResponse.from(attempt);
    }

    public DsUpgradeStatusResponse status(Integer clusterId, String upgradeId) {
        DsUpgradeAttemptEntity attempt = requireAttempt(upgradeId);
        if (!Objects.equals(attempt.getClusterId(), clusterId)) {
            throw new BusinessException("DS 升级尝试不属于指定集群");
        }
        return DsUpgradeStatusResponse.from(attempt);
    }

    public DsUpgradeStatusResponse cancel(Integer clusterId, String upgradeId, String username) {
        DsUpgradeAttemptEntity attempt = requireRecoveryAttempt(clusterId, upgradeId, "UPGRADE", username);
        return attempts.withRollbackExecutionLock(attempt.getServiceInstanceId(), () -> DsUpgradeStatusResponse.from(
                attempts.cancelPrepared(clusterId, attempt.getServiceInstanceId(), upgradeId, username.trim())));
    }

    public DsUpgradeStatusResponse closeFailedInstall(Integer clusterId, String upgradeId, Boolean confirmed, String username) {
        if (!Boolean.TRUE.equals(confirmed)) {
            throw new BusinessException("必须明确确认收口 DS 失败新装尝试");
        }
        DsUpgradeAttemptEntity attempt = requireRecoveryAttempt(clusterId, upgradeId, "INSTALL", username);
        return attempts.withRollbackExecutionLock(attempt.getServiceInstanceId(), () -> DsUpgradeStatusResponse.from(
                attempts.closeFailedInstall(clusterId, attempt.getServiceInstanceId(), upgradeId, username.trim())));
    }

    public DsUpgradeReconcileResponse reconcileInterrupted(Integer clusterId, String upgradeId, String commandId,
                                                           Boolean confirmed, String username) {
        DsUpgradeAttemptEntity attempt = requireAttempt(upgradeId);
        if (!Boolean.TRUE.equals(confirmed) || StringUtils.isAnyBlank(commandId, username)
                || !Objects.equals(clusterId, attempt.getClusterId())) {
            throw new BusinessException("中断核对必须明确确认同一集群、尝试、命令和操作人");
        }
        return attempts.withRollbackExecutionLock(attempt.getServiceInstanceId(), () -> {
            List<Check> checks = new ArrayList<>();
            DsUpgradeAttemptStore.ReconciliationSnapshot snapshot;
            try {
                snapshot = attempts.reconciliationSnapshot(clusterId, upgradeId, commandId);
            } catch (BusinessException e) {
                checks.add(new Check("ADMISSION", null, false, e.getMessage()));
                return reconcileResponse(upgradeId, commandId, false, checks);
            }
            if (snapshot.alreadyReconciled()) {
                checks.add(new Check("COMMAND", null, true, "ALREADY_RECONCILED"));
                return reconcileResponse(upgradeId, commandId, true, checks);
            }
            Map<String, DsUpgradeReply> nodeReplies = new HashMap<>();
            if (snapshot.beforeDispatch()) {
                checks.add(new Check("DISPATCH", null, true, "DURABLE_ORDER_PROVES_NO_SERVICE_MUTATION"));
            } else {
                for (String hostname : snapshot.hosts()) {
                    try {
                        attempts.assertExecutionLockHeld(attempt.getServiceInstanceId());
                        DsUpgradeReply reply = workerCalls.executeDsUpgrade(hostname, DsUpgradeRequest.newBuilder()
                                .setOperation(DsUpgradeOperation.REVOKE_COMMAND).setUpgradeId(upgradeId).setCommandId(commandId)
                                .setClusterId(clusterId).setServiceInstanceId(attempt.getServiceInstanceId())
                                .setTargetPackageSha256(attempt.getTargetPackageSha256()).build(), 30);
                        boolean safe = reply != null && reply.getResult() == DsUpgradeResult.COMMAND_REVOKED_QUIESCENT
                                && commandId.equals(reply.getCommandId()) && upgradeId.equals(reply.getUpgradeId())
                                && StringUtils.equalsIgnoreCase(attempt.getTargetPackageSha256(), reply.getTargetPackageSha256());
                        checks.add(new Check("REVOKE_COMMAND", hostname, safe, safe ? "RPC_CHAINS_EXITED" : "UNPROVEN"));
                    } catch (Exception e) {
                        checks.add(new Check("REVOKE_COMMAND", hostname, false, "UNREACHABLE_OR_UNCERTAIN"));
                    }
                }
                if (checks.stream().allMatch(Check::verified)) {
                    inspectReconciliationState(snapshot.attempt(), commandId, checks, nodeReplies);
                }
            }
            if (checks.stream().anyMatch(check -> !check.verified())) {
                return reconcileResponse(upgradeId, commandId, false, checks);
            }
            try {
                attempts.finishReconciliation(snapshot, username.trim(), checks, nodeReplies);
            } catch (BusinessException e) {
                checks.add(new Check("COMMIT", null, false, e.getMessage()));
                return reconcileResponse(upgradeId, commandId, false, checks);
            }
            return reconcileResponse(upgradeId, commandId, true, checks);
        });
    }

    private DsUpgradeReconcileResponse reconcileResponse(String upgradeId, String commandId, boolean reconciled, List<Check> checks) {
        return new DsUpgradeReconcileResponse(reconciled, commandId, DsUpgradeStatusResponse.from(requireAttempt(upgradeId)), checks);
    }

    private void inspectReconciliationState(DsUpgradeAttemptEntity attempt, String commandId, List<Check> checks,
                                            Map<String, DsUpgradeReply> nodeReplies) {
        try {
            if (!"UPGRADE".equals(attempt.getOperationKind())) {
                checks.add(new Check("INSTALL_SIDE_EFFECTS", null, false, "REQUIRES_VERIFIED_MANUAL_RECOVERY"));
                return;
            }
            List<ServiceRoleInfo> sources = sourceRoles(attempt);
            List<ServiceRoleInfo> targets = targetRoles(attempt);
            ServiceRoleInfo master = sourceMaster(attempt);
            boolean migrationDispatched = migrationMayHaveRun(attempt, master.getHostname());
            DsUpgradeReply schema = workerCalls.executeDsUpgrade(master.getHostname(), DsUpgradeRequest.newBuilder()
                    .setOperation(DsUpgradeOperation.VERIFY_MIGRATION_QUIESCENCE).setUpgradeId(attempt.getUpgradeId())
                    .setCommandId(commandId).setClusterId(attempt.getClusterId()).setServiceInstanceId(attempt.getServiceInstanceId())
                    .setCurrentInstallDir(attempt.getCurrentInstallDir()).setSourceProgramVersion(attempt.getSourceProgramVersion())
                    .setExpectedSchemaFingerprint(attempt.getSchemaFingerprint()).setTargetPackageSha256(attempt.getTargetPackageSha256())
                    .setSchemaMutationDispatched(migrationDispatched).build(), 60);
            boolean schemaQuiet = schema != null && schema.getResult() == DsUpgradeResult.MIGRATION_QUIESCENT
                    && attempt.getUpgradeId().equals(schema.getUpgradeId()) && commandId.equals(schema.getCommandId())
                    && StringUtils.equalsIgnoreCase(attempt.getSchemaFingerprint(), schema.getSchemaFingerprint())
                    && StringUtils.equalsIgnoreCase(attempt.getTargetPackageSha256(), schema.getTargetPackageSha256());
            if (DsUpgradePhase.AWAITING_ACCEPTANCE.name().equals(attempt.getPhase())) {
                schemaQuiet &= schema != null && attempt.getTargetProgramVersion().equals(schema.getSchemaVersion());
            }
            checks.add(new Check("MIGRATION_QUIESCENCE", master.getHostname(), schemaQuiet, schemaQuiet ? "QUIESCENT" : "UNPROVEN"));
            for (ServiceRoleInfo source : sources) {
                boolean stoppedRequired = migrationDispatched;
                inspectReconciliationRole(attempt, commandId, source, true, stoppedRequired, checks);
            }
            for (ServiceRoleInfo target : targets) {
                if (!nodeReplies.containsKey(target.getHostname())) {
                    DsUpgradeRequest request = nodeRequest(attempt, DsUpgradeOperation.INSPECT_NODE, target).toBuilder().setCommandId(commandId).build();
                    DsUpgradeReply reply = workerCalls.executeDsUpgrade(target.getHostname(), request, 30);
                    boolean prepared = reply != null && reply.getResult() == DsUpgradeResult.NODE_PREPARED
                            && nodeReceiptMatches(attempt, target.getHostname(), DsUpgradeOperation.PREPARE_NODE, reply);
                    boolean untouched = reply != null && reply.getResult() == DsUpgradeResult.NODE_UNTOUCHED
                            && nodeReceiptMatches(attempt, target.getHostname(), DsUpgradeOperation.PREPARE_NODE, reply)
                            && !"NODE_PREPARED".equals(operationState(attempt, target.getHostname(), null, "PREPARE_NODE"));
                    boolean matching = reply != null && attempt.getUpgradeId().equals(reply.getUpgradeId()) && commandId.equals(reply.getCommandId())
                            && StringUtils.equalsIgnoreCase(attempt.getTargetPackageSha256(), reply.getTargetPackageSha256());
                    checks.add(new Check("INSPECT_NODE", target.getHostname(), matching && (prepared || untouched),
                            matching && (prepared || untouched) ? reply.getResult().name() : "UNPROVEN"));
                    if (matching && (prepared || untouched)) {
                        nodeReplies.put(target.getHostname(), reply);
                    }
                }
                boolean operatorStop = Objects.equals(commandId, attempt.getOperatorStopCommandId());
                if (operatorStop || mayHaveReceivedStart(operationState(attempt, target.getHostname(), target.getName(), "START_TARGET_ROLE"))) {
                    inspectReconciliationRole(attempt, commandId, target, false, operatorStop, checks);
                }
            }
        } catch (Exception e) {
            checks.add(new Check("READBACK", null, false, "EVIDENCE_UNAVAILABLE"));
        }
    }

    private void inspectReconciliationRole(DsUpgradeAttemptEntity attempt, String commandId, ServiceRoleInfo role,
                                           boolean source, boolean stoppedRequired, List<Check> checks) throws Exception {
        if (role.getRoleType() == com.datasophon.common.enums.ServiceRoleType.CLIENT) {
            checks.add(new Check("ROLE_STATUS", role.getHostname(), true, "CLIENT_NO_PROCESS"));
            return;
        }
        ExecResult status = new ServiceStatusHandler().handlerRequest(role,
                new DsCommandIdentity(attempt.getClusterId(), attempt.getServiceInstanceId(), attempt.getUpgradeId(), commandId));
        boolean stopped = status != null && !status.isSuccess() && "DS_STOP_VERIFIED".equals(status.getExecOut());
        boolean running = status != null && status.isSuccess();
        boolean known = stopped || (running && !stoppedRequired);
        if (!source && DsUpgradePhase.AWAITING_ACCEPTANCE.name().equals(attempt.getPhase())) {
            known &= running;
        }
        checks.add(new Check(source ? "SOURCE_ROLE_STATUS" : "TARGET_ROLE_STATUS", role.getHostname(), known,
                stopped ? role.getName() + ":STOPPED" : running ? role.getName() + ":RUNNING" : role.getName() + ":UNPROVEN"));
    }

    public String inspectInstallDatabase(DsUpgradeAttemptEntity attempt, ServiceRoleInfo role, String commandId) {
        attempts.assertExecutionLockHeld(attempt.getServiceInstanceId());
        com.datasophon.common.command.GenerateServiceConfigCommand command = new com.datasophon.common.command.GenerateServiceConfigCommand();
        command.setClusterId(attempt.getClusterId());
        command.setServiceName(DS_SERVICE_NAME);
        command.setServiceRoleName(role.getName());
        command.setExpectedPackageSha256(attempt.getTargetPackageSha256());
        command.setCofigFileMap(role.getConfigFileMap());
        command.setDsCommandIdentity(new DsCommandIdentity(attempt.getClusterId(), attempt.getServiceInstanceId(), attempt.getUpgradeId(), commandId));
        DsUpgradeReply reply = null;
        try {
            reply = workerCalls.inspectDsInstall(role.getHostname(), command);
        } catch (Exception e) {
            /* Read-only admission failed; no service change is allowed. */ }
        attempts.recordInstallPreflight(attempt.getUpgradeId(), commandId, role.getHostname(), reply);
        if (reply == null || reply.getResult() != DsUpgradeResult.SCHEMA_EMPTY || !commandId.equals(reply.getCommandId())
                || !attempt.getUpgradeId().equals(reply.getUpgradeId())
                || !StringUtils.equalsIgnoreCase(attempt.getTargetPackageSha256(), reply.getTargetPackageSha256())
                || !reply.getSchemaFingerprint().matches("(?i)[0-9a-f]{64}")) {
            throw new BusinessException("DS 安装前未核实专用空库，未派发安装：" + role.getHostname());
        }
        return reply.getSchemaFingerprint();
    }

    private DsUpgradeAttemptEntity requireRecoveryAttempt(Integer clusterId, String upgradeId, String operationKind,
                                                          String username) {
        DsUpgradeAttemptEntity attempt = requireAttempt(upgradeId);
        if (!Objects.equals(attempt.getClusterId(), clusterId) || !operationKind.equals(attempt.getOperationKind())
                || StringUtils.isBlank(username)) {
            throw new BusinessException("DS 收口请求的集群、尝试类型或操作人不匹配");
        }
        return attempt;
    }

    public DsUpgradeStatusResponse accept(Integer clusterId, String upgradeId, Boolean confirmed, String username) {
        DsUpgradeAttemptEntity attempt = requireAcceptanceAttempt(clusterId, upgradeId);
        return attempts.withRollbackExecutionLock(attempt.getServiceInstanceId(),
                () -> acceptLocked(clusterId, upgradeId, confirmed, username));
    }

    private DsUpgradeAttemptEntity requireAcceptanceAttempt(Integer clusterId, String upgradeId) {
        DsUpgradeAttemptEntity attempt = requireAttempt(upgradeId);
        if (!Objects.equals(attempt.getClusterId(), clusterId) || !"UPGRADE".equals(attempt.getOperationKind())) {
            throw new BusinessException("DS 升级尝试不属于指定集群或不是升级操作");
        }
        return attempt;
    }

    private DsUpgradeStatusResponse acceptLocked(Integer clusterId, String upgradeId, Boolean confirmed, String username) {
        DsUpgradeAttemptEntity attempt = requireAcceptanceAttempt(clusterId, upgradeId);
        if (DsUpgradePhase.valueOf(attempt.getPhase()) != DsUpgradePhase.AWAITING_ACCEPTANCE
                || !Objects.equals(attempt.getActiveServiceInstanceId(), attempt.getServiceInstanceId())
                || !Boolean.TRUE.equals(confirmed) || StringUtils.isBlank(username)) {
            throw new BusinessException("L06 验收必须针对仍持锁的待验收 DS 升级尝试并明确确认");
        }

        List<ServiceRoleInfo> roles = targetRoles(attempt);
        if (roles.isEmpty()) {
            throw new BusinessException("DS 验收缺少已持久化的目标角色清单");
        }
        for (String hostname : roles.stream().map(ServiceRoleInfo::getHostname).distinct().toList()) {
            ServiceRoleInfo role = roles.stream().filter(candidate -> hostname.equals(candidate.getHostname()))
                    .findFirst().orElseThrow();
            verifyAcceptanceSchema(attempt, role);
        }
        for (ServiceRoleInfo role : roles) {
            try {
                ExecResult result = new ServiceStatusHandler().handlerRequest(role);
                boolean running = result != null && result.isSuccess();
                recordOperation(upgradeId, "ACCEPTANCE_ROLE_STATUS", role.getHostname(), role.getName(),
                        running ? "RUNNING" : "NOT_RUNNING", null);
                if (!running) {
                    throw new BusinessException("DS 目标角色未通过验收状态复核：" + role.getName()
                            + " @ " + role.getHostname());
                }
            } catch (BusinessException e) {
                throw e;
            } catch (Exception e) {
                recordOperation(upgradeId, "ACCEPTANCE_ROLE_STATUS", role.getHostname(), role.getName(),
                        "INDETERMINATE", null);
                throw new BusinessException("DS 目标角色验收状态结果不确定：" + role.getName()
                        + " @ " + role.getHostname());
            }
        }

        attempts.finalizeAcceptance(upgradeId, username, new Date());
        return DsUpgradeStatusResponse.from(requireAttempt(upgradeId));
    }

    public void registerDeployment(ClusterServiceInstanceEntity instance, FrameServiceEntity target,
                                   CommandType commandType, String commandId) {
        if (instance == null || target == null || !isDs(instance.getServiceName())) {
            return;
        }
        ServiceInfo targetInfo = parseServiceInfo(target);
        DsSchemaUpgradePolicy policy = targetInfo.getSchemaUpgrade();
        validatePackageDigest(policy);

        if (CommandType.UPGRADE_SERVICE.equals(commandType)) {
            DsUpgradeAttemptEntity active = attempts.findActive(instance.getId());
            if (active == null || !"UPGRADE".equals(active.getOperationKind())
                    || DsUpgradePhase.valueOf(active.getPhase()) != DsUpgradePhase.PREPARED
                    || !Objects.equals(active.getTargetFrameServiceId(), target.getId())) {
                throw new BusinessException("DS 升级前必须先提交排空与备份确认");
            }
            assertBackupConfirmation(active);
            attempts.bindDeployment(active.getUpgradeId(), target.getId(), targetInfo.getVersion(),
                    target.getServiceJsonMd5(), commandId);
            return;
        }

        if (!CommandType.INSTALL_SERVICE.equals(commandType)) {
            return;
        }
        List<ClusterServiceRoleInstanceEntity> existingRoles = roleInstances
                .getServiceRoleInstanceListByServiceId(instance.getId());
        if (existingRoles != null && !existingRoles.isEmpty()) {
            throw new BusinessException("DS 服务实例已有角色元数据，不能按空库新装路径初始化 Schema");
        }
        Map<String, ArchInfo> archInfo = ServicePkgNameUtils.getArchInfo(target);
        String decompressPackageName = archInfo.values().stream()
                .map(ArchInfo::getDecompressPackageName)
                .filter(StringUtils::isNotBlank)
                .findFirst()
                .orElseThrow(() -> new BusinessException("DS 新装缺少目标解压目录"));
        DsUpgradeAttemptEntity attempt = new DsUpgradeAttemptEntity();
        attempt.setUpgradeId(IdUtil.fastSimpleUUID());
        attempt.setClusterId(instance.getClusterId());
        attempt.setServiceInstanceId(instance.getId());
        attempt.setServiceName(instance.getServiceName());
        attempt.setOperationKind("INSTALL");
        attempt.setCommandId(commandId);
        attempt.setTargetFrameServiceId(target.getId());
        attempt.setTargetProgramVersion(targetInfo.getVersion());
        attempt.setTargetDdlMd5(target.getServiceJsonMd5());
        attempt.setTargetPackageSha256(policy.getPackageSha256());
        attempt.setTargetInstallDir(decompressPackageName);
        attempt.setStableLink(PkgInstallPathUtils.getLinkDirName(new PackageRef(DS_SERVICE_NAME, null, null,
                decompressPackageName)));
        attempt.setPreparedBy("DEPLOYMENT_DAG");
        attempt.setPreparedTime(new Date());
        attempt.setRoleSnapshotJson("{\"source\":[],\"target\":[]}");
        attempt.setNodeStateJson("{}");
        attempt.setOperationHistoryJson("[]");
        attempts.createInstallAfterAdmission(attempt);
    }

    public void verifySourceBeforeMutation(DsUpgradeAttemptEntity attempt) {
        String hostname = sourceMaster(attempt).getHostname();
        DsUpgradeRequest inspect = DsUpgradeRequest.newBuilder()
                .setOperation(DsUpgradeOperation.INSPECT_SCHEMA)
                .setUpgradeId(attempt.getUpgradeId())
                .setClusterId(attempt.getClusterId())
                .setServiceInstanceId(attempt.getServiceInstanceId())
                .setCurrentInstallDir(attempt.getCurrentInstallDir())
                .setSourceProgramVersion(attempt.getSourceProgramVersion())
                .setExpectedSchemaFingerprint(attempt.getSchemaFingerprint())
                .build();
        DsUpgradeReply reply;
        try {
            reply = workerCalls.executeDsUpgrade(hostname, inspect, 60);
        } catch (RuntimeException e) {
            recordOperation(attempt.getUpgradeId(), "SOURCE_SCHEMA_RECHECK", hostname, null,
                    "INDETERMINATE", null);
            stopWithFailure(attempt.getUpgradeId(), true, "SOURCE_SCHEMA_RECHECK", "INDETERMINATE");
            throw new BusinessException("DS 迁移前源库身份复核结果不确定，拒绝停止旧服务");
        }
        recordOperation(attempt.getUpgradeId(), "SOURCE_SCHEMA_RECHECK", hostname, null,
                reply == null ? "INDETERMINATE" : reply.getResult().name(), reply);
        if (!schemaReplyMatches(reply, attempt.getUpgradeId(), attempt.getSchemaFingerprint(),
                attempt.getSourceSchemaVersion())) {
            stopWithFailure(attempt.getUpgradeId(), true, "SOURCE_SCHEMA_RECHECK", "INDETERMINATE");
            throw new BusinessException("DS 迁移前源库版本或身份与准备记录不一致，拒绝停止旧服务");
        }
    }

    public void executeWithInstanceLock(Integer serviceInstanceId, String commandId, CommandType commandType,
                                        Runnable execution) {
        if (serviceInstanceId == null || StringUtils.isBlank(commandId)) {
            throw new BusinessException("DS DAG 命令缺少实例或命令 ID，拒绝执行");
        }
        attempts.withRollbackExecutionLock(serviceInstanceId, () -> {
            assertCommandAllowed(serviceInstanceId, commandId, commandType);
            attempts.claimDagExecution(serviceInstanceId, commandId, commandType);
            DsUpgradeAttemptEntity active = attempts.findActive(serviceInstanceId);
            DsCommandIdentity identity = active == null ? null
                    : new DsCommandIdentity(active.getClusterId(), serviceInstanceId, active.getUpgradeId(), commandId);
            DsCommandDispatchContext.run(identity, execution);
            attempts.assertExecutionLockHeld(serviceInstanceId);
            return null;
        });
    }

    public void assertExecutionLockHeld(Integer serviceInstanceId) {
        attempts.assertExecutionLockHeld(serviceInstanceId);
    }

    public DsUpgradeAttemptEntity beginDeployment(String commandId) {
        DsUpgradeAttemptEntity attempt = attempts.lambdaQuery()
                .eq(DsUpgradeAttemptEntity::getCommandId, commandId)
                .one();
        if (attempt == null || DsUpgradePhase.valueOf(attempt.getPhase()) != DsUpgradePhase.PREPARED) {
            throw new BusinessException("DS 部署尝试不存在或已开始，禁止自动重跑副作用步骤");
        }
        if ("UPGRADE".equals(attempt.getOperationKind())) {
            assertBackupConfirmation(attempt);
        }
        return attempt;
    }

    public void assertBackupConfirmation(DsUpgradeAttemptEntity attempt) {
        if (attempt == null || !"UPGRADE".equals(attempt.getOperationKind())
                || !Boolean.TRUE.equals(attempt.getDrainConfirmed())
                || !Boolean.TRUE.equals(attempt.getBackupRecoverabilityConfirmed())
                || StringUtils.isBlank(attempt.getBackupReference())
                || StringUtils.isBlank(attempt.getBackupConfirmedBy())
                || attempt.getBackupConfirmedTime() == null) {
            throw new BusinessException("DS 升级缺少持久化的排空或备份可恢复证明，拒绝停机");
        }
    }

    /** All fixed source/target Workers must enroll before any role, node or schema mutation. */
    public void openCommandFence(DsUpgradeAttemptEntity requested, String commandId) {
        DsUpgradeAttemptEntity attempt = attempts.requireCommandFenceEnrollment(requested.getUpgradeId(), commandId);
        attempts.assertExecutionLockHeld(attempt.getServiceInstanceId());
        boolean deployment = Objects.equals(commandId, attempt.getCommandId())
                && DsUpgradePhase.PREPARED.name().equals(attempt.getPhase());
        boolean operatorStop = Objects.equals(commandId, attempt.getOperatorStopCommandId())
                && DsUpgradePhase.STOPPING_OPERATOR.name().equals(attempt.getPhase());
        if (!deployment && !operatorStop) {
            throw new BusinessException("DS 协议确认只能在绑定命令首次派发前执行");
        }
        JSONObject plan = parseObjectOrEmpty(attempt.getNodePlanJson());
        if (plan.isEmpty() || plan.keySet().stream().anyMatch(StringUtils::isBlank)) {
            throw new BusinessException("DS 派发前缺少固定节点计划，拒绝服务变更");
        }
        List<String> hosts = plan.keySet().stream().sorted().toList();
        for (String hostname : hosts) {
            attempts.assertExecutionLockHeld(attempt.getServiceInstanceId());
            DsUpgradeRequest request = DsUpgradeRequest.newBuilder().setOperation(DsUpgradeOperation.OPEN_COMMAND)
                    .setUpgradeId(attempt.getUpgradeId()).setCommandId(commandId).setClusterId(attempt.getClusterId())
                    .setServiceInstanceId(attempt.getServiceInstanceId()).setTargetPackageSha256(attempt.getTargetPackageSha256()).build();
            DsUpgradeReply reply = workerCalls.executeDsUpgrade(hostname, request, 30);
            if (reply == null || reply.getResult() != DsUpgradeResult.COMMAND_FENCE_READY
                    || !Objects.equals(reply.getCommandId(), commandId) || !Objects.equals(reply.getUpgradeId(), attempt.getUpgradeId())
                    || !StringUtils.equalsIgnoreCase(reply.getTargetPackageSha256(), attempt.getTargetPackageSha256())) {
                throw new BusinessException("Worker 未确认 DS 持久撤销协议，拒绝服务变更：" + hostname);
            }
        }
        attempts.assertExecutionLockHeld(attempt.getServiceInstanceId());
        attempts.pinCommandFenceReady(attempt.getUpgradeId(), commandId, attempt.getNodePlanJson(), hosts);
    }

    public Map<Generators, List<ServiceConfig>> targetConfigFileMap(
                                                                    DsUpgradeAttemptEntity attempt, ClusterServiceRoleGroupConfig savedConfig) {
        FrameServiceEntity target = frameServices.getById(attempt.getTargetFrameServiceId());
        validatePinnedDefinition(target, attempt.getTargetDdlMd5(), "目标");
        ServiceInfo targetInfo = parseServiceInfo(target);
        if (!Objects.equals(targetInfo.getVersion(), attempt.getTargetProgramVersion())
                || StringUtils.isBlank(target.getConfigFileJson())) {
            throw new BusinessException("DS 目标版本或配置文件定义与固定尝试不匹配");
        }
        if (savedConfig == null || !DS_SERVICE_NAME.equalsIgnoreCase(savedConfig.getServiceName())
                || !Objects.equals(savedConfig.getClusterId(), attempt.getClusterId())
                || StringUtils.isBlank(savedConfig.getConfigJson())) {
            throw new BusinessException("DS 目标配置缺少同集群已保存的服务配置");
        }
        Map<Generators, List<ServiceConfig>> targetTemplate = DsUpgradeConfigMerger.mergeFiles(target, savedConfig);
        ClusterServiceRoleGroupConfig merged = new ClusterServiceRoleGroupConfig();
        merged.setServiceName(DS_SERVICE_NAME);
        merged.setConfigFileJson(ServiceConfigUtils.serializeConfigFileMap(targetTemplate));
        Map<Generators, List<ServiceConfig>> result = new HashMap<>();
        ServiceConfigUtils.generateConfigFileMap(result, merged, attempt.getClusterId());
        Map<String, String> variables = GlobalVariables.getVariables(attempt.getClusterId());
        result.keySet().forEach(generator -> generator.setOutputDirectory(PlaceholderUtils.replacePlaceholders(
                generator.getOutputDirectory(), variables, Constants.REGEX_VARIABLE)));
        return result;
    }

    public void assertTargetRolesMatch(DsUpgradeAttemptEntity attempt, List<ServiceRoleInfo> roles) {
        List<ServiceRoleInfo> pinnedRoles = targetRoles(attempt);
        if (pinnedRoles.isEmpty() || roles == null || roles.isEmpty()) {
            throw new BusinessException("DS 服务节点目标角色与固定快照不完整");
        }
        TreeSet<String> pinned = new TreeSet<>();
        pinnedRoles.forEach(role -> pinned.add(role.getName() + "@" + role.getHostname()));
        TreeSet<String> actual = new TreeSet<>();
        roles.forEach(role -> actual.add(role.getName() + "@" + role.getHostname()));
        if (!pinned.equals(actual)) {
            throw new BusinessException("DS 服务节点目标角色与持久化目标快照不匹配");
        }
    }

    public void pinNodePlan(DsUpgradeAttemptEntity attempt) {
        if (attempt == null || DsUpgradePhase.valueOf(attempt.getPhase()) != DsUpgradePhase.PREPARED) {
            throw new BusinessException("DS 节点计划必须在 PREPARED 阶段固定");
        }
        JSONObject snapshot = parseObjectOrEmpty(attempt.getRoleSnapshotJson());
        JSONArray source = snapshot.getJSONArray("source");
        JSONArray target = snapshot.getJSONArray("target");
        TreeMap<String, NodePlanBuilder> nodes = new TreeMap<>();
        if (source != null) {
            for (int index = 0; index < source.size(); index++) {
                JSONObject role = source.getJSONObject(index);
                String hostname = role == null ? null : role.getString("hostname");
                String roleName = role == null ? null : role.getString("roleName");
                String installDir = role == null ? null : role.getString("installDir");
                if (StringUtils.isBlank(hostname) || StringUtils.isBlank(roleName) || StringUtils.isBlank(installDir)) {
                    throw new BusinessException("DS 源角色快照缺少主机、角色或安装目录");
                }
                NodePlanBuilder node = nodes.computeIfAbsent(hostname, ignored -> new NodePlanBuilder());
                node.sourceRoleNames.add(roleName);
                node.currentInstallDirs.add(installDir);
            }
        }
        if (target != null) {
            for (int index = 0; index < target.size(); index++) {
                JSONObject role = target.getJSONObject(index);
                String hostname = role == null ? null : role.getString("hostname");
                String roleName = role == null ? null : role.getString("roleName");
                String installDir = role == null ? null : role.getString("installDir");
                if (StringUtils.isBlank(hostname) || StringUtils.isBlank(roleName) || StringUtils.isBlank(installDir)) {
                    throw new BusinessException("DS 目标角色快照缺少主机、角色或安装目录");
                }
                nodes.computeIfAbsent(hostname, ignored -> new NodePlanBuilder()).targetRoleNames.add(roleName);
            }
        }

        FrameServiceEntity targetService = frameServices.getById(attempt.getTargetFrameServiceId());
        for (ServiceRoleInfo role : targetRoles(attempt)) {
            NodePlanBuilder node = nodes.get(role.getHostname());
            if (node == null) {
                throw new BusinessException("DS 目标角色不在节点计划中");
            }
            PackageRef packageRef = packageFor(targetService, role, role.getHostname());
            node.targetInstallDirs.add(packageRef.decompressPackageName());
            node.stableLinks.add(PkgInstallPathUtils.getLinkDirName(packageRef));
        }

        TreeMap<String, Map<String, Object>> plan = new TreeMap<>();
        for (Map.Entry<String, NodePlanBuilder> entry : nodes.entrySet()) {
            NodePlanBuilder node = entry.getValue();
            if (node.currentInstallDirs.size() > 1 || node.targetInstallDirs.size() > 1
                    || node.stableLinks.size() > 1) {
                throw new BusinessException("DS 节点存在多个程序目录或稳定链接，拒绝合并计划：" + entry.getKey());
            }
            boolean added = node.sourceRoleNames.isEmpty();
            if (!node.targetRoleNames.isEmpty()
                    && (node.targetInstallDirs.isEmpty() || node.stableLinks.isEmpty())) {
                throw new BusinessException("DS 目标节点缺少目标程序目录或稳定链接：" + entry.getKey());
            }
            if (!added && node.currentInstallDirs.isEmpty()) {
                throw new BusinessException("DS 原有节点缺少原程序目录：" + entry.getKey());
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("nodeKind", added ? "ADDED" : "EXISTING");
            item.put("currentInstallDir", added ? "" : node.currentInstallDirs.first());
            item.put("targetInstallDir", node.targetInstallDirs.isEmpty() ? null : node.targetInstallDirs.first());
            item.put("stableLink", node.stableLinks.isEmpty() ? null : node.stableLinks.first());
            item.put("sourceRoleNames", List.copyOf(node.sourceRoleNames));
            item.put("targetRoleNames", List.copyOf(node.targetRoleNames));
            plan.put(entry.getKey(), item);
        }
        if (plan.isEmpty()) {
            throw new BusinessException("DS 服务节点没有可固定的节点计划");
        }
        String json = JSON.toJSONString(plan);
        attempts.updateNodePlan(attempt.getUpgradeId(), json);
        attempt.setNodePlanJson(json);
    }

    public DsUpgradeAttemptEntity findByCommandId(String commandId) {
        return attempts.getOne(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<DsUpgradeAttemptEntity>()
                .eq(DsUpgradeAttemptEntity::getCommandId, commandId)
                .last("LIMIT 1"));
    }

    public String upgradeIdForCommand(String commandId) {
        DsUpgradeAttemptEntity attempt = findByCommandId(commandId);
        return attempt == null ? null : attempt.getUpgradeId();
    }

    public String packageShaForCommand(String commandId) {
        DsUpgradeAttemptEntity attempt = findByCommandId(commandId);
        return attempt == null ? null : attempt.getTargetPackageSha256();
    }

    public boolean isUpgradeCommand(String commandId) {
        DsUpgradeAttemptEntity attempt = findByCommandId(commandId);
        return attempt != null && "UPGRADE".equals(attempt.getOperationKind());
    }

    public void advance(String upgradeId, DsUpgradePhase expected, DsUpgradePhase next, String operation) {
        attempts.transition(upgradeId, expected, next, operation, "IN_PROGRESS", "");
    }

    public void finish(String upgradeId, DsUpgradePhase expected, DsUpgradePhase next, String operation,
                       String result) {
        attempts.transition(upgradeId, expected, next, operation, result, "");
    }

    public void updateObservedSchema(String upgradeId, String schemaVersion, String schemaFingerprint) {
        DsUpgradeAttemptEntity attempt = requireAttempt(upgradeId);
        if (StringUtils.isBlank(schemaVersion) || StringUtils.isBlank(schemaFingerprint)
                || !Objects.equals(attempt.getTargetProgramVersion(), schemaVersion)
                || ("UPGRADE".equals(attempt.getOperationKind())
                        && !Objects.equals(attempt.getSchemaFingerprint(), schemaFingerprint))) {
            throw new BusinessException("DS schema 回执缺少版本或与已固定库身份不一致");
        }
        attempts.updateSchemaIdentity(upgradeId, schemaVersion, schemaFingerprint);
    }

    public void stopWithFailure(String upgradeId, boolean indeterminate, String operation, String result) {
        DsUpgradeAttemptEntity attempt = requireAttempt(upgradeId);
        DsUpgradePhase current = DsUpgradePhase.valueOf(attempt.getPhase());
        if (current.name().startsWith("ROLLBACK_")) {
            attempts.transition(upgradeId, current, current, operation, result,
                    indeterminate ? "RESULT_UNKNOWN" : "OPERATION_FAILED");
            return;
        }
        DsUpgradePhase next = indeterminate ? DsUpgradePhase.INDETERMINATE : DsUpgradePhase.FAILED;
        if (!current.isTerminal() && current != next) {
            attempts.transition(upgradeId, current, next, operation, result,
                    indeterminate ? "RESULT_UNKNOWN" : "OPERATION_FAILED");
        }
    }

    public void recordOperation(String upgradeId, String operation, String hostname, String roleName,
                                String result, DsUpgradeReply reply) {
        DsUpgradeAttemptEntity attempt = requireAttempt(upgradeId);
        JSONObject nodes = parseObjectOrEmpty(attempt.getNodeStateJson());
        JSONObject node = nodes.getJSONObject(hostname);
        if (node == null) {
            node = new JSONObject();
            nodes.put(hostname, node);
        }
        JSONObject role = node.getJSONObject(roleName == null ? "_service" : roleName);
        if (role == null) {
            role = new JSONObject();
            node.put(roleName == null ? "_service" : roleName, role);
        }
        boolean recoveringOriginal = "RECOVER_NODE_ORIGINAL_STATE".equals(operation);
        role.put(recoveringOriginal ? "PREPARE_NODE" : operation, result);
        if (("PREPARE_NODE".equals(operation) || recoveringOriginal) && "NODE_PREPARED".equals(result)) {
            if (roleName != null || reply == null || reply.getResult() != DsUpgradeResult.NODE_PREPARED
                    || !upgradeId.equals(reply.getUpgradeId())
                    || !StringUtils.equalsIgnoreCase(attempt.getTargetPackageSha256(), reply.getTargetPackageSha256())
                    || !nodeReceiptMatches(attempt, hostname, DsUpgradeOperation.PREPARE_NODE, reply)) {
                throw new BusinessException("DS 节点准备回执与固定尝试不匹配");
            }
            JSONObject original = JSON.parseObject(reply.getNodeStateJson());
            JSONObject saved = role.getJSONObject("nodeOriginalState");
            if (saved != null && !saved.equals(original)) {
                throw new BusinessException("DS 节点原状与已保存证据冲突");
            }
            role.put("nodeOriginalState", original);
        }

        List<JSONObject> history = parseHistory(attempt.getOperationHistoryJson());
        JSONObject event = new JSONObject();
        event.put("operation", operation);
        if (StringUtils.isNotBlank(hostname)) {
            event.put("hostname", hostname);
        }
        if (StringUtils.isNotBlank(roleName)) {
            event.put("roleName", roleName);
        }
        event.put("result", result);
        event.put("recordedAt", new Date());
        history.add(event);

        JSONObject receipt = new JSONObject();
        receipt.put("operation", operation);
        if (StringUtils.isNotBlank(hostname)) {
            receipt.put("hostname", hostname);
        }
        if (StringUtils.isNotBlank(roleName)) {
            receipt.put("roleName", roleName);
        }
        receipt.put("result", result);
        if (reply != null) {
            receipt.put("upgradeId", reply.getUpgradeId());
            receipt.put("schemaVersion", reply.getSchemaVersion());
            receipt.put("schemaFingerprint", reply.getSchemaFingerprint());
            receipt.put("targetPackageSha256", reply.getTargetPackageSha256());
            receipt.put("detail", reply.getDetail());
            receipt.put("nodeKind", reply.getNodeKind().name());
            if (StringUtils.isNotBlank(reply.getNodeStateJson())) {
                receipt.put("nodeStateJson", reply.getNodeStateJson());
            }
        }
        receipt.put("recordedAt", new Date());
        if (reply != null) {
            event.put("receipt", new JSONObject(receipt));
        }
        attempts.updateReceipts(upgradeId, JSON.toJSONString(nodes), JSON.toJSONString(history),
                JSON.toJSONString(receipt), operation, result, "");
    }

    public boolean nodeReceiptMatches(DsUpgradeAttemptEntity attempt, String hostname,
                                      DsUpgradeOperation operation, DsUpgradeReply reply) {
        if (attempt == null || reply == null
                || (operation != DsUpgradeOperation.PREPARE_NODE && operation != DsUpgradeOperation.RESTORE_NODE)) {
            return false;
        }
        DsUpgradeAttemptEntity current = requireAttempt(attempt.getUpgradeId());
        JSONObject plan = parseObjectOrEmpty(current.getNodePlanJson()).getJSONObject(hostname);
        if (plan == null) {
            return false;
        }
        String kind = plan.getString("nodeKind");
        DsNodeKind expectedKind = "EXISTING".equals(kind) ? DsNodeKind.EXISTING
                : "ADDED".equals(kind) ? DsNodeKind.ADDED : DsNodeKind.DS_NODE_KIND_UNSPECIFIED;
        if (expectedKind == DsNodeKind.DS_NODE_KIND_UNSPECIFIED || reply.getNodeKind() != expectedKind
                || StringUtils.isBlank(reply.getNodeStateJson())) {
            return false;
        }

        JSONObject state;
        try {
            state = JSON.parseObject(reply.getNodeStateJson());
        } catch (RuntimeException e) {
            return false;
        }
        if (state == null || !kind.equals(state.getString("nodeKind"))
                || !Objects.equals(StringUtils.defaultString(plan.getString("currentInstallDir")),
                        StringUtils.defaultString(state.getString("currentInstallDir")))
                || !Objects.equals(plan.getString("targetInstallDir"), state.getString("targetInstallDir"))
                || !Objects.equals(plan.getString("stableLink"), state.getString("stableLink"))
                || !Boolean.TRUE.equals(state.getBoolean("targetWasAbsent"))) {
            return false;
        }
        if (expectedKind == DsNodeKind.ADDED) {
            if (!StringUtils.isBlank(state.getString("currentInstallDir"))
                    || !Boolean.FALSE.equals(state.getBoolean("sourceExisted"))
                    || !Boolean.FALSE.equals(state.getBoolean("stableLinkExisted"))
                    || StringUtils.isNotBlank(state.getString("originalLinkTarget"))) {
                return false;
            }
        } else if (!Boolean.TRUE.equals(state.getBoolean("sourceExisted"))
                || !Boolean.TRUE.equals(state.getBoolean("stableLinkExisted"))
                || StringUtils.isBlank(state.getString("originalLinkTarget"))) {
            return false;
        }

        if (operation == DsUpgradeOperation.RESTORE_NODE) {
            JSONObject nodes = parseObjectOrEmpty(current.getNodeStateJson());
            JSONObject node = nodes.getJSONObject(hostname);
            JSONObject service = node == null ? null : node.getJSONObject("_service");
            JSONObject original = service == null ? null : service.getJSONObject("nodeOriginalState");
            return original != null && original.equals(state);
        }
        return true;
    }

    public void recordNodeOriginalState(String upgradeId, String hostname,
                                        DsUpgradeOperation operation, DsUpgradeReply reply) {
        if (operation != DsUpgradeOperation.PREPARE_NODE && operation != DsUpgradeOperation.RESTORE_NODE) {
            return;
        }
        DsUpgradeAttemptEntity attempt = requireAttempt(upgradeId);
        if (!nodeReceiptMatches(attempt, hostname, operation, reply)) {
            throw new BusinessException("DS 节点回执原状与固定计划不匹配");
        }
        if (operation == DsUpgradeOperation.RESTORE_NODE) {
            return;
        }
        JSONObject nodes = parseObjectOrEmpty(attempt.getNodeStateJson());
        JSONObject node = nodes.getJSONObject(hostname);
        if (node == null) {
            node = new JSONObject();
            nodes.put(hostname, node);
        }
        JSONObject service = node.getJSONObject("_service");
        if (service == null) {
            service = new JSONObject();
            node.put("_service", service);
        }
        service.put("nodeOriginalState", JSON.parseObject(reply.getNodeStateJson()));
        attempts.updateReceipts(upgradeId, JSON.toJSONString(nodes), attempt.getOperationHistoryJson(),
                attempt.getLastReceiptJson(), attempt.getLastOperation(), attempt.getLastResult(), "");
    }

    private void recoverPreparedNodeEvidence(DsUpgradeAttemptEntity attempt, String hostname) {
        JSONObject node = parseObjectOrEmpty(attempt.getNodeStateJson()).getJSONObject(hostname);
        JSONObject service = node == null ? null : node.getJSONObject("_service");
        if (service == null || service.getJSONObject("nodeOriginalState") != null) {
            return;
        }
        DsUpgradeReply recovered = null;
        for (JSONObject event : parseHistory(attempt.getOperationHistoryJson())) {
            if (!"PREPARE_NODE".equals(event.getString("operation"))
                    || !hostname.equals(event.getString("hostname"))
                    || !"NODE_PREPARED".equals(event.getString("result"))) {
                continue;
            }
            JSONObject receipt = event.getJSONObject("receipt");
            if (receipt == null) {
                continue;
            }
            try {
                DsUpgradeReply candidate = DsUpgradeReply.newBuilder()
                        .setUpgradeId(receipt.getString("upgradeId"))
                        .setTargetPackageSha256(receipt.getString("targetPackageSha256"))
                        .setResult(DsUpgradeResult.NODE_PREPARED)
                        .setNodeKind(DsNodeKind.valueOf(receipt.getString("nodeKind")))
                        .setNodeStateJson(receipt.getString("nodeStateJson")).build();
                if (!attempt.getUpgradeId().equals(candidate.getUpgradeId())
                        || !attempt.getTargetPackageSha256().equalsIgnoreCase(candidate.getTargetPackageSha256())
                        || !nodeReceiptMatches(attempt, hostname, DsUpgradeOperation.PREPARE_NODE, candidate)
                        || recovered != null && !recovered.equals(candidate)) {
                    throw new BusinessException("DS 历史节点回执冲突，拒绝补录原状");
                }
                recovered = candidate;
            } catch (IllegalArgumentException | NullPointerException e) {
                throw new BusinessException("DS 历史节点回执不完整，拒绝补录原状");
            }
        }
        if (recovered == null) {
            throw new BusinessException("DS 历史节点原状证据缺失，拒绝恢复");
        }
        recordOperation(attempt.getUpgradeId(), "RECOVER_NODE_ORIGINAL_STATE", hostname, null, "NODE_PREPARED", recovered);
    }

    public boolean beginTargetRoleMetadataSave(DsUpgradeAttemptEntity attempt, ServiceRoleInfo role) {
        if (!"UPGRADE".equals(attempt.getOperationKind())) {
            return false;
        }
        if (isSourceRole(attempt, role)) {
            ClusterServiceRoleInstanceEntity existing = roleInstances.getOneServiceRole(
                    role.getName(), role.getHostname(), attempt.getClusterId());
            if (!matchesRoleInstance(existing, attempt, role)) {
                throw new BusinessException("DS 原有角色元数据行缺失，拒绝覆盖固定快照");
            }
            return false;
        }
        ClusterServiceRoleInstanceEntity existing = roleInstances.getOneServiceRole(
                role.getName(), role.getHostname(), attempt.getClusterId());
        if (existing != null) {
            throw new BusinessException("DS 新增目标角色已有未归属元数据行，拒绝认领或覆盖");
        }
        recordOperation(attempt.getUpgradeId(), "TARGET_ROLE_METADATA_CREATE", role.getHostname(),
                role.getName(), "IN_PROGRESS", null);
        return true;
    }

    public void recordTargetRoleMetadataCreated(DsUpgradeAttemptEntity attempt, ServiceRoleInfo role) {
        ClusterServiceRoleInstanceEntity instance = roleInstances.getOneServiceRole(
                role.getName(), role.getHostname(), attempt.getClusterId());
        if (!matchesRoleInstance(instance, attempt, role)) {
            recordOperation(attempt.getUpgradeId(), "TARGET_ROLE_METADATA_CREATE", role.getHostname(),
                    role.getName(), "INDETERMINATE", null);
            stopWithFailure(attempt.getUpgradeId(), true, "TARGET_ROLE_METADATA_CREATE", "INDETERMINATE");
            throw new BusinessException("DS 新增角色元数据行写入结果无法确认");
        }
        ClusterServiceRoleInstanceWebuis webui = roleWebuis.getRoleInstanceWebUi(instance.getId());
        if (webui != null && (!Objects.equals(webui.getServiceRoleInstanceId(), instance.getId())
                || !Objects.equals(webui.getServiceInstanceId(), attempt.getServiceInstanceId()))) {
            recordOperation(attempt.getUpgradeId(), "TARGET_ROLE_METADATA_CREATE", role.getHostname(),
                    role.getName(), "INDETERMINATE", null);
            stopWithFailure(attempt.getUpgradeId(), true, "TARGET_ROLE_METADATA_CREATE", "INDETERMINATE");
            throw new BusinessException("DS 新增角色 WebUI 元数据归属无法确认");
        }
        JSONObject created = new JSONObject();
        created.put("roleInstanceId", instance.getId());
        created.put("serviceInstanceId", attempt.getServiceInstanceId());
        created.put("serviceRoleName", role.getName());
        created.put("hostname", role.getHostname());
        created.put("webUiId", webui == null ? null : webui.getId());
        recordOperation(attempt.getUpgradeId(), "TARGET_ROLE_METADATA_CREATE", role.getHostname(),
                role.getName(), JSON.toJSONString(created), null);
    }

    public void markTargetRoleMetadataSaveUnknown(DsUpgradeAttemptEntity attempt, ServiceRoleInfo role) {
        recordOperation(attempt.getUpgradeId(), "TARGET_ROLE_METADATA_CREATE", role.getHostname(),
                role.getName(), "INDETERMINATE", null);
        stopWithFailure(attempt.getUpgradeId(), true, "TARGET_ROLE_METADATA_CREATE", "INDETERMINATE");
    }

    public void removeCreatedTargetRoleMetadata(DsUpgradeAttemptEntity attempt, List<ServiceRoleInfo> targets) {
        try {
            attempts.rollbackMetadata(() -> removeCreatedTargetRoleMetadataInTransaction(attempt, targets));
        } catch (RuntimeException e) {
            stopWithFailure(attempt.getUpgradeId(), true, "TARGET_ROLE_METADATA_DELETE", "INDETERMINATE");
            throw e;
        }
    }

    private void removeCreatedTargetRoleMetadataInTransaction(DsUpgradeAttemptEntity attempt, List<ServiceRoleInfo> targets) {
        List<CreatedTargetRoleMetadata> created = new ArrayList<>();
        for (ServiceRoleInfo role : targets) {
            if (isSourceRole(attempt, role)) {
                continue;
            }
            DsUpgradeAttemptEntity current = requireAttempt(attempt.getUpgradeId());
            String creation = operationState(current, role.getHostname(), role.getName(),
                    "TARGET_ROLE_METADATA_CREATE");
            if (StringUtils.isBlank(creation)) {
                if (roleInstances.getOneServiceRole(role.getName(), role.getHostname(), attempt.getClusterId()) != null) {
                    stopWithFailure(attempt.getUpgradeId(), true, "TARGET_ROLE_METADATA_DELETE", "INDETERMINATE");
                    throw new BusinessException("DS 新增角色存在未归属元数据行，阻断回滚");
                }
                recordOperation(attempt.getUpgradeId(), "TARGET_ROLE_METADATA_CREATE", role.getHostname(),
                        role.getName(), "NOT_CREATED_UNTOUCHED", null);
                continue;
            }
            if ("NOT_CREATED_UNTOUCHED".equals(creation)) {
                if (roleInstances.getOneServiceRole(role.getName(), role.getHostname(), attempt.getClusterId()) != null) {
                    stopWithFailure(attempt.getUpgradeId(), true, "TARGET_ROLE_METADATA_DELETE", "INDETERMINATE");
                    throw new BusinessException("DS 未创建角色出现元数据行漂移，阻断回滚");
                }
                continue;
            }
            if ("IN_PROGRESS".equals(creation) || "INDETERMINATE".equals(creation)) {
                stopWithFailure(attempt.getUpgradeId(), true, "TARGET_ROLE_METADATA_DELETE", "INDETERMINATE");
                throw new BusinessException("DS 新增角色元数据创建结果未知，阻断回滚");
            }
            JSONObject receipt;
            try {
                receipt = JSON.parseObject(creation);
            } catch (RuntimeException e) {
                receipt = null;
            }
            if (receipt == null || !Objects.equals(receipt.getString("hostname"), role.getHostname())
                    || !Objects.equals(receipt.getString("serviceRoleName"), role.getName())
                    || !Objects.equals(receipt.getInteger("serviceInstanceId"), attempt.getServiceInstanceId())
                    || receipt.getInteger("roleInstanceId") == null) {
                stopWithFailure(attempt.getUpgradeId(), true, "TARGET_ROLE_METADATA_DELETE", "INDETERMINATE");
                throw new BusinessException("DS 新增角色创建回执身份不匹配，阻断回滚");
            }
            Integer roleInstanceId = receipt.getInteger("roleInstanceId");
            ClusterServiceRoleInstanceEntity instance = roleInstances.getById(roleInstanceId);
            Integer webUiId = receipt.getInteger("webUiId");
            boolean roleDeleted = ("DELETED:" + roleInstanceId).equals(operationState(current, role.getHostname(),
                    role.getName(), "TARGET_ROLE_METADATA_DELETE"));
            boolean webUiDeleted = webUiId != null && ("DELETED:" + webUiId).equals(operationState(current,
                    role.getHostname(), role.getName(), "TARGET_ROLE_WEBUI_DELETE"));
            if (roleDeleted) {
                if (instance != null || roleInstances.getOneServiceRole(role.getName(), role.getHostname(),
                        attempt.getClusterId()) != null || roleWebuis.getRoleInstanceWebUi(roleInstanceId) != null
                        || (webUiId != null && (!webUiDeleted || roleWebuis.getById(webUiId) != null))) {
                    throw new BusinessException("DS 已删除元数据回执与当前状态不匹配，拒绝续接");
                }
                continue;
            }
            if (!matchesRoleInstance(instance, attempt, role)) {
                stopWithFailure(attempt.getUpgradeId(), true, "TARGET_ROLE_METADATA_DELETE", "INDETERMINATE");
                throw new BusinessException("DS 新增角色当前元数据行与本次创建 ID 不匹配，阻断回滚");
            }
            if (webUiId != null) {
                ClusterServiceRoleInstanceWebuis webui = roleWebuis.getById(webUiId);
                if (webUiDeleted) {
                    if (webui != null || roleWebuis.getRoleInstanceWebUi(roleInstanceId) != null) {
                        throw new BusinessException("DS 已删除 WebUI 回执与当前状态不匹配，拒绝续接");
                    }
                } else if (webui == null || !Objects.equals(webui.getServiceRoleInstanceId(), roleInstanceId)
                        || !Objects.equals(webui.getServiceInstanceId(), attempt.getServiceInstanceId())) {
                    stopWithFailure(attempt.getUpgradeId(), true, "TARGET_ROLE_WEBUI_DELETE", "INDETERMINATE");
                    throw new BusinessException("DS 新增角色 WebUI 当前归属与本次创建回执不匹配，阻断回滚");
                }
            }
            created.add(new CreatedTargetRoleMetadata(role, roleInstanceId, webUiId));
        }

        for (CreatedTargetRoleMetadata metadata : created) {
            ServiceRoleInfo role = metadata.role();
            Integer webUiId = metadata.webUiId();
            if (webUiId != null && !("DELETED:" + webUiId).equals(operationState(requireAttempt(attempt.getUpgradeId()),
                    role.getHostname(), role.getName(), "TARGET_ROLE_WEBUI_DELETE"))) {
                recordOperation(attempt.getUpgradeId(), "TARGET_ROLE_WEBUI_DELETE", role.getHostname(),
                        role.getName(), "IN_PROGRESS", null);
                if (!roleWebuis.removeById(webUiId) || roleWebuis.getById(webUiId) != null) {
                    stopWithFailure(attempt.getUpgradeId(), true, "TARGET_ROLE_WEBUI_DELETE", "INDETERMINATE");
                    throw new BusinessException("DS 新增角色 WebUI 删除结果无法确认");
                }
                recordOperation(attempt.getUpgradeId(), "TARGET_ROLE_WEBUI_DELETE", role.getHostname(),
                        role.getName(), "DELETED:" + webUiId, null);
            }
            recordOperation(attempt.getUpgradeId(), "TARGET_ROLE_METADATA_DELETE", role.getHostname(),
                    role.getName(), "IN_PROGRESS", null);
            if (!roleInstances.removeById(metadata.roleInstanceId())
                    || roleInstances.getById(metadata.roleInstanceId()) != null) {
                stopWithFailure(attempt.getUpgradeId(), true, "TARGET_ROLE_METADATA_DELETE", "INDETERMINATE");
                throw new BusinessException("DS 新增角色元数据删除结果无法确认");
            }
            recordOperation(attempt.getUpgradeId(), "TARGET_ROLE_METADATA_DELETE", role.getHostname(),
                    role.getName(), "DELETED:" + metadata.roleInstanceId(), null);
        }
    }

    public void restoreSourceMetadata(DsUpgradeAttemptEntity attempt, List<ServiceRoleInfo> sources) {
        JSONObject plan = parseObjectOrEmpty(attempt.getNodePlanJson());
        for (ServiceRoleInfo role : sources) {
            recordOperation(attempt.getUpgradeId(), "RESTORE_SOURCE_METADATA", role.getHostname(),
                    role.getName(), "IN_PROGRESS", null);
            ClusterServiceRoleInstanceEntity instance = roleInstances.getOneServiceRole(
                    role.getName(), role.getHostname(), attempt.getClusterId());
            if (!matchesRoleInstance(instance, attempt, role)) {
                stopWithFailure(attempt.getUpgradeId(), true, "RESTORE_SOURCE_METADATA", "INDETERMINATE");
                throw new BusinessException("DS 原角色元数据行缺失或归属不匹配，阻断旧角色启动");
            }
            JSONObject node = plan.getJSONObject(role.getHostname());
            String installDir = node == null ? null : node.getString("currentInstallDir");
            if (StringUtils.isBlank(installDir)) {
                stopWithFailure(attempt.getUpgradeId(), true, "RESTORE_SOURCE_METADATA", "INDETERMINATE");
                throw new BusinessException("DS 原角色缺少固定安装目录，阻断旧角色启动");
            }
            String installHome = Constants.INSTALL_PATH + Constants.SLASH + installDir;
            ServiceConfigUtils.generateClusterVariable(attempt.getClusterId(), GlobalVariables.ROOT,
                    DS_SERVICE_NAME + "." + GlobalVariables.INSTALL_PATH, installHome);
            ServiceConfigUtils.generateClusterVariable(attempt.getClusterId(), DS_SERVICE_NAME,
                    role.getName() + "." + GlobalVariables.INSTALL_PATH, installHome);

            var externalLink = role.getExternalLink();
            boolean hasLink = externalLink != null && StringUtils.isNotBlank(externalLink.getUrl())
                    && StringUtils.isNotBlank(externalLink.getName());
            ClusterServiceRoleInstanceWebuis webui = roleWebuis.getRoleInstanceWebUi(instance.getId());
            if (webui != null && (!Objects.equals(webui.getServiceRoleInstanceId(), instance.getId())
                    || !Objects.equals(webui.getServiceInstanceId(), attempt.getServiceInstanceId()))) {
                stopWithFailure(attempt.getUpgradeId(), true, "RESTORE_SOURCE_METADATA", "INDETERMINATE");
                throw new BusinessException("DS 原角色 WebUI 元数据归属不匹配，阻断旧角色启动");
            }
            if (hasLink) {
                if (webui == null) {
                    webui = new ClusterServiceRoleInstanceWebuis();
                }
                webui.setWebUrl(externalLink.getUrl());
                webui.setServiceInstanceId(attempt.getServiceInstanceId());
                webui.setServiceRoleInstanceId(instance.getId());
                webui.setName(externalLink.getName() + "(" + role.getHostname() + ")");
                if (!roleWebuis.saveOrUpdate(webui)) {
                    stopWithFailure(attempt.getUpgradeId(), true, "RESTORE_SOURCE_METADATA", "INDETERMINATE");
                    throw new BusinessException("DS 原角色 WebUI 写入失败");
                }
                ClusterServiceRoleInstanceWebuis readback = roleWebuis.getRoleInstanceWebUi(instance.getId());
                if (readback == null || !Objects.equals(readback.getServiceRoleInstanceId(), instance.getId())
                        || !Objects.equals(readback.getServiceInstanceId(), attempt.getServiceInstanceId())
                        || !Objects.equals(readback.getWebUrl(), externalLink.getUrl())
                        || !Objects.equals(readback.getName(), externalLink.getName() + "(" + role.getHostname() + ")")) {
                    stopWithFailure(attempt.getUpgradeId(), true, "RESTORE_SOURCE_METADATA", "INDETERMINATE");
                    throw new BusinessException("DS 原角色 WebUI 读回不匹配");
                }
            } else if (webui != null && (!roleWebuis.removeById(webui.getId())
                    || roleWebuis.getById(webui.getId()) != null)) {
                stopWithFailure(attempt.getUpgradeId(), true, "RESTORE_SOURCE_METADATA", "INDETERMINATE");
                throw new BusinessException("DS 原角色 WebUI 还原结果无法确认");
            }
            String rolePathKey = DS_SERVICE_NAME + "." + role.getName() + "." + GlobalVariables.INSTALL_PATH;
            if (!Objects.equals(installHome, GlobalVariables.getValue(attempt.getClusterId(), rolePathKey))) {
                stopWithFailure(attempt.getUpgradeId(), true, "RESTORE_SOURCE_METADATA", "INDETERMINATE");
                throw new BusinessException("DS 原角色安装目录变量的内存读回不匹配");
            }
            JSONObject restoredMetadata = new JSONObject();
            restoredMetadata.put("readbackBasis", "IN_MEMORY_GLOBAL_VARIABLES_AND_WEBUI_DATABASE");
            restoredMetadata.put("installHome", installHome);
            recordOperation(attempt.getUpgradeId(), "RESTORE_SOURCE_METADATA", role.getHostname(),
                    role.getName(), JSON.toJSONString(restoredMetadata), null);
        }
        ServiceRoleInfo master = sourceMaster(attempt);
        JSONObject masterPlan = plan.getJSONObject(master.getHostname());
        if (masterPlan == null || StringUtils.isBlank(masterPlan.getString("currentInstallDir"))) {
            stopWithFailure(attempt.getUpgradeId(), true, "RESTORE_SOURCE_METADATA", "INDETERMINATE");
            throw new BusinessException("DS 原 Master 缺少固定安装目录，阻断旧角色启动");
        }
        String masterInstallHome = Constants.INSTALL_PATH + Constants.SLASH
                + masterPlan.getString("currentInstallDir");
        ServiceConfigUtils.generateClusterVariable(attempt.getClusterId(), GlobalVariables.ROOT,
                DS_SERVICE_NAME + "." + GlobalVariables.INSTALL_PATH, masterInstallHome);
        String rootPathKey = GlobalVariables.ROOT + "." + DS_SERVICE_NAME + "." + GlobalVariables.INSTALL_PATH;
        if (!Objects.equals(masterInstallHome, GlobalVariables.getValue(attempt.getClusterId(), rootPathKey))) {
            stopWithFailure(attempt.getUpgradeId(), true, "RESTORE_SOURCE_METADATA", "INDETERMINATE");
            throw new BusinessException("DS 原程序全局安装目录变量的内存读回不匹配");
        }
        JSONObject rootMetadata = new JSONObject();
        rootMetadata.put("readbackBasis", "IN_MEMORY_GLOBAL_VARIABLES");
        rootMetadata.put("installHome", masterInstallHome);
        recordOperation(attempt.getUpgradeId(), "RESTORE_SOURCE_GLOBAL_PATH", master.getHostname(),
                "_service", JSON.toJSONString(rootMetadata), null);
    }

    private boolean isSourceRole(DsUpgradeAttemptEntity attempt, ServiceRoleInfo role) {
        JSONObject snapshot = parseObjectOrEmpty(attempt.getRoleSnapshotJson());
        JSONArray sources = snapshot.getJSONArray("source");
        if (sources == null) {
            return false;
        }
        for (int index = 0; index < sources.size(); index++) {
            JSONObject source = sources.getJSONObject(index);
            if (source != null && Objects.equals(source.getString("roleName"), role.getName())
                    && Objects.equals(source.getString("hostname"), role.getHostname())) {
                return true;
            }
        }
        return false;
    }

    private boolean matchesRoleInstance(ClusterServiceRoleInstanceEntity instance,
                                        DsUpgradeAttemptEntity attempt, ServiceRoleInfo role) {
        return instance != null && instance.getId() != null
                && Objects.equals(instance.getServiceId(), attempt.getServiceInstanceId())
                && Objects.equals(instance.getClusterId(), attempt.getClusterId())
                && Objects.equals(instance.getServiceRoleName(), role.getName())
                && Objects.equals(instance.getHostname(), role.getHostname());
    }

    public void bindTargetRoles(String upgradeId, List<ServiceRoleInfo> roles) {
        if (roles == null || roles.isEmpty()) {
            throw new BusinessException("DS 部署 DAG 没有目标角色，拒绝执行");
        }
        DsUpgradeAttemptEntity attempt = requireAttempt(upgradeId);
        JSONObject snapshot = parseObjectOrEmpty(attempt.getRoleSnapshotJson());
        List<Map<String, Object>> target = new ArrayList<>();
        for (ServiceRoleInfo role : roles) {
            String installDir = packageFor(frameServices.getById(attempt.getTargetFrameServiceId()), role,
                    role.getHostname()).decompressPackageName();
            target.add(roleIdentity(role.getName(), role.getHostname(), role.getRoleType() == null ? null
                    : role.getRoleType().name(), installDir));
        }
        snapshot.put("target", target);
        attempts.updateRoleSnapshot(upgradeId, JSON.toJSONString(snapshot));
    }

    public List<ServiceRoleInfo> sourceRoles(DsUpgradeAttemptEntity attempt) {
        return rolesFromSnapshot(attempt, true);
    }

    public ServiceRoleInfo sourceMaster(DsUpgradeAttemptEntity attempt) {
        return sourceRoles(attempt).stream()
                .filter(role -> MASTER_ROLE_NAME.equalsIgnoreCase(role.getName()))
                .filter(role -> StringUtils.isNotBlank(role.getHostname()))
                .min(Comparator.comparing(ServiceRoleInfo::getHostname))
                .orElseThrow(() -> new BusinessException("DS 升级尝试缺少已记录的旧版 MasterServer"));
    }

    public List<ServiceRoleInfo> targetRoles(DsUpgradeAttemptEntity attempt) {
        return rolesFromSnapshot(attempt, false);
    }

    public List<ServiceRoleInfo> targetRolesToStopForRollback(DsUpgradeAttemptEntity attempt,
                                                              List<ServiceRoleInfo> targets) {
        JSONObject nodes = parseObjectOrEmpty(attempt.getNodeStateJson());
        Map<String, ServiceRoleInfo> targetByIdentity = new HashMap<>();
        for (ServiceRoleInfo target : targets) {
            targetByIdentity.put(roleIdentityKey(target.getHostname(), target.getName()), target);
        }

        List<ServiceRoleInfo> selected = new ArrayList<>();
        for (ServiceRoleInfo target : targets) {
            String state = operationState(attempt, target.getHostname(), target.getName(), "START_TARGET_ROLE");
            if (mayHaveReceivedStart(state)) {
                selected.add(target);
            }
        }
        for (String hostname : nodes.keySet()) {
            JSONObject node = nodes.getJSONObject(hostname);
            if (node == null) {
                continue;
            }
            for (String roleName : node.keySet()) {
                JSONObject role = node.getJSONObject(roleName);
                if (role != null && mayHaveReceivedStart(role.getString("START_TARGET_ROLE"))
                        && !targetByIdentity.containsKey(roleIdentityKey(hostname, roleName))) {
                    throw new BusinessException("DS 回滚找不到曾发出启动命令的固定目标角色：" + roleName + "@" + hostname);
                }
            }
        }
        return selected;
    }

    public DsUpgradeRequest nodeRequest(DsUpgradeAttemptEntity attempt, DsUpgradeOperation operation,
                                        ServiceRoleInfo targetRole) {
        FrameServiceEntity source = attempt.getSourceFrameServiceId() == null ? null
                : frameServices.getById(attempt.getSourceFrameServiceId());
        FrameServiceEntity target = frameServices.getById(attempt.getTargetFrameServiceId());
        if ("UPGRADE".equals(attempt.getOperationKind())) {
            validatePinnedDefinition(source, attempt.getSourceDdlMd5(), "源");
        } else if (source != null || StringUtils.isNotBlank(attempt.getSourceDdlMd5())) {
            throw new BusinessException("DS 新装尝试不应绑定源版本定义");
        }
        validatePinnedDefinition(target, attempt.getTargetDdlMd5(), "目标");
        ServiceInfo targetInfo = parseServiceInfo(target);
        DsSchemaUpgradePolicy policy = targetInfo.getSchemaUpgrade();
        validatePackageDigest(policy);
        if ("UPGRADE".equals(attempt.getOperationKind())) {
            DsVersionPolicy.validate(attempt.getSourceProgramVersion(), attempt.getTargetProgramVersion(), policy);
        }
        PackageRef targetPackage = packageFor(target, targetRole, targetRole.getHostname());

        DsUpgradeRequest.Builder request = DsUpgradeRequest.newBuilder()
                .setOperation(operation)
                .setUpgradeId(attempt.getUpgradeId())
                .setClusterId(attempt.getClusterId())
                .setServiceInstanceId(attempt.getServiceInstanceId())
                .setTargetInstallDir(targetPackage.decompressPackageName())
                .setTargetVersion(attempt.getTargetProgramVersion())
                .setTargetPackage(targetPackage.packageName())
                .setTargetPackageSha256(attempt.getTargetPackageSha256());
        if (StringUtils.isNotBlank(attempt.getSchemaFingerprint())) {
            request.setExpectedSchemaFingerprint(attempt.getSchemaFingerprint());
        }
        if (source != null) {
            if (operation == DsUpgradeOperation.MIGRATE_SCHEMA || operation == DsUpgradeOperation.INSPECT_SCHEMA) {
                request.setCurrentInstallDir(attempt.getCurrentInstallDir());
            }
            if (operation == DsUpgradeOperation.MIGRATE_SCHEMA) {
                request.setSourceProgramVersion(attempt.getSourceProgramVersion())
                        .setSourceSchemaVersion(attempt.getSourceSchemaVersion());
            }
            if (operation == DsUpgradeOperation.PREPARE_NODE || operation == DsUpgradeOperation.RESTORE_NODE
                    || operation == DsUpgradeOperation.INSPECT_NODE) {
                JSONObject plan = parseObjectOrEmpty(attempt.getNodePlanJson())
                        .getJSONObject(targetRole.getHostname());
                if (plan == null) {
                    throw new BusinessException("DS 节点计划中没有目标主机：" + targetRole.getHostname());
                }
                String kind = plan.getString("nodeKind");
                DsNodeKind nodeKind = "EXISTING".equals(kind) ? DsNodeKind.EXISTING
                        : "ADDED".equals(kind) ? DsNodeKind.ADDED : DsNodeKind.DS_NODE_KIND_UNSPECIFIED;
                if (nodeKind == DsNodeKind.DS_NODE_KIND_UNSPECIFIED
                        || !Objects.equals(plan.getString("targetInstallDir"), targetPackage.decompressPackageName())
                        || !Objects.equals(plan.getString("stableLink"), PkgInstallPathUtils.getLinkDirName(targetPackage))) {
                    throw new BusinessException("DS 节点计划与目标程序目录或稳定链接不匹配");
                }
                request.setNodeKind(nodeKind)
                        .setTargetInstallDir(plan.getString("targetInstallDir"))
                        .setStableLink(plan.getString("stableLink"))
                        .setSourceProgramVersion(attempt.getSourceProgramVersion());
                if (nodeKind == DsNodeKind.EXISTING) {
                    if (StringUtils.isBlank(plan.getString("currentInstallDir"))) {
                        throw new BusinessException("DS 原有节点缺少原程序目录");
                    }
                    request.setCurrentInstallDir(plan.getString("currentInstallDir"));
                } else if (StringUtils.isNotBlank(plan.getString("currentInstallDir"))) {
                    throw new BusinessException("DS 新增节点不得伪造原程序目录");
                }
            }
        }
        if (policy != null) {
            request.setMinimumSourceVersion(policy.getMinimumSourceVersion());
            if (policy.getBlockedSourceRanges() != null) {
                policy.getBlockedSourceRanges().stream().map(range -> com.datasophon.grpc.api.DsSourceVersionRange
                        .newBuilder()
                        .setMinimumInclusive(range.getMinimumInclusive())
                        .setMaximumExclusive(range.getMaximumExclusive())
                        .setReason(range.getReason())
                        .build()).forEach(request::addBlockedSourceRanges);
            }
        }
        return request.build();
    }

    public DsUpgradeStatusResponse confirmRollbackStop(Integer clusterId, String upgradeId,
                                                       Boolean confirmed, String username) {
        DsUpgradeAttemptEntity attempt = requireAttempt(upgradeId);
        validateRollbackAttempt(clusterId, attempt);
        return attempts.withRollbackExecutionLock(attempt.getServiceInstanceId(),
                () -> confirmRollbackStopLocked(clusterId, upgradeId, confirmed, username));
    }

    private DsUpgradeStatusResponse confirmRollbackStopLocked(Integer clusterId, String upgradeId,
                                                              Boolean confirmed, String username) {
        DsUpgradeAttemptEntity attempt = requireAttempt(upgradeId);
        validateRollbackAttempt(clusterId, attempt);
        if (!Boolean.TRUE.equals(confirmed) || StringUtils.isBlank(username)) {
            throw new BusinessException("第一次回滚确认必须明确确认停止新版角色");
        }
        DsUpgradePhase phase = DsUpgradePhase.valueOf(attempt.getPhase());
        if (phase == DsUpgradePhase.ROLLBACK_WAIT_BACKUP_RESTORE
                || phase == DsUpgradePhase.ROLLBACK_RESTORING_NODES
                || phase == DsUpgradePhase.ROLLBACK_STARTING_OLD || phase == DsUpgradePhase.ROLLED_BACK) {
            return DsUpgradeStatusResponse.from(attempt);
        }
        if (phase == DsUpgradePhase.PREPARED || phase.isTerminal()) {
            throw new BusinessException("DS 升级尚未进入可回滚阶段");
        }
        requireRollbackNodePlan(attempt);
        DsUpgradeAttemptEntity active = attempts.findActive(attempt.getServiceInstanceId());
        if (active != null && !Objects.equals(active.getUpgradeId(), upgradeId)) {
            throw new BusinessException("该 DS 实例已有其他未收口尝试，不能开始回滚");
        }
        attempts.beginRollbackAfterAdmission(upgradeId);
        attempt = requireAttempt(upgradeId);
        List<ServiceRoleInfo> sources = sourceRoles(attempt);
        List<ServiceRoleInfo> targets = targetRoles(attempt);
        ServiceRoleInfo sourceMaster = sourceMaster(attempt);
        List<ServiceRoleInfo> targetsToStop = targetRolesToStopForRollback(attempt, targets);

        targetsToStop.sort(Comparator.comparing(ServiceRoleInfo::getSortNum,
                Comparator.nullsLast(Comparator.reverseOrder())));
        for (ServiceRoleInfo role : targetsToStop) {
            role.setCommandType(CommandType.STOP_SERVICE);
            role.setUpgradeId(upgradeId);
            role.setExpectedPackageSha256(attempt.getTargetPackageSha256());
            recordOperation(upgradeId, "ROLLBACK_STOP_TARGET", role.getHostname(), role.getName(), "IN_PROGRESS", null);
            try {
                ExecResult result = ServiceLifecycleUtils.stopService(role);
                boolean stopped = result != null && result.isSuccess()
                        && "DS_STOP_VERIFIED".equals(result.getExecOut());
                recordOperation(upgradeId, "ROLLBACK_STOP_TARGET", role.getHostname(), role.getName(),
                        stopped ? "DS_STOP_VERIFIED" : "INDETERMINATE", null);
                if (!stopped) {
                    stopWithFailure(upgradeId, true, "ROLLBACK_STOP_TARGET", "INDETERMINATE");
                    throw new BusinessException("新版 DS 角色未取得明确退出回执，不能进入备份恢复确认");
                }
            } catch (BusinessException e) {
                throw e;
            } catch (Exception e) {
                stopWithFailure(upgradeId, true, "ROLLBACK_STOP_TARGET", "INDETERMINATE");
                throw new BusinessException("新版 DS 角色停止结果不确定，不能进入备份恢复确认");
            }
        }

        ensureSourceRolesStoppedForRollback(attempt, sources, sourceMaster);

        DsUpgradeReply inspectReply;
        try {
            inspectReply = verifyMigrationQuiescence(requireAttempt(upgradeId), sourceMaster);
        } catch (BusinessException e) {
            stopWithFailure(upgradeId, true, "ROLLBACK_INSPECT_SCHEMA", "INDETERMINATE");
            throw new BusinessException("DS 数据库迁移静默读回未确认，回滚停止关口保持关闭");
        }
        if (inspectReply == null || !upgradeId.equals(inspectReply.getUpgradeId())
                || inspectReply.getResult() != DsUpgradeResult.MIGRATION_QUIESCENT
                || !Objects.equals(attempt.getSchemaFingerprint(), inspectReply.getSchemaFingerprint())
                || !attempt.getTargetPackageSha256().equalsIgnoreCase(inspectReply.getTargetPackageSha256())) {
            stopWithFailure(upgradeId, true, "ROLLBACK_INSPECT_SCHEMA", "INDETERMINATE");
            throw new BusinessException("DS 数据库身份或迁移静默状态无法证明，回滚停止关口保持关闭");
        }
        attempts.finishRollbackStop(upgradeId, username, new Date(), "ROLLBACK_STOP_TARGET",
                targetsToStop.isEmpty() ? "NO_TARGET_START_DISPATCHED" : "DS_STOP_VERIFIED");
        return DsUpgradeStatusResponse.from(requireAttempt(upgradeId));
    }

    private void ensureSourceRolesStoppedForRollback(DsUpgradeAttemptEntity attempt, List<ServiceRoleInfo> sources,
                                                     ServiceRoleInfo sourceMaster) {
        boolean migrationMayHaveRun = migrationMayHaveRun(attempt, sourceMaster.getHostname());
        for (ServiceRoleInfo role : sources) {
            if (sourceRoleStopVerified(attempt, role)) {
                continue;
            }
            if (migrationMayHaveRun) {
                stopWithFailure(attempt.getUpgradeId(), true, "ROLLBACK_STOP_OLD_ROLE", "INDETERMINATE");
                throw new BusinessException("Schema 迁移可能已派发，但旧版角色缺少精确停止回执，禁止确认手工还库");
            }
            if (role.getRoleType() == com.datasophon.common.enums.ServiceRoleType.CLIENT) {
                recordOperation(attempt.getUpgradeId(), "ROLLBACK_STOP_OLD_ROLE", role.getHostname(), role.getName(),
                        "CLIENT_NO_PROCESS", null);
                continue;
            }

            role.setCommandType(CommandType.STOP_SERVICE);
            role.setUpgradeId(null);
            role.setExpectedPackageSha256(null);
            recordOperation(attempt.getUpgradeId(), "ROLLBACK_STOP_OLD_ROLE", role.getHostname(), role.getName(),
                    "IN_PROGRESS", null);
            try {
                ExecResult result = ServiceLifecycleUtils.stopService(role);
                boolean stopped = result != null && result.isSuccess()
                        && "DS_STOP_VERIFIED".equals(result.getExecOut());
                recordOperation(attempt.getUpgradeId(), "ROLLBACK_STOP_OLD_ROLE", role.getHostname(), role.getName(),
                        stopped ? "DS_STOP_VERIFIED" : "INDETERMINATE", null);
                if (!stopped) {
                    stopWithFailure(attempt.getUpgradeId(), true, "ROLLBACK_STOP_OLD_ROLE", "INDETERMINATE");
                    throw new BusinessException("旧版 DS 角色没有明确退出回执，禁止确认手工还库");
                }
            } catch (BusinessException e) {
                throw e;
            } catch (Exception e) {
                recordOperation(attempt.getUpgradeId(), "ROLLBACK_STOP_OLD_ROLE", role.getHostname(), role.getName(),
                        "INDETERMINATE", null);
                stopWithFailure(attempt.getUpgradeId(), true, "ROLLBACK_STOP_OLD_ROLE", "INDETERMINATE");
                throw new BusinessException("旧版 DS 角色停止结果不确定，禁止确认手工还库");
            }
        }
    }

    private boolean sourceRoleStopVerified(DsUpgradeAttemptEntity attempt, ServiceRoleInfo role) {
        String stopState = operationState(attempt, role.getHostname(), role.getName(), "STOP_OLD_ROLE");
        String rollbackStopState = operationState(attempt, role.getHostname(), role.getName(), "ROLLBACK_STOP_OLD_ROLE");
        String required = role.getRoleType() == com.datasophon.common.enums.ServiceRoleType.CLIENT
                ? "CLIENT_NO_PROCESS"
                : "DS_STOP_VERIFIED";
        return required.equals(stopState) || required.equals(rollbackStopState);
    }

    private boolean migrationMayHaveRun(DsUpgradeAttemptEntity attempt, String sourceMasterHostname) {
        String migrationState = operationState(attempt, sourceMasterHostname, "_service", "MIGRATE_SCHEMA");
        if (StringUtils.isNotBlank(migrationState) && !"REJECTED_UNTOUCHED".equals(migrationState)) {
            return true;
        }
        return hasOperation(attempt, "PREPARE_NODE") || hasOperation(attempt, "INSTALL_TARGET_ROLE")
                || hasOperation(attempt, "CONFIGURE_TARGET_ROLE") || hasOperation(attempt, "START_TARGET_ROLE");
    }

    private boolean hasOperation(DsUpgradeAttemptEntity attempt, String operation) {
        JSONObject nodes = parseObjectOrEmpty(attempt.getNodeStateJson());
        for (String hostname : nodes.keySet()) {
            JSONObject node = nodes.getJSONObject(hostname);
            if (node == null) {
                continue;
            }
            for (String roleName : node.keySet()) {
                JSONObject role = node.getJSONObject(roleName);
                if (role != null && StringUtils.isNotBlank(role.getString(operation))) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean mayHaveReceivedStart(String state) {
        return StringUtils.isNotBlank(state) && !"NOT_DISPATCHED".equals(state);
    }

    private String roleIdentityKey(String hostname, String roleName) {
        return StringUtils.defaultString(hostname) + "\u0000" + StringUtils.defaultString(roleName);
    }

    public DsUpgradeStatusResponse confirmBackupRestored(Integer clusterId, String upgradeId,
                                                         Boolean confirmed, String backupReference,
                                                         String username) {
        DsUpgradeAttemptEntity attempt = requireAttempt(upgradeId);
        validateRollbackAttempt(clusterId, attempt);
        return attempts.withRollbackExecutionLock(attempt.getServiceInstanceId(),
                () -> confirmBackupRestoredLocked(clusterId, upgradeId, confirmed, backupReference, username));
    }

    private DsUpgradeStatusResponse confirmBackupRestoredLocked(Integer clusterId, String upgradeId,
                                                                Boolean confirmed, String backupReference,
                                                                String username) {
        DsUpgradeAttemptEntity attempt = requireAttempt(upgradeId);
        validateRollbackAttempt(clusterId, attempt);
        DsUpgradePhase phase = DsUpgradePhase.valueOf(attempt.getPhase());
        if (!Boolean.TRUE.equals(confirmed) || StringUtils.isBlank(username)
                || !Objects.equals(attempt.getBackupReference(), StringUtils.trimToEmpty(backupReference))) {
            throw new BusinessException("第二次回滚确认必须匹配同一备份引用，并确认数据库已恢复");
        }
        if (phase != DsUpgradePhase.ROLLBACK_WAIT_BACKUP_RESTORE
                && phase != DsUpgradePhase.ROLLBACK_RESTORING_NODES
                && phase != DsUpgradePhase.ROLLBACK_STARTING_OLD && phase != DsUpgradePhase.ROLLED_BACK) {
            throw new BusinessException("DS 尝试不在可确认或续接的备份恢复阶段");
        }
        if (phase != DsUpgradePhase.ROLLBACK_WAIT_BACKUP_RESTORE
                && (StringUtils.isBlank(attempt.getBackupRestoreConfirmedBy())
                        || attempt.getBackupRestoreConfirmedTime() == null)) {
            throw new BusinessException("DS 已保存的第二次确认缺失，拒绝推断备份已经恢复");
        }
        if (phase == DsUpgradePhase.ROLLED_BACK) {
            return DsUpgradeStatusResponse.from(attempt);
        }
        JSONObject plan = phase == DsUpgradePhase.ROLLBACK_STARTING_OLD ? null : requireRollbackNodePlan(attempt);
        List<ServiceRoleInfo> sources = sourceRoles(attempt);
        List<ServiceRoleInfo> targets = targetRoles(attempt);
        ServiceRoleInfo sourceMaster = sourceMaster(attempt);
        if (phase == DsUpgradePhase.ROLLBACK_WAIT_BACKUP_RESTORE) {
            attempts.beginBackupRestore(upgradeId, username, new Date());
        }
        attempt = requireAttempt(upgradeId);

        if (plan != null) {
            for (String hostname : new TreeSet<>(plan.keySet())) {
                if ("NODE_PREPARED".equals(operationState(attempt, hostname, "_service", "PREPARE_NODE"))) {
                    recoverPreparedNodeEvidence(requireAttempt(upgradeId), hostname);
                }
            }
            Map<String, ServiceRoleInfo> targetRoleByHost = new HashMap<>();
            for (ServiceRoleInfo role : targets) {
                targetRoleByHost.putIfAbsent(role.getHostname(), role);
            }
            for (String hostname : new TreeSet<>(plan.keySet())) {
                String prepared = operationState(attempt, hostname, "_service", "PREPARE_NODE");
                if (StringUtils.isBlank(prepared) || "NOT_DISPATCHED".equals(prepared)
                        || "REJECTED_UNTOUCHED".equals(prepared)) {
                    continue;
                }
                if (!"NODE_PREPARED".equals(prepared)) {
                    stopWithFailure(upgradeId, true, "RESTORE_NODE", "INDETERMINATE");
                    throw new BusinessException("DS 节点准备状态未知，拒绝推断为可安全恢复");
                }
                ServiceRoleInfo targetRole = targetRoleByHost.get(hostname);
                if (targetRole == null) {
                    stopWithFailure(upgradeId, true, "RESTORE_NODE", "INDETERMINATE");
                    throw new BusinessException("DS 已准备节点不在固定目标角色快照中，拒绝恢复");
                }
                DsUpgradeRequest restore = nodeRequest(attempt, DsUpgradeOperation.RESTORE_NODE, targetRole);
                recordOperation(upgradeId, "RESTORE_NODE", hostname, null, "IN_PROGRESS", null);
                try {
                    DsUpgradeReply reply = workerCalls.executeDsUpgrade(hostname, restore, 60);
                    boolean matched = reply != null && upgradeId.equals(reply.getUpgradeId())
                            && reply.getResult() == DsUpgradeResult.NODE_RESTORED
                            && attempt.getTargetPackageSha256().equalsIgnoreCase(reply.getTargetPackageSha256())
                            && nodeReceiptMatches(attempt, hostname, DsUpgradeOperation.RESTORE_NODE, reply);
                    recordOperation(upgradeId, "RESTORE_NODE", hostname, null,
                            matched ? "NODE_RESTORED" : "INDETERMINATE", reply);
                    if (!matched) {
                        stopWithFailure(upgradeId, true, "RESTORE_NODE", "INDETERMINATE");
                        throw new BusinessException("DS 节点恢复没有可确认回执，保留人工核验关口");
                    }
                    recordNodeOriginalState(upgradeId, hostname, DsUpgradeOperation.RESTORE_NODE, reply);
                } catch (BusinessException e) {
                    throw e;
                } catch (RuntimeException e) {
                    stopWithFailure(upgradeId, true, "RESTORE_NODE", "INDETERMINATE");
                    throw new BusinessException("DS 节点恢复 RPC 结果不确定，保留人工核验关口");
                }
            }
        }

        DsUpgradeReply restored = inspectSchema(attempt, sourceMaster, "ROLLBACK_SCHEMA_READBACK");
        if (!schemaReplyMatches(restored, upgradeId, attempt.getSchemaFingerprint(), attempt.getSourceSchemaVersion())) {
            stopWithFailure(upgradeId, true, "ROLLBACK_SCHEMA_READBACK", "INDETERMINATE");
            throw new BusinessException("旧库最终读回不匹配，禁止启动旧 DS 程序");
        }
        attempts.updateSchemaIdentity(upgradeId, restored.getSchemaVersion(), restored.getSchemaFingerprint());
        if (phase != DsUpgradePhase.ROLLBACK_STARTING_OLD) {
            removeCreatedTargetRoleMetadata(attempt, targets);
            restoreSourceMetadata(attempt, sources);
            attempts.transition(upgradeId, DsUpgradePhase.ROLLBACK_RESTORING_NODES,
                    DsUpgradePhase.ROLLBACK_STARTING_OLD, "ROLLBACK_START_OLD", "IN_PROGRESS", "");
        }
        List<ServiceRoleInfo> orderedSources = new ArrayList<>(sources);
        orderedSources.sort(Comparator.comparing(ServiceRoleInfo::getSortNum,
                Comparator.nullsLast(Comparator.naturalOrder())));
        for (ServiceRoleInfo role : orderedSources) {
            role.setCommandType(CommandType.START_SERVICE);
            role.setUpgradeId(null);
            role.setExpectedPackageSha256(null);
            try {
                String previousStart = operationState(requireAttempt(upgradeId), role.getHostname(), role.getName(),
                        "ROLLBACK_START_OLD");
                if (StringUtils.isNotBlank(previousStart)
                        && role.getRoleType() != com.datasophon.common.enums.ServiceRoleType.CLIENT) {
                    ExecResult currentStatus = new ServiceStatusHandler().handlerRequest(role);
                    if (currentStatus != null && currentStatus.isSuccess()) {
                        ServiceCommandUtils.updateServiceRoleState(CommandType.START_SERVICE, role.getName(), role.getHostname(),
                                role.getClusterId(), ServiceRoleState.RUNNING);
                        recordOperation(upgradeId, "ROLLBACK_START_OLD", role.getHostname(), role.getName(), "SUCCEEDED", null);
                        continue;
                    }
                    if (currentStatus == null || !"DS_STOP_VERIFIED".equals(currentStatus.getExecOut())) {
                        stopWithFailure(upgradeId, true, "ROLLBACK_START_OLD", "INDETERMINATE");
                        throw new BusinessException("旧版 DS 角色状态未知，拒绝重放启动命令");
                    }
                }
                recordOperation(upgradeId, "ROLLBACK_START_OLD", role.getHostname(), role.getName(), "IN_PROGRESS", null);
                ExecResult started = ServiceLifecycleUtils.startService(role, false);
                ExecResult status = role.getRoleType() == com.datasophon.common.enums.ServiceRoleType.CLIENT
                        ? ExecResult.success("CLIENT_NO_PROCESS")
                        : new ServiceStatusHandler().handlerRequest(role);
                if (started == null || !started.isSuccess() || status == null || !status.isSuccess()) {
                    stopWithFailure(upgradeId, true, "ROLLBACK_START_OLD", "INDETERMINATE");
                    throw new BusinessException("旧版 DS 角色启动或状态核验未通过");
                }
                ServiceCommandUtils.updateServiceRoleState(CommandType.START_SERVICE, role.getName(), role.getHostname(),
                        role.getClusterId(), ServiceRoleState.RUNNING);
                recordOperation(upgradeId, "ROLLBACK_START_OLD", role.getHostname(), role.getName(), "SUCCEEDED", null);
            } catch (BusinessException e) {
                throw e;
            } catch (Exception e) {
                stopWithFailure(upgradeId, true, "ROLLBACK_START_OLD", "INDETERMINATE");
                throw new BusinessException("旧版 DS 角色启动结果不确定，保留人工核验关口");
            }
        }
        attempts.finishRollback(upgradeId);
        return DsUpgradeStatusResponse.from(requireAttempt(upgradeId));
    }

    public void assertCommandAllowed(Integer serviceInstanceId, String commandId, CommandType commandType) {
        if (serviceInstanceId == null) {
            return;
        }
        DsUpgradeAttemptEntity active = attempts.findActive(serviceInstanceId);
        if (active == null) {
            return;
        }
        boolean isDeploymentCommand = CommandType.INSTALL_SERVICE.equals(commandType)
                || CommandType.UPGRADE_SERVICE.equals(commandType);
        boolean matchesAttempt = isDeploymentCommand
                && Objects.equals(active.getCommandId(), commandId)
                && DsUpgradePhase.valueOf(active.getPhase()) == DsUpgradePhase.PREPARED
                && Objects.equals(active.getOperationKind(),
                        CommandType.INSTALL_SERVICE.equals(commandType) ? "INSTALL" : "UPGRADE");
        if (matchesAttempt) {
            if ("UPGRADE".equals(active.getOperationKind())) {
                assertBackupConfirmation(active);
            }
            return;
        }
        boolean matchesOperatorStop = CommandType.STOP_SERVICE.equals(commandType)
                && DsUpgradePhase.valueOf(active.getPhase()) == DsUpgradePhase.STOPPING_OPERATOR
                && Objects.equals(active.getOperatorStopCommandId(), commandId);
        if (matchesOperatorStop) {
            return;
        }
        throw new BusinessException("DS 服务存在未收口升级尝试，当前操作被互斥保护阻止");
    }

    public void assertDeploymentAdmission(ClusterServiceInstanceEntity instance, FrameServiceEntity target,
                                          CommandType commandType) {
        if (instance == null || !isDs(instance.getServiceName())) {
            return;
        }
        attempts.lockServiceInstance(instance.getId());
        if (attempts.hasPendingCommand(instance.getId())) {
            throw new BusinessException("DS 服务仍有等待或执行中的命令，拒绝创建部署命令");
        }
        DsUpgradeAttemptEntity active = attempts.findActive(instance.getId());
        if (active == null) {
            return;
        }
        boolean preparedUpgrade = CommandType.UPGRADE_SERVICE.equals(commandType)
                && "UPGRADE".equals(active.getOperationKind())
                && DsUpgradePhase.valueOf(active.getPhase()) == DsUpgradePhase.PREPARED
                && Objects.equals(active.getTargetFrameServiceId(), target.getId());
        if (!preparedUpgrade) {
            throw new BusinessException("DS 服务已有未收口升级尝试，拒绝创建新的部署命令");
        }
    }

    public void assertCommandAdmission(ClusterServiceInstanceEntity instance, CommandType commandType,
                                       String commandId) {
        if (instance == null || !isDs(instance.getServiceName())) {
            return;
        }
        attempts.lockServiceInstance(instance.getId());
        DsUpgradeAttemptEntity active = attempts.findActive(instance.getId());
        if (active == null) {
            return;
        }
        if (CommandType.STOP_SERVICE.equals(commandType)
                && DsUpgradePhase.valueOf(active.getPhase()) == DsUpgradePhase.AWAITING_ACCEPTANCE) {
            if (attempts.hasPendingCommand(instance.getId())) {
                throw new BusinessException("DS 服务仍有等待或执行中的命令，拒绝创建停止命令");
            }
            attempts.reserveOperatorStop(active.getUpgradeId(), instance.getId(), commandId);
            return;
        }
        throw new BusinessException("DS 服务存在未收口升级尝试，当前操作被互斥保护阻止");
    }

    public ClusterServiceInstanceEntity lockInstanceForCommand(ClusterServiceInstanceEntity instance) {
        if (instance == null || !isDs(instance.getServiceName())) {
            return instance;
        }
        return attempts.lockServiceInstance(instance.getId());
    }

    public void assertReplayAdmission(ServiceNode serviceNode) {
        if (serviceNode == null || !isDs(serviceNode.getServiceName())) {
            return;
        }
        Integer serviceInstanceId = serviceInstanceId(serviceNode);
        if (serviceInstanceId == null) {
            return;
        }
        attempts.lockServiceInstance(serviceInstanceId);
        assertCommandAllowed(serviceInstanceId, serviceNode.getCommandId(), serviceNode.getCommandType());
        if (CommandType.INSTALL_SERVICE.equals(serviceNode.getCommandType())
                || CommandType.UPGRADE_SERVICE.equals(serviceNode.getCommandType())) {
            attempts.requirePendingDagCommand(serviceInstanceId, serviceNode.getCommandId(), serviceNode.getCommandType());
        }
    }

    private Integer serviceInstanceId(ServiceNode serviceNode) {
        List<List<ServiceRoleInfo>> roleGroups = new ArrayList<>();
        if (serviceNode.getMasterRoles() != null) {
            roleGroups.add(serviceNode.getMasterRoles());
        }
        if (serviceNode.getClientRoles() != null) {
            roleGroups.add(serviceNode.getClientRoles());
        }
        if (serviceNode.getWorkerRoles() != null) {
            roleGroups.add(serviceNode.getWorkerRoles());
        }
        for (List<ServiceRoleInfo> roles : roleGroups) {
            for (ServiceRoleInfo role : roles) {
                if (role.getServiceInstanceId() != null) {
                    return role.getServiceInstanceId();
                }
            }
        }
        return null;
    }

    public DsUpgradeAttemptEntity operatorStopAttempt(Integer serviceInstanceId, String commandId) {
        DsUpgradeAttemptEntity attempt = attempts.findActiveByOperatorStopCommand(commandId);
        if (attempt == null || !Objects.equals(attempt.getServiceInstanceId(), serviceInstanceId)
                || !Objects.equals(attempt.getActiveServiceInstanceId(), serviceInstanceId)
                || DsUpgradePhase.valueOf(attempt.getPhase()) != DsUpgradePhase.STOPPING_OPERATOR) {
            return null;
        }
        return attempt;
    }

    public List<ServiceRoleInfo> targetRolesForOperatorStop(DsUpgradeAttemptEntity attempt,
                                                            List<String> selectedRoleHosts) {
        List<ServiceRoleInfo> target = targetRoles(attempt);
        List<String> sourceRoleHosts = sourceRoles(attempt).stream()
                .map(role -> role.getName() + "@" + role.getHostname())
                .toList();
        boolean allSourceSelected = sourceRoleHosts.stream().allMatch(selectedRoleHosts::contains);
        if (allSourceSelected) {
            target.forEach(role -> role.setCommandType(CommandType.STOP_SERVICE));
            return target;
        }
        List<ServiceRoleInfo> selected = target.stream()
                .filter(role -> selectedRoleHosts.contains(role.getName() + "@" + role.getHostname()))
                .toList();
        if (selected.size() != selectedRoleHosts.size()) {
            throw new BusinessException("DS 待验收停止选择的角色与固定目标定义不匹配");
        }
        selected.forEach(role -> role.setCommandType(CommandType.STOP_SERVICE));
        return selected;
    }

    public void finishOperatorStop(Integer serviceInstanceId, String commandId) {
        DsUpgradeAttemptEntity attempt = operatorStopAttempt(serviceInstanceId, commandId);
        if (attempt == null) {
            throw new BusinessException("DS 普通停止没有对应的受保护尝试");
        }
        attempts.finishOperatorStop(attempt.getUpgradeId(), commandId);
    }

    public void assertMutable(Integer serviceInstanceId, String operation) {
        DsUpgradeAttemptEntity active = attempts.findActive(serviceInstanceId);
        if (active != null) {
            throw new BusinessException("DS 服务升级处于 " + active.getPhase() + "，拒绝" + operation);
        }
    }

    public void assertMutableIfDs(ClusterServiceInstanceEntity instance, String operation) {
        if (instance == null || !isDs(instance.getServiceName())) {
            return;
        }
        attempts.lockServiceInstance(instance.getId());
        DsUpgradeAttemptEntity active = attempts.findActive(instance.getId());
        boolean preparedForDeployment = active != null
                && "UPGRADE".equals(active.getOperationKind())
                && DsUpgradePhase.valueOf(active.getPhase()) == DsUpgradePhase.PREPARED
                && active.getCommandId() == null;
        if (active != null && !preparedForDeployment) {
            throw new BusinessException("DS 服务升级处于 " + active.getPhase() + "，拒绝" + operation);
        }
    }

    public void assertMutable(Integer clusterId, String serviceName, String operation) {
        if (!isDs(serviceName)) {
            return;
        }
        ClusterServiceInstanceEntity instance = serviceInstances
                .getServiceInstanceByClusterIdAndServiceName(clusterId, serviceName);
        if (instance != null) {
            assertMutable(instance.getId(), operation);
        }
    }

    public DsUpgradeAttemptEntity requireAttempt(String upgradeId) {
        DsUpgradeAttemptEntity attempt = attempts.findByUpgradeId(upgradeId);
        if (attempt == null) {
            throw new BusinessException("DS 升级尝试不存在");
        }
        return attempt;
    }

    private ClusterInfoEntity requirePhysicalCluster(Integer clusterId) {
        ClusterInfoEntity cluster = clusters.getById(clusterId);
        if (cluster == null || cluster.getArchType() != ClusterArchType.physical) {
            throw new BusinessException("DS 升级仅支持物理集群");
        }
        return cluster;
    }

    private void validateDefinitions(ClusterInfoEntity cluster, FrameServiceEntity source, FrameServiceEntity target) {
        if (source == null || target == null
                || !isDs(source.getServiceName()) || !isDs(target.getServiceName())
                || !Objects.equals(cluster.getClusterFrame(), source.getFrameCode())
                || !Objects.equals(cluster.getClusterFrame(), target.getFrameCode())) {
            throw new BusinessException("DS 源/目标服务定义与集群框架不匹配");
        }
    }

    private void validateDdlDigests(FrameServiceEntity source, FrameServiceEntity target) {
        if (StringUtils.isBlank(source.getServiceJsonMd5()) || StringUtils.isBlank(target.getServiceJsonMd5())) {
            throw new BusinessException("DS 源或目标 DDL 缺少固定摘要");
        }
    }

    private ServiceInfo parseServiceInfo(FrameServiceEntity service) {
        if (StringUtils.isBlank(service.getServiceJson())) {
            throw new BusinessException("DS 服务定义内容为空");
        }
        ServiceInfo info = JSON.parseObject(service.getServiceJson(), ServiceInfo.class);
        if (info == null || !isDs(info.getName()) || StringUtils.isBlank(info.getVersion())) {
            throw new BusinessException("DS 服务定义名称或版本无效");
        }
        if (!Objects.equals(service.getServiceVersion(), info.getVersion())) {
            throw new BusinessException("DS 服务定义版本与数据库索引不一致");
        }
        return info;
    }

    private Map<String, FrameServiceRoleEntity> roleDefinitions(Integer frameServiceId) {
        List<FrameServiceRoleEntity> definitions = frameServiceRoles.getAllServiceRoleList(frameServiceId);
        Map<String, FrameServiceRoleEntity> byName = new HashMap<>();
        if (definitions != null) {
            for (FrameServiceRoleEntity definition : definitions) {
                byName.put(definition.getServiceRoleName(), definition);
            }
        }
        return byName;
    }

    private ServiceRoleInfo sourceRoleInfo(FrameServiceEntity source,
                                           Map<String, FrameServiceRoleEntity> roleDefinitions,
                                           ClusterServiceRoleInstanceEntity installedRole,
                                           Integer clusterId, Integer serviceInstanceId) {
        FrameServiceRoleEntity definition = roleDefinitions.get(installedRole.getServiceRoleName());
        if (definition == null || StringUtils.isBlank(definition.getServiceRoleJson())) {
            throw new BusinessException("旧版 DS DDL 缺少已安装角色定义：" + installedRole.getServiceRoleName());
        }
        ServiceRoleInfo roleInfo = JSON.parseObject(definition.getServiceRoleJson(), ServiceRoleInfo.class);
        roleInfo.setName(installedRole.getServiceRoleName());
        roleInfo.setParentName(DS_SERVICE_NAME);
        roleInfo.setFrameCode(source.getFrameCode());
        roleInfo.setClusterId(clusterId);
        roleInfo.setServiceInstanceId(serviceInstanceId);
        roleInfo.setHostname(installedRole.getHostname());
        roleInfo.setArchInfoMap(ServicePkgNameUtils.getArchInfo(source));
        roleInfo.setMetaPath(source.getMetaPath());
        roleInfo.setFrameServiceId(source.getId());
        roleInfo.setUpgradeId(null);
        roleInfo.setExpectedPackageSha256(null);
        return roleInfo;
    }

    private List<ServiceRoleInfo> rolesFromSnapshot(DsUpgradeAttemptEntity attempt, boolean source) {
        Integer frameServiceId = source ? attempt.getSourceFrameServiceId() : attempt.getTargetFrameServiceId();
        if (frameServiceId == null) {
            return List.of();
        }
        FrameServiceEntity service = frameServices.getById(frameServiceId);
        String pinnedMd5 = source ? attempt.getSourceDdlMd5() : attempt.getTargetDdlMd5();
        validatePinnedDefinition(service, pinnedMd5, source ? "源" : "目标");
        ServiceInfo serviceInfo = parseServiceInfo(service);
        Map<String, FrameServiceRoleEntity> definitions = roleDefinitions(frameServiceId);
        JSONObject snapshot = parseObjectOrEmpty(attempt.getRoleSnapshotJson());
        JSONArray entries = snapshot.getJSONArray(source ? "source" : "target");
        if (entries == null || entries.isEmpty()) {
            return List.of();
        }
        List<ServiceRoleInfo> roles = new ArrayList<>();
        for (int index = 0; index < entries.size(); index++) {
            JSONObject identity = entries.getJSONObject(index);
            String roleName = identity.getString("roleName");
            String hostname = identity.getString("hostname");
            FrameServiceRoleEntity definition = definitions.get(roleName);
            if (definition == null || StringUtils.isBlank(definition.getServiceRoleJson())) {
                throw new BusinessException((source ? "旧" : "目标") + "版 DS DDL 缺少已记录角色定义：" + roleName);
            }
            ServiceRoleInfo role = JSON.parseObject(definition.getServiceRoleJson(), ServiceRoleInfo.class);
            if (role == null) {
                throw new BusinessException("DS 角色定义无效：" + roleName);
            }
            role.setName(roleName);
            role.setParentName(DS_SERVICE_NAME);
            role.setFrameCode(service.getFrameCode());
            role.setClusterId(attempt.getClusterId());
            role.setServiceInstanceId(attempt.getServiceInstanceId());
            role.setHostname(hostname);
            role.setArchInfoMap(ServicePkgNameUtils.getArchInfo(service));
            role.setMetaPath(service.getMetaPath());
            role.setFrameServiceId(service.getId());
            role.setCreateDecompressDir(serviceInfo.getCreateDecompressDir());
            role.setUpgradeId(!source && "UPGRADE".equals(attempt.getOperationKind())
                    ? attempt.getUpgradeId()
                    : null);
            role.setExpectedPackageSha256(attempt.getTargetPackageSha256());
            if (source) {
                role.setExpectedPackageSha256(null);
            }
            com.datasophon.api.strategy.ServiceRoleStrategy strategy =
                    com.datasophon.api.strategy.ServiceRoleStrategyContext.getServiceRoleHandler(roleName);
            if (strategy != null) {
                strategy.handlerServiceRoleInfo(role, hostname);
            }
            roles.add(role);
        }
        return roles;
    }

    private Map<String, Object> roleIdentity(String roleName, String hostname, String roleType, String installDir) {
        Map<String, Object> identity = new HashMap<>();
        identity.put("roleName", roleName);
        identity.put("hostname", hostname);
        identity.put("roleType", roleType);
        identity.put("installDir", installDir);
        return identity;
    }

    private JSONObject parseObjectOrEmpty(String json) {
        if (StringUtils.isBlank(json)) {
            return new JSONObject();
        }
        JSONObject object = JSON.parseObject(json);
        return object == null ? new JSONObject() : object;
    }

    private List<JSONObject> parseHistory(String json) {
        if (StringUtils.isBlank(json)) {
            return new ArrayList<>();
        }
        JSONArray array = JSON.parseArray(json);
        if (array == null) {
            return new ArrayList<>();
        }
        List<JSONObject> history = new ArrayList<>(array.size());
        for (int i = 0; i < array.size(); i++) {
            JSONObject event = array.getJSONObject(i);
            if (event != null) {
                history.add(event);
            }
        }
        return history;
    }

    private void validatePinnedDefinition(FrameServiceEntity service, String pinnedMd5, String label) {
        if (service == null || StringUtils.isBlank(pinnedMd5)
                || !Objects.equals(service.getServiceJsonMd5(), pinnedMd5)) {
            throw new BusinessException("DS " + label + " DDL 已变化或不可读，拒绝继续操作");
        }
    }

    public String operationState(DsUpgradeAttemptEntity attempt, String hostname, String roleName,
                                 String operation) {
        JSONObject nodes = parseObjectOrEmpty(attempt.getNodeStateJson());
        JSONObject node = nodes.getJSONObject(hostname);
        JSONObject role = node == null ? null : node.getJSONObject(roleName);
        return role == null ? null : role.getString(operation);
    }

    private void validateRollbackAttempt(Integer clusterId, DsUpgradeAttemptEntity attempt) {
        if (!Objects.equals(clusterId, attempt.getClusterId()) || !"UPGRADE".equals(attempt.getOperationKind())) {
            throw new BusinessException("DS 回滚尝试不属于指定集群或不是升级操作");
        }
    }

    private JSONObject requireRollbackNodePlan(DsUpgradeAttemptEntity attempt) {
        try {
            JSONObject plan = parseObjectOrEmpty(attempt.getNodePlanJson());
            if (!plan.isEmpty()) {
                return plan;
            }
        } catch (JSONException ignored) {
            // Invalid persisted data cannot be used to infer the rollback scope.
        }
        throw new BusinessException("DS 固定节点计划缺失或无效，拒绝开始回滚");
    }

    private DsUpgradeReply inspectSchema(DsUpgradeAttemptEntity attempt, ServiceRoleInfo master, String operation) {
        DsUpgradeRequest inspect = DsUpgradeRequest.newBuilder()
                .setOperation(DsUpgradeOperation.INSPECT_SCHEMA)
                .setUpgradeId(attempt.getUpgradeId())
                .setClusterId(attempt.getClusterId())
                .setServiceInstanceId(attempt.getServiceInstanceId())
                .setCurrentInstallDir(attempt.getCurrentInstallDir())
                .setSourceProgramVersion(attempt.getSourceProgramVersion())
                .setExpectedSchemaFingerprint(attempt.getSchemaFingerprint())
                .build();
        try {
            DsUpgradeReply reply = workerCalls.executeDsUpgrade(master.getHostname(), inspect, 60);
            recordOperation(attempt.getUpgradeId(), operation, master.getHostname(), null,
                    reply == null ? "INDETERMINATE" : reply.getResult().name(), reply);
            return reply;
        } catch (RuntimeException e) {
            recordOperation(attempt.getUpgradeId(), operation, master.getHostname(), null,
                    "INDETERMINATE", null);
            throw new BusinessException("DS 数据库恢复读回 RPC 结果不确定");
        }
    }

    private DsUpgradeReply verifyMigrationQuiescence(DsUpgradeAttemptEntity attempt, ServiceRoleInfo master) {
        DsUpgradeRequest request = DsUpgradeRequest.newBuilder()
                .setOperation(DsUpgradeOperation.VERIFY_MIGRATION_QUIESCENCE)
                .setUpgradeId(attempt.getUpgradeId())
                .setClusterId(attempt.getClusterId())
                .setServiceInstanceId(attempt.getServiceInstanceId())
                .setCurrentInstallDir(attempt.getCurrentInstallDir())
                .setSourceProgramVersion(attempt.getSourceProgramVersion())
                .setExpectedSchemaFingerprint(attempt.getSchemaFingerprint())
                .setTargetPackageSha256(attempt.getTargetPackageSha256())
                .setSchemaMutationDispatched(migrationMayHaveRun(attempt, master.getHostname()))
                .build();
        try {
            DsUpgradeReply reply = workerCalls.executeDsUpgrade(master.getHostname(), request, 60);
            recordOperation(attempt.getUpgradeId(), "ROLLBACK_INSPECT_SCHEMA", master.getHostname(), null,
                    reply == null ? "INDETERMINATE" : reply.getResult().name(), reply);
            return reply;
        } catch (RuntimeException e) {
            recordOperation(attempt.getUpgradeId(), "ROLLBACK_INSPECT_SCHEMA", master.getHostname(), null,
                    "INDETERMINATE", null);
            throw new BusinessException("DS 迁移静默检查结果不确定");
        }
    }

    private void verifyAcceptanceSchema(DsUpgradeAttemptEntity attempt, ServiceRoleInfo role) {
        DsUpgradeRequest request = nodeRequest(attempt, DsUpgradeOperation.VERIFY_SCHEMA, role);
        recordOperation(attempt.getUpgradeId(), "ACCEPTANCE_VERIFY_SCHEMA", role.getHostname(), null,
                "IN_PROGRESS", null);
        DsUpgradeReply reply;
        try {
            reply = workerCalls.executeDsUpgrade(role.getHostname(), request, 60);
        } catch (RuntimeException e) {
            recordOperation(attempt.getUpgradeId(), "ACCEPTANCE_VERIFY_SCHEMA", role.getHostname(), null,
                    "INDETERMINATE", null);
            throw new BusinessException("DS 目标 Schema 验收读回 RPC 结果不确定：" + role.getHostname());
        }
        recordOperation(attempt.getUpgradeId(), "ACCEPTANCE_VERIFY_SCHEMA", role.getHostname(), null,
                reply == null ? "INDETERMINATE" : reply.getResult().name(), reply);
        if (reply == null || !attempt.getUpgradeId().equals(reply.getUpgradeId())
                || reply.getResult() != DsUpgradeResult.SCHEMA_VERIFIED
                || !attempt.getTargetProgramVersion().equals(reply.getSchemaVersion())
                || !Objects.equals(attempt.getSchemaFingerprint(), reply.getSchemaFingerprint())
                || !attempt.getTargetPackageSha256().equalsIgnoreCase(reply.getTargetPackageSha256())) {
            throw new BusinessException("DS 目标 Schema、库身份或制品验收读回不匹配：" + role.getHostname());
        }
    }

    private boolean schemaReplyMatches(DsUpgradeReply reply, String upgradeId, String expectedFingerprint,
                                       String expectedVersion) {
        return reply != null && upgradeId.equals(reply.getUpgradeId())
                && reply.getResult() == DsUpgradeResult.SCHEMA_VERSION_READ
                && StringUtils.isNotBlank(reply.getSchemaVersion())
                && StringUtils.equals(expectedFingerprint, reply.getSchemaFingerprint())
                && (expectedVersion == null || expectedVersion.equals(reply.getSchemaVersion()));
    }

    private PackageRef packageFor(FrameServiceEntity service, ServiceRoleInfo role, String hostname) {
        ClusterHostDO host = hosts.getClusterHostByHostname(hostname);
        if (host == null || StringUtils.isBlank(host.getCpuArchitecture())) {
            throw new BusinessException("无法解析 DS 角色主机架构：" + hostname);
        }
        Map<String, ArchInfo> serviceArchInfo = ServicePkgNameUtils.getArchInfo(service);
        ArchInfo archInfo = serviceArchInfo.get(host.getCpuArchitecture());
        if (archInfo == null) {
            archInfo = serviceArchInfo.get(ServicePkgNameUtils.COMMON_ARCH);
        }
        if (archInfo == null || StringUtils.isBlank(archInfo.getPackageName())
                || StringUtils.isBlank(archInfo.getDecompressPackageName())) {
            throw new BusinessException("DS DDL 缺少主机架构对应的包名或解压目录：" + hostname);
        }
        return new PackageRef(DS_SERVICE_NAME, role.getName(), archInfo.getPackageName(), archInfo.getDecompressPackageName());
    }

    private Map<String, Object> roleIdentity(ClusterServiceRoleInstanceEntity role, String installDir) {
        Map<String, Object> identity = new HashMap<>();
        identity.put("roleInstanceId", role.getId());
        identity.put("roleGroupId", role.getRoleGroupId());
        identity.put("roleName", role.getServiceRoleName());
        identity.put("hostname", role.getHostname());
        identity.put("roleType", role.getRoleType() == null ? null : role.getRoleType().name());
        identity.put("installDir", installDir);
        return identity;
    }

    private void requireSchemaReadback(DsUpgradeReply reply, String upgradeId) {
        if (reply == null || !upgradeId.equals(reply.getUpgradeId())
                || reply.getResult() != DsUpgradeResult.SCHEMA_VERSION_READ
                || StringUtils.isBlank(reply.getSchemaVersion())
                || StringUtils.isBlank(reply.getSchemaFingerprint())) {
            throw new BusinessException("DS 旧库只读核对未得到可确认版本与库身份回执");
        }
    }

    private JSONObject schemaReceipt(String operation, DsUpgradeReply reply, Date recordedAt) {
        JSONObject receipt = new JSONObject();
        receipt.put("operation", operation);
        receipt.put("result", reply.getResult().name());
        receipt.put("upgradeId", reply.getUpgradeId());
        receipt.put("schemaVersion", reply.getSchemaVersion());
        receipt.put("schemaFingerprint", reply.getSchemaFingerprint());
        receipt.put("targetPackageSha256", reply.getTargetPackageSha256());
        receipt.put("recordedAt", recordedAt);
        return receipt;
    }

    private void validatePackageDigest(DsSchemaUpgradePolicy policy) {
        if (policy == null || StringUtils.isBlank(policy.getPackageSha256())
                || !policy.getPackageSha256().matches("(?i)[0-9a-f]{64}")) {
            throw new BusinessException("DS 目标 DDL 缺少有效制品 SHA-256");
        }
        if (StringUtils.isBlank(policy.getMinimumSourceVersion())) {
            throw new BusinessException("DS 目标 DDL 缺少 schemaUpgrade 最低源版本");
        }
        DsVersionPolicy.compare(policy.getMinimumSourceVersion(), policy.getMinimumSourceVersion());
        if (policy.getBlockedSourceRanges() != null) {
            for (DsSchemaUpgradePolicy.BlockedSourceRange range : policy.getBlockedSourceRanges()) {
                if (range == null || StringUtils.isBlank(range.getMinimumInclusive())
                        || StringUtils.isBlank(range.getMaximumExclusive()) || StringUtils.isBlank(range.getReason())
                        || DsVersionPolicy.compare(range.getMinimumInclusive(), range.getMaximumExclusive()) >= 0) {
                    throw new BusinessException("DS schemaUpgrade 包含无效的 blockedSourceRanges");
                }
            }
        }
    }

    private boolean isDs(String serviceName) {
        return DS_SERVICE_NAME.equalsIgnoreCase(serviceName);
    }

    private static final class NodePlanBuilder {

        private final TreeSet<String> sourceRoleNames = new TreeSet<>();
        private final TreeSet<String> targetRoleNames = new TreeSet<>();
        private final TreeSet<String> currentInstallDirs = new TreeSet<>();
        private final TreeSet<String> targetInstallDirs = new TreeSet<>();
        private final TreeSet<String> stableLinks = new TreeSet<>();
    }

    private record CreatedTargetRoleMetadata(ServiceRoleInfo role, Integer roleInstanceId, Integer webUiId) {
    }

    private record PackageRef(String serviceName, String serviceRoleName, String packageName,
                              String decompressPackageName) implements ServiceRoleResource {

    @Override
    public String getServiceName() {
        return serviceName;
    }

    @Override
    public String getServiceRoleName() {
        return serviceRoleName;
    }

    @Override
    public String getPackageName() {
        return packageName;
    }

    @Override
    public String getDecompressPackageName() {
        return decompressPackageName;
    }
}}
