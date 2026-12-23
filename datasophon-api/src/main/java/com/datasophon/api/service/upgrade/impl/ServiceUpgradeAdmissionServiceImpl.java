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

package com.datasophon.api.service.upgrade.impl;

import com.datasophon.api.dag.model.DagDefinition;
import com.datasophon.api.dto.upgrade.ServiceUpgradeCandidateResponse;
import com.datasophon.api.dto.upgrade.ServiceUpgradeCandidateResponse.Candidate;
import com.datasophon.api.dto.upgrade.ServiceUpgradeConfigPreviewResponse;
import com.datasophon.api.dto.upgrade.ServiceUpgradeExecuteResponse;
import com.datasophon.api.dto.upgrade.ServiceUpgradePrepareRequest;
import com.datasophon.api.dto.upgrade.ServiceUpgradeStatusResponse;
import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.load.GlobalVariables;
import com.datasophon.api.master.DAGExecutor;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.ClusterInfoService;
import com.datasophon.api.service.ClusterServiceInstanceRoleGroupService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.ClusterServiceRoleGroupConfigService;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.service.FrameServiceRoleService;
import com.datasophon.api.service.FrameServiceService;
import com.datasophon.api.service.cmd.ClusterServiceCommandHostCommandService;
import com.datasophon.api.service.cmd.ClusterServiceCommandHostService;
import com.datasophon.api.service.cmd.ClusterServiceCommandService;
import com.datasophon.api.service.dag.DAGService;
import com.datasophon.api.service.host.ClusterHostService;
import com.datasophon.api.service.upgrade.ServiceMigrationAdapter;
import com.datasophon.api.service.upgrade.ServiceUpgradeAdmissionService;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore;
import com.datasophon.api.service.upgrade.ServiceUpgradeConfigMerger;
import com.datasophon.api.service.upgrade.ServiceUpgradePhase;
import com.datasophon.api.service.upgrade.UpgradeJson;
import com.datasophon.api.strategy.ServiceRoleStrategyContext;
import com.datasophon.api.utils.ServiceCommandUtils;
import com.datasophon.api.utils.ServiceConfigUtils;
import com.datasophon.api.utils.ServicePkgNameUtils;
import com.datasophon.common.Constants;
import com.datasophon.common.cache.CacheUtils;
import com.datasophon.common.cache.Namespace;
import com.datasophon.common.command.ServiceRoleResource;
import com.datasophon.common.command.dag.DAGExecCommand;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.enums.ServiceRoleType;
import com.datasophon.common.model.ArchInfo;
import com.datasophon.common.model.Generators;
import com.datasophon.common.model.ServiceConfig;
import com.datasophon.common.model.ServiceInfo;
import com.datasophon.common.model.ServiceNode;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.model.ServiceUpgradePolicy;
import com.datasophon.common.model.upgrade.NodePlanEntry;
import com.datasophon.common.model.upgrade.RoleSnapshotPayload;
import com.datasophon.common.model.upgrade.RoleSnapshotPayload.RoleSnapshotItem;
import com.datasophon.common.utils.PkgInstallPathUtils;
import com.datasophon.common.utils.PlaceholderUtils;
import com.datasophon.common.utils.SemanticVersionUtils;
import com.datasophon.common.utils.Sha256Utils;
import com.datasophon.dao.entity.ClusterHostDO;
import com.datasophon.dao.entity.ClusterInfoEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceRoleGroup;
import com.datasophon.dao.entity.ClusterServiceRoleGroupConfig;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.dao.entity.FrameServiceRoleEntity;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.dao.entity.cmd.ClusterServiceCommandEntity;
import com.datasophon.dao.entity.cmd.ClusterServiceCommandHostCommandEntity;
import com.datasophon.dao.entity.cmd.ClusterServiceCommandHostEntity;
import com.datasophon.dao.entity.dag.NodeDefinitionEntity;
import com.datasophon.dao.enums.ClusterArchType;
import com.datasophon.dao.enums.ClusterState;
import com.datasophon.dao.enums.CommandState;
import com.datasophon.dao.enums.ServiceState;
import com.datasophon.grpc.api.ServiceSourceVersionRange;
import com.datasophon.grpc.api.ServiceUpgradeOperation;
import com.datasophon.grpc.api.ServiceUpgradeReply;
import com.datasophon.grpc.api.ServiceUpgradeRequest;
import com.datasophon.grpc.api.ServiceUpgradeResult;

import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.alibaba.fastjson2.JSONObject;
import com.fasterxml.jackson.core.type.TypeReference;

