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

import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.common.enums.CommandType;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceRoleGroup;
import com.datasophon.dao.entity.ClusterServiceRoleGroupConfig;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.entity.DsUpgradeAttemptEntity;
import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.dao.entity.cmd.ClusterServiceCommandEntity;
import com.datasophon.dao.entity.cmd.ClusterServiceCommandHostCommandEntity;
import com.datasophon.dao.entity.cmd.ClusterServiceCommandHostEntity;
import com.datasophon.dao.enums.CommandState;
import com.datasophon.dao.enums.ServiceState;
import com.datasophon.dao.mapper.ClusterServiceInstanceMapper;
import com.datasophon.dao.mapper.ClusterServiceInstanceRoleGroupMapper;
import com.datasophon.dao.mapper.ClusterServiceRoleGroupConfigMapper;
import com.datasophon.dao.mapper.ClusterServiceRoleInstanceMapper;
import com.datasophon.dao.mapper.DsUpgradeAttemptMapper;
import com.datasophon.dao.mapper.FrameServiceMapper;
import com.datasophon.dao.mapper.cmd.ClusterServiceCommandHostCommandMapper;
import com.datasophon.dao.mapper.cmd.ClusterServiceCommandHostMapper;
import com.datasophon.dao.mapper.cmd.ClusterServiceCommandMapper;
import com.datasophon.grpc.api.DsUpgradeReply;
import com.datasophon.grpc.api.DsUpgradeResult;

