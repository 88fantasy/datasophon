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
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.DsUpgradeAttemptEntity;
import com.datasophon.dao.entity.cmd.ClusterServiceCommandEntity;
import com.datasophon.dao.enums.CommandState;
import com.datasophon.dao.mapper.ClusterServiceInstanceMapper;
import com.datasophon.dao.mapper.DsUpgradeAttemptMapper;
import com.datasophon.dao.mapper.cmd.ClusterServiceCommandMapper;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import javax.sql.DataSource;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class DsUpgradeAttemptStore extends ServiceImpl<DsUpgradeAttemptMapper, DsUpgradeAttemptEntity> {

    private final ClusterServiceInstanceMapper serviceInstanceMapper;
    private final ClusterServiceCommandMapper commandMapper;
    private final DataSource dataSource;

    private final ThreadLocal<RollbackLock> rollbackLock = new ThreadLocal<>();

    /** Dedicated session lock: remote calls never hold a transaction containing their durable receipts. */
    public <T> T withRollbackExecutionLock(Integer serviceInstanceId, Supplier<T> action) {
        String name = "datasophon-ds-rollback-" + serviceInstanceId;
        try (Connection connection = dataSource.getConnection()) {
            try (PreparedStatement statement = connection.prepareStatement("SELECT GET_LOCK(?, 0)")) {
                statement.setString(1, name);
                try (ResultSet result = statement.executeQuery()) {
                    if (!result.next() || result.getInt(1) != 1) {
                        throw new BusinessException("DS 回滚已有执行者，拒绝并发确认");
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
                            throw new BusinessException("DS 回滚执行锁释放未确认，请读回状态后重试");
                        }
                    }
                }
            }
        } catch (SQLException e) {
            throw new BusinessException("DS 回滚执行锁连接不可用，执行结果需读回确认");
        }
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
                    throw new BusinessException("DS 回滚执行锁已失效，拒绝继续副作用");
                }
            }
        } catch (SQLException e) {
            throw new BusinessException("DS 回滚执行锁状态未知，拒绝继续副作用");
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
        if (!"DS".equalsIgnoreCase(instance.getServiceName())) {
            throw new BusinessException("DS 升级尝试只能绑定 DS 服务实例");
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
        return create(attempt);
    }

    public DsUpgradeAttemptEntity create(DsUpgradeAttemptEntity attempt) {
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
                    .isNull(DsUpgradeAttemptEntity::getCommandId)
                    .set(DsUpgradeAttemptEntity::getCommandId, commandId)
                    .set(DsUpgradeAttemptEntity::getUpdateTime, new Date()));
            if (!updated) {
                throw new BusinessException("DS 升级尝试已被另一个部署命令认领");
            }
        }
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
        if (!update(update)) {
            throw new BusinessException("DS 升级状态已改变，拒绝重复执行操作");
        }
    }

    public void updateReceipts(String upgradeId, String nodeStateJson, String operationHistoryJson,
                               String receiptJson, String operation, String result, String error) {
        assertRollbackExecutionLock();
        boolean updated = update(new LambdaUpdateWrapper<DsUpgradeAttemptEntity>()
                .eq(DsUpgradeAttemptEntity::getUpgradeId, upgradeId)
                .set(DsUpgradeAttemptEntity::getNodeStateJson, nodeStateJson)
                .set(DsUpgradeAttemptEntity::getOperationHistoryJson, operationHistoryJson)
                .set(DsUpgradeAttemptEntity::getLastReceiptJson, receiptJson)
                .set(DsUpgradeAttemptEntity::getLastOperation, operation)
                .set(DsUpgradeAttemptEntity::getLastResult, result)
                .set(DsUpgradeAttemptEntity::getLastError, error)
                .set(DsUpgradeAttemptEntity::getUpdateTime, new Date()));
        if (!updated) {
            throw new BusinessException("DS 升级尝试状态记录写入失败");
        }
    }

    public void setRollbackConfirmation(String upgradeId, String user, Date confirmedAt, boolean backupRestored) {
        LambdaUpdateWrapper<DsUpgradeAttemptEntity> update = new LambdaUpdateWrapper<DsUpgradeAttemptEntity>()
                .eq(DsUpgradeAttemptEntity::getUpgradeId, upgradeId)
                .set(DsUpgradeAttemptEntity::getUpdateTime, new Date());
        if (backupRestored) {
            update.set(DsUpgradeAttemptEntity::getBackupRestoreConfirmedBy, user)
                    .set(DsUpgradeAttemptEntity::getBackupRestoreConfirmedTime, confirmedAt);
        } else {
            update.set(DsUpgradeAttemptEntity::getRollbackStopConfirmedBy, user)
                    .set(DsUpgradeAttemptEntity::getRollbackStopConfirmedTime, confirmedAt);
        }
        if (!update(update)) {
            throw new BusinessException("DS 回滚确认记录写入失败");
        }
    }

    public void updateRoleSnapshot(String upgradeId, String roleSnapshotJson) {
        boolean updated = update(new LambdaUpdateWrapper<DsUpgradeAttemptEntity>()
                .eq(DsUpgradeAttemptEntity::getUpgradeId, upgradeId)
                .set(DsUpgradeAttemptEntity::getRoleSnapshotJson, roleSnapshotJson)
                .set(DsUpgradeAttemptEntity::getUpdateTime, new Date()));
        if (!updated) {
            throw new BusinessException("DS 升级角色快照写入失败");
        }
    }

    public void updateNodePlan(String upgradeId, String nodePlanJson) {
        if (nodePlanJson == null || nodePlanJson.isBlank()) {
            throw new BusinessException("DS 升级节点计划不能为空");
        }
        if (!update(new LambdaUpdateWrapper<DsUpgradeAttemptEntity>()
                .eq(DsUpgradeAttemptEntity::getUpgradeId, upgradeId)
                .eq(DsUpgradeAttemptEntity::getPhase, DsUpgradePhase.PREPARED.name())
                .and(condition -> condition.isNull(DsUpgradeAttemptEntity::getNodePlanJson)
                        .or().eq(DsUpgradeAttemptEntity::getNodePlanJson, nodePlanJson))
                .set(DsUpgradeAttemptEntity::getNodePlanJson, nodePlanJson)
                .set(DsUpgradeAttemptEntity::getUpdateTime, new Date()))) {
            throw new BusinessException("DS 升级节点计划已固定或阶段已改变，拒绝覆盖");
        }
    }

    public void beginRollback(String upgradeId) {
        assertRollbackExecutionLock();
        DsUpgradeAttemptEntity attempt = findByUpgradeId(upgradeId);
        if (attempt == null || !"UPGRADE".equals(attempt.getOperationKind())) {
            throw new BusinessException("只有已有版本的 DS 升级尝试可以回滚");
        }
        DsUpgradePhase phase = DsUpgradePhase.valueOf(attempt.getPhase());
        if (phase == DsUpgradePhase.ROLLBACK_STOPPING_TARGET) {
            return;
        }
        if (phase.isTerminal() || phase.name().startsWith("ROLLBACK_")) {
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
        lockServiceInstance(attempt.getServiceInstanceId());
        if (hasPendingCommand(attempt.getServiceInstanceId())) {
            throw new BusinessException("DS 仍有等待或执行中的命令，暂不能开始回滚确认");
        }
        beginRollback(upgradeId);
    }

    public void reserveOperatorStop(String upgradeId, Integer serviceInstanceId, String commandId) {
        boolean updated = update(new LambdaUpdateWrapper<DsUpgradeAttemptEntity>()
                .eq(DsUpgradeAttemptEntity::getUpgradeId, upgradeId)
                .eq(DsUpgradeAttemptEntity::getServiceInstanceId, serviceInstanceId)
                .eq(DsUpgradeAttemptEntity::getActiveServiceInstanceId, serviceInstanceId)
                .eq(DsUpgradeAttemptEntity::getPhase, DsUpgradePhase.AWAITING_ACCEPTANCE.name())
                .set(DsUpgradeAttemptEntity::getPhase, DsUpgradePhase.STOPPING_OPERATOR.name())
                .set(DsUpgradeAttemptEntity::getOperatorStopCommandId, commandId)
                .set(DsUpgradeAttemptEntity::getLastOperation, "OPERATOR_STOP")
                .set(DsUpgradeAttemptEntity::getLastResult, "IN_PROGRESS")
                .set(DsUpgradeAttemptEntity::getUpdateTime, new Date()));
        if (!updated) {
            throw new BusinessException("DS 待验收停止已被其他操作认领");
        }
    }

    public void finishOperatorStop(String upgradeId, String commandId) {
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
        boolean updated = update(new LambdaUpdateWrapper<DsUpgradeAttemptEntity>()
                .eq(DsUpgradeAttemptEntity::getUpgradeId, upgradeId)
                .set(DsUpgradeAttemptEntity::getObservedSchemaVersion, schemaVersion)
                .set(DsUpgradeAttemptEntity::getSchemaFingerprint, schemaFingerprint)
                .set(DsUpgradeAttemptEntity::getUpdateTime, new Date()));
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

        lockServiceInstance(attempt.getServiceInstanceId());
        if (hasPendingCommand(attempt.getServiceInstanceId())) {
            throw new BusinessException("DS 仍有等待或执行中的命令，暂不能完成验收写回");
        }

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