import cn.hutool.core.collection.CollectionUtil;
import cn.hutool.core.date.DatePattern;
import cn.hutool.core.date.DateUtil;
import cn.hutool.core.util.IdUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Generic physical-cluster upgrade admission, preview, preparation, and standalone execution service.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ServiceUpgradeAdmissionServiceImpl implements ServiceUpgradeAdmissionService {

    private static final String DEFAULT_ROLE_GROUP_TYPE = "default";

    private final ServiceUpgradeAttemptStore attempts;
    private final ClusterInfoService clusters;
    private final ClusterServiceInstanceService serviceInstances;
    private final ClusterServiceRoleInstanceService roleInstances;
    private final ClusterServiceInstanceRoleGroupService roleGroups;
    private final ClusterServiceRoleGroupConfigService roleGroupConfigs;
    private final FrameServiceService frameServices;
    private final FrameServiceRoleService frameServiceRoles;
    private final ClusterHostService hosts;
    private final ClusterServiceCommandService commandService;
    private final ClusterServiceCommandHostService commandHostService;
    private final ClusterServiceCommandHostCommandService hostCommandService;
    private final DAGService dagService;
    private final PlatformTransactionManager transactionManager;
    @Lazy
    private final DAGExecutor dagExecutor;
    private final WorkerCallAdapter workerCalls;
    private final List<ServiceMigrationAdapter> migrationAdapters;

    @Override
    public ServiceUpgradeCandidateResponse candidates(Integer clusterId, Integer serviceInstanceId) {
        ClusterInfoEntity cluster = requirePhysicalCluster(clusterId);
        ClusterServiceInstanceEntity instance = requireClusterInstance(clusterId, serviceInstanceId);
        FrameServiceEntity current = frameServices.getById(instance.getFrameServiceId());
        if (current == null) {
            throw new BusinessException("服务实例当前绑定版本定义不存在");
        }
        List<FrameServiceEntity> versions = frameServices.lambdaQuery()
                .eq(FrameServiceEntity::getFrameCode, cluster.getClusterFrame())
                .eq(FrameServiceEntity::getServiceName, instance.getServiceName())
                .list();

        List<Candidate> candidateList = new ArrayList<>();
        List<ClusterHostDO> clusterHosts = hosts.getHostListByClusterId(clusterId);
        for (FrameServiceEntity target : versions) {
            if (Objects.equals(target.getId(), current.getId())) {
                continue;
            }
            ServiceUpgradePolicy policy = resolvePolicy(target);
            ServiceUpgradePolicy.UpgradeMode mode = effectiveMode(target.getServiceName(), policy);
            boolean requiresBackup = mode == ServiceUpgradePolicy.UpgradeMode.STATEFUL_FULL_STOP
                    || (policy != null && policy.isRequiresBackup());
            boolean requiresAcceptance = policy == null || policy.isRequiresAcceptance();
            String incompatibleReason = checkCompatibilityReason(current.getServiceVersion(), target, policy);
            if (incompatibleReason == null) {
                incompatibleReason = checkClusterArchitecture(target, clusterHosts);
            }
            candidateList.add(new Candidate(
                    target.getId(),
                    target.getServiceVersion(),
                    mode,
                    requiresBackup,
                    requiresAcceptance,
                    incompatibleReason == null,
                    incompatibleReason));
        }
        candidateList.sort((a, b) -> compareVersionsSafe(b.getVersion(), a.getVersion()));
        return new ServiceUpgradeCandidateResponse(
                instance.getId(),
                instance.getServiceName(),
                current.getId(),
                current.getServiceVersion(),
                candidateList);
    }

    private String checkClusterArchitecture(FrameServiceEntity target, List<ClusterHostDO> clusterHosts) {
        if (clusterHosts == null || clusterHosts.isEmpty()) {
            return "集群缺少可核验的主机架构信息";
        }
        ServiceRoleInfo packageRole = new ServiceRoleInfo();
        packageRole.setArchInfoMap(ServicePkgNameUtils.getArchInfo(target));
        for (ClusterHostDO host : clusterHosts) {
            if (StringUtils.isBlank(host.getCpuArchitecture())) {
                return "主机 " + host.getHostname() + " 缺少 CPU 架构信息";
            }
            ArchInfo arch = ServicePkgNameUtils.getArchInfo(packageRole, host.getCpuArchitecture());
            if (arch == null || StringUtils.isAnyBlank(arch.getPackageName(), arch.getDecompressPackageName())) {
                return "目标版本缺少主机 " + host.getHostname() + " 的 " + host.getCpuArchitecture() + " 架构安装包";
            }
        }
        return null;
    }

    @Override
    public ServiceUpgradeConfigPreviewResponse configPreview(Integer clusterId, Integer serviceInstanceId,
                                                             Integer targetFrameServiceId) {
        ClusterInfoEntity cluster = requirePhysicalCluster(clusterId);
        ClusterServiceInstanceEntity instance = requireClusterInstance(clusterId, serviceInstanceId);
        FrameServiceEntity source = frameServices.getById(instance.getFrameServiceId());
        FrameServiceEntity target = requireMatchingDefinition(cluster, instance.getServiceName(), targetFrameServiceId, "目标");
        ClusterServiceRoleGroupConfig saved = roleGroupConfigs.getConfigByRoleGroupId(
                requireDefaultRoleGroup(serviceInstanceId).getId());
        return ServiceUpgradeConfigMerger.preview(serviceInstanceId, source, target, saved);
    }

    @Override
    public ServiceUpgradeStatusResponse prepare(Integer clusterId, ServiceUpgradePrepareRequest request, String username) {
        if (!Boolean.TRUE.equals(request.getSchedulingDrained()) || StringUtils.isBlank(username)) {
            throw new BusinessException("升级准备必须确认业务调度已排空并提供操作人");
        }
        requireClusterInstance(clusterId, request.getServiceInstanceId());
        return attempts.withExecutionLock(request.getServiceInstanceId(), () -> prepareUnderLock(clusterId, request, username));
    }

    private ServiceUpgradeStatusResponse prepareUnderLock(Integer clusterId,
                                                          ServiceUpgradePrepareRequest request,
                                                          String username) {
        ClusterServiceInstanceEntity instance = requireClusterInstance(clusterId, request.getServiceInstanceId());
        ClusterInfoEntity cluster = requirePhysicalCluster(clusterId);
        if (ServiceState.WAIT_INSTALL.equals(instance.getServiceState())) {
            throw new BusinessException("未完成首次安装的服务不能发起升级");
        }
        if (attempts.hasPendingCommand(instance.getId())) {
            throw new BusinessException("服务实例仍有在途命令，拒绝准备升级");
        }
        if (attempts.findActive(instance.getId()) != null) {
            throw new BusinessException("服务实例已有未收口升级尝试");
        }

        FrameServiceEntity source = requireMatchingDefinition(cluster, instance.getServiceName(),
                instance.getFrameServiceId(), "源");
        FrameServiceEntity target = requireMatchingDefinition(cluster, instance.getServiceName(),
                request.getTargetFrameServiceId(), "目标");
        if (Objects.equals(source.getId(), target.getId())) {
            throw new BusinessException("目标版本与当前绑定版本相同");
        }
        validateDdlDigests(source, target);

        ServiceInfo sourceInfo = parseServiceInfo(source);
        ServiceInfo targetInfo = parseServiceInfo(target);
        ServiceUpgradePolicy policy = resolvePolicy(target);
        ServiceUpgradePolicy.UpgradeMode mode = effectiveMode(instance.getServiceName(), policy);
        String incompatibleReason = checkCompatibilityReason(sourceInfo.getVersion(), target, policy);
        if (incompatibleReason != null) {
            throw new BusinessException(incompatibleReason);
        }

        if (request.getConfigOverrides() != null && !request.getConfigOverrides().isEmpty()) {
            var saved = roleGroupConfigs.getConfigByRoleGroupId(requireDefaultRoleGroup(instance.getId()).getId());
            ServiceUpgradeConfigMerger.validateOverrides(source, target, saved, request.getConfigOverrides());
        }

        boolean backupRequired = mode == ServiceUpgradePolicy.UpgradeMode.STATEFUL_FULL_STOP
                || (policy != null && policy.isRequiresBackup());
        if (backupRequired && (!Boolean.TRUE.equals(request.getBackupRecoverabilityConfirmed())
                || StringUtils.isBlank(request.getBackupReference()))) {
            throw new BusinessException("有状态或强备升级必须提供备份标识并确认可恢复性");
        }

        List<ClusterServiceRoleInstanceEntity> installedRoles = roleInstances
                .getServiceRoleInstanceListByServiceId(instance.getId());
        if (installedRoles.isEmpty()) {
            throw new BusinessException("服务实例缺少已安装角色记录");
        }

        Map<String, FrameServiceRoleEntity> sourceDefinitions = roleDefinitions(source.getId());
        List<RoleSnapshotItem> sourceSnapshot = new ArrayList<>();
        TreeSet<String> currentInstallDirs = new TreeSet<>();
        TreeSet<String> targetInstallDirs = new TreeSet<>();
        TreeSet<String> stableLinks = new TreeSet<>();
        TreeSet<String> targetPackages = new TreeSet<>();
        for (ClusterServiceRoleInstanceEntity roleInstance : installedRoles) {
            ServiceRoleInfo sourceRole = sourceRoleInfo(source, sourceDefinitions, roleInstance, clusterId, instance.getId());
            PackageRef sourcePkg = packageFor(source, sourceRole, roleInstance.getHostname());
            String installDir = sourcePkg.decompressPackageName();
            currentInstallDirs.add(installDir);
            sourceSnapshot.add(new RoleSnapshotItem(
                    roleInstance.getId(),
                    roleInstance.getRoleGroupId(),
                    roleInstance.getServiceRoleName(),
                    roleInstance.getHostname(),
                    roleInstance.getRoleType() == null ? null : roleInstance.getRoleType().name(),
                    installDir));
        }

        Map<String, FrameServiceRoleEntity> targetDefinitions = roleDefinitions(target.getId());
        for (RoleSnapshotItem item : sourceSnapshot) {
            if (targetDefinitions.containsKey(item.roleName())) {
                ServiceRoleInfo targetRole = parseRoleInfo(target, targetDefinitions.get(item.roleName()),
                        clusterId, instance.getId(), item.hostname());
                PackageRef targetPkg = packageFor(target, targetRole, item.hostname());
                targetInstallDirs.add(targetPkg.decompressPackageName());
                stableLinks.add(PkgInstallPathUtils.getLinkDirName(targetPkg));
                targetPackages.add(targetPkg.packageName());
            }
        }
        requireSingleTargetPackage(targetPackages);
        if (currentInstallDirs.size() != 1 || targetInstallDirs.size() != 1 || stableLinks.size() != 1) {
            throw new BusinessException("服务当前或目标程序目录在各主机不一致，拒绝升级");
        }
        String currentInstallDir = currentInstallDirs.first();
        String targetInstallDir = targetInstallDirs.first();
        String stableLink = stableLinks.first();
        // 稳定链接由服务名推导（PkgInstallPathUtils#getLinkDirName），DDL 声明只作一致性断言，不一致即拒绝而非静默忽略
        if (policy != null && StringUtils.isNotBlank(policy.getStableLink())
                && !policy.getStableLink().equals(stableLink)) {
            throw new BusinessException("upgradePolicy.stableLink=" + policy.getStableLink()
                    + " 与平台推导的稳定链接 " + stableLink + " 不一致，拒绝升级");
        }
        String targetPackageSha256 = resolveTargetPackageSha256(policy);

        String upgradeId = IdUtil.fastSimpleUUID();
        Date preparedAt = new Date();
        String observedSchemaVersion = null;
        String schemaFingerprint = null;
        String lastOperation = "PREPARE_ADMISSION";
        String lastResult = "PREPARED";
        Map<String, Object> receiptMap = new LinkedHashMap<>();
        receiptMap.put("operation", lastOperation);
        receiptMap.put("result", lastResult);
        receiptMap.put("recordedAt", preparedAt);

        List<Map<String, Object>> history = new ArrayList<>();
        ServiceMigrationAdapter adapter = resolveMigrationAdapter(instance.getServiceName(), policy);
        if (adapter != null) {
            RoleSnapshotItem masterItem = sourceSnapshot.stream()
                    .filter(item -> "MASTER".equalsIgnoreCase(item.roleType()))
                    .findFirst()
                    .orElse(sourceSnapshot.getFirst());
            ServiceUpgradeReply reply = adapter.inspectBeforeMutation(
                    masterItem.hostname(),
                    upgradeId,
                    clusterId,
                    instance.getId(),
                    currentInstallDir,
                    sourceInfo.getVersion(),
                    null,
                    policy);
            if (!Objects.equals(sourceInfo.getVersion(), reply.getSchemaVersion())) {
                throw new BusinessException("组件实测 Schema 版本与当前安装定义不一致，拒绝开工");
            }
            observedSchemaVersion = reply.getSchemaVersion();
            schemaFingerprint = reply.getSchemaFingerprint();
            lastOperation = "INSPECT_SCHEMA";
            lastResult = reply.getResult().name();
            receiptMap.put("operation", lastOperation);
            receiptMap.put("result", lastResult);
            receiptMap.put("schemaVersion", observedSchemaVersion);
            receiptMap.put("schemaFingerprint", schemaFingerprint);
            receiptMap.put("targetPackageSha256", reply.getTargetPackageSha256());

            Map<String, Object> event = new LinkedHashMap<>();
            event.put("operation", lastOperation);
            event.put("result", lastResult);
            event.put("schemaVersion", observedSchemaVersion);
            event.put("schemaFingerprint", schemaFingerprint);
            event.put("recordedAt", preparedAt);
            history.add(event);
        } else {
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("operation", lastOperation);
            event.put("result", lastResult);
            event.put("upgradeMode", mode.name());
            event.put("recordedAt", preparedAt);
            history.add(event);
        }

        String mergedOverridesJson = request.getConfigOverrides() == null || request.getConfigOverrides().isEmpty()
                ? null
                : UpgradeJson.toJson(request.getConfigOverrides());

        ServiceUpgradeAttemptEntity attempt = new ServiceUpgradeAttemptEntity();
        attempt.setUpgradeId(upgradeId);
        attempt.setClusterId(clusterId);
        attempt.setServiceInstanceId(instance.getId());
        attempt.setServiceName(instance.getServiceName());
        attempt.setUpgradeMode(mode.name());
        attempt.setOperationKind("UPGRADE");
        attempt.setSourceFrameServiceId(source.getId());
        attempt.setSourceDdlMd5(source.getServiceJsonMd5());
        attempt.setTargetFrameServiceId(target.getId());
        attempt.setSourceProgramVersion(sourceInfo.getVersion());
        attempt.setSourceSchemaVersion(observedSchemaVersion);
        attempt.setObservedSchemaVersion(observedSchemaVersion);
        attempt.setTargetProgramVersion(targetInfo.getVersion());
        attempt.setTargetDdlMd5(target.getServiceJsonMd5());
        attempt.setTargetPackageSha256(targetPackageSha256);
        attempt.setCurrentInstallDir(currentInstallDir);
        attempt.setTargetInstallDir(targetInstallDir);
        attempt.setStableLink(stableLink);
        attempt.setSchemaFingerprint(schemaFingerprint);
        attempt.setBackupReference(StringUtils.trimToNull(request.getBackupReference()));
        attempt.setBackupRecoverabilityConfirmed(Boolean.TRUE.equals(request.getBackupRecoverabilityConfirmed()));
        attempt.setBackupConfirmedBy(Boolean.TRUE.equals(request.getBackupRecoverabilityConfirmed()) ? username.trim() : null);
        attempt.setBackupConfirmedTime(Boolean.TRUE.equals(request.getBackupRecoverabilityConfirmed()) ? preparedAt : null);
        attempt.setDrainConfirmed(true);
        attempt.setPreparedBy(username.trim());
        attempt.setPreparedTime(preparedAt);
        attempt.setLastOperation(lastOperation);
        attempt.setLastResult(lastResult);
        attempt.setLastReceiptJson(UpgradeJson.toJson(receiptMap));
        attempt.setRoleSnapshotJson(UpgradeJson.toJson(new RoleSnapshotPayload(sourceSnapshot, List.of())));
        attempt.setMergedConfigJson(mergedOverridesJson);
        attempt.setNodeStateJson("{}");
        attempt.setOperationHistoryJson(UpgradeJson.toJson(history));
        return ServiceUpgradeStatusResponse.from(attempts.createAfterAdmission(attempt));
    }

    @Override
    public ServiceUpgradeExecuteResponse executeUpgrade(Integer clusterId, String upgradeId, String username) {
        if (StringUtils.isBlank(username)) {
            throw new BusinessException("执行升级必须提供操作人");
        }
        ClusterInfoEntity cluster = requirePhysicalCluster(clusterId);
        ServiceUpgradeAttemptEntity initial = requireAttempt(upgradeId);
        if (!Objects.equals(clusterId, initial.getClusterId())) {
            throw new BusinessException("升级尝试不属于指定集群");
        }
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        ServiceUpgradeExecuteResponse response = attempts.withExecutionLock(initial.getServiceInstanceId(),
                () -> transaction.execute(status -> createUpgradeDag(cluster, upgradeId, initial.getServiceInstanceId(), username)));
        dispatchDagExecution(response.dagId(), response.commandId());
        return response;
    }

    private ServiceUpgradeExecuteResponse createUpgradeDag(ClusterInfoEntity cluster, String upgradeId, Integer instanceId,
                                                           String username) {
        Integer clusterId = cluster.getId();
        ClusterServiceInstanceEntity instance = attempts.lockServiceInstance(instanceId);
        ServiceUpgradeAttemptEntity attempt = requireAttempt(upgradeId);
        if (!"UPGRADE".equals(attempt.getOperationKind())
                || ServiceUpgradePhase.valueOf(attempt.getPhase()) != ServiceUpgradePhase.PREPARED
                || attempt.getOperatorStopCommandId() != null) {
            throw new BusinessException("当前升级尝试不处于可启动执行状态");
        }
        if (attempt.getCommandId() != null) {
            attempts.unbindFailedDeployment(upgradeId, attempt.getCommandId());
        }
        if (attempts.hasPendingCommand(instance.getId())) {
            throw new BusinessException("服务实例仍有在途命令，拒绝发起升级");
        }
        FrameServiceEntity target = frameServices.getById(attempt.getTargetFrameServiceId());
        if (target == null || !Objects.equals(target.getServiceJsonMd5(), attempt.getTargetDdlMd5())) {
            throw new BusinessException("目标版本 DDL 已变化或不可读，拒绝执行升级");
        }
        resolveMigrationAdapter(attempt.getServiceName(), resolvePolicy(target));

        ClusterServiceInstanceRoleGroup defaultRoleGroup = requireDefaultRoleGroup(instance.getId());

        List<ClusterServiceRoleInstanceEntity> existingRoles = roleInstances
                .getServiceRoleInstanceListByServiceId(instance.getId());
        Map<String, List<String>> roleHostsByRoleName = resolveUpgradeRoleHostMapping(cluster, existingRoles);

        ClusterServiceCommandEntity cmd = ServiceCommandUtils.generateCommandEntity(
                clusterId, CommandType.UPGRADE_SERVICE, instance.getServiceName());
        cmd.setServiceInstanceId(instance.getId());
        cmd.setCreateBy(username);
        cmd.setCommandState(CommandState.RUNNING);
        cmd.setCommandProgress(0);
        if (!commandService.save(cmd)) {
            throw new BusinessException("升级命令保存失败");
        }

        attempts.bindDeployment(attempt.getUpgradeId(), target.getId(),
                target.getServiceVersion(), target.getServiceJsonMd5(), cmd.getCommandId());

        List<FrameServiceRoleEntity> targetRoles = frameServiceRoles.getAllServiceRoleList(target.getId());
        targetRoles.sort(Comparator.comparing(FrameServiceRoleEntity::getSortNum,
                Comparator.nullsLast(Comparator.naturalOrder())));

        Set<String> existingRoleHosts = new HashSet<>();
        for (ClusterServiceRoleInstanceEntity roleInstance : existingRoles) {
            existingRoleHosts.add(roleInstance.getServiceRoleName() + "@" + roleInstance.getHostname());
        }

        Set<String> hostnames = new HashSet<>();
        for (FrameServiceRoleEntity roleDef : targetRoles) {
            hostnames.addAll(roleHostsByRoleName.getOrDefault(roleDef.getServiceRoleName(), List.of()));
        }
        if (hostnames.isEmpty()) {
            throw new BusinessException("服务缺少可升级角色主机拓扑");
        }

        List<ClusterServiceCommandHostEntity> hostEntities = new ArrayList<>();
        Map<String, ClusterServiceCommandHostEntity> hostMap = new HashMap<>();
        for (String hostname : hostnames) {
            ClusterServiceCommandHostEntity hostEntity = ServiceCommandUtils
                    .generateCommandHostEntity(cmd.getCommandId(), hostname);
            hostEntity.setCommandState(CommandState.RUNNING);
            hostEntities.add(hostEntity);
            hostMap.put(hostname, hostEntity);
        }
        if (!commandHostService.saveBatch(hostEntities)) {
            throw new BusinessException("升级主机命令保存失败");
        }

        List<ClusterServiceCommandHostCommandEntity> hostCommands = new ArrayList<>();
        for (FrameServiceRoleEntity roleDef : targetRoles) {
            List<String> roleHosts = roleHostsByRoleName.getOrDefault(roleDef.getServiceRoleName(), List.of());
            for (int i = 0; i < roleHosts.size(); i++) {
                String hostname = roleHosts.get(i);
                boolean exists = existingRoleHosts.contains(roleDef.getServiceRoleName() + "@" + hostname);
                CommandType roleCmdType = exists ? CommandType.UPGRADE_SERVICE : CommandType.INSTALL_SERVICE;
                ClusterServiceCommandHostCommandEntity hostCmd = ServiceCommandUtils
                        .generateCommandHostCommandEntity(
                                roleCmdType,
                                cmd.getCommandId(),
                                roleDef.getServiceRoleName(),
                                roleDef.getServiceRoleType(),
                                hostMap.get(hostname));
                hostCmd.setCommandState(CommandState.RUNNING);
                hostCmd.setSort(i);
                hostCommands.add(hostCmd);
            }
        }
        if (hostCommands.isEmpty()) {
            throw new BusinessException("未生成任何可执行的升级主机子命令");
        }
        if (!hostCommandService.saveBatch(hostCommands)) {
            throw new BusinessException("升级角色命令保存失败");
        }

        ServiceInfo targetInfo = parseServiceInfo(target);
        Map<String, FrameServiceRoleEntity> roleDefMap = roleDefinitions(target.getId());
        List<ServiceRoleInfo> masterRoles = new ArrayList<>();
        List<ServiceRoleInfo> workerRoles = new ArrayList<>();
        List<ServiceRoleInfo> clientRoles = new ArrayList<>();
        List<ServiceRoleInfo> allTargetRoles = new ArrayList<>();
        for (ClusterServiceCommandHostCommandEntity hostCmd : hostCommands) {
            FrameServiceRoleEntity roleDef = roleDefMap.get(hostCmd.getServiceRoleName());
            ServiceRoleInfo roleInfo = parseRoleInfo(target, roleDef, clusterId, instance.getId(), hostCmd.getHostname());
            roleInfo.setHostCommandId(hostCmd.getHostCommandId());
            roleInfo.setCommandType(CommandType.ofCode(hostCmd.getCommandType()));
            roleInfo.setUpgradeId(attempt.getUpgradeId());
            roleInfo.setExpectedPackageSha256(attempt.getTargetPackageSha256());
            Optional.ofNullable(ServiceRoleStrategyContext.getServiceRoleHandler(roleInfo.getName()))
                    .ifPresent(handler -> handler.handlerServiceRoleInfo(roleInfo, hostCmd.getHostname()));
            allTargetRoles.add(roleInfo);
            if (ServiceRoleType.MASTER.equals(roleInfo.getRoleType())) {
                masterRoles.add(roleInfo);
            } else if (ServiceRoleType.WORKER.equals(roleInfo.getRoleType())) {
                workerRoles.add(roleInfo);
            } else if (ServiceRoleType.CLIENT.equals(roleInfo.getRoleType())) {
                clientRoles.add(roleInfo);
            }
        }

        bindTargetRoles(attempt.getUpgradeId(), allTargetRoles);

        ServiceNode serviceNode = new ServiceNode();
        serviceNode.setCommandId(cmd.getCommandId());
        serviceNode.setServiceName(instance.getServiceName());
        serviceNode.setCommandType(CommandType.UPGRADE_SERVICE);
        serviceNode.setMasterRoles(masterRoles);
        serviceNode.setWorkerRoles(workerRoles);
        serviceNode.setClientRoles(clientRoles);
        serviceNode.setServiceHooks(targetInfo.getServiceHooks());

        NodeDefinitionEntity nodeEntity = new NodeDefinitionEntity();
        nodeEntity.setNodeName(targetInfo.getName());
        nodeEntity.setNodeConfig(JSONObject.toJSONString(serviceNode));

        DagDefinition definition = new DagDefinition();
        definition.setDagName(String.format("升级服务-%s-%s",
                instance.getServiceName(),
                DateUtil.format(new Date(), DatePattern.NORM_DATETIME_PATTERN)));
        definition.setDescription("升级服务:" + targetInfo.getName() + "->" + target.getServiceVersion());
        String dagId = dagService.saveDAG(clusterId, definition);
        if (StringUtils.isBlank(dagId)) {
            throw new BusinessException("升级 DAG 保存失败");
        }
        dagService.saveNodes(dagId, List.of(nodeEntity));

        ServiceUpgradeAttemptEntity updatedAttempt = requireAttempt(attempt.getUpgradeId());
        CacheUtils.put("UseRoleGroup_" + instance.getId(), defaultRoleGroup.getId());
        return new ServiceUpgradeExecuteResponse(
                updatedAttempt.getUpgradeId(),
                updatedAttempt.getServiceInstanceId(),
                updatedAttempt.getUpgradeMode(),
                updatedAttempt.getPhase(),
                updatedAttempt.getCommandId(),
                dagId);
    }

    @Override
    public ServiceUpgradeStatusResponse current(Integer clusterId, Integer serviceInstanceId) {
        ClusterServiceInstanceEntity instance = serviceInstances.getById(serviceInstanceId);
        if (instance == null || !Objects.equals(instance.getClusterId(), clusterId)) {
            throw new BusinessException("服务实例不存在或不属于指定集群");
        }
        requirePhysicalCluster(clusterId);
        ServiceUpgradeAttemptEntity attempt = attempts.findCurrentByInstance(clusterId, serviceInstanceId);
        return attempt == null ? null : ServiceUpgradeStatusResponse.from(attempt);
    }

    @Override
    public ServiceUpgradeStatusResponse status(Integer clusterId, String upgradeId) {
        ServiceUpgradeAttemptEntity attempt = requireAttempt(upgradeId);
        if (!Objects.equals(attempt.getClusterId(), clusterId)) {
            throw new BusinessException("升级尝试不属于指定集群");
        }
        return ServiceUpgradeStatusResponse.from(attempt);
    }

    @Override
    public ClusterServiceInstanceEntity lockInstanceForCommand(ClusterServiceInstanceEntity instance) {
        if (instance == null) {
            return null;
        }
        return attempts.lockServiceInstance(instance.getId());
    }

    @Override
    public void assertDeploymentAdmission(ClusterServiceInstanceEntity instance, FrameServiceEntity target,
                                          CommandType commandType) {
        if (instance == null) {
            return;
        }
        attempts.lockServiceInstance(instance.getId());
        if (attempts.hasPendingCommand(instance.getId())) {
            throw new BusinessException("服务实例仍有等待或执行中的命令，拒绝创建部署命令");
        }
        ServiceUpgradeAttemptEntity active = attempts.findActive(instance.getId());
        if (active == null) {
            return;
        }
        boolean preparedUpgrade = CommandType.UPGRADE_SERVICE.equals(commandType)
                && "UPGRADE".equals(active.getOperationKind())
                && ServiceUpgradePhase.valueOf(active.getPhase()) == ServiceUpgradePhase.PREPARED
                && Objects.equals(active.getTargetFrameServiceId(), target.getId());
        if (!preparedUpgrade) {
            throw new BusinessException("服务存在未收口升级尝试，拒绝创建新的部署命令");
        }
    }

    @Override
    public void registerDeployment(ClusterServiceInstanceEntity instance, FrameServiceEntity target,
                                   CommandType commandType, String commandId) {
        if (instance == null || target == null || StringUtils.isBlank(commandId)) {
            return;
        }
        if (CommandType.INSTALL_SERVICE.equals(commandType)) {
            registerInstallAttempt(instance, target, commandId);
            return;
        }
        if (CommandType.UPGRADE_SERVICE.equals(commandType)) {
            ServiceUpgradeAttemptEntity active = attempts.findActive(instance.getId());
            if (active == null) {
                return;
            }
            if (!"UPGRADE".equals(active.getOperationKind())
                    || ServiceUpgradePhase.valueOf(active.getPhase()) != ServiceUpgradePhase.PREPARED) {
                throw new BusinessException("活动升级尝试不处于 PREPARED 阶段，拒绝绑定升级命令");
            }
            attempts.bindDeployment(active.getUpgradeId(), target.getId(),
                    target.getServiceVersion(), target.getServiceJsonMd5(), commandId);
        }
    }

    private void registerInstallAttempt(ClusterServiceInstanceEntity instance, FrameServiceEntity target, String commandId) {
        ServiceUpgradePolicy policy = resolvePolicy(target);
        ServiceUpgradePolicy.UpgradeMode mode = effectiveMode(instance.getServiceName(), policy);
        // Only enroll new installs for services opting into managed lifecycle (DS / explicit stateful policy).
        if (!"DS".equalsIgnoreCase(instance.getServiceName())
                && mode != ServiceUpgradePolicy.UpgradeMode.STATEFUL_FULL_STOP) {
            return;
        }
        resolveMigrationAdapter(instance.getServiceName(), policy);
        validateDdlDigests(null, target);
        ServiceInfo info = parseServiceInfo(target);
        String targetInstallDir = resolveSingleInstallDir(target, instance.getClusterId(), instance.getId());
        String stableLink = PkgInstallPathUtils.getLinkDirName(
                new PackageRef(instance.getServiceName(), instance.getServiceName(), targetInstallDir, targetInstallDir));
        String targetSha = resolveTargetPackageSha256(policy);

        ServiceUpgradeAttemptEntity attempt = new ServiceUpgradeAttemptEntity();
        attempt.setUpgradeId(IdUtil.fastSimpleUUID());
        attempt.setClusterId(instance.getClusterId());
        attempt.setServiceInstanceId(instance.getId());
        attempt.setServiceName(instance.getServiceName());
        attempt.setUpgradeMode(mode.name());
        attempt.setOperationKind("INSTALL");
        attempt.setCommandId(commandId);
        attempt.setTargetFrameServiceId(target.getId());
        attempt.setTargetProgramVersion(info.getVersion());
        attempt.setTargetDdlMd5(target.getServiceJsonMd5());
        attempt.setTargetPackageSha256(targetSha);
        attempt.setTargetInstallDir(targetInstallDir);
        attempt.setStableLink(stableLink);
        attempt.setPreparedBy("SYSTEM");
        attempt.setPreparedTime(new Date());
        attempt.setRoleSnapshotJson(UpgradeJson.toJson(new RoleSnapshotPayload(List.of(), List.of())));
        attempt.setNodeStateJson("{}");
        attempt.setOperationHistoryJson("[]");
        attempts.createInstallAfterAdmission(attempt);
    }

    @Override
    public void assertCommandAdmission(ClusterServiceInstanceEntity instance, CommandType commandType, String commandId) {
        if (instance == null) {
            return;
        }
        attempts.lockServiceInstance(instance.getId());
        ServiceUpgradeAttemptEntity active = attempts.findActive(instance.getId());
        if (active == null) {
            return;
        }
        if (CommandType.STOP_SERVICE.equals(commandType)
                && ServiceUpgradePhase.valueOf(active.getPhase()) == ServiceUpgradePhase.AWAITING_ACCEPTANCE) {
            if (attempts.hasPendingCommand(instance.getId())) {
                throw new BusinessException("服务仍有等待或执行中的命令，拒绝创建停止命令");
            }
            attempts.reserveOperatorStop(active.getUpgradeId(), instance.getId(), commandId);
            return;
        }
        throw new BusinessException("服务存在未收口升级尝试，当前操作被互斥保护阻止");
    }

    @Override
    public void assertReplayAdmission(ServiceNode serviceNode) {
        if (serviceNode == null) {
            return;
        }
        Integer serviceInstanceId = serviceInstanceId(serviceNode);
        if (serviceInstanceId == null) {
            return;
        }
        attempts.lockServiceInstance(serviceInstanceId);
        assertCommandAllowed(serviceInstanceId, serviceNode.getCommandId(), serviceNode.getCommandType());
        ServiceUpgradeAttemptEntity active = attempts.findActive(serviceInstanceId);
        if (active != null && (CommandType.INSTALL_SERVICE.equals(serviceNode.getCommandType())
                || CommandType.UPGRADE_SERVICE.equals(serviceNode.getCommandType()))) {
            attempts.requireCommandFenceEnrollment(active.getUpgradeId(), serviceNode.getCommandId());
        }
    }

    @Override
    public void assertCommandAllowed(Integer serviceInstanceId, String commandId, CommandType commandType) {
        if (serviceInstanceId == null) {
            return;
        }
        ServiceUpgradeAttemptEntity active = attempts.findActive(serviceInstanceId);
        if (active == null) {
            return;
        }
        boolean isDeploymentCommand = CommandType.INSTALL_SERVICE.equals(commandType)
                || CommandType.UPGRADE_SERVICE.equals(commandType);
        boolean matchesAttempt = isDeploymentCommand
                && Objects.equals(active.getCommandId(), commandId)
                && ServiceUpgradePhase.valueOf(active.getPhase()) == ServiceUpgradePhase.PREPARED
                && Objects.equals(active.getOperationKind(),
                        CommandType.INSTALL_SERVICE.equals(commandType) ? "INSTALL" : "UPGRADE");
        if (matchesAttempt) {
            return;
        }
        boolean matchesOperatorStop = CommandType.STOP_SERVICE.equals(commandType)
                && ServiceUpgradePhase.valueOf(active.getPhase()) == ServiceUpgradePhase.STOPPING_OPERATOR
                && Objects.equals(active.getOperatorStopCommandId(), commandId);
        if (matchesOperatorStop) {
            return;
        }
        throw new BusinessException("服务存在未收口升级尝试，当前操作被互斥保护阻止");
    }

    @Override
    public void bindTargetRoles(String upgradeId, List<ServiceRoleInfo> targetRoles) {
        if (StringUtils.isBlank(upgradeId) || targetRoles == null || targetRoles.isEmpty()) {
            return;
        }
        ServiceUpgradeAttemptEntity attempt = requireAttempt(upgradeId);
        FrameServiceEntity target = frameServices.getById(attempt.getTargetFrameServiceId());
        RoleSnapshotPayload current = UpgradeJson.fromJson(attempt.getRoleSnapshotJson(), RoleSnapshotPayload.class);
        List<RoleSnapshotItem> sourceItems = current == null || current.source() == null ? List.of() : current.source();
        List<RoleSnapshotItem> targetItems = new ArrayList<>();
        for (ServiceRoleInfo role : targetRoles) {
            PackageRef pkg = packageFor(target, role, role.getHostname());
            targetItems.add(new RoleSnapshotItem(
                    null,
                    null,
                    role.getName(),
                    role.getHostname(),
                    role.getRoleType() == null ? null : role.getRoleType().name(),
                    pkg.decompressPackageName()));
        }
        attempts.updateRoleSnapshot(upgradeId, UpgradeJson.toJson(new RoleSnapshotPayload(sourceItems, targetItems)));
    }

    @Override
    public ServiceUpgradeAttemptEntity operatorStopAttempt(Integer serviceInstanceId, String commandId) {
        ServiceUpgradeAttemptEntity attempt = attempts.findActiveByOperatorStopCommand(commandId);
        if (attempt == null || !Objects.equals(attempt.getServiceInstanceId(), serviceInstanceId)
                || !Objects.equals(attempt.getActiveServiceInstanceId(), serviceInstanceId)
                || ServiceUpgradePhase.valueOf(attempt.getPhase()) != ServiceUpgradePhase.STOPPING_OPERATOR) {
            return null;
        }
        return attempt;
    }

    @Override
    public boolean requiresLifecycleGuard(Integer serviceInstanceId) {
        if (attempts.findActive(serviceInstanceId) != null) {
            return true;
        }
        ClusterServiceInstanceEntity instance = serviceInstances.getById(serviceInstanceId);
        if (instance == null) {
            throw new BusinessException("服务实例不存在");
        }
        FrameServiceEntity definition = frameServices.getById(instance.getFrameServiceId());
        if (definition == null) {
            throw new BusinessException("服务实例绑定版本定义不存在");
        }
        return resolvePolicy(definition) != null;
    }

    @Override
    public List<ServiceRoleInfo> targetRolesForOperatorStop(ServiceUpgradeAttemptEntity attempt,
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
            throw new BusinessException("待验收停止选择的角色与固定目标定义不匹配");
        }
        selected.forEach(role -> role.setCommandType(CommandType.STOP_SERVICE));
        return selected;
    }

    @Override
    public void finishOperatorStop(Integer serviceInstanceId, String commandId) {
        ServiceUpgradeAttemptEntity attempt = operatorStopAttempt(serviceInstanceId, commandId);
        if (attempt == null) {
            throw new BusinessException("普通停止没有对应的受保护升级尝试");
        }
        attempts.finishOperatorStop(attempt.getUpgradeId(), commandId);
    }

    @Override
    public ServiceUpgradeAttemptEntity findByCommandId(String commandId) {
        return attempts.findByCommandId(commandId);
    }

    @Override
    public String upgradeIdForCommand(String commandId) {
        ServiceUpgradeAttemptEntity attempt = findByCommandId(commandId);
        return attempt == null ? null : attempt.getUpgradeId();
    }

    @Override
    public String packageShaForCommand(String commandId) {
        ServiceUpgradeAttemptEntity attempt = findByCommandId(commandId);
        return attempt == null ? null : attempt.getTargetPackageSha256();
    }

    @Override
    public boolean isUpgradeCommand(String commandId) {
        ServiceUpgradeAttemptEntity attempt = findByCommandId(commandId);
        return attempt != null && "UPGRADE".equals(attempt.getOperationKind());
    }

    @Override
    public ServiceUpgradeAttemptEntity requireAttempt(String upgradeId) {
        ServiceUpgradeAttemptEntity attempt = attempts.findByUpgradeId(upgradeId);
        if (attempt == null) {
            throw new BusinessException("升级尝试不存在: " + upgradeId);
        }
        return attempt;
    }

    @Override
    public ServiceUpgradePolicy resolvePolicy(FrameServiceEntity service) {
        if (service == null || StringUtils.isBlank(service.getServiceJson())) {
            return null;
        }
        ServiceUpgradePolicy policy = parseServiceInfo(service).resolveUpgradePolicy();
        if (policy != null && policy.getMigrationTimeoutSeconds() != null
                && !ServiceUpgradePolicy.validDeclaredTimeouts(JSONObject.parseObject(service.getServiceJson()))) {
            throw new BusinessException("migrationTimeoutSeconds 必须为 60–86400 的整数");
        }
        return policy;
    }

    @Override
    public ServiceUpgradePolicy resolveTargetPolicy(ServiceUpgradeAttemptEntity attempt) {
        if (attempt == null || attempt.getTargetFrameServiceId() == null) {
            return null;
        }
        return resolvePolicy(frameServices.getById(attempt.getTargetFrameServiceId()));
    }

    @Override
    public ServiceMigrationAdapter resolveMigrationAdapter(String serviceName, ServiceUpgradePolicy policy) {
        boolean required = policy != null && policy.requiresSchemaMigration();
        String selector = required ? policy.getMigrationAdapter() : serviceName;
        if (migrationAdapters != null) {
            for (ServiceMigrationAdapter adapter : migrationAdapters) {
                if (adapter.supports(selector)) {
                    return adapter;
                }
            }
        }
        if (required) {
            throw new BusinessException("升级策略声明的迁移适配器 " + selector + " 未注册");
        }
        return null;
    }

    @Override
    public List<ServiceRoleInfo> sourceRoles(ServiceUpgradeAttemptEntity attempt) {
        return rolesFromSnapshot(attempt, true);
    }

    @Override
    public List<ServiceRoleInfo> targetRoles(ServiceUpgradeAttemptEntity attempt) {
        return rolesFromSnapshot(attempt, false);
    }

    @Override
    public ServiceRoleInfo sourceMaster(ServiceUpgradeAttemptEntity attempt) {
        return sourceRoles(attempt).stream()
                .filter(role -> ServiceRoleType.MASTER == role.getRoleType())
                .findFirst()
                .orElseThrow(() -> new BusinessException("源服务快照缺少 MASTER 角色"));
    }

    @Override
    public void assertTargetRolesMatch(ServiceUpgradeAttemptEntity attempt, List<ServiceRoleInfo> roles) {
        List<ServiceRoleInfo> pinnedRoles = targetRoles(attempt);
        if (pinnedRoles.isEmpty() || roles == null || roles.isEmpty()) {
            throw new BusinessException("服务节点目标角色与固定快照不完整");
        }
        TreeSet<String> pinned = new TreeSet<>();
        pinnedRoles.forEach(role -> pinned.add(role.getName() + "@" + role.getHostname()));
        TreeSet<String> actual = new TreeSet<>();
        roles.forEach(role -> actual.add(role.getName() + "@" + role.getHostname()));
        if (!pinned.equals(actual)) {
            throw new BusinessException("服务节点目标角色与持久化目标快照不匹配");
        }
    }

    @Override
    public void pinNodePlan(ServiceUpgradeAttemptEntity attempt) {
        if (attempt == null || ServiceUpgradePhase.valueOf(attempt.getPhase()) != ServiceUpgradePhase.PREPARED) {
            throw new BusinessException("节点计划必须在 PREPARED 阶段固定");
        }
        RoleSnapshotPayload snapshot = UpgradeJson.fromJson(attempt.getRoleSnapshotJson(), RoleSnapshotPayload.class);
        TreeMap<String, NodePlanBuilder> nodes = new TreeMap<>();
        if (snapshot != null && snapshot.source() != null) {
            for (RoleSnapshotItem item : snapshot.source()) {
                if (item == null || StringUtils.isAnyBlank(item.hostname(), item.roleName(), item.installDir())) {
                    throw new BusinessException("源角色快照缺少主机、角色或安装目录");
                }
                NodePlanBuilder builder = nodes.computeIfAbsent(item.hostname(), ignored -> new NodePlanBuilder());
                builder.sourceRoleNames.add(item.roleName());
                builder.currentInstallDirs.add(item.installDir());
            }
        }
        if (snapshot != null && snapshot.target() != null) {
            for (RoleSnapshotItem item : snapshot.target()) {
                if (item == null || StringUtils.isAnyBlank(item.hostname(), item.roleName(), item.installDir())) {
                    throw new BusinessException("目标角色快照缺少主机、角色或安装目录");
                }
                nodes.computeIfAbsent(item.hostname(), ignored -> new NodePlanBuilder()).targetRoleNames.add(item.roleName());
            }
        }
        FrameServiceEntity targetService = frameServices.getById(attempt.getTargetFrameServiceId());
        TreeSet<String> targetPackages = new TreeSet<>();
        for (ServiceRoleInfo role : targetRoles(attempt)) {
            NodePlanBuilder builder = nodes.get(role.getHostname());
            if (builder == null) {
                throw new BusinessException("目标角色不在节点计划中");
            }
            PackageRef packageRef = packageFor(targetService, role, role.getHostname());
            builder.targetInstallDirs.add(packageRef.decompressPackageName());
            builder.stableLinks.add(PkgInstallPathUtils.getLinkDirName(packageRef));
            targetPackages.add(packageRef.packageName());
        }
        // 覆盖新增节点：prepare 只看到已有主机，新增主机的架构在这里才确定
        requireSingleTargetPackage(targetPackages);

        TreeMap<String, NodePlanEntry> plan = new TreeMap<>();
        for (Map.Entry<String, NodePlanBuilder> entry : nodes.entrySet()) {
            NodePlanBuilder builder = entry.getValue();
            if (builder.currentInstallDirs.size() > 1 || builder.targetInstallDirs.size() > 1
                    || builder.stableLinks.size() > 1) {
                throw new BusinessException("节点存在多个程序目录或稳定链接，拒绝合并计划：" + entry.getKey());
            }
            boolean added = builder.sourceRoleNames.isEmpty();
            if (!builder.targetRoleNames.isEmpty()
                    && (builder.targetInstallDirs.isEmpty() || builder.stableLinks.isEmpty())) {
                throw new BusinessException("目标节点缺少目标程序目录或稳定链接：" + entry.getKey());
            }
            if (!added && builder.currentInstallDirs.isEmpty()) {
                throw new BusinessException("原有节点缺少原程序目录：" + entry.getKey());
            }
            plan.put(entry.getKey(), new NodePlanEntry(
                    added ? "ADDED" : "EXISTING",
                    added ? "" : builder.currentInstallDirs.first(),
                    builder.targetInstallDirs.isEmpty() ? null : builder.targetInstallDirs.first(),
                    builder.stableLinks.isEmpty() ? null : builder.stableLinks.first(),
                    List.copyOf(builder.sourceRoleNames),
                    List.copyOf(builder.targetRoleNames)));
        }
        if (plan.isEmpty()) {
            throw new BusinessException("服务节点没有可固定的节点计划");
        }
        String json = UpgradeJson.toJson(plan);
        attempts.updateNodePlan(attempt.getUpgradeId(), json);
        attempt.setNodePlanJson(json);
    }

    @Override
    public void openCommandFence(ServiceUpgradeAttemptEntity requested, String commandId) {
        ServiceUpgradeAttemptEntity attempt = attempts.requireCommandFenceEnrollment(requested.getUpgradeId(), commandId);
        attempts.assertExecutionLockHeld(attempt.getServiceInstanceId());
        boolean deployment = Objects.equals(commandId, attempt.getCommandId())
                && ServiceUpgradePhase.PREPARED.name().equals(attempt.getPhase());
        boolean operatorStop = Objects.equals(commandId, attempt.getOperatorStopCommandId())
                && ServiceUpgradePhase.STOPPING_OPERATOR.name().equals(attempt.getPhase());
        if (!deployment && !operatorStop) {
            throw new BusinessException("协议确认只能在绑定命令首次派发前执行");
        }
        Map<String, Object> plan = UpgradeJson.parseObjectOrEmpty(attempt.getNodePlanJson());
        if (plan.isEmpty() || plan.keySet().stream().anyMatch(StringUtils::isBlank)) {
            throw new BusinessException("派发前缺少固定节点计划，拒绝服务变更");
        }
        List<String> hosts = plan.keySet().stream().sorted().toList();
        ServiceUpgradeRequest request = ServiceUpgradeRequest.newBuilder()
                .setOperation(ServiceUpgradeOperation.OPEN_COMMAND)
                .setServiceName(attempt.getServiceName())
                .setUpgradeId(attempt.getUpgradeId())
                .setCommandId(commandId)
                .setClusterId(attempt.getClusterId())
                .setServiceInstanceId(attempt.getServiceInstanceId())
                .setTargetPackageSha256(attempt.getTargetPackageSha256())
                .build();
        List<String> contacted = new ArrayList<>();
        try {
            for (String hostname : hosts) {
                attempts.assertExecutionLockHeld(attempt.getServiceInstanceId());
                contacted.add(hostname);
                ServiceUpgradeReply reply;
                try {
                    reply = workerCalls.executeServiceUpgrade(hostname, request, 30);
                } catch (io.grpc.StatusRuntimeException e) {
                    if (e.getStatus().getCode() == io.grpc.Status.Code.UNIMPLEMENTED) {
                        throw new BusinessException("Worker 不支持命令围栏协议，请先升级 Worker：" + hostname, e);
                    }
                    throw e;
                }
                if (!matchesFenceReply(request, reply, ServiceUpgradeResult.COMMAND_FENCE_READY)) {
                    throw new BusinessException("Worker 未确认命令持久撤销协议，拒绝服务变更：" + hostname);
                }
            }
            attempts.assertExecutionLockHeld(attempt.getServiceInstanceId());
            attempts.pinCommandFenceReady(attempt.getUpgradeId(), commandId, attempt.getNodePlanJson(), hosts);
        } catch (ServiceUpgradeAttemptStore.ExecutionLockException e) {
            throw e;
        } catch (RuntimeException failure) {
            // 升级和待验收停机重试均使用新命令。超时的节点也可能已经落盘，按原身份逐台撤销。
            if ("UPGRADE".equals(attempt.getOperationKind())) {
                revokePartialEnrollment(request, contacted);
            }
            throw failure;
        }
    }

    private void revokePartialEnrollment(ServiceUpgradeRequest opened, List<String> hosts) {
        var revoke = opened.toBuilder().setOperation(ServiceUpgradeOperation.REVOKE_COMMAND).build();
        for (String hostname : hosts) {
            attempts.assertExecutionLockHeld(opened.getServiceInstanceId());
            try {
                ServiceUpgradeReply reply = workerCalls.executeServiceUpgrade(hostname, revoke, 30);
                if (!matchesFenceReply(revoke, reply, ServiceUpgradeResult.COMMAND_REVOKED_QUIESCENT)) {
                    log.warn("Partial enrollment revocation unconfirmed on {} for command {}", hostname, opened.getCommandId());
                }
            } catch (ServiceUpgradeAttemptStore.ExecutionLockException e) {
                throw e;
            } catch (RuntimeException e) {
                log.warn("Cannot confirm partial enrollment revocation on {} for command {} ({})",
                        hostname, opened.getCommandId(), e.getClass().getSimpleName());
            }
        }
        attempts.assertExecutionLockHeld(opened.getServiceInstanceId());
    }

    private static boolean matchesFenceReply(ServiceUpgradeRequest request, ServiceUpgradeReply reply,
                                             ServiceUpgradeResult expected) {
        return reply != null && reply.getResult() == expected
                && request.getCommandId().equals(reply.getCommandId())
                && request.getUpgradeId().equals(reply.getUpgradeId())
                && StringUtils.equalsIgnoreCase(request.getTargetPackageSha256(), reply.getTargetPackageSha256());
    }

    @Override
    public void restoreTargetRoleGroupCache(ServiceUpgradeAttemptEntity attempt) {
        String key = "UseRoleGroup_" + attempt.getServiceInstanceId();
        if (CacheUtils.get(key) == null) {
            CacheUtils.put(key, requireDefaultRoleGroup(attempt.getServiceInstanceId()).getId());
        }
    }

    @Override
    public Map<Generators, List<ServiceConfig>> targetConfigFileMap(ServiceUpgradeAttemptEntity attempt,
                                                                    ClusterServiceRoleGroupConfig savedConfig) {
        FrameServiceEntity target = frameServices.getById(attempt.getTargetFrameServiceId());
        if (target == null || !Objects.equals(target.getServiceJsonMd5(), attempt.getTargetDdlMd5())) {
            throw new BusinessException("目标服务 DDL 已变化或不可读");
        }
        if (savedConfig == null || !StringUtils.equalsIgnoreCase(savedConfig.getServiceName(), attempt.getServiceName())
                || !Objects.equals(savedConfig.getClusterId(), attempt.getClusterId())
                || StringUtils.isBlank(savedConfig.getConfigJson())) {
            throw new BusinessException("目标配置缺少同集群已保存的服务配置");
        }
        Map<String, Object> overrides = StringUtils.isBlank(attempt.getMergedConfigJson())
                ? Map.of()
                : UpgradeJson.fromJson(attempt.getMergedConfigJson(), new TypeReference<>() {
                });
        Map<Generators, List<ServiceConfig>> targetTemplate = ServiceUpgradeConfigMerger
                .mergeFiles(target, savedConfig, overrides);
        ClusterServiceRoleGroupConfig merged = new ClusterServiceRoleGroupConfig();
        merged.setServiceName(attempt.getServiceName());
        merged.setConfigFileJson(UpgradeJson.serializeConfigFileMap(targetTemplate));
        Map<Generators, List<ServiceConfig>> result = new HashMap<>();
        ServiceConfigUtils.generateConfigFileMap(result, merged, attempt.getClusterId());
        Map<String, String> variables = GlobalVariables.getVariables(attempt.getClusterId());
        result.keySet().forEach(generator -> generator.setOutputDirectory(PlaceholderUtils.replacePlaceholders(
                generator.getOutputDirectory(), variables, Constants.REGEX_VARIABLE)));
        return result;
    }

    @Override
    public ServiceUpgradeRequest nodeRequest(ServiceUpgradeAttemptEntity attempt, ServiceUpgradeOperation operation,
                                             ServiceRoleInfo role) {
        Map<String, NodePlanEntry> plan = UpgradeJson.fromJson(attempt.getNodePlanJson(), new TypeReference<>() {
        });
        NodePlanEntry entry = plan == null || role == null ? null : plan.get(role.getHostname());
        if (entry == null || StringUtils.isBlank(entry.nodeKind())) {
            throw new BusinessException("服务节点缺少固定节点计划：" + (role == null ? null : role.getHostname()));
        }
        ServiceUpgradeRequest.Builder builder = ServiceUpgradeRequest.newBuilder()
                .setOperation(operation)
                .setServiceName(attempt.getServiceName())
                .setUpgradeId(attempt.getUpgradeId())
                .setClusterId(attempt.getClusterId())
                .setServiceInstanceId(attempt.getServiceInstanceId())
                .setTargetPackageSha256(attempt.getTargetPackageSha256())
                .setStableLink(StringUtils.defaultString(entry.stableLink()))
                .setCurrentInstallDir(StringUtils.defaultString(entry.currentInstallDir()))
                .setTargetInstallDir(StringUtils.defaultString(entry.targetInstallDir()))
                .setTargetVersion(attempt.getTargetProgramVersion())
                .setSourceProgramVersion(StringUtils.defaultString(attempt.getSourceProgramVersion()))
                .setSourceSchemaVersion(StringUtils.defaultString(attempt.getSourceSchemaVersion()))
                .setExpectedSchemaFingerprint(StringUtils.defaultString(attempt.getSchemaFingerprint()))
                .setNodeKind("ADDED".equalsIgnoreCase(entry.nodeKind())
                        ? com.datasophon.grpc.api.ServiceNodeKind.ADDED
                        : com.datasophon.grpc.api.ServiceNodeKind.EXISTING);
        if (operation == ServiceUpgradeOperation.RESTORE_NODE && StringUtils.isNotBlank(attempt.getRecoveryCommandId())) {
            builder.setCommandId(attempt.getRecoveryCommandId());
        } else if (StringUtils.isNotBlank(attempt.getCommandId())) {
            builder.setCommandId(attempt.getCommandId());
        }
        FrameServiceEntity target = attempt.getTargetFrameServiceId() == null
                ? null
                : frameServices.getById(attempt.getTargetFrameServiceId());
        if (operation == ServiceUpgradeOperation.INITIALIZE_SCHEMA || operation == ServiceUpgradeOperation.MIGRATE_SCHEMA
                || operation == ServiceUpgradeOperation.VERIFY_SCHEMA) {
            if (target == null || !Objects.equals(target.getServiceJsonMd5(), attempt.getTargetDdlMd5())) {
                throw new BusinessException("目标服务 DDL 已变化或不可读");
            }
            PackageRef targetPackage = packageFor(target, role, role.getHostname());
            if (!Objects.equals(entry.targetInstallDir(), targetPackage.decompressPackageName())) {
                throw new BusinessException("目标软件包的解压目录与固定节点计划不一致：" + role.getHostname());
            }
            builder.setTargetPackage(targetPackage.packageName());
        }
        ServiceUpgradePolicy policy = resolvePolicy(target);
        if (policy != null) {
            if ((operation == ServiceUpgradeOperation.INITIALIZE_SCHEMA || operation == ServiceUpgradeOperation.MIGRATE_SCHEMA)
                    && policy.getMigrationTimeoutSeconds() != null) {
                builder.setMigrationTimeoutSeconds(policy.getMigrationTimeoutSeconds());
            }
            if (StringUtils.isNotBlank(policy.getMinSourceVersion())) {
                builder.setMinimumSourceVersion(policy.getMinSourceVersion());
            }
            if (policy.getBlockedSourceRanges() != null) {
                policy.getBlockedSourceRanges().stream()
                        .map(range -> ServiceSourceVersionRange.newBuilder()
                                .setMinimumInclusive(StringUtils.defaultString(range.getMinimumInclusive()))
                                .setMaximumExclusive(StringUtils.defaultString(range.getMaximumExclusive()))
                                .setReason(StringUtils.defaultString(range.getReason()))
                                .build())
                        .forEach(builder::addBlockedSourceRanges);
            }
        }
        return builder.build();
    }

    private List<ServiceRoleInfo> rolesFromSnapshot(ServiceUpgradeAttemptEntity attempt, boolean source) {
        Integer frameServiceId = source ? attempt.getSourceFrameServiceId() : attempt.getTargetFrameServiceId();
        if (frameServiceId == null) {
            return List.of();
        }
        FrameServiceEntity service = frameServices.getById(frameServiceId);
        String pinnedMd5 = source ? attempt.getSourceDdlMd5() : attempt.getTargetDdlMd5();
        if (service == null || StringUtils.isBlank(pinnedMd5) || !Objects.equals(service.getServiceJsonMd5(), pinnedMd5)) {
            throw new BusinessException((source ? "源" : "目标") + "服务 DDL 已变化或不可读");
        }
        ServiceInfo serviceInfo = parseServiceInfo(service);
        Map<String, FrameServiceRoleEntity> definitions = roleDefinitions(frameServiceId);
        RoleSnapshotPayload payload = UpgradeJson.fromJson(attempt.getRoleSnapshotJson(), RoleSnapshotPayload.class);
        List<RoleSnapshotItem> items = payload == null ? null : (source ? payload.source() : payload.target());
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        List<ServiceRoleInfo> roles = new ArrayList<>();
        for (RoleSnapshotItem item : items) {
            FrameServiceRoleEntity definition = definitions.get(item.roleName());
            if (definition == null || StringUtils.isBlank(definition.getServiceRoleJson())) {
                throw new BusinessException((source ? "旧" : "目标") + "服务 DDL 缺少已记录角色定义：" + item.roleName());
            }
            ServiceRoleInfo role = UpgradeJson.fromJson(definition.getServiceRoleJson(), ServiceRoleInfo.class);
            role.setName(item.roleName());
            role.setParentName(attempt.getServiceName());
            role.setFrameCode(service.getFrameCode());
            role.setMetaPath(service.getMetaPath());
            role.setFrameServiceId(service.getId());
            role.setClusterId(attempt.getClusterId());
            role.setServiceInstanceId(attempt.getServiceInstanceId());
            role.setHostname(item.hostname());
            role.setArchInfoMap(ServicePkgNameUtils.getArchInfo(service));
            role.setCreateDecompressDir(serviceInfo.getCreateDecompressDir());
            role.setUpgradeId(!source && "UPGRADE".equals(attempt.getOperationKind()) ? attempt.getUpgradeId() : null);
            role.setExpectedPackageSha256(source ? null : attempt.getTargetPackageSha256());
            Optional.ofNullable(ServiceRoleStrategyContext.getServiceRoleHandler(item.roleName()))
                    .ifPresent(strategy -> strategy.handlerServiceRoleInfo(role, item.hostname()));
            roles.add(role);
        }
        return roles;
    }

    private void dispatchDagExecution(String dagId, String commandId) {
        DAGExecCommand execCmd = new DAGExecCommand();
        execCmd.setDagId(dagId);
        execCmd.setRestart(false);
        try {
            dagExecutor.execDAG(execCmd);
        } catch (org.springframework.core.task.TaskRejectedException e) {
            boolean failed = commandService.update(null, new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<ClusterServiceCommandEntity>()
                    .eq(ClusterServiceCommandEntity::getCommandId, commandId)
                    .in(ClusterServiceCommandEntity::getCommandState, CommandState.WAIT, CommandState.RUNNING)
                    .set(ClusterServiceCommandEntity::getCommandState, CommandState.FAILED)
                    .set(ClusterServiceCommandEntity::getEndTime, new Date()));
            if (!failed) {
                throw new BusinessException("调度线程池拒绝升级任务，命令失败状态写回未成功：" + commandId, e);
            }
            throw new BusinessException("调度线程池拒绝升级任务，命令已标记失败，可核对中断状态后重试：" + commandId, e);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, List<String>> resolveUpgradeRoleHostMapping(ClusterInfoEntity cluster,
                                                                    List<ClusterServiceRoleInstanceEntity> existingRoles) {
        Map<String, List<String>> cached = (Map<String, List<String>>) CacheUtils.get(
                Namespace.of(cluster.getClusterCode(), Constants.SERVICE_ROLE_HOST_MAPPING));
        Map<String, List<String>> result = new LinkedHashMap<>();
        if (cached != null) {
            cached.forEach((role, list) -> {
                if (CollectionUtil.isNotEmpty(list)) {
                    result.put(role, list);
                }
            });
        }
        for (ClusterServiceRoleInstanceEntity role : existingRoles) {
            result.computeIfAbsent(role.getServiceRoleName(), ignored -> new ArrayList<>());
            if (!cachedContains(cached, role.getServiceRoleName())) {
                List<String> list = result.get(role.getServiceRoleName());
                if (!list.contains(role.getHostname())) {
                    list.add(role.getHostname());
                }
            }
        }
        return result;
    }

    private static boolean cachedContains(Map<String, List<String>> cached, String roleName) {
        return cached != null && CollectionUtil.isNotEmpty(cached.get(roleName));
    }

    private ClusterInfoEntity requirePhysicalCluster(Integer clusterId) {
        ClusterInfoEntity cluster = clusters.getById(clusterId);
        if (cluster == null || cluster.getArchType() != ClusterArchType.physical) {
            throw new BusinessException("服务升级仅支持物理集群");
        }
        if (cluster.getClusterState() == ClusterState.DELETING) {
            throw new BusinessException("集群正在删除，拒绝升级操作");
        }
        return cluster;
    }

    private ClusterServiceInstanceEntity requireClusterInstance(Integer clusterId, Integer serviceInstanceId) {
        ClusterServiceInstanceEntity instance = serviceInstances.getById(serviceInstanceId);
        if (instance == null || !Objects.equals(instance.getClusterId(), clusterId)) {
            throw new BusinessException("服务实例不存在或不属于指定集群");
        }
        return instance;
    }

    private FrameServiceEntity requireMatchingDefinition(ClusterInfoEntity cluster, String serviceName,
                                                         Integer frameServiceId, String label) {
        FrameServiceEntity service = frameServices.getById(frameServiceId);
        if (service == null
                || !StringUtils.equalsIgnoreCase(service.getServiceName(), serviceName)
                || !Objects.equals(cluster.getClusterFrame(), service.getFrameCode())) {
            throw new BusinessException(label + "服务定义与集群框架或服务名称不匹配");
        }
        return service;
    }

    private ClusterServiceInstanceRoleGroup requireDefaultRoleGroup(Integer serviceInstanceId) {
        ClusterServiceInstanceRoleGroup defaultGroup = roleGroups.getDefaultRoleGroupByServiceInstanceId(serviceInstanceId);
        if (defaultGroup == null) {
            defaultGroup = roleGroups.listRoleGroupByServiceInstanceId(serviceInstanceId).stream()
                    .findFirst()
                    .orElseThrow(() -> new BusinessException("服务实例缺少默认角色组配置"));
        }
        return defaultGroup;
    }

    private static void validateDdlDigests(FrameServiceEntity source, FrameServiceEntity target) {
        if ((source != null && StringUtils.isBlank(source.getServiceJsonMd5()))
                || target == null || StringUtils.isBlank(target.getServiceJsonMd5())) {
            throw new BusinessException("服务 DDL 缺少固定摘要");
        }
    }

    private static ServiceUpgradePolicy.UpgradeMode effectiveMode(String serviceName, ServiceUpgradePolicy policy) {
        if (policy != null && policy.getMode() != null) {
            return policy.getMode();
        }
        return "DS".equalsIgnoreCase(serviceName)
                ? ServiceUpgradePolicy.UpgradeMode.STATEFUL_FULL_STOP
                : ServiceUpgradePolicy.UpgradeMode.STATELESS_DIRECT;
    }

    private String checkCompatibilityReason(String currentVersion, FrameServiceEntity target, ServiceUpgradePolicy policy) {
        String targetVersion = target.getServiceVersion();
        if (StringUtils.isAnyBlank(currentVersion, targetVersion)) {
            return "源版本或目标版本为空";
        }
        // Catalog ordering supports prereleases. Upgrade admission uses the Worker version grammar.
        if (!SemanticVersionUtils.isValid(currentVersion) || !SemanticVersionUtils.isValid(targetVersion)) {
            return "自动升级要求源版本和目标版本均为三段数字版本";
        }
        if (SemanticVersionUtils.compare(currentVersion, targetVersion) >= 0) {
            return "目标版本必须高于当前版本 (" + currentVersion + " -> " + targetVersion + ")";
        }
        if (policy == null && !"DS".equalsIgnoreCase(target.getServiceName())) {
            return "目标版本 DDL 未声明 upgradePolicy，暂不支持平台自动升级";
        }
        if (policy != null && policy.getMode() == null && !"DS".equalsIgnoreCase(target.getServiceName())) {
            return "目标版本 upgradePolicy 缺少有效的 mode 配置";
        }
        if (policy == null || !Sha256Utils.isValidHex(policy.getPackageSha256())) {
            return "目标版本 DDL 缺少有效的 upgradePolicy.packageSha256";
        }
        ServiceUpgradePolicy.UpgradeMode mode = policy.getMode();
        if (mode == ServiceUpgradePolicy.UpgradeMode.ROLLING_STATEFUL) {
            return "当前平台尚未实现 ROLLING_STATEFUL 滚动升级策略";
        }
        String minimum = policy.getMinSourceVersion();
        String maximum = policy.getMaxSourceVersionExclusive();
        if ((minimum != null && !SemanticVersionUtils.isValid(minimum))
                || (maximum != null && !SemanticVersionUtils.isValid(maximum))) {
            return "升级策略的源版本上下限必须为三段数字版本";
        }
        if (minimum != null && maximum != null && SemanticVersionUtils.compare(minimum, maximum) >= 0) {
            return "升级策略的源版本下限必须小于上限";
        }
        if (minimum != null && SemanticVersionUtils.compare(currentVersion, minimum) < 0) {
            return "当前版本低于目标允许的最低源版本 " + minimum;
        }
        if (maximum != null && SemanticVersionUtils.compare(currentVersion, maximum) >= 0) {
            return "当前版本不满足目标版本上限 < " + maximum;
        }
        if (policy.getBlockedSourceRanges() != null) {
            for (ServiceUpgradePolicy.BlockedSourceRange range : policy.getBlockedSourceRanges()) {
                if (range == null || !SemanticVersionUtils.isValid(range.getMinimumInclusive())
                        || !SemanticVersionUtils.isValid(range.getMaximumExclusive())) {
                    return "升级策略 blockedSourceRanges 的上下限必须为三段数字版本";
                }
                if (SemanticVersionUtils.compare(range.getMinimumInclusive(), range.getMaximumExclusive()) >= 0) {
                    return "升级策略 blockedSourceRanges 的下限必须小于上限";
                }
                if (SemanticVersionUtils.isInRange(currentVersion, range.getMinimumInclusive(), range.getMaximumExclusive())) {
                    return StringUtils.defaultIfBlank(range.getReason(), "当前版本处于受阻升级区间内");
                }
            }
        }
        return null;
    }

    private static int compareVersionsSafe(String left, String right) {
        return SemanticVersionUtils.compareWithFallback(left, right);
    }

    /**
     * upgradePolicy.packageSha256 只能固定一个安装包；涉及主机按架构解析出多个安装包时，
     * Worker 必然在 INSTALL_TARGET 校验失败并把尝试打成 INDETERMINATE，因此在改动任何节点前拒绝。
     */
    private static void requireSingleTargetPackage(Set<String> targetPackages) {
        if (targetPackages.size() > 1) {
            throw new BusinessException("目标版本在各主机对应不同架构的安装包 " + targetPackages
                    + "，upgradePolicy.packageSha256 只能校验一个安装包，暂不支持跨架构集群升级");
        }
    }

    private static String resolveTargetPackageSha256(ServiceUpgradePolicy policy) {
        if (policy == null || !Sha256Utils.isValidHex(policy.getPackageSha256())) {
            throw new BusinessException("目标版本 DDL 缺少有效的 upgradePolicy.packageSha256");
        }
        return policy.getPackageSha256();
    }

    private String resolveSingleInstallDir(FrameServiceEntity service, Integer clusterId, Integer serviceInstanceId) {
        List<FrameServiceRoleEntity> roles = frameServiceRoles.getAllServiceRoleList(service.getId());
        if (roles == null || roles.isEmpty()) {
            throw new BusinessException("目标服务定义缺少角色");
        }
        Map<String, ArchInfo> archInfo = ServicePkgNameUtils.getArchInfo(service);
        ArchInfo first = archInfo.values().stream().findFirst().orElse(null);
        if (first == null || StringUtils.isBlank(first.getDecompressPackageName())) {
            throw new BusinessException("目标服务定义缺少安装包解压目录");
        }
        return first.getDecompressPackageName();
    }

    private ServiceInfo parseServiceInfo(FrameServiceEntity service) {
        if (service == null || StringUtils.isBlank(service.getServiceJson())) {
            throw new BusinessException("服务定义内容为空");
        }
        ServiceInfo info = UpgradeJson.fromJson(service.getServiceJson(), ServiceInfo.class);
        if (info == null || StringUtils.isBlank(info.getName()) || StringUtils.isBlank(info.getVersion())) {
            throw new BusinessException("服务定义名称或版本无效");
        }
        if (!Objects.equals(service.getServiceVersion(), info.getVersion())) {
            throw new BusinessException("服务定义版本与数据库索引不一致");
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
                                           Map<String, FrameServiceRoleEntity> definitions,
                                           ClusterServiceRoleInstanceEntity installedRole,
                                           Integer clusterId, Integer serviceInstanceId) {
        FrameServiceRoleEntity definition = definitions.get(installedRole.getServiceRoleName());
        if (definition == null || StringUtils.isBlank(definition.getServiceRoleJson())) {
            throw new BusinessException("源服务 DDL 缺少已安装角色定义：" + installedRole.getServiceRoleName());
        }
        return parseRoleInfo(source, definition, clusterId, serviceInstanceId, installedRole.getHostname());
    }

    private ServiceRoleInfo parseRoleInfo(FrameServiceEntity service,
                                          FrameServiceRoleEntity definition,
                                          Integer clusterId, Integer serviceInstanceId,
                                          String hostname) {
        ServiceInfo serviceInfo = parseServiceInfo(service);
        ServiceRoleInfo roleInfo = UpgradeJson.fromJson(definition.getServiceRoleJson(), ServiceRoleInfo.class);
        roleInfo.setName(definition.getServiceRoleName());
        roleInfo.setParentName(service.getServiceName());
        roleInfo.setFrameCode(service.getFrameCode());
        roleInfo.setMetaPath(service.getMetaPath());
        roleInfo.setFrameServiceId(service.getId());
        roleInfo.setClusterId(clusterId);
        roleInfo.setServiceInstanceId(serviceInstanceId);
        roleInfo.setHostname(hostname);
        roleInfo.setArchInfoMap(ServicePkgNameUtils.getArchInfo(service));
        roleInfo.setCreateDecompressDir(serviceInfo.getCreateDecompressDir());
        return roleInfo;
    }

    private PackageRef packageFor(FrameServiceEntity service, ServiceRoleInfo role, String hostname) {
        ClusterHostDO host = hosts.getClusterHostByHostname(hostname);
        if (host == null || StringUtils.isBlank(host.getCpuArchitecture())) {
            throw new BusinessException("服务主机缺少 CPU 架构信息：" + hostname);
        }
        Map<String, ArchInfo> serviceArchInfo = ServicePkgNameUtils.getArchInfo(service);
        ArchInfo archInfo = serviceArchInfo.get(host.getCpuArchitecture());
        if (archInfo == null) {
            archInfo = serviceArchInfo.get(ServicePkgNameUtils.COMMON_ARCH);
        }
        if (archInfo == null || StringUtils.isAnyBlank(archInfo.getPackageName(), archInfo.getDecompressPackageName())) {
            throw new BusinessException("服务 DDL 缺少主机架构对应的包名或解压目录：" + hostname);
        }
        return new PackageRef(service.getServiceName(), role.getName(),
                archInfo.getPackageName(), archInfo.getDecompressPackageName());
    }

    private static Integer serviceInstanceId(ServiceNode serviceNode) {
        List<List<ServiceRoleInfo>> groups = new ArrayList<>();
        if (serviceNode.getMasterRoles() != null) {
            groups.add(serviceNode.getMasterRoles());
        }
        if (serviceNode.getWorkerRoles() != null) {
            groups.add(serviceNode.getWorkerRoles());
        }
        if (serviceNode.getClientRoles() != null) {
            groups.add(serviceNode.getClientRoles());
        }
        for (List<ServiceRoleInfo> roles : groups) {
            for (ServiceRoleInfo role : roles) {
                if (role.getServiceInstanceId() != null) {
                    return role.getServiceInstanceId();
                }
            }
        }
        return null;
    }

    private static final class NodePlanBuilder {
        private final TreeSet<String> sourceRoleNames = new TreeSet<>();
        private final TreeSet<String> targetRoleNames = new TreeSet<>();
        private final TreeSet<String> currentInstallDirs = new TreeSet<>();
        private final TreeSet<String> targetInstallDirs = new TreeSet<>();
        private final TreeSet<String> stableLinks = new TreeSet<>();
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