import org.apache.commons.lang3.StringUtils;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONException;
import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class DsUpgradeAttemptStore extends ServiceImpl<DsUpgradeAttemptMapper, DsUpgradeAttemptEntity> {

    private static final String CANCEL_PREPARED = "CANCEL_PREPARED";
    private static final String CLOSE_FAILED_INSTALL = "CLOSE_FAILED_INSTALL";

    private final ClusterServiceInstanceMapper serviceInstanceMapper;
    private final ClusterServiceCommandMapper commandMapper;
    private final ClusterServiceRoleInstanceMapper roleInstanceMapper;
    private final FrameServiceMapper frameServiceMapper;
    private final DataSource dataSource;

    @Autowired
    private ClusterServiceInstanceRoleGroupMapper roleGroupMapper;

    @Autowired
    private ClusterServiceRoleGroupConfigMapper roleGroupConfigMapper;

    @Autowired
    private ClusterServiceCommandHostMapper commandHostMapper;
    @Autowired
    private ClusterServiceCommandHostCommandMapper hostCommandMapper;

    private final ThreadLocal<RollbackLock> rollbackLock = new ThreadLocal<>();

    /** Dedicated session lock: remote calls never hold a transaction containing their durable receipts. */
    public <T> T withRollbackExecutionLock(Integer serviceInstanceId, Supplier<T> action) {
        String name = rollbackExecutionLockName(serviceInstanceId);
        try (Connection connection = dataSource.getConnection()) {
            try (PreparedStatement statement = connection.prepareStatement("SELECT GET_LOCK(?, 0)")) {
                statement.setString(1, name);
                try (ResultSet result = statement.executeQuery()) {
                    if (!result.next()) {
                        throw new ExecutionLockException("DS 实例执行锁返回缺少结果");
                    }
                    int acquired = result.getInt(1);
                    if (result.wasNull()) {
                        throw new ExecutionLockException("DS 实例执行锁状态未知，拒绝开始操作");
                    }
                    if (acquired != 1) {
                        throw new ExecutionLockBusyException();
                    }
                }
            }
            rollbackLock.set(new RollbackLock(connection, name));
            try {
                return action.get();
            } finally {
                rollbackLock.remove();
                try (PreparedStatement statement = connection.prepareStatement("SELECT RELEASE_LOCK(?)")) {
                    statement.setString(1, name);
                    try (ResultSet result = statement.executeQuery()) {
                        if (!result.next() || result.getInt(1) != 1) {
                            throw new ExecutionLockException("DS 实例执行锁释放未确认，请读回状态后重试");
                        }
                    }
                }
            }
        } catch (SQLException e) {
            throw new ExecutionLockException("DS 实例执行锁连接不可用，执行结果需读回确认");
        }
    }

    private static String rollbackExecutionLockName(Integer serviceInstanceId) {
        return "datasophon-ds-rollback-" + serviceInstanceId;
    }

    public static class ExecutionLockException extends BusinessException {

        public ExecutionLockException(String message) {
            super(message);
        }
    }

    public static final class ExecutionLockBusyException extends ExecutionLockException {

        public ExecutionLockBusyException() {
            super("DS 实例已有执行者，拒绝并发确认或执行");
        }
    }

    @Transactional
    public void claimDagExecution(Integer serviceInstanceId, String commandId, CommandType commandType) {
        requireRollbackExecutionLock(serviceInstanceId);
        ClusterServiceCommandEntity command = requirePendingDagCommand(serviceInstanceId, commandId, commandType);
        if (command.getCommandState() == CommandState.WAIT) {
            int updated = commandMapper.update(null, new LambdaUpdateWrapper<ClusterServiceCommandEntity>()
                    .eq(ClusterServiceCommandEntity::getCommandId, commandId)
                    .eq(ClusterServiceCommandEntity::getServiceInstanceId, serviceInstanceId)
                    .eq(ClusterServiceCommandEntity::getCommandState, CommandState.WAIT)
                    .set(ClusterServiceCommandEntity::getCommandState, CommandState.RUNNING));
            if (updated != 1) {
                throw new BusinessException("DS 命令状态已变化，拒绝执行");
            }
        }
    }

    public ClusterServiceCommandEntity requirePendingDagCommand(Integer serviceInstanceId, String commandId,
                                                                CommandType commandType) {
        ClusterServiceCommandEntity command = commandMapper.selectOne(new LambdaQueryWrapper<ClusterServiceCommandEntity>()
                .eq(ClusterServiceCommandEntity::getCommandId, commandId)
                .eq(ClusterServiceCommandEntity::getServiceInstanceId, serviceInstanceId)
                .last("FOR UPDATE"));
        if (command == null || !"DS".equalsIgnoreCase(command.getServiceName())
                || !Objects.equals(command.getCommandType(), commandType.getValue())
                || (command.getCommandState() != CommandState.WAIT && command.getCommandState() != CommandState.RUNNING)) {
            throw new BusinessException("DS 命令已进入终态或不属于该服务实例，拒绝重放");
        }
        return command;
    }

    public void assertExecutionLockHeld(Integer serviceInstanceId) {
        requireRollbackExecutionLock(serviceInstanceId);
    }

    private void requireRollbackExecutionLock(Integer serviceInstanceId) {
        RollbackLock lock = rollbackLock.get();
        if (lock == null || !lock.name().equals(rollbackExecutionLockName(serviceInstanceId))) {
            throw new ExecutionLockException("DS 操作缺少实例执行锁，拒绝写入状态");
        }
        assertRollbackExecutionLock();
    }

    private void assertRollbackExecutionLock() {
        RollbackLock lock = rollbackLock.get();
        if (lock == null) {
            return;
        }
        try (PreparedStatement statement = lock.connection().prepareStatement("SELECT CONNECTION_ID(), IS_USED_LOCK(?)")) {
            statement.setString(1, lock.name());
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next() || result.getLong(1) != result.getLong(2) || result.wasNull()) {
                    throw new ExecutionLockException("DS 实例执行锁已失效，拒绝继续副作用");
                }
            }
        } catch (SQLException e) {
            throw new ExecutionLockException("DS 实例执行锁状态未知，拒绝继续副作用");
        }
    }

    @Transactional
    public void rollbackMetadata(Runnable action) {
        assertRollbackExecutionLock();
        action.run();
    }

    private record RollbackLock(Connection connection, String name) {
    }

    public DsUpgradeAttemptEntity findActive(Integer serviceInstanceId) {
        return getOne(new LambdaQueryWrapper<DsUpgradeAttemptEntity>()
                .eq(DsUpgradeAttemptEntity::getActiveServiceInstanceId, serviceInstanceId)
                .last("LIMIT 1"));
    }

    public DsUpgradeAttemptEntity findByUpgradeId(String upgradeId) {
        return getOne(new LambdaQueryWrapper<DsUpgradeAttemptEntity>()
                .eq(DsUpgradeAttemptEntity::getUpgradeId, upgradeId)
                .last("LIMIT 1"));
    }

    /** Prefer the active attempt; retain the latest upgrade's acceptance result after it is closed. */
    public DsUpgradeAttemptEntity findCurrentByInstance(Integer clusterId, Integer serviceInstanceId) {
        return getOne(new LambdaQueryWrapper<DsUpgradeAttemptEntity>()
                .eq(DsUpgradeAttemptEntity::getClusterId, clusterId)
                .eq(DsUpgradeAttemptEntity::getServiceInstanceId, serviceInstanceId)
                .and(query -> query.eq(DsUpgradeAttemptEntity::getActiveServiceInstanceId, serviceInstanceId)
                        .or().eq(DsUpgradeAttemptEntity::getOperationKind, "UPGRADE"))
                .orderByDesc(DsUpgradeAttemptEntity::getActiveServiceInstanceId)
                .orderByDesc(DsUpgradeAttemptEntity::getId)
                .last("LIMIT 1"));
    }

    public Map<Integer, DsUpgradeAttemptEntity> findAcceptedVersionTimes(Integer clusterId, List<Integer> instanceIds) {
        if (instanceIds.isEmpty()) {
            return Map.of();
        }
        return baseMapper.selectAcceptedVersionTimes(clusterId, instanceIds).stream()
                .collect(Collectors.toMap(DsUpgradeAttemptEntity::getServiceInstanceId, Function.identity()));
    }

    public Map<Integer, DsUpgradeAttemptEntity> findCurrentSummaries(Integer clusterId, List<Integer> instanceIds) {
        if (instanceIds.isEmpty()) {
            return Map.of();
        }
        return baseMapper.selectCurrentSummaries(clusterId, instanceIds).stream()
                .collect(Collectors.toMap(DsUpgradeAttemptEntity::getServiceInstanceId, attempt -> attempt));
    }

    public DsUpgradeAttemptEntity findActiveByOperatorStopCommand(String commandId) {
        return getOne(new LambdaQueryWrapper<DsUpgradeAttemptEntity>()
                .eq(DsUpgradeAttemptEntity::getOperatorStopCommandId, commandId)
                .last("LIMIT 1"));
    }

    public ClusterServiceInstanceEntity lockServiceInstance(Integer serviceInstanceId) {
        ClusterServiceInstanceEntity instance = serviceInstanceMapper.selectByIdForUpdate(serviceInstanceId);
        if (instance == null) {
            throw new BusinessException("DS 服务实例不存在，无法串行化操作");
        }
        return instance;
    }

    public boolean hasPendingCommand(Integer serviceInstanceId) {
        return commandMapper.selectCount(new LambdaQueryWrapper<ClusterServiceCommandEntity>()
                .eq(ClusterServiceCommandEntity::getServiceInstanceId, serviceInstanceId)
                .in(ClusterServiceCommandEntity::getCommandState, CommandState.WAIT, CommandState.RUNNING)) > 0;
    }

    public void assertConfigMutable(Integer serviceInstanceId) {
        ClusterServiceInstanceEntity instance = lockServiceInstance(serviceInstanceId);
        if (!"DS".equalsIgnoreCase(instance.getServiceName())) {
            return;
        }
        DsUpgradeAttemptEntity active = findActive(serviceInstanceId);
        boolean preparedForDeployment = active != null
                && "UPGRADE".equals(active.getOperationKind())
                && DsUpgradePhase.valueOf(active.getPhase()) == DsUpgradePhase.PREPARED
                && active.getCommandId() == null;
        if (active != null && !preparedForDeployment) {
            throw new BusinessException("DS 服务升级处于 " + active.getPhase() + "，拒绝修改配置");
        }
    }

    @Transactional
    public DsUpgradeAttemptEntity createAfterAdmission(DsUpgradeAttemptEntity attempt) {
        ClusterServiceInstanceEntity instance = lockServiceInstance(attempt.getServiceInstanceId());
        if (!"DS".equalsIgnoreCase(instance.getServiceName()) || !Objects.equals(instance.getClusterId(), attempt.getClusterId())) {
            throw new BusinessException("DS 升级尝试只能绑定指定集群的 DS 服务实例");
        }
        if (!Objects.equals(instance.getFrameServiceId(), attempt.getSourceFrameServiceId())) {
            throw new BusinessException("DS 当前服务定义已在预检后变化，拒绝创建升级尝试");
        }
        if (findActive(attempt.getServiceInstanceId()) != null) {
            throw new BusinessException("该 DS 服务实例已有未收口升级尝试");
        }
        if (hasPendingCommand(attempt.getServiceInstanceId())) {
            throw new BusinessException("DS 服务已有等待或执行中的命令，拒绝创建升级尝试");
        }
        verifySourceRoleSnapshot(attempt);
        lockPinnedDefinitions(attempt);
        return create(attempt);
    }

    private void verifySourceRoleSnapshot(DsUpgradeAttemptEntity attempt) {
        Set<SourceRoleIdentity> expected = sourceRoleIdentities(attempt.getRoleSnapshotJson());
        List<ClusterServiceRoleInstanceEntity> current = roleInstanceMapper.selectList(
                new LambdaQueryWrapper<ClusterServiceRoleInstanceEntity>()
                        .select(ClusterServiceRoleInstanceEntity::getId, ClusterServiceRoleInstanceEntity::getClusterId,
                                ClusterServiceRoleInstanceEntity::getServiceRoleName, ClusterServiceRoleInstanceEntity::getHostname,
                                ClusterServiceRoleInstanceEntity::getRoleType, ClusterServiceRoleInstanceEntity::getRoleGroupId)
                        .eq(ClusterServiceRoleInstanceEntity::getServiceId, attempt.getServiceInstanceId())
                        .orderByAsc(ClusterServiceRoleInstanceEntity::getId)
                        .last("FOR UPDATE"));
        if (current.size() != expected.size()) {
            throw new BusinessException("DS 源角色快照已变化，请重新准备升级");
        }
        for (ClusterServiceRoleInstanceEntity role : current) {
            SourceRoleIdentity identity = new SourceRoleIdentity(role.getId(), role.getServiceRoleName(), role.getHostname(),
                    role.getRoleType() == null ? null : role.getRoleType().name(), role.getRoleGroupId());
            if (!Objects.equals(role.getClusterId(), attempt.getClusterId()) || !expected.contains(identity)) {
                throw new BusinessException("DS 源角色快照已变化，请重新准备升级");
            }
        }
    }

    private Set<SourceRoleIdentity> sourceRoleIdentities(String snapshotJson) {
        try {
            JSONObject snapshot = JSON.parseObject(snapshotJson);
            JSONArray source = snapshot == null ? null : snapshot.getJSONArray("source");
            if (source == null || source.isEmpty()) {
                throw new BusinessException("DS 源角色快照缺失，请重新准备升级");
            }
            Set<SourceRoleIdentity> identities = new HashSet<>();
            for (Object entry : source) {
                if (!(entry instanceof JSONObject role) || role.getInteger("roleInstanceId") == null
                        || StringUtils.isAnyBlank(role.getString("roleName"), role.getString("hostname"))
                        || !identities.add(new SourceRoleIdentity(role.getInteger("roleInstanceId"), role.getString("roleName"),
                                role.getString("hostname"), role.getString("roleType"), role.getInteger("roleGroupId")))) {
                    throw new BusinessException("DS 源角色快照不完整或重复，请重新准备升级");
                }
            }
            return identities;
        } catch (JSONException | NumberFormatException e) {
            throw new BusinessException("DS 源角色快照无法读取，请重新准备升级", e);
        }
    }

    private record SourceRoleIdentity(Integer id, String name, String hostname, String roleType, Integer roleGroupId) {
    }

    @Transactional
    public void createInstallAfterAdmission(DsUpgradeAttemptEntity attempt) {
        ClusterServiceInstanceEntity instance = lockServiceInstance(attempt.getServiceInstanceId());
        if (!"DS".equalsIgnoreCase(instance.getServiceName())
                || !Objects.equals(attempt.getClusterId(), instance.getClusterId())
                || instance.getServiceState() != ServiceState.WAIT_INSTALL) {
            throw new BusinessException("DS 实例已离开待安装状态，拒绝创建新装尝试");
        }
        lockPinnedDefinitions(attempt);
        attempt.setOperationHistoryJson(enrollCommandFence(attempt, attempt.getCommandId()));
        create(attempt);
    }

    private void lockPinnedDefinitions(DsUpgradeAttemptEntity attempt) {
        Integer sourceId = attempt.getSourceFrameServiceId();
        Integer targetId = attempt.getTargetFrameServiceId();
        if (targetId == null) {
            throw new BusinessException("DS 尝试缺少固定目标定义");
        }
        TreeSet<Integer> definitionIds = new TreeSet<>();
        definitionIds.add(targetId);
        if (sourceId != null) {
            definitionIds.add(sourceId);
        }
        for (Integer id : definitionIds) {
            FrameServiceEntity definition = frameServiceMapper.selectByIdForUpdate(id);
            if (definition == null || !"DS".equalsIgnoreCase(definition.getServiceName())
                    || (id.equals(sourceId) && !matchesPinnedDefinition(definition,
                            attempt.getSourceProgramVersion(), attempt.getSourceDdlMd5()))
                    || (id.equals(targetId) && !matchesPinnedDefinition(definition,
                            attempt.getTargetProgramVersion(), attempt.getTargetDdlMd5()))) {
                throw new BusinessException("DS 固定服务定义已变化或被删除，拒绝创建尝试");
            }
        }
    }

    private boolean matchesPinnedDefinition(FrameServiceEntity definition, String version, String md5) {
        return StringUtils.isNotBlank(md5) && Objects.equals(version, definition.getServiceVersion())
                && Objects.equals(md5, definition.getServiceJsonMd5());
    }

    private DsUpgradeAttemptEntity create(DsUpgradeAttemptEntity attempt) {
        Date now = new Date();
        attempt.setActiveServiceInstanceId(attempt.getServiceInstanceId());
        attempt.setPhase(DsUpgradePhase.PREPARED.name());
        attempt.setCreateTime(now);
        attempt.setUpdateTime(now);
        try {
            if (!save(attempt)) {
                throw new BusinessException("DS 升级尝试持久化失败");
            }
        } catch (DuplicateKeyException e) {
            throw new BusinessException("该 DS 服务实例已有未收口升级尝试");
        }
        return attempt;
    }

    public void bindDeployment(String upgradeId, Integer targetFrameServiceId, String targetVersion,
                               String targetDdlMd5, String commandId) {
        DsUpgradeAttemptEntity attempt = findByUpgradeId(upgradeId);
        if (attempt == null || DsUpgradePhase.valueOf(attempt.getPhase()) != DsUpgradePhase.PREPARED) {
            throw new BusinessException("DS 升级尝试不存在或已离开待部署阶段");
        }
        if (!targetFrameServiceId.equals(attempt.getTargetFrameServiceId())
                || !targetVersion.equals(attempt.getTargetProgramVersion())
                || !targetDdlMd5.equals(attempt.getTargetDdlMd5())) {
            throw new BusinessException("部署目标与已确认的 DS 升级尝试不一致");
        }
        if (attempt.getCommandId() != null && !attempt.getCommandId().equals(commandId)) {
            throw new BusinessException("DS 升级尝试已绑定其他部署命令");
        }
        if (attempt.getCommandId() == null) {
            boolean updated = update(new LambdaUpdateWrapper<DsUpgradeAttemptEntity>()
                    .eq(DsUpgradeAttemptEntity::getUpgradeId, upgradeId)
                    .eq(DsUpgradeAttemptEntity::getPhase, DsUpgradePhase.PREPARED.name())
                    .eq(DsUpgradeAttemptEntity::getActiveServiceInstanceId, attempt.getServiceInstanceId())
                    .isNull(DsUpgradeAttemptEntity::getCommandId)
                    .eq(DsUpgradeAttemptEntity::getOperationHistoryJson, attempt.getOperationHistoryJson())
                    .set(DsUpgradeAttemptEntity::getCommandId, commandId)
                    .set(DsUpgradeAttemptEntity::getOperationHistoryJson, enrollCommandFence(attempt, commandId))
                    .set(DsUpgradeAttemptEntity::getUpdateTime, new Date()));
            if (!updated) {
                throw new BusinessException("DS 升级尝试已被另一个部署命令认领");
            }
        }
    }

    public void recordInstallPreflight(String upgradeId, String commandId, String hostname, DsUpgradeReply reply) {
        DsUpgradeAttemptEntity attempt = requireCommandFenceEnrollment(upgradeId, commandId);
        requireRollbackExecutionLock(attempt.getServiceInstanceId());
        if (!"INSTALL".equals(attempt.getOperationKind()) || !DsUpgradePhase.PREPARED.name().equals(attempt.getPhase())) {
            throw new BusinessException("DS 安装前空库检查只能在首次派发前记录");
        }
        JSONArray history = fenceHistory(attempt);
        JSONObject event = fenceEvent(attempt, commandId, "INSTALL_SCHEMA_PREFLIGHT");
        event.put("hostname", hostname);
        event.put("result", reply == null ? "INDETERMINATE" : reply.getResult().name());
        if (reply != null) {
            event.put("schemaFingerprint", reply.getSchemaFingerprint());
        }
        history.add(event);
        if (!update(pendingDagWrite(new LambdaUpdateWrapper<DsUpgradeAttemptEntity>()
                .eq(DsUpgradeAttemptEntity::getUpgradeId, upgradeId).eq(DsUpgradeAttemptEntity::getPhase, DsUpgradePhase.PREPARED.name())
                .eq(DsUpgradeAttemptEntity::getOperationHistoryJson, attempt.getOperationHistoryJson())
                .set(DsUpgradeAttemptEntity::getOperationHistoryJson, history.toJSONString())
                .set(DsUpgradeAttemptEntity::getLastOperation, "INSTALL_SCHEMA_PREFLIGHT")
                .set(DsUpgradeAttemptEntity::getLastResult, event.getString("result"))
                .set(DsUpgradeAttemptEntity::getUpdateTime, new Date())))) {
            throw new BusinessException("DS 安装前检查记录写入失败");
        }
    }

    public record ReconciliationSnapshot(DsUpgradeAttemptEntity attempt, String commandId, CommandState commandState,
                                         boolean beforeDispatch, boolean alreadyReconciled, List<String> hosts) {
    }

    @Transactional
    public ReconciliationSnapshot reconciliationSnapshot(Integer clusterId, String upgradeId, String commandId) {
        DsUpgradeAttemptEntity initial = findByUpgradeId(upgradeId);
        if (initial == null) {
            throw new BusinessException("DS 尝试不存在");
        }
        requireRollbackExecutionLock(initial.getServiceInstanceId());
        lockServiceInstance(initial.getServiceInstanceId());
        DsUpgradeAttemptEntity attempt = getOne(new LambdaQueryWrapper<DsUpgradeAttemptEntity>()
                .eq(DsUpgradeAttemptEntity::getUpgradeId, upgradeId).last("FOR UPDATE"));
        if (attempt == null || !Objects.equals(clusterId, attempt.getClusterId())
                || !Objects.equals(attempt.getServiceInstanceId(), attempt.getActiveServiceInstanceId())
                || (!Objects.equals(commandId, attempt.getCommandId()) && !Objects.equals(commandId, attempt.getOperatorStopCommandId()))) {
            throw new BusinessException("DS 命令不属于当前活动尝试");
        }
        ClusterServiceCommandEntity command = commandMapper.selectOne(new LambdaQueryWrapper<ClusterServiceCommandEntity>()
                .eq(ClusterServiceCommandEntity::getCommandId, commandId).last("FOR UPDATE"));
        boolean operatorStop = Objects.equals(commandId, attempt.getOperatorStopCommandId());
        int expectedType = operatorStop ? CommandType.STOP_SERVICE.getValue()
                : "INSTALL".equals(attempt.getOperationKind()) ? CommandType.INSTALL_SERVICE.getValue() : CommandType.UPGRADE_SERVICE.getValue();
        if (command == null || !Objects.equals(command.getClusterId(), clusterId)
                || !Objects.equals(command.getServiceInstanceId(), attempt.getServiceInstanceId())
                || !"DS".equalsIgnoreCase(command.getServiceName()) || !Objects.equals(command.getCommandType(), expectedType)) {
            throw new BusinessException("DS 绑定命令身份不匹配");
        }
        JSONArray history = fenceHistory(attempt);
        boolean already = history.stream().anyMatch(value -> value instanceof JSONObject event
                && "RECONCILE_INTERRUPTED".equals(event.getString("operation")) && commandId.equals(event.getString("commandId")));
        if (already && command.getCommandState() == CommandState.FAILED) {
            return new ReconciliationSnapshot(attempt, commandId, command.getCommandState(), false, true, List.of());
        }
        DsUpgradePhase phase = DsUpgradePhase.valueOf(attempt.getPhase());
        if (phase.isTerminal() || phase.name().startsWith("ROLLBACK_")
                || (command.getCommandState() != CommandState.WAIT && command.getCommandState() != CommandState.RUNNING
                        && command.getCommandState() != CommandState.FAILED)) {
            throw new BusinessException("DS 命令或尝试已离开可核对状态");
        }
        requireCommandFenceEnrollment(upgradeId, commandId);
        if (commandMapper.selectCount(new LambdaQueryWrapper<ClusterServiceCommandEntity>()
                .eq(ClusterServiceCommandEntity::getServiceInstanceId, attempt.getServiceInstanceId())
                .ne(ClusterServiceCommandEntity::getCommandId, commandId)
                .in(ClusterServiceCommandEntity::getCommandState, CommandState.WAIT, CommandState.RUNNING)) > 0) {
            throw new BusinessException("DS 实例还有其他在途命令，不能只收口当前命令");
        }
        boolean beforeDispatch = JSON.parseObject(attempt.getNodeStateJson()).isEmpty()
                && history.stream().allMatch(value -> value instanceof JSONObject event
                        && (isCommandFenceMetadata(value, attempt, commandId) || "INSPECT_SCHEMA".equals(event.getString("operation"))));
        if (beforeDispatch) {
            return new ReconciliationSnapshot(attempt, commandId, command.getCommandState(), true, false, List.of());
        }
        JSONObject ready = null;
        for (Object value : history) {
            if (isCommandFenceMetadata(value, attempt, commandId) && "COMMAND_FENCE_V1_READY".equals(((JSONObject) value).getString("operation"))) {
                if (ready != null) {
                    throw new BusinessException("DS 协议证明重复");
                }
                ready = (JSONObject) value;
            }
        }
        JSONObject plan = JSON.parseObject(attempt.getNodePlanJson());
        if (ready == null || plan == null || plan.isEmpty() || ready.getJSONArray("hosts") == null) {
            throw new BusinessException("DS 缺少派发前全部主机协议证明");
        }
        List<String> hosts = ready.getList("hosts", String.class);
        if (hosts.size() != new HashSet<>(hosts).size() || !new TreeSet<>(hosts).equals(new TreeSet<>(plan.keySet()))) {
            throw new BusinessException("DS 协议证明主机集合与节点计划不一致");
        }
        return new ReconciliationSnapshot(attempt, commandId, command.getCommandState(), false, false, hosts.stream().sorted().toList());
    }

    @Transactional
    public void finishReconciliation(ReconciliationSnapshot snapshot, String operator, Object checks,
                                     Map<String, DsUpgradeReply> nodeReplies) {
        DsUpgradeAttemptEntity attempt = snapshot.attempt();
        requireRollbackExecutionLock(attempt.getServiceInstanceId());
        lockServiceInstance(attempt.getServiceInstanceId());
        if (!snapshot.beforeDispatch()) {
            var hosts = commandHostMapper.selectList(new LambdaQueryWrapper<ClusterServiceCommandHostEntity>()
                    .eq(ClusterServiceCommandHostEntity::getCommandId, snapshot.commandId()).last("FOR UPDATE"));
            var roles = hostCommandMapper.selectList(new LambdaQueryWrapper<ClusterServiceCommandHostCommandEntity>()
                    .eq(ClusterServiceCommandHostCommandEntity::getCommandId, snapshot.commandId()).last("FOR UPDATE"));
            if (hosts.stream().anyMatch(host -> !snapshot.hosts().contains(host.getHostname()))
                    || roles.stream().anyMatch(role -> !snapshot.hosts().contains(role.getHostname()))) {
                throw new BusinessException("DS 子命令主机超出已核对范围");
            }
        }
        JSONArray history = fenceHistory(attempt);
        JSONObject nodes = JSON.parseObject(attempt.getNodeStateJson());
        for (var entry : nodeReplies.entrySet()) {
            var reply = entry.getValue();
            JSONObject node = nodes.getJSONObject(entry.getKey());
            if (node == null) {
                node = new JSONObject();
                nodes.put(entry.getKey(), node);
            }
            JSONObject state = node.getJSONObject("_service");
            if (state == null) {
                state = new JSONObject();
                node.put("_service", state);
            }
            if (reply.getResult() == DsUpgradeResult.NODE_PREPARED) {
                JSONObject original = JSON.parseObject(reply.getNodeStateJson());
                if (state.getJSONObject("nodeOriginalState") != null && !state.getJSONObject("nodeOriginalState").equals(original)) {
                    throw new BusinessException("DS 节点原状与已保存证据冲突");
                }
                state.put("nodeOriginalState", original);
                state.put("PREPARE_NODE", "NODE_PREPARED");
            } else if (reply.getResult() == DsUpgradeResult.NODE_UNTOUCHED) {
                state.put("PREPARE_NODE", "REJECTED_UNTOUCHED");
            }
        }
        JSONObject event = fenceEvent(attempt, snapshot.commandId(), "RECONCILE_INTERRUPTED");
        event.put("beforeDispatch", snapshot.beforeDispatch());
        event.put("operator", operator);
        event.put("checks", checks);
        event.put("previousPhase", attempt.getPhase());
        history.add(event);
        String phase = snapshot.beforeDispatch() || DsUpgradePhase.AWAITING_ACCEPTANCE.name().equals(attempt.getPhase())
                ? attempt.getPhase()
                : Objects.equals(snapshot.commandId(), attempt.getOperatorStopCommandId())
                        ? DsUpgradePhase.STOPPED_OPERATOR.name()
                        : DsUpgradePhase.INDETERMINATE.name();
        int attemptUpdated = baseMapper.update(null, new LambdaUpdateWrapper<DsUpgradeAttemptEntity>()
                .eq(DsUpgradeAttemptEntity::getUpgradeId, attempt.getUpgradeId())
                .eq(DsUpgradeAttemptEntity::getActiveServiceInstanceId, attempt.getServiceInstanceId())
                .eq(DsUpgradeAttemptEntity::getPhase, attempt.getPhase())
                .eq(DsUpgradeAttemptEntity::getOperationHistoryJson, attempt.getOperationHistoryJson())
                .eq(DsUpgradeAttemptEntity::getNodeStateJson, attempt.getNodeStateJson())
                .eq(DsUpgradeAttemptEntity::getNodePlanJson, attempt.getNodePlanJson())
                .eq(attempt.getRoleSnapshotJson() != null, DsUpgradeAttemptEntity::getRoleSnapshotJson, attempt.getRoleSnapshotJson())
                .isNull(attempt.getRoleSnapshotJson() == null, DsUpgradeAttemptEntity::getRoleSnapshotJson)
                .set(DsUpgradeAttemptEntity::getNodeStateJson, nodes.toJSONString())
                .set(DsUpgradeAttemptEntity::getOperationHistoryJson, history.toJSONString())
                .set(DsUpgradeAttemptEntity::getPhase, phase)
                .set(DsUpgradeAttemptEntity::getLastOperation, "RECONCILE_INTERRUPTED")
                .set(DsUpgradeAttemptEntity::getLastResult, "COMMAND_CLOSED_ATTEMPT_RETAINED")
                .set(DsUpgradeAttemptEntity::getUpdateTime, new Date()));
        if (attemptUpdated != 1) {
            throw new BusinessException("DS 核对期间证据已改变，拒绝收口");
        }
        int commandUpdated = commandMapper.update(null, new LambdaUpdateWrapper<ClusterServiceCommandEntity>()
                .eq(ClusterServiceCommandEntity::getCommandId, snapshot.commandId())
                .eq(ClusterServiceCommandEntity::getServiceInstanceId, attempt.getServiceInstanceId())
                .eq(ClusterServiceCommandEntity::getCommandState, snapshot.commandState())
                .set(ClusterServiceCommandEntity::getCommandState, CommandState.FAILED)
                .set(ClusterServiceCommandEntity::getEndTime, new Date()));
        if (commandUpdated != 1) {
            throw new BusinessException("DS 绑定命令已变化，拒绝部分收口");
        }
        commandHostMapper.update(null, new LambdaUpdateWrapper<ClusterServiceCommandHostEntity>()
                .eq(ClusterServiceCommandHostEntity::getCommandId, snapshot.commandId())
                .in(ClusterServiceCommandHostEntity::getCommandState, CommandState.WAIT, CommandState.RUNNING)
                .set(ClusterServiceCommandHostEntity::getCommandState, CommandState.FAILED));
        hostCommandMapper.update(null, new LambdaUpdateWrapper<ClusterServiceCommandHostCommandEntity>()
                .eq(ClusterServiceCommandHostCommandEntity::getCommandId, snapshot.commandId())
                .in(ClusterServiceCommandHostCommandEntity::getCommandState, CommandState.WAIT, CommandState.RUNNING)
                .set(ClusterServiceCommandHostCommandEntity::getCommandState, CommandState.FAILED)
                .set(ClusterServiceCommandHostCommandEntity::getResultMsg, "中断命令已核对收口，升级尝试仍保留"));
        assertRollbackExecutionLock();
    }

    private <T> LambdaUpdateWrapper<T> pendingDagWrite(LambdaUpdateWrapper<T> update) {
        var identity = com.datasophon.api.master.transport.DsCommandDispatchContext.current();
        if (identity != null) {
            update.apply("EXISTS (SELECT 1 FROM t_ddh_cluster_service_command c WHERE c.command_id = {0} AND c.service_instance_id = {1} AND c.command_state IN (0,1))",
                    identity.commandId(), identity.serviceInstanceId());
        }
        return update;
    }

    private static String enrollCommandFence(DsUpgradeAttemptEntity attempt, String commandId) {
        if (StringUtils.isBlank(commandId)) {
            throw new BusinessException("DS 协议登记缺少命令 ID");
        }
        JSONArray history = fenceHistory(attempt);
        JSONObject event = fenceEvent(attempt, commandId, "COMMAND_FENCE_V1_REQUIRED");
        history.add(event);
        return history.toJSONString();
    }

    private static JSONObject fenceEvent(DsUpgradeAttemptEntity attempt, String commandId, String operation) {
        JSONObject event = new JSONObject();
        event.put("operation", operation);
        event.put("commandId", commandId);
        event.put("upgradeId", attempt.getUpgradeId());
        event.put("clusterId", attempt.getClusterId());
        event.put("serviceInstanceId", attempt.getServiceInstanceId());
        event.put("protocolVersion", 1);
        event.put("recordedAt", new Date());
        return event;
    }

    private static JSONArray fenceHistory(DsUpgradeAttemptEntity attempt) {
        try {
            JSONArray history = JSON.parseArray(attempt.getOperationHistoryJson());
            if (history != null) {
                return history;
            }
        } catch (JSONException e) {
            throw new BusinessException("DS 命令协议登记历史无法读取", e);
        }
        throw new BusinessException("DS 命令协议登记历史缺失");
    }

    private static boolean isCommandFenceMetadata(Object value, DsUpgradeAttemptEntity attempt, String commandId) {
        if (!(value instanceof JSONObject event)) {
            return false;
        }
        String operation = event.getString("operation");
        return ("COMMAND_FENCE_V1_REQUIRED".equals(operation) || "COMMAND_FENCE_V1_READY".equals(operation)
                || "INSTALL_SCHEMA_PREFLIGHT".equals(operation)
                || ("RECONCILE_INTERRUPTED".equals(operation) && Boolean.TRUE.equals(event.getBoolean("beforeDispatch"))))
                && Objects.equals(event.getInteger("protocolVersion"), 1)
                && Objects.equals(event.getString("upgradeId"), attempt.getUpgradeId())
                && Objects.equals(event.getString("commandId"), commandId)
                && Objects.equals(event.getInteger("clusterId"), attempt.getClusterId())
                && Objects.equals(event.getInteger("serviceInstanceId"), attempt.getServiceInstanceId());
    }

    public DsUpgradeAttemptEntity requireCommandFenceEnrollment(String upgradeId, String commandId) {
        DsUpgradeAttemptEntity attempt = findByUpgradeId(upgradeId);
        if (attempt == null || !Objects.equals(attempt.getActiveServiceInstanceId(), attempt.getServiceInstanceId())
                || StringUtils.isBlank(commandId)
                || (!Objects.equals(commandId, attempt.getCommandId()) && !Objects.equals(commandId, attempt.getOperatorStopCommandId()))) {
            throw new BusinessException("DS 命令不属于当前活动升级尝试");
        }
        if (fenceHistory(attempt).stream().anyMatch(value -> value instanceof JSONObject event
                && "RECONCILE_INTERRUPTED".equals(event.getString("operation")) && commandId.equals(event.getString("commandId")))) {
            throw new BusinessException("DS 命令已核对收口，禁止旧执行者重新派发");
        }
        long matches = fenceHistory(attempt).stream().filter(value -> isCommandFenceMetadata(value, attempt, commandId)
                && "COMMAND_FENCE_V1_REQUIRED".equals(((JSONObject) value).getString("operation"))).count();
        if (matches != 1) {
            throw new BusinessException("历史 DS 命令缺少唯一的新协议登记，禁止自动执行或核对收口");
        }
        return attempt;
    }

    @Transactional
    public void pinCommandFenceReady(String upgradeId, String commandId, String expectedNodePlan, List<String> hosts) {
        DsUpgradeAttemptEntity attempt = requireCommandFenceEnrollment(upgradeId, commandId);
        requireRollbackExecutionLock(attempt.getServiceInstanceId());
        lockServiceInstance(attempt.getServiceInstanceId());
        boolean beforeDeployment = Objects.equals(commandId, attempt.getCommandId()) && DsUpgradePhase.PREPARED.name().equals(attempt.getPhase());
        boolean beforeStop = Objects.equals(commandId, attempt.getOperatorStopCommandId()) && DsUpgradePhase.STOPPING_OPERATOR.name().equals(attempt.getPhase());
        if (!beforeDeployment && !beforeStop) {
            throw new BusinessException("DS 命令已离开首次派发阶段");
        }
        if (!Objects.equals(expectedNodePlan, attempt.getNodePlanJson()) || hosts == null || hosts.isEmpty()
                || hosts.size() != new TreeSet<>(hosts).size()
                || !new TreeSet<>(hosts).equals(new TreeSet<>(JSON.parseObject(expectedNodePlan).keySet()))) {
            throw new BusinessException("DS 协议确认主机与固定节点计划不一致");
        }
        JSONArray history = fenceHistory(attempt);
        if (history.stream().anyMatch(value -> isCommandFenceMetadata(value, attempt, commandId)
                && "COMMAND_FENCE_V1_READY".equals(((JSONObject) value).getString("operation")))) {
            throw new BusinessException("DS 命令已有派发协议证明，禁止自动重放");
        }
        JSONObject event = fenceEvent(attempt, commandId, "COMMAND_FENCE_V1_READY");
        event.put("hosts", hosts);
        history.add(event);
        assertRollbackExecutionLock();
        if (!update(new LambdaUpdateWrapper<DsUpgradeAttemptEntity>()
                .eq(DsUpgradeAttemptEntity::getUpgradeId, upgradeId)
                .eq(DsUpgradeAttemptEntity::getActiveServiceInstanceId, attempt.getServiceInstanceId())
                .eq(DsUpgradeAttemptEntity::getPhase, attempt.getPhase())
                .eq(DsUpgradeAttemptEntity::getNodePlanJson, expectedNodePlan)
                .eq(DsUpgradeAttemptEntity::getOperationHistoryJson, attempt.getOperationHistoryJson())
                .set(DsUpgradeAttemptEntity::getOperationHistoryJson, history.toJSONString())
                .set(DsUpgradeAttemptEntity::getUpdateTime, new Date()))) {
            throw new BusinessException("DS 派发协议证明写入失败，拒绝服务变更");
        }
    }

    @Transactional
    public DsUpgradeAttemptEntity cancelPrepared(Integer clusterId, Integer instanceId, String upgradeId, String operator) {
        requireRollbackExecutionLock(instanceId);
        ClusterServiceInstanceEntity instance = lockServiceInstance(instanceId);
        DsUpgradeAttemptEntity attempt = requireClosureAttempt(instance, clusterId, upgradeId, "UPGRADE");
        if (wasClosed(attempt, CANCEL_PREPARED)) {
            return attempt;
        }
        if (!DsUpgradePhase.PREPARED.name().equals(attempt.getPhase()) || attempt.getOperatorStopCommandId() != null) {
            throw new BusinessException("DS 仅可取消未绑定命令的待执行升级尝试");
        }
        verifyIdleAttempt(attempt);
        JSONArray history = undispatchedHistory(attempt);
        boolean original = attempt.getCommandId() == null && history.size() == 1
                && history.getFirst() instanceof JSONObject event && "INSPECT_SCHEMA".equals(event.getString("operation"))
                && "INSPECT_SCHEMA".equals(attempt.getLastOperation());
        boolean reconciled = attempt.getCommandId() != null
                && history.stream().allMatch(value -> value instanceof JSONObject event
                        && ("INSPECT_SCHEMA".equals(event.getString("operation")) || isCommandFenceMetadata(value, attempt, attempt.getCommandId())))
                && history.stream().anyMatch(value -> value instanceof JSONObject event && "RECONCILE_INTERRUPTED".equals(event.getString("operation"))
                        && Boolean.TRUE.equals(event.getBoolean("beforeDispatch")) && attempt.getCommandId().equals(event.getString("commandId")))
                && commandMapper.selectById(attempt.getCommandId()) != null
                && commandMapper.selectById(attempt.getCommandId()).getCommandState() == CommandState.FAILED;
        if (!original && !reconciled) {
            throw new BusinessException("DS 仅可取消未绑定命令或已核对未派发的升级尝试，保留实例占位");
        }
        return finishClosure(attempt, history, CANCEL_PREPARED, "CANCELLED", operator);
    }

    @Transactional
    public DsUpgradeAttemptEntity closeFailedInstall(Integer clusterId, Integer instanceId, String upgradeId, String operator) {
        requireRollbackExecutionLock(instanceId);
        ClusterServiceInstanceEntity instance = lockServiceInstance(instanceId);
        DsUpgradeAttemptEntity attempt = requireClosureAttempt(instance, clusterId, upgradeId, "INSTALL");
        if (wasClosed(attempt, CLOSE_FAILED_INSTALL)) {
            return attempt;
        }
        DsUpgradePhase phase = DsUpgradePhase.valueOf(attempt.getPhase());
        if (instance.getServiceState() != ServiceState.WAIT_INSTALL || StringUtils.isBlank(attempt.getCommandId())
                || (phase != DsUpgradePhase.PREPARED && phase != DsUpgradePhase.INSTALLING_TARGET
                        && phase != DsUpgradePhase.FAILED && phase != DsUpgradePhase.INDETERMINATE)) {
            throw new BusinessException("DS 新装尝试未处于可核对的失败阶段");
        }
        verifyIdleAttempt(attempt);
        ClusterServiceCommandEntity command = commandMapper.selectById(attempt.getCommandId());
        if (command == null || !Objects.equals(command.getClusterId(), clusterId)
                || !Objects.equals(command.getServiceInstanceId(), instanceId)
                || !"DS".equalsIgnoreCase(command.getServiceName())
                || !Objects.equals(command.getCommandType(), CommandType.INSTALL_SERVICE.getValue())
                || (command.getCommandState() != CommandState.FAILED && command.getCommandState() != CommandState.CANCEL)) {
            throw new BusinessException("DS 新装绑定命令未确认失败或取消，保留实例占位");
        }
        JSONArray history = undispatchedHistory(attempt);
        if (history.stream().anyMatch(event -> !isCommandFenceMetadata(event, attempt, attempt.getCommandId()))
                || attempt.getObservedSchemaVersion() != null || attempt.getSchemaFingerprint() != null
                || roleInstanceMapper.selectCount(new LambdaQueryWrapper<ClusterServiceRoleInstanceEntity>()
                        .eq(ClusterServiceRoleInstanceEntity::getServiceId, instanceId)) > 0) {
            throw new BusinessException("DS 新装存在已派发或不明确的节点、库或角色变更，保留实例占位");
        }
        return finishClosure(attempt, history, CLOSE_FAILED_INSTALL, "NO_SIDE_EFFECTS_CONFIRMED", operator);
    }

    private DsUpgradeAttemptEntity requireClosureAttempt(ClusterServiceInstanceEntity instance, Integer clusterId,
                                                         String upgradeId, String operationKind) {
        DsUpgradeAttemptEntity attempt = findByUpgradeId(upgradeId);
        if (attempt == null || !Objects.equals(instance.getClusterId(), clusterId)
                || !Objects.equals(attempt.getClusterId(), clusterId)
                || !Objects.equals(attempt.getServiceInstanceId(), instance.getId())
                || !"DS".equalsIgnoreCase(instance.getServiceName()) || !operationKind.equals(attempt.getOperationKind())) {
            throw new BusinessException("DS 尝试不属于指定集群、服务实例或操作类型");
        }
        return attempt;
    }

    private boolean wasClosed(DsUpgradeAttemptEntity attempt, String operation) {
        return DsUpgradePhase.CANCELLED.name().equals(attempt.getPhase())
                && attempt.getActiveServiceInstanceId() == null && operation.equals(attempt.getLastOperation());
    }

    private void verifyIdleAttempt(DsUpgradeAttemptEntity attempt) {
        if (!Objects.equals(attempt.getServiceInstanceId(), attempt.getActiveServiceInstanceId())
                || hasPendingCommand(attempt.getServiceInstanceId())) {
            throw new BusinessException("DS 尝试已失去占位或仍有在途命令，不能收口");
        }
    }

    private JSONArray undispatchedHistory(DsUpgradeAttemptEntity attempt) {
        try {
            JSONObject nodes = JSON.parseObject(attempt.getNodeStateJson());
            JSONArray history = JSON.parseArray(attempt.getOperationHistoryJson());
            if (nodes != null && nodes.isEmpty() && history != null) {
                return history;
            }
        } catch (JSONException ignored) {
            // Unreadable evidence cannot establish that no operation was dispatched.
        }
        throw new BusinessException("DS 节点回执有操作记录或无法核对，保留实例占位");
    }

    private DsUpgradeAttemptEntity finishClosure(DsUpgradeAttemptEntity attempt, JSONArray history,
                                                 String operation, String result, String operator) {
        assertRollbackExecutionLock();
        Date now = new Date();
        JSONObject event = new JSONObject();
        event.put("operation", operation);
        event.put("result", result);
        event.put("operator", operator);
        event.put("recordedAt", now);
        event.put("previousPhase", attempt.getPhase());
        event.put("previousOperation", attempt.getLastOperation());
        event.put("previousResult", attempt.getLastResult());
        event.put("previousError", attempt.getLastError());
        history.add(event);
        String commandId = attempt.getCommandId();
        int updated = baseMapper.update(null, new LambdaUpdateWrapper<DsUpgradeAttemptEntity>()
                .eq(DsUpgradeAttemptEntity::getUpgradeId, attempt.getUpgradeId())
                .eq(DsUpgradeAttemptEntity::getActiveServiceInstanceId, attempt.getServiceInstanceId())
                .eq(DsUpgradeAttemptEntity::getPhase, attempt.getPhase())
                .isNull(commandId == null, DsUpgradeAttemptEntity::getCommandId)
                .eq(commandId != null, DsUpgradeAttemptEntity::getCommandId, commandId)
                .eq(DsUpgradeAttemptEntity::getNodeStateJson, attempt.getNodeStateJson())
                .eq(DsUpgradeAttemptEntity::getOperationHistoryJson, attempt.getOperationHistoryJson())
                .set(DsUpgradeAttemptEntity::getPhase, DsUpgradePhase.CANCELLED.name())
                .set(DsUpgradeAttemptEntity::getActiveServiceInstanceId, null)
                .set(DsUpgradeAttemptEntity::getLastOperation, operation)
                .set(DsUpgradeAttemptEntity::getLastResult, result)
                .set(DsUpgradeAttemptEntity::getLastError, "")
                .set(DsUpgradeAttemptEntity::getOperationHistoryJson, JSON.toJSONString(history))
                .set(DsUpgradeAttemptEntity::getUpdateTime, now));
        if (updated != 1) {
            throw new BusinessException("DS 收口前尝试或派发记录已变化，拒绝释放实例占位");
        }
        return findByUpgradeId(attempt.getUpgradeId());
    }

    public void transition(String upgradeId, DsUpgradePhase expected, DsUpgradePhase next,
                           String operation, String result, String error) {
        assertRollbackExecutionLock();
        LambdaUpdateWrapper<DsUpgradeAttemptEntity> update = new LambdaUpdateWrapper<DsUpgradeAttemptEntity>()
                .eq(DsUpgradeAttemptEntity::getUpgradeId, upgradeId)
                .eq(DsUpgradeAttemptEntity::getPhase, expected.name())
                .set(DsUpgradeAttemptEntity::getPhase, next.name())
                .set(DsUpgradeAttemptEntity::getLastOperation, operation)
                .set(DsUpgradeAttemptEntity::getLastResult, result)
                .set(DsUpgradeAttemptEntity::getLastError, error)
                .set(DsUpgradeAttemptEntity::getUpdateTime, new Date());
        if (next.isTerminal()) {
            update.set(DsUpgradeAttemptEntity::getActiveServiceInstanceId, null);
        }
        if (!update(pendingDagWrite(update))) {
            throw new BusinessException("DS 升级状态已改变，拒绝重复执行操作");
        }
    }

    public void updateReceipts(String upgradeId, String nodeStateJson, String operationHistoryJson,
                               String receiptJson, String operation, String result, String error) {
        assertRollbackExecutionLock();
        boolean updated = update(pendingDagWrite(new LambdaUpdateWrapper<DsUpgradeAttemptEntity>()
                .eq(DsUpgradeAttemptEntity::getUpgradeId, upgradeId)
                .ne(DsUpgradeAttemptEntity::getPhase, DsUpgradePhase.CANCELLED.name())
                .set(DsUpgradeAttemptEntity::getNodeStateJson, nodeStateJson)
                .set(DsUpgradeAttemptEntity::getOperationHistoryJson, operationHistoryJson)
                .set(DsUpgradeAttemptEntity::getLastReceiptJson, receiptJson)
                .set(DsUpgradeAttemptEntity::getLastOperation, operation)
                .set(DsUpgradeAttemptEntity::getLastResult, result)
                .set(DsUpgradeAttemptEntity::getLastError, error)
                .set(DsUpgradeAttemptEntity::getUpdateTime, new Date())));
        if (!updated) {
            throw new BusinessException("DS 升级尝试状态记录写入失败");
        }
    }

    public void updateRoleSnapshot(String upgradeId, String roleSnapshotJson) {
        boolean updated = update(pendingDagWrite(new LambdaUpdateWrapper<DsUpgradeAttemptEntity>()
                .eq(DsUpgradeAttemptEntity::getUpgradeId, upgradeId)
                .set(DsUpgradeAttemptEntity::getRoleSnapshotJson, roleSnapshotJson)
                .set(DsUpgradeAttemptEntity::getUpdateTime, new Date())));
        if (!updated) {
            throw new BusinessException("DS 升级角色快照写入失败");
        }
    }

    public void updateNodePlan(String upgradeId, String nodePlanJson) {
        assertRollbackExecutionLock();
        if (nodePlanJson == null || nodePlanJson.isBlank()) {
            throw new BusinessException("DS 升级节点计划不能为空");
        }
        if (!update(pendingDagWrite(new LambdaUpdateWrapper<DsUpgradeAttemptEntity>()
                .eq(DsUpgradeAttemptEntity::getUpgradeId, upgradeId)
                .eq(DsUpgradeAttemptEntity::getPhase, DsUpgradePhase.PREPARED.name())
                .and(condition -> condition.isNull(DsUpgradeAttemptEntity::getNodePlanJson)
                        .or().eq(DsUpgradeAttemptEntity::getNodePlanJson, nodePlanJson))
                .set(DsUpgradeAttemptEntity::getNodePlanJson, nodePlanJson)
                .set(DsUpgradeAttemptEntity::getUpdateTime, new Date())))) {
            throw new BusinessException("DS 升级节点计划已固定或阶段已改变，拒绝覆盖");
        }
    }

    private void beginRollback(String upgradeId) {
        assertRollbackExecutionLock();
        DsUpgradeAttemptEntity attempt = findByUpgradeId(upgradeId);
        if (attempt == null || !"UPGRADE".equals(attempt.getOperationKind())) {
            throw new BusinessException("只有已有版本的 DS 升级尝试可以回滚");
        }
        DsUpgradePhase phase = DsUpgradePhase.valueOf(attempt.getPhase());
        if (phase == DsUpgradePhase.ROLLBACK_STOPPING_TARGET) {
            return;
        }
        if (phase == DsUpgradePhase.PREPARED || phase.isTerminal() || phase.name().startsWith("ROLLBACK_")) {
            throw new BusinessException("该 DS 尝试已收口或进入回滚流程，禁止重复执行");
        }
        LambdaUpdateWrapper<DsUpgradeAttemptEntity> update = new LambdaUpdateWrapper<DsUpgradeAttemptEntity>()
                .eq(DsUpgradeAttemptEntity::getUpgradeId, upgradeId)
                .eq(DsUpgradeAttemptEntity::getPhase, attempt.getPhase())
                .set(DsUpgradeAttemptEntity::getPhase, DsUpgradePhase.ROLLBACK_STOPPING_TARGET.name())
                .set(DsUpgradeAttemptEntity::getActiveServiceInstanceId, attempt.getServiceInstanceId())
                .set(DsUpgradeAttemptEntity::getUpdateTime, new Date());
        if (!update(update)) {
            throw new BusinessException("DS 回滚尝试已被另一个操作认领");
        }
    }

    @Transactional
    public void beginRollbackAfterAdmission(String upgradeId) {
        DsUpgradeAttemptEntity attempt = findByUpgradeId(upgradeId);
        if (attempt == null) {
            throw new BusinessException("DS 回滚尝试不存在");
        }
        requireRollbackExecutionLock(attempt.getServiceInstanceId());
        lockServiceInstance(attempt.getServiceInstanceId());
        if (hasPendingCommand(attempt.getServiceInstanceId())) {
            throw new BusinessException("DS 仍有等待或执行中的命令，暂不能开始回滚确认");
        }
        beginRollback(upgradeId);
    }

    public void reserveOperatorStop(String upgradeId, Integer serviceInstanceId, String commandId) {
        DsUpgradeAttemptEntity attempt = findByUpgradeId(upgradeId);
        if (attempt == null) {
            throw new BusinessException("DS 升级尝试不存在");
        }
        boolean updated = update(new LambdaUpdateWrapper<DsUpgradeAttemptEntity>()
                .eq(DsUpgradeAttemptEntity::getUpgradeId, upgradeId)
                .eq(DsUpgradeAttemptEntity::getServiceInstanceId, serviceInstanceId)
                .eq(DsUpgradeAttemptEntity::getActiveServiceInstanceId, serviceInstanceId)
                .eq(DsUpgradeAttemptEntity::getPhase, DsUpgradePhase.AWAITING_ACCEPTANCE.name())
                .eq(DsUpgradeAttemptEntity::getOperationHistoryJson, attempt.getOperationHistoryJson())
                .set(DsUpgradeAttemptEntity::getPhase, DsUpgradePhase.STOPPING_OPERATOR.name())
                .set(DsUpgradeAttemptEntity::getOperatorStopCommandId, commandId)
                .set(DsUpgradeAttemptEntity::getOperationHistoryJson, enrollCommandFence(attempt, commandId))
                .set(DsUpgradeAttemptEntity::getLastOperation, "OPERATOR_STOP")
                .set(DsUpgradeAttemptEntity::getLastResult, "IN_PROGRESS")
                .set(DsUpgradeAttemptEntity::getUpdateTime, new Date()));
        if (!updated) {
            throw new BusinessException("DS 待验收停止已被其他操作认领");
        }
    }

    public void finishOperatorStop(String upgradeId, String commandId) {
        assertRollbackExecutionLock();
        boolean updated = update(new LambdaUpdateWrapper<DsUpgradeAttemptEntity>()
                .eq(DsUpgradeAttemptEntity::getUpgradeId, upgradeId)
                .eq(DsUpgradeAttemptEntity::getPhase, DsUpgradePhase.STOPPING_OPERATOR.name())
                .eq(DsUpgradeAttemptEntity::getOperatorStopCommandId, commandId)
                .set(DsUpgradeAttemptEntity::getPhase, DsUpgradePhase.STOPPED_OPERATOR.name())
                .set(DsUpgradeAttemptEntity::getLastResult, "STOPPED")
                .set(DsUpgradeAttemptEntity::getUpdateTime, new Date()));
        if (!updated) {
            throw new BusinessException("DS 普通停止完成状态写入失败");
        }
    }

    public void finishRollbackStop(String upgradeId, String user, Date confirmedAt, String operation, String result) {
        assertRollbackExecutionLock();
        LambdaUpdateWrapper<DsUpgradeAttemptEntity> update = new LambdaUpdateWrapper<DsUpgradeAttemptEntity>()
                .eq(DsUpgradeAttemptEntity::getUpgradeId, upgradeId)
                .eq(DsUpgradeAttemptEntity::getPhase, DsUpgradePhase.ROLLBACK_STOPPING_TARGET.name())
                .set(DsUpgradeAttemptEntity::getPhase, DsUpgradePhase.ROLLBACK_WAIT_BACKUP_RESTORE.name())
                .set(DsUpgradeAttemptEntity::getRollbackStopConfirmedBy, user)
                .set(DsUpgradeAttemptEntity::getRollbackStopConfirmedTime, confirmedAt)
                .set(DsUpgradeAttemptEntity::getLastOperation, operation)
                .set(DsUpgradeAttemptEntity::getLastResult, result)
                .set(DsUpgradeAttemptEntity::getLastError, "")
                .set(DsUpgradeAttemptEntity::getUpdateTime, confirmedAt);
        if (!update(update)) {
            throw new BusinessException("DS 第一次回滚确认状态写入失败");
        }
    }

    public void beginBackupRestore(String upgradeId, String user, Date confirmedAt) {
        assertRollbackExecutionLock();
        LambdaUpdateWrapper<DsUpgradeAttemptEntity> update = new LambdaUpdateWrapper<DsUpgradeAttemptEntity>()
                .eq(DsUpgradeAttemptEntity::getUpgradeId, upgradeId)
                .eq(DsUpgradeAttemptEntity::getPhase, DsUpgradePhase.ROLLBACK_WAIT_BACKUP_RESTORE.name())
                .set(DsUpgradeAttemptEntity::getPhase, DsUpgradePhase.ROLLBACK_RESTORING_NODES.name())
                .set(DsUpgradeAttemptEntity::getBackupRestoreConfirmedBy, user)
                .set(DsUpgradeAttemptEntity::getBackupRestoreConfirmedTime, confirmedAt)
                .set(DsUpgradeAttemptEntity::getUpdateTime, confirmedAt);
        if (!update(update)) {
            throw new BusinessException("DS 第二次回滚确认阶段不正确或已被认领");
        }
    }

    public void updateSchemaIdentity(String upgradeId, String schemaVersion, String schemaFingerprint) {
        assertRollbackExecutionLock();
        boolean updated = update(pendingDagWrite(new LambdaUpdateWrapper<DsUpgradeAttemptEntity>()
                .eq(DsUpgradeAttemptEntity::getUpgradeId, upgradeId)
                .set(DsUpgradeAttemptEntity::getObservedSchemaVersion, schemaVersion)
                .set(DsUpgradeAttemptEntity::getSchemaFingerprint, schemaFingerprint)
                .set(DsUpgradeAttemptEntity::getUpdateTime, new Date())));
        if (!updated) {
            throw new BusinessException("DS schema 身份回写失败");
        }
    }

    @Transactional
    public void finalizeAcceptance(String upgradeId, String username, Date acceptedAt) {
        DsUpgradeAttemptEntity attempt = findByUpgradeId(upgradeId);
        if (attempt == null || !"UPGRADE".equals(attempt.getOperationKind())
                || DsUpgradePhase.valueOf(attempt.getPhase()) != DsUpgradePhase.AWAITING_ACCEPTANCE
                || !attempt.getServiceInstanceId().equals(attempt.getActiveServiceInstanceId())
                || !attempt.getTargetProgramVersion().equals(attempt.getObservedSchemaVersion())) {
            throw new BusinessException("DS 升级尝试未通过 L06 验收或已离开待验收状态");
        }

        requireRollbackExecutionLock(attempt.getServiceInstanceId());
        lockServiceInstance(attempt.getServiceInstanceId());
        if (hasPendingCommand(attempt.getServiceInstanceId())) {
            throw new BusinessException("DS 仍有等待或执行中的命令，暂不能完成验收写回");
        }
        assertRollbackExecutionLock();
        lockPinnedDefinitions(attempt);
        persistAcceptedConfigurations(attempt, acceptedAt);

        int serviceUpdated = serviceInstanceMapper.update(null,
                new LambdaUpdateWrapper<ClusterServiceInstanceEntity>()
                        .eq(ClusterServiceInstanceEntity::getId, attempt.getServiceInstanceId())
                        .eq(ClusterServiceInstanceEntity::getClusterId, attempt.getClusterId())
                        .eq(ClusterServiceInstanceEntity::getFrameServiceId, attempt.getSourceFrameServiceId())
                        .set(ClusterServiceInstanceEntity::getFrameServiceId, attempt.getTargetFrameServiceId())
                        .set(ClusterServiceInstanceEntity::getUpdateTime, acceptedAt));
        if (serviceUpdated != 1) {
            throw new BusinessException("DS 服务实例版本定义已变化，拒绝验收写回");
        }

        int attemptUpdated = baseMapper.update(null, new LambdaUpdateWrapper<DsUpgradeAttemptEntity>()
                .eq(DsUpgradeAttemptEntity::getUpgradeId, upgradeId)
                .eq(DsUpgradeAttemptEntity::getOperationKind, "UPGRADE")
                .eq(DsUpgradeAttemptEntity::getPhase, DsUpgradePhase.AWAITING_ACCEPTANCE.name())
                .eq(DsUpgradeAttemptEntity::getActiveServiceInstanceId, attempt.getServiceInstanceId())
                .set(DsUpgradeAttemptEntity::getPhase, DsUpgradePhase.SUCCEEDED.name())
                .set(DsUpgradeAttemptEntity::getActiveServiceInstanceId, null)
                .set(DsUpgradeAttemptEntity::getAcceptedBy, username)
                .set(DsUpgradeAttemptEntity::getAcceptedTime, acceptedAt)
                .set(DsUpgradeAttemptEntity::getLastOperation, "L06_ACCEPTANCE")
                .set(DsUpgradeAttemptEntity::getLastResult, "ACCEPTED")
                .set(DsUpgradeAttemptEntity::getLastError, "")
                .set(DsUpgradeAttemptEntity::getUpdateTime, acceptedAt));
        if (attemptUpdated != 1) {
            throw new BusinessException("DS 验收状态已改变，拒绝重复写回");
        }
    }

    private void persistAcceptedConfigurations(DsUpgradeAttemptEntity attempt, Date acceptedAt) {
        FrameServiceEntity target = frameServiceMapper.selectByIdForUpdate(attempt.getTargetFrameServiceId());
        List<ClusterServiceInstanceRoleGroup> groups = roleGroupMapper.selectList(
                new LambdaQueryWrapper<ClusterServiceInstanceRoleGroup>()
                        .eq(ClusterServiceInstanceRoleGroup::getServiceInstanceId, attempt.getServiceInstanceId())
                        .orderByAsc(ClusterServiceInstanceRoleGroup::getId).last("FOR UPDATE"));
        if (groups.isEmpty()) {
            throw new BusinessException("DS 验收缺少角色组配置");
        }
        for (ClusterServiceInstanceRoleGroup group : groups) {
            if (!Objects.equals(group.getClusterId(), attempt.getClusterId()) || !"DS".equalsIgnoreCase(group.getServiceName())) {
                throw new BusinessException("DS 验收角色组归属不匹配");
            }
            ClusterServiceRoleGroupConfig saved = roleGroupConfigMapper.selectOne(
                    new LambdaQueryWrapper<ClusterServiceRoleGroupConfig>()
                            .eq(ClusterServiceRoleGroupConfig::getRoleGroupId, group.getId())
                            .orderByDesc(ClusterServiceRoleGroupConfig::getConfigVersion).last("LIMIT 1 FOR UPDATE"));
            if (saved == null || saved.getConfigVersion() == null
                    || !Objects.equals(saved.getClusterId(), attempt.getClusterId())
                    || !"DS".equalsIgnoreCase(saved.getServiceName())) {
                throw new BusinessException("DS 验收角色组配置缺失或归属不匹配");
            }
            ClusterServiceRoleGroupConfig merged = DsUpgradeConfigMerger.merge(target, saved);
            merged.setCreateTime(acceptedAt);
            merged.setUpdateTime(acceptedAt);
            if (roleGroupConfigMapper.insert(merged) != 1) {
                throw new BusinessException("DS 验收目标配置写入失败");
            }
        }
        assertRollbackExecutionLock();
    }

    public void finishRollback(String upgradeId) {
        assertRollbackExecutionLock();
        LambdaUpdateWrapper<DsUpgradeAttemptEntity> update = new LambdaUpdateWrapper<DsUpgradeAttemptEntity>()
                .eq(DsUpgradeAttemptEntity::getUpgradeId, upgradeId)
                .eq(DsUpgradeAttemptEntity::getPhase, DsUpgradePhase.ROLLBACK_STARTING_OLD.name())
                .set(DsUpgradeAttemptEntity::getPhase, DsUpgradePhase.ROLLED_BACK.name())
                .set(DsUpgradeAttemptEntity::getActiveServiceInstanceId, null)
                .set(DsUpgradeAttemptEntity::getLastOperation, "ROLLBACK_START_OLD")
                .set(DsUpgradeAttemptEntity::getLastResult, "SUCCEEDED")
                .set(DsUpgradeAttemptEntity::getLastError, "")
                .set(DsUpgradeAttemptEntity::getUpdateTime, new Date());
        if (!update(update)) {
            throw new BusinessException("DS 回滚完成状态写入失败");
        }
    }
}
