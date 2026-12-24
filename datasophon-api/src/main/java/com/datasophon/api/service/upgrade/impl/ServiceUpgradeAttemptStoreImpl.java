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

import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.master.transport.DsCommandDispatchContext;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore;
import com.datasophon.api.service.upgrade.ServiceUpgradeConfigMerger;
import com.datasophon.api.service.upgrade.ServiceUpgradePhase;
import com.datasophon.api.service.upgrade.UpgradeJson;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.model.upgrade.RoleSnapshotPayload;
import com.datasophon.dao.entity.ClusterInfoEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceRoleGroup;
import com.datasophon.dao.entity.ClusterServiceRoleGroupConfig;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.dao.entity.cmd.ClusterServiceCommandEntity;
import com.datasophon.dao.entity.cmd.ClusterServiceCommandHostCommandEntity;
import com.datasophon.dao.entity.cmd.ClusterServiceCommandHostEntity;
import com.datasophon.dao.enums.ClusterState;
import com.datasophon.dao.enums.CommandState;
import com.datasophon.dao.enums.ServiceRoleState;
import com.datasophon.dao.enums.ServiceState;
import com.datasophon.dao.mapper.ClusterInfoMapper;
import com.datasophon.dao.mapper.ClusterServiceInstanceMapper;
import com.datasophon.dao.mapper.ClusterServiceInstanceRoleGroupMapper;
import com.datasophon.dao.mapper.ClusterServiceRoleGroupConfigMapper;
import com.datasophon.dao.mapper.ClusterServiceRoleInstanceMapper;
import com.datasophon.dao.mapper.FrameServiceMapper;
import com.datasophon.dao.mapper.ServiceUpgradeAttemptMapper;
import com.datasophon.dao.mapper.cmd.ClusterServiceCommandHostCommandMapper;
import com.datasophon.dao.mapper.cmd.ClusterServiceCommandHostMapper;
import com.datasophon.dao.mapper.cmd.ClusterServiceCommandMapper;
import com.datasophon.grpc.api.ServiceNodeKind;
import com.datasophon.grpc.api.ServiceUpgradeOperation;
import com.datasophon.grpc.api.ServiceUpgradeReply;
import com.datasophon.grpc.api.ServiceUpgradeResult;

import org.apache.commons.lang3.StringUtils;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Semaphore;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import javax.sql.DataSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.alibaba.druid.pool.DruidDataSource;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.fasterxml.jackson.core.type.TypeReference;

import lombok.RequiredArgsConstructor;

/**
 * Generic persistence store for {@code t_ddh_service_upgrade_attempt} enforcing:
 * <ul>
 *   <li>Dedicated session-level MySQL named execution lock {@code datasophon_upgrade_lock_<instanceId>}</li>
 *   <li>Explicit optimistic CAS via {@code lock_version} on every update</li>
 *   <li>Single-statement atomic persistence for {@code nodeOriginalState}, receipts, and acceptance configs</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class ServiceUpgradeAttemptStoreImpl extends ServiceImpl<ServiceUpgradeAttemptMapper, ServiceUpgradeAttemptEntity>
        implements
            ServiceUpgradeAttemptStore {

    private static final String CANCEL_PREPARED = "CANCEL_PREPARED";
    private static final String CLOSE_FAILED_INSTALL = "CLOSE_FAILED_INSTALL";
    private static final String LOCK_PREFIX = "datasophon_upgrade_lock_";
    private static final int MAX_EXECUTION_LOCK_CONNECTIONS = 16;

    private final ClusterServiceInstanceMapper serviceInstanceMapper;
    private final ClusterServiceCommandMapper commandMapper;
    private final ClusterServiceRoleInstanceMapper roleInstanceMapper;
    private final FrameServiceMapper frameServiceMapper;
    private final DataSource dataSource;

    @Autowired
    private ClusterInfoMapper clusterMapper;

    @Autowired
    private ClusterServiceInstanceRoleGroupMapper roleGroupMapper;

    @Autowired
    private ClusterServiceRoleGroupConfigMapper roleGroupConfigMapper;

    @Autowired
    private ClusterServiceCommandHostMapper commandHostMapper;

    @Autowired
    private ClusterServiceCommandHostCommandMapper hostCommandMapper;

    private final ThreadLocal<ExecutionLock> executionLock = new ThreadLocal<>();
    private final Semaphore executionLockConnections = new Semaphore(MAX_EXECUTION_LOCK_CONNECTIONS);

    @Override
    public <T> T withExecutionLock(Integer serviceInstanceId, Supplier<T> action) {
        if (executionLock.get() != null) {
            throw new ExecutionLockAcquireException("同一线程不能嵌套获取服务实例执行锁");
        }
        String name = executionLockName(serviceInstanceId);
        if (!executionLockConnections.tryAcquire()) {
            throw new ExecutionLockBusyException("服务实例执行锁会话已达并发上限，请稍后重试");
        }
        boolean acquired = false;
        try (Connection connection = openLockConnection()) {
            acquireExecutionLock(connection, name);
            acquired = true;
            executionLock.set(new ExecutionLock(connection, name));
            Throwable primary = null;
            try {
                return action.get();
            } catch (Throwable failure) {
                primary = failure;
                throw failure;
            } finally {
                executionLock.remove();
                if (!(primary instanceof ExecutionLockLostException)) {
                    try {
                        releaseExecutionLock(connection, name);
                    } catch (RuntimeException | Error releaseFailure) {
                        if (primary == null) {
                            throw releaseFailure;
                        }
                        primary.addSuppressed(releaseFailure);
                    }
                }
            }
        } catch (SQLException e) {
            if (acquired) {
                throw new ExecutionLockLostException("服务实例执行锁连接关闭失败，请读回状态后重试", e);
            }
            throw new ExecutionLockAcquireException("获取服务实例执行锁失败，拒绝绕过并发控制", e);
        } finally {
            executionLockConnections.release();
        }
    }

    private static void acquireExecutionLock(Connection connection, String name) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT GET_LOCK(?, 0)")) {
            statement.setString(1, name);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    throw new ExecutionLockAcquireException("服务实例执行锁返回缺少结果");
                }
                int locked = result.getInt(1);
                if (result.wasNull()) {
                    throw new ExecutionLockAcquireException("服务实例执行锁状态未知，拒绝开始操作");
                }
                if (locked != 1) {
                    throw new ExecutionLockBusyException();
                }
            }
        }
    }

    private static void releaseExecutionLock(Connection connection, String name) {
        try (PreparedStatement statement = connection.prepareStatement("SELECT RELEASE_LOCK(?)")) {
            statement.setString(1, name);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next() || result.getInt(1) != 1) {
                    throw new ExecutionLockLostException("服务实例执行锁释放未确认，请读回状态后重试");
                }
            }
        } catch (SQLException e) {
            throw new ExecutionLockLostException("服务实例执行锁释放异常，请读回状态后重试", e);
        }
    }

    /**
     * GET_LOCK 是会话级锁，需要在整个升级期间独占一条连接。若从业务连接池借用，长时间持锁会占满池
     * （Druid 默认 maxActive=8、maxWait 无限），持锁线程再借第二条连接时整个 Master 挂死。
     * 因此锁会话使用不入池的独立物理连接；非 Druid 数据源（测试替身等）沿用原数据源。
     */
    Connection openLockConnection() throws SQLException {
        if (dataSource.isWrapperFor(DruidDataSource.class)) {
            DruidDataSource druid = dataSource.unwrap(DruidDataSource.class);
            String url = druid.getUrl();
            Properties properties = new Properties();
            properties.putAll(druid.getConnectProperties());
            if (druid.getUsername() != null) {
                properties.setProperty("user", druid.getUsername());
            }
            if (druid.getPassword() != null) {
                properties.setProperty("password", druid.getPassword());
            }
            if (url.startsWith("jdbc:mysql:")) {
                properties.putIfAbsent("connectTimeout", "5000");
                properties.putIfAbsent("socketTimeout", "15000");
                properties.putIfAbsent("tcpKeepAlive", "true");
            }
            return DriverManager.getConnection(url, properties);
        }
        log.warn("DataSource " + dataSource.getClass().getName()
                + " is not a DruidDataSource; execution lock falls back to pooled connection and may risk pool exhaustion under long upgrades");
        return dataSource.getConnection();
    }

    @Override
    public void assertExecutionLockHeld(Integer serviceInstanceId) {
        requireExecutionLock(serviceInstanceId);
        assertExecutionLockConnectionHealthy();
    }

    @Override
    public void claimDagExecution(Integer serviceInstanceId, String commandId, CommandType commandType) {
        if (serviceInstanceId == null || StringUtils.isBlank(commandId) || commandType == null) {
            throw new BusinessException("升级 DAG 命令认领缺少服务实例或命令标识");
        }
        requireExecutionLock(serviceInstanceId);
        ClusterServiceCommandEntity command = commandMapper.selectById(commandId);
        if (command == null || !Objects.equals(command.getServiceInstanceId(), serviceInstanceId)
                || !Objects.equals(command.getCommandType(), commandType.getValue())
                || (command.getCommandState() != CommandState.WAIT && command.getCommandState() != CommandState.RUNNING)) {
            throw new BusinessException("升级命令状态已变更，拒绝在执行锁下继续调度");
        }
        assertExecutionLockConnectionHealthy();
    }

    @Override
    public ServiceUpgradeAttemptEntity findActive(Integer serviceInstanceId) {
        return lambdaQuery().eq(ServiceUpgradeAttemptEntity::getActiveServiceInstanceId, serviceInstanceId).one();
    }

    @Override
    public Set<Integer> findActiveServiceInstanceIds() {
        Set<Integer> ids = new LinkedHashSet<>();
        List<ServiceUpgradeAttemptEntity> rows = getBaseMapper().selectList(
                Wrappers.<ServiceUpgradeAttemptEntity>lambdaQuery()
                        .select(ServiceUpgradeAttemptEntity::getActiveServiceInstanceId)
                        .isNotNull(ServiceUpgradeAttemptEntity::getActiveServiceInstanceId));
        if (rows != null) {
            for (ServiceUpgradeAttemptEntity row : rows) {
                if (row != null && row.getActiveServiceInstanceId() != null) {
                    ids.add(row.getActiveServiceInstanceId());
                }
            }
        }
        return Set.copyOf(ids);
    }

    @Override
    public ServiceUpgradeAttemptEntity findByUpgradeId(String upgradeId) {
        if (StringUtils.isBlank(upgradeId)) {
            return null;
        }
        return lambdaQuery().eq(ServiceUpgradeAttemptEntity::getUpgradeId, upgradeId).one();
    }

    @Override
    public ServiceUpgradeAttemptEntity findByCommandId(String commandId) {
        if (StringUtils.isBlank(commandId)) {
            return null;
        }
        return lambdaQuery().eq(ServiceUpgradeAttemptEntity::getCommandId, commandId).last("LIMIT 1").one();
    }

    @Override
    public ServiceUpgradeAttemptEntity findCurrentByInstance(Integer clusterId, Integer serviceInstanceId) {
        ServiceUpgradeAttemptEntity active = lambdaQuery()
                .eq(ServiceUpgradeAttemptEntity::getClusterId, clusterId)
                .eq(ServiceUpgradeAttemptEntity::getActiveServiceInstanceId, serviceInstanceId)
                .one();
        if (active != null) {
            return active;
        }
        return lambdaQuery()
                .eq(ServiceUpgradeAttemptEntity::getClusterId, clusterId)
                .eq(ServiceUpgradeAttemptEntity::getServiceInstanceId, serviceInstanceId)
                .eq(ServiceUpgradeAttemptEntity::getOperationKind, "UPGRADE")
                .orderByDesc(ServiceUpgradeAttemptEntity::getId)
                .last("LIMIT 1")
                .one();
    }

    @Override
    public Map<Integer, ServiceUpgradeAttemptEntity> findCurrentSummaries(Integer clusterId, List<Integer> instanceIds) {
        if (clusterId == null || instanceIds == null || instanceIds.isEmpty()) {
            return Map.of();
        }
        return baseMapper.selectCurrentSummaries(clusterId, instanceIds).stream()
                .collect(Collectors.toMap(ServiceUpgradeAttemptEntity::getServiceInstanceId, Function.identity(),
                        (left, right) -> right));
    }

    @Override
    public Map<Integer, ServiceUpgradeAttemptEntity> findAcceptedVersionTimes(Integer clusterId, List<Integer> instanceIds) {
        if (clusterId == null || instanceIds == null || instanceIds.isEmpty()) {
            return Map.of();
        }
        return baseMapper.selectAcceptedVersionTimes(clusterId, instanceIds).stream()
                .collect(Collectors.toMap(ServiceUpgradeAttemptEntity::getServiceInstanceId, Function.identity(),
                        (left, right) -> right));
    }

    @Override
    public ServiceUpgradeAttemptEntity findActiveByOperatorStopCommand(String commandId) {
        if (StringUtils.isBlank(commandId)) {
            return null;
        }
        return lambdaQuery().eq(ServiceUpgradeAttemptEntity::getOperatorStopCommandId, commandId)
                .isNotNull(ServiceUpgradeAttemptEntity::getActiveServiceInstanceId)
                .one();
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
    public ClusterServiceInstanceEntity lockServiceInstance(Integer serviceInstanceId) {
        ClusterServiceInstanceEntity instance = serviceInstanceMapper.selectByIdForUpdate(serviceInstanceId);
        if (instance == null) {
            throw new BusinessException("服务实例不存在");
        }
        return instance;
    }

    @Override
    public boolean hasPendingCommand(Integer serviceInstanceId) {
        return hasOtherPendingCommand(serviceInstanceId, null);
    }

    @Override
    public boolean hasOtherPendingCommand(Integer serviceInstanceId, String excludedCommandId) {
        Long count = commandMapper.selectCount(new LambdaQueryWrapper<ClusterServiceCommandEntity>()
                .eq(ClusterServiceCommandEntity::getServiceInstanceId, serviceInstanceId)
                .ne(StringUtils.isNotBlank(excludedCommandId), ClusterServiceCommandEntity::getCommandId, excludedCommandId)
                .in(ClusterServiceCommandEntity::getCommandState, CommandState.WAIT, CommandState.RUNNING));
        return count != null && count > 0;
    }

    private boolean hasPendingCommandForUpdate(Integer serviceInstanceId, String excludedCommandId) {
        return commandMapper.selectOne(new LambdaQueryWrapper<ClusterServiceCommandEntity>()
                .select(ClusterServiceCommandEntity::getCommandId)
                .eq(ClusterServiceCommandEntity::getServiceInstanceId, serviceInstanceId)
                .ne(excludedCommandId != null, ClusterServiceCommandEntity::getCommandId, excludedCommandId)
                .in(ClusterServiceCommandEntity::getCommandState, CommandState.WAIT, CommandState.RUNNING)
                .orderByAsc(ClusterServiceCommandEntity::getCommandId).last("LIMIT 1 FOR UPDATE")) != null;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ServiceUpgradeAttemptEntity createAfterAdmission(ServiceUpgradeAttemptEntity attempt) {
        ClusterInfoEntity cluster = clusterMapper.selectByIdForUpdate(attempt.getClusterId());
        if (cluster == null || ClusterState.DELETING.equals(cluster.getClusterState())) {
            throw new BusinessException("集群不存在或正在删除，拒绝创建升级尝试");
        }
        ClusterServiceInstanceEntity instance = lockServiceInstance(attempt.getServiceInstanceId());
        if (!Objects.equals(instance.getClusterId(), attempt.getClusterId())
                || !StringUtils.equalsIgnoreCase(instance.getServiceName(), attempt.getServiceName())) {
            throw new BusinessException("升级尝试与指定集群的服务实例不匹配");
        }
        if (!Objects.equals(instance.getFrameServiceId(), attempt.getSourceFrameServiceId())) {
            throw new BusinessException("当前服务定义已在预检后变化，拒绝创建升级尝试");
        }
        if (findActive(attempt.getServiceInstanceId()) != null) {
            throw new BusinessException("该服务实例已有未收口升级尝试");
        }
        if (hasPendingCommandForUpdate(attempt.getServiceInstanceId(), null)) {
            throw new BusinessException("服务已有等待或执行中的命令，拒绝创建升级尝试");
        }
        verifySourceRoleSnapshot(attempt);
        lockPinnedDefinitions(attempt);
        return create(attempt);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void createInstallAfterAdmission(ServiceUpgradeAttemptEntity attempt) {
        ClusterServiceInstanceEntity instance = lockServiceInstance(attempt.getServiceInstanceId());
        if (!StringUtils.equalsIgnoreCase(instance.getServiceName(), attempt.getServiceName())
                || !Objects.equals(attempt.getClusterId(), instance.getClusterId())
                || instance.getServiceState() != ServiceState.WAIT_INSTALL) {
            throw new BusinessException("服务实例已离开待安装状态，拒绝创建新装尝试");
        }
        lockPinnedDefinitions(attempt);
        attempt.setOperationHistoryJson(enrollCommandFence(attempt, attempt.getCommandId()));
        create(attempt);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
    public void unbindFailedDeployment(String upgradeId, String commandId) {
        ServiceUpgradeAttemptEntity attempt = requireExecutionAttempt(upgradeId);
        if (!"UPGRADE".equals(attempt.getOperationKind()) || !ServiceUpgradePhase.PREPARED.name().equals(attempt.getPhase())
                || !Objects.equals(commandId, attempt.getCommandId()) || attempt.getOperatorStopCommandId() != null
                || !reconciledBeforeDispatch(attempt, undispatchedHistory(attempt))) {
            throw new BusinessException("原升级命令未核实为派发前失败，拒绝重新执行");
        }
        verifyIdleAttempt(attempt);
        casUpdate(upgradeId, attempt, update -> update
                .eq(ServiceUpgradeAttemptEntity::getActiveServiceInstanceId, attempt.getServiceInstanceId())
                .eq(ServiceUpgradeAttemptEntity::getPhase, ServiceUpgradePhase.PREPARED.name())
                .eq(ServiceUpgradeAttemptEntity::getCommandId, commandId)
                .set(ServiceUpgradeAttemptEntity::getCommandId, null),
                "原升级命令已变化，拒绝重新执行");
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
    public void bindDeployment(String upgradeId, Integer targetFrameServiceId, String targetVersion,
                               String targetDdlMd5, String commandId) {
        ServiceUpgradeAttemptEntity attempt = findByUpgradeId(upgradeId);
        if (attempt == null || ServiceUpgradePhase.valueOf(attempt.getPhase()) != ServiceUpgradePhase.PREPARED) {
            throw new BusinessException("升级尝试不存在或已离开待部署阶段");
        }
        if (!targetFrameServiceId.equals(attempt.getTargetFrameServiceId())
                || !targetVersion.equals(attempt.getTargetProgramVersion())
                || !targetDdlMd5.equals(attempt.getTargetDdlMd5())) {
            throw new BusinessException("部署目标与已确认的升级尝试不一致");
        }
        if (attempt.getCommandId() != null && !attempt.getCommandId().equals(commandId)) {
            throw new BusinessException("升级尝试已绑定其他部署命令");
        }
        if (attempt.getCommandId() == null) {
            casUpdate(upgradeId, attempt, update -> update
                    .eq(ServiceUpgradeAttemptEntity::getPhase, ServiceUpgradePhase.PREPARED.name())
                    .eq(ServiceUpgradeAttemptEntity::getActiveServiceInstanceId, attempt.getServiceInstanceId())
                    .isNull(ServiceUpgradeAttemptEntity::getCommandId)
                    .set(ServiceUpgradeAttemptEntity::getCommandId, commandId)
                    .set(ServiceUpgradeAttemptEntity::getOperationHistoryJson, enrollCommandFence(attempt, commandId)),
                    "升级尝试已被另一个部署命令认领或版本已变更");
        }
    }

    @Override
    public void recordInstallPreflight(String upgradeId, String commandId, String hostname, ServiceUpgradeReply reply) {
        ServiceUpgradeAttemptEntity attempt = requireCommandFenceEnrollment(upgradeId, commandId);
        assertExecutionLockHeld(attempt.getServiceInstanceId());
        if (!"INSTALL".equals(attempt.getOperationKind())
                || !ServiceUpgradePhase.PREPARED.name().equals(attempt.getPhase())) {
            throw new BusinessException("安装前空库检查只能在首次派发前记录");
        }
        List<Map<String, Object>> history = fenceHistory(attempt);
        Map<String, Object> event = fenceEvent(attempt, commandId, "INSTALL_SCHEMA_PREFLIGHT");
        event.put("hostname", hostname);
        event.put("result", reply == null ? "INDETERMINATE" : reply.getResult().name());
        if (reply != null) {
            event.put("schemaFingerprint", reply.getSchemaFingerprint());
        }
        history.add(event);
        casUpdatePendingDag(upgradeId, attempt, update -> update
                .eq(ServiceUpgradeAttemptEntity::getPhase, ServiceUpgradePhase.PREPARED.name())
                .set(ServiceUpgradeAttemptEntity::getOperationHistoryJson, UpgradeJson.toJson(history))
                .set(ServiceUpgradeAttemptEntity::getLastOperation, "INSTALL_SCHEMA_PREFLIGHT")
                .set(ServiceUpgradeAttemptEntity::getLastResult, String.valueOf(event.get("result"))),
                "安装前检查记录写入失败");
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ReconciliationSnapshot reconciliationSnapshot(Integer clusterId, String upgradeId, String commandId) {
        ServiceUpgradeAttemptEntity initial = findByUpgradeId(upgradeId);
        if (initial == null) {
            throw new BusinessException("升级尝试不存在");
        }
        assertExecutionLockHeld(initial.getServiceInstanceId());
        lockServiceInstance(initial.getServiceInstanceId());
        ServiceUpgradeAttemptEntity attempt = getOne(new LambdaQueryWrapper<ServiceUpgradeAttemptEntity>()
                .eq(ServiceUpgradeAttemptEntity::getUpgradeId, upgradeId).last("FOR UPDATE"));
        if (attempt == null || !Objects.equals(clusterId, attempt.getClusterId())
                || !Objects.equals(attempt.getServiceInstanceId(), attempt.getActiveServiceInstanceId())
                || (!Objects.equals(commandId, attempt.getCommandId())
                        && !Objects.equals(commandId, attempt.getOperatorStopCommandId()))) {
            throw new BusinessException("命令不属于当前活动尝试");
        }
        ClusterServiceCommandEntity command = commandMapper.selectOne(new LambdaQueryWrapper<ClusterServiceCommandEntity>()
                .eq(ClusterServiceCommandEntity::getCommandId, commandId).last("FOR UPDATE"));
        boolean operatorStop = Objects.equals(commandId, attempt.getOperatorStopCommandId());
        int expectedType = operatorStop ? CommandType.STOP_SERVICE.getValue()
                : "INSTALL".equals(attempt.getOperationKind())
                        ? CommandType.INSTALL_SERVICE.getValue()
                        : CommandType.UPGRADE_SERVICE.getValue();
        if (!matchesCommand(attempt, command, expectedType)) {
            throw new BusinessException("绑定命令身份不匹配");
        }
        List<Map<String, Object>> history = fenceHistory(attempt);
        ServiceUpgradePhase phase = ServiceUpgradePhase.valueOf(attempt.getPhase());
        Map<String, Object> nodeState = UpgradeJson.parseObjectOrEmpty(attempt.getNodeStateJson());
        boolean historyQuiet = "UPGRADE".equals(attempt.getOperationKind())
                ? undispatchedUpgradeHistory(attempt, history, commandId)
                : history.stream().allMatch(event -> isBeforeDispatchEvent(event, attempt, commandId) || isPreparationEvent(event));
        boolean preparedBeforeDispatch = phase == ServiceUpgradePhase.PREPARED && nodeState.isEmpty() && historyQuiet;
        boolean failedBeforeReady = false;
        if (!preparedBeforeDispatch && "INSTALL".equals(attempt.getOperationKind()) && phase == ServiceUpgradePhase.FAILED
                && nodeState.isEmpty() && historyQuiet && attempt.getObservedSchemaVersion() == null
                && attempt.getSchemaFingerprint() == null
                && history.stream().noneMatch(event -> isCommandFenceEvent(event, attempt, commandId,
                        "COMMAND_FENCE_V1_READY"))) {
            Long roleCount = roleInstanceMapper.selectCount(new LambdaQueryWrapper<ClusterServiceRoleInstanceEntity>()
                    .eq(ClusterServiceRoleInstanceEntity::getServiceId, attempt.getServiceInstanceId()));
            failedBeforeReady = roleCount != null && roleCount == 0;
        }
        final boolean beforeDispatch = preparedBeforeDispatch || failedBeforeReady;
        boolean already = history.stream().anyMatch(event -> isCommandFenceEvent(event, attempt, commandId, "RECONCILE_INTERRUPTED")
                && (beforeDispatch || Boolean.FALSE.equals(event.get("beforeDispatch"))));
        if (already && command.getCommandState() == CommandState.FAILED) {
            return new ReconciliationSnapshot(attempt, commandId, command.getCommandState(), false, true, List.of());
        }
        if (phase.isTerminal() || phase.name().startsWith("ROLLBACK_")
                || (command.getCommandState() != CommandState.WAIT && command.getCommandState() != CommandState.RUNNING
                        && command.getCommandState() != CommandState.FAILED
                        && !("INSTALL".equals(attempt.getOperationKind()) && command.getCommandState() == CommandState.CANCEL))) {
            throw new BusinessException("命令或尝试已离开可核对状态");
        }
        verifyFenceRegistration(attempt, commandId, history);
        if (hasPendingCommandForUpdate(attempt.getServiceInstanceId(), commandId)) {
            throw new BusinessException("实例还有其他在途命令，不能只收口当前命令");
        }
        if (beforeDispatch) {
            return new ReconciliationSnapshot(attempt, commandId, command.getCommandState(), true, false, List.of());
        }
        return new ReconciliationSnapshot(attempt, commandId, command.getCommandState(), false, false,
                commandFenceHosts(attempt, commandId, history));
    }

    static List<String> commandFenceHosts(ServiceUpgradeAttemptEntity attempt, String commandId,
                                          List<Map<String, Object>> history) {
        Map<String, Object> ready = null;
        for (Map<String, Object> event : history) {
            if (isCommandFenceEvent(event, attempt, commandId, "COMMAND_FENCE_V1_READY")) {
                if (ready != null) {
                    throw new BusinessException("命令协议证明重复");
                }
                ready = event;
            }
        }
        Map<String, Object> plan = UpgradeJson.parseObjectOrEmpty(attempt.getNodePlanJson());
        if (ready == null || plan.isEmpty() || !(ready.get("hosts") instanceof List<?> rawHosts)
                || rawHosts.stream().anyMatch(host -> !(host instanceof String))) {
            throw new BusinessException("缺少派发前全部主机协议证明");
        }
        List<String> hosts = rawHosts.stream().map(Object::toString).toList();
        if (hosts.size() != new HashSet<>(hosts).size() || !new TreeSet<>(hosts).equals(new TreeSet<>(plan.keySet()))) {
            throw new BusinessException("协议证明主机集合与节点计划不一致");
        }
        return hosts.stream().sorted().toList();
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void finishReconciliation(ReconciliationSnapshot snapshot, String operator, Object checks,
                                     Map<String, ServiceUpgradeReply> nodeReplies) {
        ServiceUpgradeAttemptEntity attempt = snapshot.attempt();
        assertExecutionLockHeld(attempt.getServiceInstanceId());
        lockServiceInstance(attempt.getServiceInstanceId());
        if (hasPendingCommandForUpdate(attempt.getServiceInstanceId(), snapshot.commandId())) {
            throw new BusinessException("实例还有其他在途命令，不能只收口当前命令");
        }
        if (!snapshot.beforeDispatch()) {
            var hosts = commandHostMapper.selectList(new LambdaQueryWrapper<ClusterServiceCommandHostEntity>()
                    .eq(ClusterServiceCommandHostEntity::getCommandId, snapshot.commandId()).last("FOR UPDATE"));
            var roles = hostCommandMapper.selectList(new LambdaQueryWrapper<ClusterServiceCommandHostCommandEntity>()
                    .eq(ClusterServiceCommandHostCommandEntity::getCommandId, snapshot.commandId()).last("FOR UPDATE"));
            if (hosts.stream().anyMatch(host -> !snapshot.hosts().contains(host.getHostname()))
                    || roles.stream().anyMatch(role -> !snapshot.hosts().contains(role.getHostname()))) {
                throw new BusinessException("子命令主机超出已核对范围");
            }
        }
        List<Map<String, Object>> history = fenceHistory(attempt);
        Map<String, Object> nodes = UpgradeJson.parseObjectOrEmpty(attempt.getNodeStateJson());
        for (var entry : nodeReplies.entrySet()) {
            ServiceUpgradeReply reply = entry.getValue();
            Map<String, Object> node = stringMap(nodes.computeIfAbsent(entry.getKey(), ignored -> new LinkedHashMap<>()));
            Map<String, Object> state = stringMap(node.computeIfAbsent("_service", ignored -> new LinkedHashMap<>()));
            if (reply.getResult() == ServiceUpgradeResult.NODE_PREPARED) {
                Map<String, Object> original = UpgradeJson.parseObjectOrEmpty(reply.getNodeStateJson());
                Object existingOriginal = state.get("nodeOriginalState");
                if (existingOriginal != null && !Objects.equals(existingOriginal, original)) {
                    throw new BusinessException("节点原状与已保存证据冲突");
                }
                state.put("nodeOriginalState", original);
                state.put("PREPARE_NODE", "NODE_PREPARED");
            } else if (reply.getResult() == ServiceUpgradeResult.NODE_UNTOUCHED) {
                state.put("PREPARE_NODE", "REJECTED_UNTOUCHED");
            }
        }
        Date now = new Date();
        Map<String, Object> event = fenceEvent(attempt, snapshot.commandId(), "RECONCILE_INTERRUPTED");
        event.put("beforeDispatch", snapshot.beforeDispatch());
        event.put("operator", operator);
        event.put("checks", checks);
        event.put("previousPhase", attempt.getPhase());
        history.add(event);

        String phase = snapshot.beforeDispatch() || ServiceUpgradePhase.AWAITING_ACCEPTANCE.name().equals(attempt.getPhase())
                ? attempt.getPhase()
                : Objects.equals(snapshot.commandId(), attempt.getOperatorStopCommandId())
                        ? ServiceUpgradePhase.STOPPED_OPERATOR.name()
                        : ServiceUpgradePhase.INDETERMINATE.name();
        casUpdateExactlyOne(attempt.getUpgradeId(), attempt, update -> update
                .eq(ServiceUpgradeAttemptEntity::getActiveServiceInstanceId, attempt.getServiceInstanceId())
                .eq(ServiceUpgradeAttemptEntity::getPhase, attempt.getPhase())
                .set(ServiceUpgradeAttemptEntity::getNodeStateJson, UpgradeJson.toJson(nodes))
                .set(ServiceUpgradeAttemptEntity::getOperationHistoryJson, UpgradeJson.toJson(history))
                .set(ServiceUpgradeAttemptEntity::getPhase, phase)
                .set(ServiceUpgradeAttemptEntity::getReconciledBy, operator)
                .set(ServiceUpgradeAttemptEntity::getReconciledTime, now)
                .set(ServiceUpgradeAttemptEntity::getLastOperation, "RECONCILE_INTERRUPTED")
                .set(ServiceUpgradeAttemptEntity::getLastResult, "COMMAND_CLOSED_ATTEMPT_RETAINED"),
                now, "核对期间尝试状态或版本号已改变，拒绝收口");
        failBoundCommand(snapshot, now, "中断命令已核对收口，升级尝试仍保留");
        assertExecutionLockConnectionHealthy();
    }

    private void failBoundCommand(ReconciliationSnapshot snapshot, Date now, String resultMessage) {
        int commandUpdated = commandMapper.update(null, new LambdaUpdateWrapper<ClusterServiceCommandEntity>()
                .eq(ClusterServiceCommandEntity::getCommandId, snapshot.commandId())
                .eq(ClusterServiceCommandEntity::getServiceInstanceId, snapshot.attempt().getServiceInstanceId())
                .eq(ClusterServiceCommandEntity::getCommandState, snapshot.commandState())
                .set(ClusterServiceCommandEntity::getCommandState, CommandState.FAILED)
                .set(ClusterServiceCommandEntity::getEndTime, now));
        if (commandUpdated != 1) {
            throw new BusinessException("绑定命令已变化，拒绝部分收口");
        }
        commandHostMapper.update(null, new LambdaUpdateWrapper<ClusterServiceCommandHostEntity>()
                .eq(ClusterServiceCommandHostEntity::getCommandId, snapshot.commandId())
                .in(ClusterServiceCommandHostEntity::getCommandState, CommandState.WAIT, CommandState.RUNNING)
                .set(ClusterServiceCommandHostEntity::getCommandState, CommandState.FAILED));
        hostCommandMapper.update(null, new LambdaUpdateWrapper<ClusterServiceCommandHostCommandEntity>()
                .eq(ClusterServiceCommandHostCommandEntity::getCommandId, snapshot.commandId())
                .in(ClusterServiceCommandHostCommandEntity::getCommandState, CommandState.WAIT, CommandState.RUNNING)
                .set(ClusterServiceCommandHostCommandEntity::getCommandState, CommandState.FAILED)
                .set(ClusterServiceCommandHostCommandEntity::getResultMsg, resultMessage));
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void closeRejectedPreflight(Integer clusterId, String upgradeId, String commandId, String error) {
        ReconciliationSnapshot snapshot = reconciliationSnapshot(clusterId, upgradeId, commandId);
        ServiceUpgradeAttemptEntity attempt = snapshot.attempt();
        List<Map<String, Object>> history = undispatchedHistory(attempt);
        if (!snapshot.beforeDispatch()
                || !"INSTALL".equals(attempt.getOperationKind())
                || !ServiceUpgradePhase.PREPARED.name().equals(attempt.getPhase())
                || !commandId.equals(attempt.getCommandId()) || attempt.getOperatorStopCommandId() != null
                || history.stream().anyMatch(event -> !isPreparationEvent(event)
                        && !isCommandFenceEvent(event, attempt, commandId, "COMMAND_FENCE_V1_REQUIRED"))) {
            throw new BusinessException("无法确认目标配置预检失败前未派发命令，保留升级占位");
        }
        failBoundCommand(snapshot, new Date(), "目标角色配置预检失败，命令未派发");
        finishClosure(attempt, history, "PREFLIGHT_TARGET_ROLE", "PREFLIGHT_REJECTED", "SYSTEM", error);
        assertExecutionLockConnectionHealthy();
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ServiceUpgradeAttemptEntity cancelPrepared(Integer clusterId, Integer instanceId, String upgradeId, String operator) {
        assertExecutionLockHeld(instanceId);
        ClusterServiceInstanceEntity instance = lockServiceInstance(instanceId);
        ServiceUpgradeAttemptEntity attempt = requireClosureAttempt(instance, clusterId, upgradeId, "UPGRADE");
        if (wasClosed(attempt, CANCEL_PREPARED)) {
            return attempt;
        }
        if (!ServiceUpgradePhase.PREPARED.name().equals(attempt.getPhase()) || attempt.getOperatorStopCommandId() != null) {
            throw new BusinessException("仅可取消未进入停机流程的待执行升级尝试");
        }
        verifyIdleAttempt(attempt);
        List<Map<String, Object>> history = undispatchedHistory(attempt);
        boolean original = attempt.getCommandId() == null && history.stream().allMatch(this::isPreparationEvent);
        boolean reconciled = reconciledBeforeDispatch(attempt, history);
        if (!original && !reconciled) {
            throw new BusinessException("仅可取消未派发或经中断核对未产生副作用的待执行升级尝试，保留实例占位");
        }
        return finishClosure(attempt, history, CANCEL_PREPARED, "CANCELLED", operator, "");
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ServiceUpgradeAttemptEntity closeFailedInstall(Integer clusterId, Integer instanceId, String upgradeId, String operator) {
        assertExecutionLockHeld(instanceId);
        ClusterServiceInstanceEntity instance = lockServiceInstance(instanceId);
        ServiceUpgradeAttemptEntity attempt = requireClosureAttempt(instance, clusterId, upgradeId, "INSTALL");
        if (wasClosed(attempt, CLOSE_FAILED_INSTALL)) {
            return attempt;
        }
        ServiceUpgradePhase phase = ServiceUpgradePhase.valueOf(attempt.getPhase());
        if (instance.getServiceState() != ServiceState.WAIT_INSTALL || StringUtils.isBlank(attempt.getCommandId())) {
            throw new BusinessException("新装尝试未处于可核对的失败阶段");
        }
        if (phase != ServiceUpgradePhase.PREPARED && !failedInstallBeforeDispatch(attempt, phase)) {
            throw new BusinessException("新装尝试已离开派发前阶段，须先核对命令撤销，保留实例占位");
        }
        failActiveInstallCommand(attempt);
        verifyFailedInstallCommand(attempt);
        List<Map<String, Object>> history = undispatchedHistory(attempt);
        Long roleCount = roleInstanceMapper.selectCount(new LambdaQueryWrapper<ClusterServiceRoleInstanceEntity>()
                .eq(ClusterServiceRoleInstanceEntity::getServiceId, instanceId));
        if (history.stream().anyMatch(event -> !isBeforeDispatchEvent(event, attempt, attempt.getCommandId()))
                || attempt.getObservedSchemaVersion() != null || attempt.getSchemaFingerprint() != null
                || (roleCount != null && roleCount > 0)) {
            throw new BusinessException("新装存在已派发或不明确的节点、库或角色变更，保留实例占位");
        }
        return finishClosure(attempt, history, CLOSE_FAILED_INSTALL, "NO_SIDE_EFFECTS_CONFIRMED", operator, "");
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ServiceUpgradeAttemptEntity forceCloseFailedInstall(Integer clusterId, Integer instanceId, String upgradeId,
                                                               String operator, String reason) {
        if (StringUtils.isAnyBlank(operator, reason)) {
            throw new BusinessException("收口失败新装需要操作人和现场清理确认");
        }
        assertExecutionLockHeld(instanceId);
        ClusterServiceInstanceEntity instance = lockServiceInstance(instanceId);
        ServiceUpgradeAttemptEntity attempt = requireClosureAttempt(instance, clusterId, upgradeId, "INSTALL");
        if (wasClosed(attempt, CLOSE_FAILED_INSTALL)) {
            return attempt;
        }
        if (instance.getServiceState() != ServiceState.WAIT_INSTALL || StringUtils.isBlank(attempt.getCommandId())
                || (!ServiceUpgradePhase.FAILED.name().equals(attempt.getPhase())
                        && !ServiceUpgradePhase.INDETERMINATE.name().equals(attempt.getPhase()))) {
            throw new BusinessException("新装尝试未处于可收口的失败阶段");
        }
        verifyFailedInstallCommand(attempt);
        String commandId = attempt.getCommandId();
        List<Map<String, Object>> history = fenceHistory(attempt);
        Set<String> hosts = Set.copyOf(commandFenceHosts(attempt, commandId, history));
        if (history.stream().noneMatch(event -> isCommandFenceEvent(event, attempt, commandId, "RECONCILE_INTERRUPTED")
                && Boolean.FALSE.equals(event.get("beforeDispatch")) && hasRevocationChecks(event, hosts))) {
            throw new BusinessException("未获得全部固定主机的命令撤销凭据，保留实例占位");
        }
        Long runningRoles = roleInstanceMapper.selectCount(new LambdaQueryWrapper<ClusterServiceRoleInstanceEntity>()
                .eq(ClusterServiceRoleInstanceEntity::getServiceId, instanceId)
                .ne(ClusterServiceRoleInstanceEntity::getServiceRoleState, ServiceRoleState.STOP));
        if (runningRoles == null || runningRoles > 0) {
            throw new BusinessException("新装角色仍在运行或状态未知，保留实例占位");
        }
        Map<String, Object> audit = fenceEvent(attempt, commandId, "CONFIRM_FAILED_INSTALL_CLEANUP");
        audit.put("operator", operator);
        audit.put("reason", reason);
        history.add(audit);
        return finishClosure(attempt, history, CLOSE_FAILED_INSTALL, "CLEANUP_CONFIRMED_AFTER_REVOCATION", operator, "");
    }

    private static boolean hasRevocationChecks(Map<String, Object> event, Set<String> hosts) {
        if (!(event.get("checks") instanceof List<?> checks)) {
            return false;
        }
        Set<String> revoked = new HashSet<>();
        for (Object check : checks) {
            if (check instanceof Map<?, ?> values && "REVOKE_COMMAND".equals(values.get("operation"))
                    && (!(values.get("hostname") instanceof String hostname)
                            || !Boolean.TRUE.equals(values.get("verified")) || !"RPC_CHAINS_EXITED".equals(values.get("result"))
                            || !revoked.add(hostname))) {
                return false;
            }
        }
        return revoked.equals(hosts);
    }

    private void verifyFailedInstallCommand(ServiceUpgradeAttemptEntity attempt) {
        verifyIdleAttempt(attempt);
        ClusterServiceCommandEntity command = commandMapper.selectOne(new LambdaQueryWrapper<ClusterServiceCommandEntity>()
                .eq(ClusterServiceCommandEntity::getCommandId, attempt.getCommandId()).last("FOR UPDATE"));
        if (command == null || !Objects.equals(command.getClusterId(), attempt.getClusterId())
                || !Objects.equals(command.getServiceInstanceId(), attempt.getServiceInstanceId())
                || !StringUtils.equalsIgnoreCase(command.getServiceName(), attempt.getServiceName())
                || !Objects.equals(command.getCommandType(), CommandType.INSTALL_SERVICE.getValue())
                || (command.getCommandState() != CommandState.FAILED && command.getCommandState() != CommandState.CANCEL)) {
            throw new BusinessException("新装绑定命令未确认失败或取消，保留实例占位");
        }
    }

    /**
     * 把仍在等待或执行中的新装绑定命令标成失败。已经失败或取消的命令保持原状。
     * 主机行更新行数不作为成功条件，测试和空主机列表都可能是 0。
     */
    private void failActiveInstallCommand(ServiceUpgradeAttemptEntity attempt) {
        ClusterServiceCommandEntity command = commandMapper.selectOne(new LambdaQueryWrapper<ClusterServiceCommandEntity>()
                .eq(ClusterServiceCommandEntity::getCommandId, attempt.getCommandId()).last("FOR UPDATE"));
        if (command == null || (command.getCommandState() != CommandState.WAIT
                && command.getCommandState() != CommandState.RUNNING)) {
            return;
        }
        Date now = new Date();
        int commandUpdated = commandMapper.update(null, new LambdaUpdateWrapper<ClusterServiceCommandEntity>()
                .eq(ClusterServiceCommandEntity::getCommandId, attempt.getCommandId())
                .eq(ClusterServiceCommandEntity::getServiceInstanceId, attempt.getServiceInstanceId())
                .in(ClusterServiceCommandEntity::getCommandState, CommandState.WAIT, CommandState.RUNNING)
                .set(ClusterServiceCommandEntity::getCommandState, CommandState.FAILED)
                .set(ClusterServiceCommandEntity::getEndTime, now));
        if (commandUpdated != 1) {
            throw new BusinessException("绑定命令已变化，拒绝部分收口");
        }
        commandHostMapper.update(null, new LambdaUpdateWrapper<ClusterServiceCommandHostEntity>()
                .eq(ClusterServiceCommandHostEntity::getCommandId, attempt.getCommandId())
                .in(ClusterServiceCommandHostEntity::getCommandState, CommandState.WAIT, CommandState.RUNNING)
                .set(ClusterServiceCommandHostEntity::getCommandState, CommandState.FAILED));
        hostCommandMapper.update(null, new LambdaUpdateWrapper<ClusterServiceCommandHostCommandEntity>()
                .eq(ClusterServiceCommandHostCommandEntity::getCommandId, attempt.getCommandId())
                .in(ClusterServiceCommandHostCommandEntity::getCommandState, CommandState.WAIT, CommandState.RUNNING)
                .set(ClusterServiceCommandHostCommandEntity::getCommandState, CommandState.FAILED)
                .set(ClusterServiceCommandHostCommandEntity::getResultMsg, "派发前失败的新装命令已收口"));
    }

    /**
     * FAILED 且栅栏尚未 READY、库和角色都未变化时，才允许走派发前收口。
     * READY 或其他派发后事件直接返回 false，避免额外查询角色数量。
     */
    private boolean failedInstallBeforeDispatch(ServiceUpgradeAttemptEntity attempt, ServiceUpgradePhase phase) {
        if (phase != ServiceUpgradePhase.FAILED || !"INSTALL".equals(attempt.getOperationKind())
                || attempt.getObservedSchemaVersion() != null || attempt.getSchemaFingerprint() != null
                || !UpgradeJson.parseObjectOrEmpty(attempt.getNodeStateJson()).isEmpty()) {
            return false;
        }
        List<Map<String, Object>> history = fenceHistory(attempt);
        if (history.stream().anyMatch(event -> isCommandFenceEvent(event, attempt, attempt.getCommandId(),
                "COMMAND_FENCE_V1_READY")
                || (!isBeforeDispatchEvent(event, attempt, attempt.getCommandId()) && !isPreparationEvent(event)))) {
            return false;
        }
        Long roleCount = roleInstanceMapper.selectCount(new LambdaQueryWrapper<ClusterServiceRoleInstanceEntity>()
                .eq(ClusterServiceRoleInstanceEntity::getServiceId, attempt.getServiceInstanceId()));
        return roleCount != null && roleCount == 0;
    }

    @Override
    public void transition(String upgradeId, ServiceUpgradePhase expected, ServiceUpgradePhase next,
                           String operation, String result, String error) {
        ServiceUpgradeAttemptEntity current = requireExecutionAttempt(upgradeId);
        casUpdatePendingDag(upgradeId, current, update -> {
            update
                    .eq(ServiceUpgradeAttemptEntity::getPhase, expected.name())
                    .set(ServiceUpgradeAttemptEntity::getPhase, next.name())
                    .set(ServiceUpgradeAttemptEntity::getLastOperation, operation)
                    .set(ServiceUpgradeAttemptEntity::getLastResult, result)
                    .set(ServiceUpgradeAttemptEntity::getLastError, error);
            if (next.isTerminal()) {
                update.set(ServiceUpgradeAttemptEntity::getActiveServiceInstanceId, null);
            }
        }, "升级状态或乐观锁版本已改变，拒绝重复执行操作");
    }

    @Override
    public void updateReceipts(String upgradeId, String nodeStateJson, String operationHistoryJson,
                               String receiptJson, String operation, String result, String error) {
        ServiceUpgradeAttemptEntity current = requireExecutionAttempt(upgradeId);
        casUpdatePendingDag(upgradeId, current, update -> update
                .ne(ServiceUpgradeAttemptEntity::getPhase, ServiceUpgradePhase.CANCELLED.name())
                .set(ServiceUpgradeAttemptEntity::getNodeStateJson, nodeStateJson)
                .set(ServiceUpgradeAttemptEntity::getOperationHistoryJson, operationHistoryJson)
                .set(ServiceUpgradeAttemptEntity::getLastReceiptJson, receiptJson)
                .set(ServiceUpgradeAttemptEntity::getLastOperation, operation)
                .set(ServiceUpgradeAttemptEntity::getLastResult, result)
                .set(ServiceUpgradeAttemptEntity::getLastError, error),
                "升级尝试状态记录写入失败（锁版本冲突）");
    }

    @Override
    public void recordOperation(String upgradeId, String operation, String hostname, String roleName,
                                String result, ServiceUpgradeReply reply) {
        ServiceUpgradeAttemptEntity attempt = requireExecutionAttempt(upgradeId);
        Map<String, Object> nodes = UpgradeJson.parseObjectOrEmpty(attempt.getNodeStateJson());
        List<Map<String, Object>> history = UpgradeJson.fromJson(attempt.getOperationHistoryJson(), new TypeReference<>() {
        });
        if (history == null) {
            history = new java.util.ArrayList<>();
        }
        String roleKey = roleName == null ? "_service" : roleName;
        Map<String, Object> node = stringMap(nodes.get(hostname));
        nodes.put(hostname, node);
        Map<String, Object> roleState = stringMap(node.get(roleKey));
        node.put(roleKey, roleState);
        roleState.put(operation, result);

        Map<String, Object> event = new LinkedHashMap<>();
        event.put("operation", operation);
        event.put("hostname", hostname);
        event.put("roleName", roleName);
        event.put("result", result);
        event.put("recordedAt", new Date());
        if (reply != null) {
            event.put("commandId", reply.getCommandId());
            event.put("originalCommandId", reply.getOriginalCommandId());
            event.put("recoveryStage", reply.getRecoveryStage().name());
            event.put("schemaVersion", reply.getSchemaVersion());
            event.put("schemaFingerprint", reply.getSchemaFingerprint());
            event.put("packageSha256", reply.getTargetPackageSha256());
            event.put("nodeStateJson", reply.getNodeStateJson());
            if (reply.getResult() == ServiceUpgradeResult.NODE_PREPARED
                    || ServiceUpgradeOperation.PREPARE_NODE.name().equals(operation)) {
                Map<String, Object> observedOriginal = UpgradeJson.parseObjectOrEmpty(reply.getNodeStateJson());
                if (!observedOriginal.isEmpty()) {
                    Object existing = roleState.get("nodeOriginalState");
                    if (existing != null && !Objects.equals(existing, observedOriginal)) {
                        throw new BusinessException("节点原状记录与已存快照冲突: " + hostname);
                    }
                    if (existing == null) {
                        roleState.put("nodeOriginalState", observedOriginal);
                    }
                }
            }
        } else if (ServiceUpgradeOperation.PREPARE_NODE.name().equals(operation)
                && "NODE_PREPARED".equals(result)
                && !roleState.containsKey("nodeOriginalState")) {
            repairMissingOriginalStateFromHistory(hostname, history, roleState);
        }
        history.add(event);

        String receiptJson = reply == null ? attempt.getLastReceiptJson() : UpgradeJson.toJson(replyReceiptMap(reply));
        String error = "INDETERMINATE".equals(result) || "REJECTED".equals(result)
                ? (reply != null && StringUtils.isNotBlank(reply.getDetail()) ? reply.getDetail() : operation + ":" + result)
                : "";
        updateReceipts(upgradeId, UpgradeJson.toJson(nodes), UpgradeJson.toJson(history),
                receiptJson, operation, result, error);
    }

    @Override
    public void stopWithFailure(String upgradeId, boolean indeterminate, String operation, String error) {
        ServiceUpgradeAttemptEntity current = requireExecutionAttempt(upgradeId);
        ServiceUpgradePhase currentPhase = ServiceUpgradePhase.valueOf(current.getPhase());
        if (currentPhase == ServiceUpgradePhase.CANCELLED
                || currentPhase == ServiceUpgradePhase.SUCCEEDED
                || currentPhase == ServiceUpgradePhase.ROLLED_BACK) {
            return;
        }
        ServiceUpgradePhase target = indeterminate
                ? ServiceUpgradePhase.INDETERMINATE
                : ServiceUpgradePhase.FAILED;
        casUpdatePendingDag(upgradeId, current, update -> update
                .eq(ServiceUpgradeAttemptEntity::getPhase, current.getPhase())
                .set(ServiceUpgradeAttemptEntity::getPhase, target.name())
                .set(ServiceUpgradeAttemptEntity::getLastOperation, operation)
                .set(ServiceUpgradeAttemptEntity::getLastResult, target.name())
                .set(ServiceUpgradeAttemptEntity::getLastError, StringUtils.defaultString(error)),
                "升级失败状态写回冲突");
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void retainBeforeDispatchFailure(String upgradeId, String commandId, String error) {
        ServiceUpgradeAttemptEntity current = requireExecutionAttempt(upgradeId);
        if (ServiceUpgradePhase.STOPPING_OPERATOR.name().equals(current.getPhase())) {
            restoreAwaitingAcceptance(current, commandId, error);
            return;
        }
        if (StringUtils.isBlank(commandId) || !commandId.equals(current.getCommandId())) {
            throw new BusinessException("派发失败命令与当前绑定不一致");
        }
        List<Map<String, Object>> history = fenceHistory(current);
        boolean ready = history.stream().anyMatch(event -> isCommandFenceEvent(event, current, current.getCommandId(),
                "COMMAND_FENCE_V1_READY"));
        if ("UPGRADE".equals(current.getOperationKind()) && !ready) {
            ReconciliationSnapshot snapshot = reconciliationSnapshot(current.getClusterId(), upgradeId, commandId);
            ServiceUpgradeAttemptEntity attempt = snapshot.attempt();
            if (!snapshot.beforeDispatch() || snapshot.alreadyReconciled() || attempt.getOperatorStopCommandId() != null
                    || snapshot.commandState() == CommandState.FAILED) {
                throw new BusinessException("无法确认当前升级命令尚未派发，保留升级占位");
            }
            history = undispatchedHistory(attempt);
            Map<String, Object> event = fenceEvent(attempt, commandId, "RECONCILE_INTERRUPTED");
            event.put("beforeDispatch", true);
            event.put("previousPhase", attempt.getPhase());
            event.put("operator", "SYSTEM");
            event.put("error", error);
            history.add(event);
            String audit = UpgradeJson.toJson(history);
            casUpdatePendingDag(upgradeId, attempt, update -> update
                    .eq(ServiceUpgradeAttemptEntity::getActiveServiceInstanceId, attempt.getServiceInstanceId())
                    .eq(ServiceUpgradeAttemptEntity::getCommandId, commandId)
                    .eq(ServiceUpgradeAttemptEntity::getPhase, ServiceUpgradePhase.PREPARED.name())
                    .set(ServiceUpgradeAttemptEntity::getOperationHistoryJson, audit)
                    .set(ServiceUpgradeAttemptEntity::getLastOperation, "DEPLOYMENT")
                    .set(ServiceUpgradeAttemptEntity::getLastResult, ServiceUpgradePhase.FAILED.name())
                    .set(ServiceUpgradeAttemptEntity::getLastError, StringUtils.defaultIfBlank(error, "升级命令派发前失败")),
                    "升级失败状态写回冲突");
            failBoundCommand(snapshot, new Date(), "升级命令派发前失败，保留待执行状态");
            assertExecutionLockConnectionHealthy();
            return;
        }
        if (!"INSTALL".equals(current.getOperationKind()) || !ServiceUpgradePhase.PREPARED.name().equals(current.getPhase())
                || ready) {
            stopWithFailure(upgradeId, false, "DEPLOYMENT", error);
            return;
        }
        casUpdatePendingDag(upgradeId, current, update -> update
                .eq(ServiceUpgradeAttemptEntity::getPhase, ServiceUpgradePhase.PREPARED.name())
                .set(ServiceUpgradeAttemptEntity::getLastOperation, "DEPLOYMENT")
                .set(ServiceUpgradeAttemptEntity::getLastResult, ServiceUpgradePhase.FAILED.name())
                .set(ServiceUpgradeAttemptEntity::getLastError, StringUtils.defaultString(error)),
                "升级失败状态写回冲突");
        failActiveInstallCommand(current);
    }

    private void restoreAwaitingAcceptance(ServiceUpgradeAttemptEntity current, String commandId, String error) {
        var identity = DsCommandDispatchContext.current();
        if (identity == null || StringUtils.isBlank(commandId) || !commandId.equals(identity.commandId())
                || !Objects.equals(identity.upgradeId(), current.getUpgradeId())
                || !Objects.equals(identity.serviceInstanceId(), current.getServiceInstanceId())
                || !Objects.equals(identity.clusterId(), current.getClusterId())) {
            throw new BusinessException("停机失败命令与执行上下文不一致");
        }
        lockServiceInstance(current.getServiceInstanceId());
        ServiceUpgradeAttemptEntity attempt = requireExistingForUpdate(current.getUpgradeId());
        if (!"UPGRADE".equals(attempt.getOperationKind()) || !ServiceUpgradePhase.STOPPING_OPERATOR.name().equals(attempt.getPhase())
                || !commandId.equals(attempt.getOperatorStopCommandId()) || commandId.equals(attempt.getCommandId())
                || StringUtils.isBlank(attempt.getCommandId()) || attempt.getRecoveryCommandId() != null) {
            throw new BusinessException("停机命令与当前待验收尝试不一致");
        }
        verifyFenceEnrollment(attempt, commandId);
        List<Map<String, Object>> history = fenceHistory(attempt);
        commandFenceHosts(attempt, attempt.getCommandId(), history);
        if (history.stream().anyMatch(event -> isCommandFenceEvent(event, attempt, commandId, "COMMAND_FENCE_V1_READY"))) {
            stopWithFailure(attempt.getUpgradeId(), false, "OPERATOR_STOP", error);
            return;
        }
        // 停机登记后必须先持久化全部主机 READY，才能调用角色执行器。主升级的回执不能代替本次停机证明。
        if (!isCommandFenceEvent(history.getLast(), attempt, commandId, "COMMAND_FENCE_V1_REQUIRED")
                || history.subList(0, history.size() - 1).stream().anyMatch(event -> event == null || commandId.equals(event.get("commandId")))
                || hasPendingCommandForUpdate(attempt.getServiceInstanceId(), commandId)) {
            throw new BusinessException("无法核实停机命令尚未派发，保留当前占位");
        }
        ClusterServiceCommandEntity command = commandMapper.selectOne(new LambdaQueryWrapper<ClusterServiceCommandEntity>()
                .eq(ClusterServiceCommandEntity::getCommandId, commandId).last("FOR UPDATE"));
        if (!matchesCommand(attempt, command, CommandType.STOP_SERVICE.getValue())
                || (command.getCommandState() != CommandState.RUNNING && command.getCommandState() != CommandState.WAIT)) {
            throw new BusinessException("待验收停机命令身份或状态已变化");
        }
        Map<String, Object> event = fenceEvent(attempt, commandId, "OPERATOR_STOP_FAILED");
        event.put("beforeDispatch", true);
        event.put("previousPhase", attempt.getPhase());
        event.put("error", error);
        history.add(event);
        casUpdatePendingDag(attempt.getUpgradeId(), attempt, update -> update
                .eq(ServiceUpgradeAttemptEntity::getPhase, ServiceUpgradePhase.STOPPING_OPERATOR.name())
                .eq(ServiceUpgradeAttemptEntity::getActiveServiceInstanceId, attempt.getServiceInstanceId())
                .eq(ServiceUpgradeAttemptEntity::getCommandId, attempt.getCommandId())
                .eq(ServiceUpgradeAttemptEntity::getOperatorStopCommandId, commandId)
                .set(ServiceUpgradeAttemptEntity::getPhase, ServiceUpgradePhase.AWAITING_ACCEPTANCE.name())
                .set(ServiceUpgradeAttemptEntity::getOperatorStopCommandId, null)
                .set(ServiceUpgradeAttemptEntity::getOperationHistoryJson, UpgradeJson.toJson(history))
                .set(ServiceUpgradeAttemptEntity::getLastOperation, "OPERATOR_STOP")
                .set(ServiceUpgradeAttemptEntity::getLastResult, "FAILED")
                .set(ServiceUpgradeAttemptEntity::getLastError, StringUtils.defaultIfBlank(error, "停机命令派发前失败")),
                "恢复待验收状态时尝试已变化");
        failBoundCommand(new ReconciliationSnapshot(attempt, commandId, command.getCommandState(), true, false, List.of()),
                new Date(), "停机命令派发前失败，升级仍待验收");
        assertExecutionLockConnectionHealthy();
    }

    @Override
    public boolean nodeReceiptMatches(String upgradeId, String hostname, ServiceUpgradeOperation operation,
                                      ServiceUpgradeReply reply) {
        if (reply == null || StringUtils.isBlank(hostname)
                || (operation != ServiceUpgradeOperation.PREPARE_NODE && operation != ServiceUpgradeOperation.RESTORE_NODE)) {
            return false;
        }
        ServiceUpgradeAttemptEntity attempt = requireExisting(upgradeId);
        Map<String, Object> plan = UpgradeJson.parseObjectOrEmpty(attempt.getNodePlanJson());
        Map<String, Object> nodePlan = stringMap(plan.get(hostname));
        if (nodePlan.isEmpty()) {
            return false;
        }
        String kind = nodePlan.get("nodeKind") == null ? null : nodePlan.get("nodeKind").toString();
        ServiceNodeKind expectedKind = "EXISTING".equals(kind) ? ServiceNodeKind.EXISTING
                : "ADDED".equals(kind) ? ServiceNodeKind.ADDED : ServiceNodeKind.SERVICE_NODE_KIND_UNSPECIFIED;
        if (expectedKind == ServiceNodeKind.SERVICE_NODE_KIND_UNSPECIFIED
                || reply.getNodeKind() != expectedKind
                || StringUtils.isBlank(reply.getNodeStateJson())) {
            return false;
        }
        Map<String, Object> observed;
        try {
            observed = UpgradeJson.parseObjectOrEmpty(reply.getNodeStateJson());
        } catch (RuntimeException e) {
            return false;
        }
        if (observed.isEmpty() || !kind.equals(observed.get("nodeKind"))
                || !Objects.equals(StringUtils.defaultString(Objects.toString(nodePlan.get("currentInstallDir"), "")),
                        StringUtils.defaultString(Objects.toString(observed.get("currentInstallDir"), "")))
                || !Objects.equals(nodePlan.get("targetInstallDir"), observed.get("targetInstallDir"))
                || !Objects.equals(nodePlan.get("stableLink"), observed.get("stableLink"))
                || !Boolean.TRUE.equals(observed.get("targetWasAbsent"))) {
            return false;
        }
        if (expectedKind == ServiceNodeKind.ADDED) {
            if (!StringUtils.isBlank(Objects.toString(observed.get("currentInstallDir"), null))
                    || !Boolean.FALSE.equals(observed.get("sourceExisted"))
                    || !Boolean.FALSE.equals(observed.get("stableLinkExisted"))
                    || StringUtils.isNotBlank(Objects.toString(observed.get("originalLinkTarget"), null))) {
                return false;
            }
        } else if (!Boolean.TRUE.equals(observed.get("sourceExisted"))
                || !Boolean.TRUE.equals(observed.get("stableLinkExisted"))
                || StringUtils.isBlank(Objects.toString(observed.get("originalLinkTarget"), null))) {
            return false;
        }
        if (operation == ServiceUpgradeOperation.RESTORE_NODE) {
            Map<String, Object> nodes = UpgradeJson.parseObjectOrEmpty(attempt.getNodeStateJson());
            Map<String, Object> node = stringMap(nodes.get(hostname));
            Map<String, Object> service = stringMap(node.get("_service"));
            Object original = service.get("nodeOriginalState");
            return original != null && Objects.equals(original, observed);
        }
        return true;
    }

    private void repairMissingOriginalStateFromHistory(String hostname, List<Map<String, Object>> history,
                                                       Map<String, Object> roleState) {
        for (int i = history.size() - 1; i >= 0; i--) {
            Map<String, Object> event = history.get(i);
            if (Objects.equals(hostname, event.get("hostname"))
                    && "PREPARE_NODE".equals(event.get("operation"))
                    && "NODE_PREPARED".equals(event.get("result"))
                    && event.get("nodeStateJson") instanceof String rawNodeState
                    && StringUtils.isNotBlank(rawNodeState)) {
                Map<String, Object> parsed = UpgradeJson.parseObjectOrEmpty(rawNodeState);
                if (!parsed.isEmpty()) {
                    roleState.put("nodeOriginalState", parsed);
                    roleState.put("originalStateRepairedFromHistory", Boolean.TRUE);
                }
                return;
            }
        }
    }

    private static Map<String, Object> replyReceiptMap(ServiceUpgradeReply reply) {
        Map<String, Object> receipt = new LinkedHashMap<>();
        receipt.put("upgradeId", reply.getUpgradeId());
        receipt.put("commandId", reply.getCommandId());
        receipt.put("originalCommandId", reply.getOriginalCommandId());
        receipt.put("recoveryStage", reply.getRecoveryStage().name());
        receipt.put("result", reply.getResult().name());
        receipt.put("schemaVersion", reply.getSchemaVersion());
        receipt.put("schemaFingerprint", reply.getSchemaFingerprint());
        receipt.put("targetPackageSha256", reply.getTargetPackageSha256());
        receipt.put("nodeStateJson", reply.getNodeStateJson());
        receipt.put("message", reply.getDetail());
        return receipt;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
    public void updateRoleSnapshot(String upgradeId, String roleSnapshotJson) {
        ServiceUpgradeAttemptEntity current = requireExisting(upgradeId);
        casUpdatePendingDag(upgradeId, current, update -> update
                .set(ServiceUpgradeAttemptEntity::getRoleSnapshotJson, roleSnapshotJson),
                "升级角色快照写入失败");
    }

    @Override
    public void updateNodePlan(String upgradeId, String nodePlanJson) {
        if (nodePlanJson == null || nodePlanJson.isBlank()) {
            throw new BusinessException("升级节点计划不能为空");
        }
        ServiceUpgradeAttemptEntity current = requireExecutionAttempt(upgradeId);
        casUpdatePendingDag(upgradeId, current, update -> update
                .eq(ServiceUpgradeAttemptEntity::getPhase, ServiceUpgradePhase.PREPARED.name())
                .and(condition -> condition.isNull(ServiceUpgradeAttemptEntity::getNodePlanJson)
                        .or().eq(ServiceUpgradeAttemptEntity::getNodePlanJson, nodePlanJson))
                .set(ServiceUpgradeAttemptEntity::getNodePlanJson, nodePlanJson),
                "升级节点计划已固定或阶段已改变，拒绝覆盖");
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void pinCommandFenceReady(String upgradeId, String commandId, String expectedNodePlan, List<String> hosts) {
        ServiceUpgradeAttemptEntity initial = requireExecutionAttempt(upgradeId);
        lockServiceInstance(initial.getServiceInstanceId());
        ServiceUpgradeAttemptEntity attempt = requireExistingForUpdate(upgradeId);
        verifyFenceEnrollment(attempt, commandId);
        boolean beforeDeployment = Objects.equals(commandId, attempt.getCommandId())
                && ServiceUpgradePhase.PREPARED.name().equals(attempt.getPhase());
        boolean beforeStop = Objects.equals(commandId, attempt.getOperatorStopCommandId())
                && ServiceUpgradePhase.STOPPING_OPERATOR.name().equals(attempt.getPhase());
        if (!beforeDeployment && !beforeStop) {
            throw new BusinessException("命令已离开首次派发阶段");
        }
        Map<String, Object> planMap = UpgradeJson.parseObjectOrEmpty(expectedNodePlan);
        if (!Objects.equals(expectedNodePlan, attempt.getNodePlanJson()) || hosts == null || hosts.isEmpty()
                || hosts.size() != new TreeSet<>(hosts).size()
                || !new TreeSet<>(hosts).equals(new TreeSet<>(planMap.keySet()))) {
            throw new BusinessException("协议确认主机与固定节点计划不一致");
        }
        List<Map<String, Object>> history = fenceHistory(attempt);
        if (history.stream().anyMatch(event -> isCommandFenceEvent(event, attempt, commandId, "COMMAND_FENCE_V1_READY"))) {
            throw new BusinessException("命令已有派发协议证明，禁止自动重放");
        }
        Map<String, Object> event = fenceEvent(attempt, commandId, "COMMAND_FENCE_V1_READY");
        event.put("hosts", hosts);
        history.add(event);
        assertExecutionLockConnectionHealthy();
        casUpdate(upgradeId, attempt, update -> update
                .eq(ServiceUpgradeAttemptEntity::getActiveServiceInstanceId, attempt.getServiceInstanceId())
                .eq(ServiceUpgradeAttemptEntity::getPhase, attempt.getPhase())
                .set(ServiceUpgradeAttemptEntity::getOperationHistoryJson, UpgradeJson.toJson(history)),
                "派发协议证明写入失败，拒绝服务变更");
    }

    @Override
    public ServiceUpgradeAttemptEntity requireCommandFenceEnrollment(String upgradeId, String commandId) {
        ServiceUpgradeAttemptEntity attempt = findByUpgradeId(upgradeId);
        verifyFenceEnrollment(attempt, commandId);
        return attempt;
    }

    private static void verifyFenceEnrollment(ServiceUpgradeAttemptEntity attempt, String commandId) {
        if (attempt == null || !Objects.equals(attempt.getActiveServiceInstanceId(), attempt.getServiceInstanceId())
                || StringUtils.isBlank(commandId)
                || (!Objects.equals(commandId, attempt.getCommandId())
                        && !Objects.equals(commandId, attempt.getOperatorStopCommandId()))) {
            throw new BusinessException("命令不属于当前活动升级尝试");
        }
        List<Map<String, Object>> history = fenceHistory(attempt);
        if (history.stream().anyMatch(event -> isCommandFenceEvent(event, attempt, commandId, "RECONCILE_INTERRUPTED"))) {
            throw new BusinessException("命令已核对收口，禁止旧执行者重新派发");
        }
        verifyFenceRegistration(attempt, commandId, history);
    }

    private static void verifyFenceRegistration(ServiceUpgradeAttemptEntity attempt, String commandId,
                                                List<Map<String, Object>> history) {
        long matches = history.stream()
                .filter(event -> isCommandFenceEvent(event, attempt, commandId, "COMMAND_FENCE_V1_REQUIRED"))
                .count();
        if (matches != 1) {
            throw new BusinessException("命令缺少唯一协议登记，禁止自动执行或核对收口");
        }
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public String ensureRecoveryCommandId(String upgradeId) {
        ServiceUpgradeAttemptEntity initial = requireExecutionAttempt(upgradeId);
        lockServiceInstance(initial.getServiceInstanceId());
        ServiceUpgradeAttemptEntity attempt = requireExistingForUpdate(upgradeId);
        if (hasPendingCommandForUpdate(attempt.getServiceInstanceId(), null)) {
            throw new BusinessException("仍有等待或执行中的命令，拒绝分配恢复身份");
        }
        ServiceUpgradePhase phase = ServiceUpgradePhase.valueOf(attempt.getPhase());
        if (!"UPGRADE".equals(attempt.getOperationKind()) || phase.isTerminal() || phase == ServiceUpgradePhase.PREPARED
                || StringUtils.isBlank(attempt.getCommandId()) || UpgradeJson.parseObjectOrEmpty(attempt.getNodePlanJson()).isEmpty()
                || !Objects.equals(attempt.getActiveServiceInstanceId(), attempt.getServiceInstanceId())) {
            throw new BusinessException("当前尝试不满足恢复身份分配条件");
        }
        if (StringUtils.isNotBlank(attempt.getRecoveryCommandId())) {
            assertExecutionLockConnectionHealthy();
            return attempt.getRecoveryCommandId();
        }
        String recoveryId;
        do {
            recoveryId = cn.hutool.core.util.IdUtil.fastSimpleUUID();
        } while (recoveryId.equals(attempt.getCommandId()) || recoveryId.equals(attempt.getOperatorStopCommandId()));
        List<Map<String, Object>> history = new java.util.ArrayList<>(fenceHistory(attempt));
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("operation", "RECOVERY_COMMAND_ALLOCATED");
        event.put("commandId", recoveryId);
        event.put("originalCommandId", attempt.getCommandId());
        event.put("recordedAt", new Date());
        history.add(event);
        String allocatedRecoveryId = recoveryId;
        casUpdate(upgradeId, attempt, update -> update
                .eq(ServiceUpgradeAttemptEntity::getActiveServiceInstanceId, attempt.getServiceInstanceId())
                .isNull(ServiceUpgradeAttemptEntity::getRecoveryCommandId)
                .set(ServiceUpgradeAttemptEntity::getRecoveryCommandId, allocatedRecoveryId)
                .set(ServiceUpgradeAttemptEntity::getOperationHistoryJson, UpgradeJson.toJson(history)),
                "恢复身份分配失败（锁版本冲突）");
        assertExecutionLockConnectionHealthy();
        return recoveryId;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void beginRollbackAfterAdmission(String upgradeId, Set<ServiceUpgradePhase> resumablePhases) {
        ServiceUpgradeAttemptEntity initial = requireExecutionAttempt(upgradeId);
        lockServiceInstance(initial.getServiceInstanceId());
        ServiceUpgradeAttemptEntity attempt = requireExistingForUpdate(upgradeId);
        if (hasPendingCommandForUpdate(attempt.getServiceInstanceId(), null)) {
            throw new BusinessException("仍有等待或执行中的命令，暂不能开始回滚确认");
        }
        assertExecutionLockConnectionHealthy();
        if (!"UPGRADE".equals(attempt.getOperationKind())) {
            throw new BusinessException("只有已有版本的升级尝试可以回滚");
        }
        ServiceUpgradePhase phase = ServiceUpgradePhase.valueOf(attempt.getPhase());
        if (resumablePhases != null && resumablePhases.contains(phase)) {
            resumeRollbackInPlace(attempt);
            return;
        }
        if (phase == ServiceUpgradePhase.PREPARED || phase.isTerminal() || phase.name().startsWith("ROLLBACK_")) {
            throw new BusinessException("该尝试已收口或进入回滚流程，禁止重复执行");
        }
        casUpdate(upgradeId, attempt, update -> update
                .eq(ServiceUpgradeAttemptEntity::getPhase, attempt.getPhase())
                .set(ServiceUpgradeAttemptEntity::getPhase, ServiceUpgradePhase.ROLLBACK_STOPPING_TARGET.name())
                .set(ServiceUpgradeAttemptEntity::getActiveServiceInstanceId, attempt.getServiceInstanceId()),
                "回滚尝试已被另一个操作认领或版本冲突");
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
    public void reserveOperatorStop(String upgradeId, Integer serviceInstanceId, String commandId) {
        ServiceUpgradeAttemptEntity attempt = requireExisting(upgradeId);
        casUpdate(upgradeId, attempt, update -> update
                .eq(ServiceUpgradeAttemptEntity::getServiceInstanceId, serviceInstanceId)
                .eq(ServiceUpgradeAttemptEntity::getActiveServiceInstanceId, serviceInstanceId)
                .eq(ServiceUpgradeAttemptEntity::getPhase, ServiceUpgradePhase.AWAITING_ACCEPTANCE.name())
                .set(ServiceUpgradeAttemptEntity::getPhase, ServiceUpgradePhase.STOPPING_OPERATOR.name())
                .set(ServiceUpgradeAttemptEntity::getOperatorStopCommandId, commandId)
                .set(ServiceUpgradeAttemptEntity::getOperationHistoryJson, enrollCommandFence(attempt, commandId))
                .set(ServiceUpgradeAttemptEntity::getLastOperation, "OPERATOR_STOP")
                .set(ServiceUpgradeAttemptEntity::getLastResult, "IN_PROGRESS"),
                "待验收停止已被其他操作认领");
    }

    @Override
    public void finishOperatorStop(String upgradeId, String commandId) {
        ServiceUpgradeAttemptEntity current = requireExecutionAttempt(upgradeId);
        casUpdate(upgradeId, current, update -> update
                .eq(ServiceUpgradeAttemptEntity::getPhase, ServiceUpgradePhase.STOPPING_OPERATOR.name())
                .eq(ServiceUpgradeAttemptEntity::getOperatorStopCommandId, commandId)
                .set(ServiceUpgradeAttemptEntity::getPhase, ServiceUpgradePhase.STOPPED_OPERATOR.name())
                .set(ServiceUpgradeAttemptEntity::getLastResult, "STOPPED"),
                "普通停止完成状态写入失败");
    }

    @Override
    public void finishRollbackStop(String upgradeId, String user, Date confirmedAt, String operation, String result) {
        ServiceUpgradeAttemptEntity current = requireExecutionAttempt(upgradeId);
        casUpdate(upgradeId, current, update -> update
                .eq(ServiceUpgradeAttemptEntity::getPhase, ServiceUpgradePhase.ROLLBACK_STOPPING_TARGET.name())
                .set(ServiceUpgradeAttemptEntity::getPhase, ServiceUpgradePhase.ROLLBACK_WAIT_BACKUP_RESTORE.name())
                .set(ServiceUpgradeAttemptEntity::getRollbackStopConfirmedBy, user)
                .set(ServiceUpgradeAttemptEntity::getRollbackStopConfirmedTime, confirmedAt)
                .set(ServiceUpgradeAttemptEntity::getLastOperation, operation)
                .set(ServiceUpgradeAttemptEntity::getLastResult, result)
                .set(ServiceUpgradeAttemptEntity::getLastError, ""),
                () -> confirmedAt, this::update, "第一次回滚确认状态写入失败");
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void beginBackupRestore(String upgradeId, String user, Date confirmedAt) {
        ServiceUpgradeAttemptEntity initial = requireExecutionAttempt(upgradeId);
        lockServiceInstance(initial.getServiceInstanceId());
        ServiceUpgradeAttemptEntity current = requireExistingForUpdate(upgradeId);
        if (hasPendingCommandForUpdate(current.getServiceInstanceId(), null)) {
            throw new BusinessException("仍有等待或执行中的命令，暂不能开始回滚确认");
        }
        assertExecutionLockConnectionHealthy();
        ServiceUpgradePhase phase = ServiceUpgradePhase.valueOf(current.getPhase());
        if (phase == ServiceUpgradePhase.ROLLBACK_RESTORING_NODES
                || phase == ServiceUpgradePhase.ROLLBACK_STARTING_OLD) {
            resumeRollbackInPlace(current);
            return;
        }
        if (phase != ServiceUpgradePhase.ROLLBACK_WAIT_BACKUP_RESTORE) {
            throw new BusinessException("第二次回滚确认阶段不正确或已被认领");
        }
        casUpdate(upgradeId, current, update -> update
                .eq(ServiceUpgradeAttemptEntity::getPhase, ServiceUpgradePhase.ROLLBACK_WAIT_BACKUP_RESTORE.name())
                .set(ServiceUpgradeAttemptEntity::getPhase, ServiceUpgradePhase.ROLLBACK_RESTORING_NODES.name())
                .set(ServiceUpgradeAttemptEntity::getBackupRestoreConfirmedBy, user)
                .set(ServiceUpgradeAttemptEntity::getBackupRestoreConfirmedTime, confirmedAt),
                () -> confirmedAt, this::update, "第二次回滚确认阶段不正确或已被认领");
    }

    private void resumeRollbackInPlace(ServiceUpgradeAttemptEntity current) {
        List<Map<String, Object>> previousHistory = UpgradeJson.fromJson(current.getOperationHistoryJson(), new TypeReference<>() {
        });
        List<Map<String, Object>> history = previousHistory == null ? new java.util.ArrayList<>() : previousHistory;
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("operation", "ROLLBACK_RESUME");
        event.put("result", "RESUMED");
        event.put("recordedAt", new Date());
        history.add(event);
        casUpdate(current.getUpgradeId(), current, update -> update
                .eq(ServiceUpgradeAttemptEntity::getPhase, current.getPhase())
                .set(ServiceUpgradeAttemptEntity::getOperationHistoryJson, UpgradeJson.toJson(history))
                .set(ServiceUpgradeAttemptEntity::getLastOperation, "ROLLBACK_RESUME")
                .set(ServiceUpgradeAttemptEntity::getLastResult, "RESUMED"),
                "回滚尝试已被另一个操作认领或版本冲突");
    }

    @Override
    public void updateSchemaIdentity(String upgradeId, String schemaVersion, String schemaFingerprint) {
        ServiceUpgradeAttemptEntity current = requireExecutionAttempt(upgradeId);
        casUpdatePendingDag(upgradeId, current, update -> update
                .set(ServiceUpgradeAttemptEntity::getObservedSchemaVersion, schemaVersion)
                .set(ServiceUpgradeAttemptEntity::getSchemaFingerprint, schemaFingerprint),
                "Schema 身份回写失败");
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void finalizeAcceptance(String upgradeId, String username, Date acceptedAt, boolean requiresSchemaVerification) {
        ServiceUpgradeAttemptEntity attempt = lockAcceptanceAttempt(upgradeId);
        if (!"UPGRADE".equals(attempt.getOperationKind())
                || ServiceUpgradePhase.valueOf(attempt.getPhase()) != ServiceUpgradePhase.AWAITING_ACCEPTANCE
                || !attempt.getServiceInstanceId().equals(attempt.getActiveServiceInstanceId())) {
            throw new BusinessException("升级尝试未处于待验收状态");
        }
        if (requiresSchemaVerification && (StringUtils.isBlank(attempt.getObservedSchemaVersion())
                || !Objects.equals(attempt.getTargetProgramVersion(), attempt.getObservedSchemaVersion()))) {
            throw new BusinessException("需要 Schema 迁移的服务缺少目标 Schema 观测版本或与目标版本不一致，拒绝验收");
        }

        if (hasPendingCommandForUpdate(attempt.getServiceInstanceId(), null)) {
            throw new BusinessException("仍有等待或执行中的命令，暂不能完成验收写回");
        }
        assertExecutionLockConnectionHealthy();
        persistAcceptedConfigurations(attempt, acceptedAt);

        int serviceUpdated = serviceInstanceMapper.update(null,
                new LambdaUpdateWrapper<ClusterServiceInstanceEntity>()
                        .eq(ClusterServiceInstanceEntity::getId, attempt.getServiceInstanceId())
                        .eq(ClusterServiceInstanceEntity::getClusterId, attempt.getClusterId())
                        .eq(ClusterServiceInstanceEntity::getFrameServiceId, attempt.getSourceFrameServiceId())
                        .set(ClusterServiceInstanceEntity::getFrameServiceId, attempt.getTargetFrameServiceId())
                        .set(ClusterServiceInstanceEntity::getUpdateTime, acceptedAt));
        if (serviceUpdated != 1) {
            throw new BusinessException("服务实例版本定义已变化，拒绝验收写回");
        }

        casUpdateExactlyOne(upgradeId, attempt, update -> update
                .eq(ServiceUpgradeAttemptEntity::getOperationKind, "UPGRADE")
                .eq(ServiceUpgradeAttemptEntity::getPhase, ServiceUpgradePhase.AWAITING_ACCEPTANCE.name())
                .eq(ServiceUpgradeAttemptEntity::getActiveServiceInstanceId, attempt.getServiceInstanceId())
                .set(ServiceUpgradeAttemptEntity::getPhase, ServiceUpgradePhase.SUCCEEDED.name())
                .set(ServiceUpgradeAttemptEntity::getActiveServiceInstanceId, null)
                .set(ServiceUpgradeAttemptEntity::getAcceptedBy, username)
                .set(ServiceUpgradeAttemptEntity::getAcceptedTime, acceptedAt)
                .set(ServiceUpgradeAttemptEntity::getLastOperation, "MANUAL_ACCEPTANCE")
                .set(ServiceUpgradeAttemptEntity::getLastResult, "ACCEPTED")
                .set(ServiceUpgradeAttemptEntity::getLastError, ""),
                acceptedAt, "验收状态或乐观锁版本已改变，拒绝重复写回");
        assertExecutionLockConnectionHealthy();
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void finalizeAutoAcceptance(String upgradeId, String username, Date acceptedAt) {
        ServiceUpgradeAttemptEntity attempt = lockAcceptanceAttempt(upgradeId);
        if (!"UPGRADE".equals(attempt.getOperationKind())
                || ServiceUpgradePhase.valueOf(attempt.getPhase()) != ServiceUpgradePhase.STARTING_TARGET
                || !Objects.equals(attempt.getServiceInstanceId(), attempt.getActiveServiceInstanceId())
                || StringUtils.isBlank(username)) {
            throw new BusinessException("升级尝试未处于可自动验收状态");
        }
        assertExecutionLockConnectionHealthy();
        persistAcceptedConfigurations(attempt, acceptedAt);

        int serviceUpdated = serviceInstanceMapper.update(null,
                new LambdaUpdateWrapper<ClusterServiceInstanceEntity>()
                        .eq(ClusterServiceInstanceEntity::getId, attempt.getServiceInstanceId())
                        .eq(ClusterServiceInstanceEntity::getClusterId, attempt.getClusterId())
                        .eq(ClusterServiceInstanceEntity::getFrameServiceId, attempt.getSourceFrameServiceId())
                        .set(ClusterServiceInstanceEntity::getFrameServiceId, attempt.getTargetFrameServiceId())
                        .set(ClusterServiceInstanceEntity::getUpdateTime, acceptedAt));
        if (serviceUpdated != 1) {
            throw new BusinessException("服务实例版本定义已变化，拒绝自动验收写回");
        }

        casUpdateExactlyOne(upgradeId, attempt, update -> update
                .eq(ServiceUpgradeAttemptEntity::getOperationKind, "UPGRADE")
                .eq(ServiceUpgradeAttemptEntity::getPhase, ServiceUpgradePhase.STARTING_TARGET.name())
                .eq(ServiceUpgradeAttemptEntity::getActiveServiceInstanceId, attempt.getServiceInstanceId())
                .set(ServiceUpgradeAttemptEntity::getPhase, ServiceUpgradePhase.SUCCEEDED.name())
                .set(ServiceUpgradeAttemptEntity::getActiveServiceInstanceId, null)
                .set(ServiceUpgradeAttemptEntity::getAcceptedBy, username)
                .set(ServiceUpgradeAttemptEntity::getAcceptedTime, acceptedAt)
                .set(ServiceUpgradeAttemptEntity::getLastOperation, "AUTO_ACCEPTANCE")
                .set(ServiceUpgradeAttemptEntity::getLastResult, "SUCCEEDED")
                .set(ServiceUpgradeAttemptEntity::getLastError, ""),
                acceptedAt, "自动验收状态或乐观锁版本已改变");
        assertExecutionLockConnectionHealthy();
    }

    @Override
    public void finishRollback(String upgradeId) {
        ServiceUpgradeAttemptEntity current = requireExecutionAttempt(upgradeId);
        casUpdate(upgradeId, current, update -> update
                .eq(ServiceUpgradeAttemptEntity::getPhase, ServiceUpgradePhase.ROLLBACK_STARTING_OLD.name())
                .set(ServiceUpgradeAttemptEntity::getPhase, ServiceUpgradePhase.ROLLED_BACK.name())
                .set(ServiceUpgradeAttemptEntity::getActiveServiceInstanceId, null)
                .set(ServiceUpgradeAttemptEntity::getLastOperation, "ROLLBACK_START_OLD")
                .set(ServiceUpgradeAttemptEntity::getLastResult, "SUCCEEDED")
                .set(ServiceUpgradeAttemptEntity::getLastError, ""),
                "回滚完成状态写入失败");
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void rollbackMetadata(Runnable action) {
        assertExecutionLockConnectionHealthy();
        action.run();
        assertExecutionLockConnectionHealthy();
    }

    private void persistAcceptedConfigurations(ServiceUpgradeAttemptEntity attempt, Date acceptedAt) {
        FrameServiceEntity target = frameServiceMapper.selectByIdForUpdate(attempt.getTargetFrameServiceId());
        List<ClusterServiceInstanceRoleGroup> groups = roleGroupMapper.selectList(
                new LambdaQueryWrapper<ClusterServiceInstanceRoleGroup>()
                        .eq(ClusterServiceInstanceRoleGroup::getServiceInstanceId, attempt.getServiceInstanceId())
                        .orderByAsc(ClusterServiceInstanceRoleGroup::getId).last("FOR UPDATE"));
        if (groups.isEmpty()) {
            throw new BusinessException("验收缺少角色组配置");
        }
        for (ClusterServiceInstanceRoleGroup group : groups) {
            if (!Objects.equals(group.getClusterId(), attempt.getClusterId())
                    || !StringUtils.equalsIgnoreCase(group.getServiceName(), attempt.getServiceName())) {
                throw new BusinessException("验收角色组归属不匹配");
            }
            ClusterServiceRoleGroupConfig saved = roleGroupConfigMapper.selectOne(
                    new LambdaQueryWrapper<ClusterServiceRoleGroupConfig>()
                            .eq(ClusterServiceRoleGroupConfig::getRoleGroupId, group.getId())
                            .orderByDesc(ClusterServiceRoleGroupConfig::getConfigVersion).last("LIMIT 1 FOR UPDATE"));
            if (saved == null || saved.getConfigVersion() == null
                    || !Objects.equals(saved.getClusterId(), attempt.getClusterId())
                    || !StringUtils.equalsIgnoreCase(saved.getServiceName(), attempt.getServiceName())) {
                throw new BusinessException("验收角色组配置缺失或归属不匹配");
            }
            ClusterServiceRoleGroupConfig merged = ServiceUpgradeConfigMerger.merge(
                    target, saved, attempt.getMergedConfigJson());
            merged.setCreateTime(acceptedAt);
            merged.setUpdateTime(acceptedAt);
            if (roleGroupConfigMapper.insert(merged) != 1) {
                throw new BusinessException("验收目标配置写入失败");
            }
        }
        assertExecutionLockConnectionHealthy();
    }

    private void verifySourceRoleSnapshot(ServiceUpgradeAttemptEntity attempt) {
        RoleSnapshotPayload payload = UpgradeJson.fromJson(attempt.getRoleSnapshotJson(), RoleSnapshotPayload.class);
        if (payload == null || payload.source() == null || payload.source().isEmpty()) {
            throw new BusinessException("源角色快照缺失，请重新准备升级");
        }
        Set<SourceRoleIdentity> expected = new HashSet<>();
        for (RoleSnapshotPayload.RoleSnapshotItem role : payload.source()) {
            if (role.roleInstanceId() == null || StringUtils.isAnyBlank(role.roleName(), role.hostname())
                    || !expected.add(new SourceRoleIdentity(role.roleInstanceId(), role.roleName(),
                            role.hostname(), role.roleType(), role.roleGroupId()))) {
                throw new BusinessException("源角色快照不完整或重复，请重新准备升级");
            }
        }
        List<ClusterServiceRoleInstanceEntity> current = roleInstanceMapper.selectList(
                new LambdaQueryWrapper<ClusterServiceRoleInstanceEntity>()
                        .select(ClusterServiceRoleInstanceEntity::getId, ClusterServiceRoleInstanceEntity::getClusterId,
                                ClusterServiceRoleInstanceEntity::getServiceRoleName, ClusterServiceRoleInstanceEntity::getHostname,
                                ClusterServiceRoleInstanceEntity::getRoleType, ClusterServiceRoleInstanceEntity::getRoleGroupId)
                        .eq(ClusterServiceRoleInstanceEntity::getServiceId, attempt.getServiceInstanceId())
                        .orderByAsc(ClusterServiceRoleInstanceEntity::getId)
                        .last("FOR UPDATE"));
        if (current.size() != expected.size()) {
            throw new BusinessException("源角色快照已变化，请重新准备升级");
        }
        for (ClusterServiceRoleInstanceEntity role : current) {
            SourceRoleIdentity identity = new SourceRoleIdentity(role.getId(), role.getServiceRoleName(), role.getHostname(),
                    role.getRoleType() == null ? null : role.getRoleType().name(), role.getRoleGroupId());
            if (!Objects.equals(role.getClusterId(), attempt.getClusterId()) || !expected.contains(identity)) {
                throw new BusinessException("源角色快照已变化，请重新准备升级");
            }
        }
    }

    private void lockPinnedDefinitions(ServiceUpgradeAttemptEntity attempt) {
        Integer sourceId = attempt.getSourceFrameServiceId();
        Integer targetId = attempt.getTargetFrameServiceId();
        if (targetId == null) {
            throw new BusinessException("升级尝试缺少固定目标定义");
        }
        TreeSet<Integer> definitionIds = new TreeSet<>();
        definitionIds.add(targetId);
        if (sourceId != null) {
            definitionIds.add(sourceId);
        }
        for (Integer id : definitionIds) {
            FrameServiceEntity definition = frameServiceMapper.selectByIdForUpdate(id);
            if (definition == null || !StringUtils.equalsIgnoreCase(definition.getServiceName(), attempt.getServiceName())
                    || (id.equals(sourceId) && !matchesPinnedDefinition(definition,
                            attempt.getSourceProgramVersion(), attempt.getSourceDdlMd5()))
                    || (id.equals(targetId) && !matchesPinnedDefinition(definition,
                            attempt.getTargetProgramVersion(), attempt.getTargetDdlMd5()))) {
                throw new BusinessException("固定服务定义已变化或被删除，拒绝操作");
            }
        }
    }

    private ServiceUpgradeAttemptEntity lockAcceptanceAttempt(String upgradeId) {
        ServiceUpgradeAttemptEntity initial = requireExecutionAttempt(upgradeId);
        lockServiceInstance(initial.getServiceInstanceId());
        lockPinnedDefinitions(initial);
        ServiceUpgradeAttemptEntity attempt = requireExistingForUpdate(upgradeId);
        if (lockVersionOf(initial) != lockVersionOf(attempt)) {
            throw new BusinessException("验收前升级尝试已变更，拒绝写回");
        }
        return attempt;
    }

    private static boolean matchesPinnedDefinition(FrameServiceEntity definition, String version, String md5) {
        return StringUtils.isNotBlank(md5) && Objects.equals(version, definition.getServiceVersion())
                && Objects.equals(md5, definition.getServiceJsonMd5());
    }

    private ServiceUpgradeAttemptEntity create(ServiceUpgradeAttemptEntity attempt) {
        Date now = new Date();
        attempt.setActiveServiceInstanceId(attempt.getServiceInstanceId());
        attempt.setPhase(ServiceUpgradePhase.PREPARED.name());
        if (attempt.getLockVersion() == null) {
            attempt.setLockVersion(0);
        }
        attempt.setCreateTime(now);
        attempt.setUpdateTime(now);
        try {
            if (!save(attempt)) {
                throw new BusinessException("升级尝试持久化失败");
            }
        } catch (DuplicateKeyException e) {
            throw new BusinessException("该服务实例已有未收口升级尝试");
        }
        return attempt;
    }

    private ServiceUpgradeAttemptEntity requireExisting(String upgradeId) {
        ServiceUpgradeAttemptEntity entity = findByUpgradeId(upgradeId);
        if (entity == null) {
            throw new BusinessException("升级尝试不存在: " + upgradeId);
        }
        return entity;
    }

    private ServiceUpgradeAttemptEntity requireExecutionAttempt(String upgradeId) {
        ServiceUpgradeAttemptEntity attempt = requireExisting(upgradeId);
        assertExecutionLockHeld(attempt.getServiceInstanceId());
        return attempt;
    }

    private ServiceUpgradeAttemptEntity requireExistingForUpdate(String upgradeId) {
        ServiceUpgradeAttemptEntity attempt = baseMapper.selectOne(new LambdaQueryWrapper<ServiceUpgradeAttemptEntity>()
                .eq(ServiceUpgradeAttemptEntity::getUpgradeId, upgradeId).last("FOR UPDATE"));
        if (attempt == null) {
            throw new BusinessException("升级尝试不存在: " + upgradeId);
        }
        return attempt;
    }

    private static int lockVersionOf(ServiceUpgradeAttemptEntity attempt) {
        return attempt.getLockVersion() == null ? 0 : attempt.getLockVersion();
    }

    private ServiceUpgradeAttemptEntity requireClosureAttempt(ClusterServiceInstanceEntity instance, Integer clusterId,
                                                              String upgradeId, String operationKind) {
        ServiceUpgradeAttemptEntity attempt = requireExistingForUpdate(upgradeId);
        if (!Objects.equals(instance.getClusterId(), clusterId)
                || !Objects.equals(attempt.getClusterId(), clusterId)
                || !Objects.equals(attempt.getServiceInstanceId(), instance.getId())
                || !StringUtils.equalsIgnoreCase(instance.getServiceName(), attempt.getServiceName())
                || !operationKind.equals(attempt.getOperationKind())) {
            throw new BusinessException("尝试不属于指定集群、服务实例或操作类型");
        }
        return attempt;
    }

    private boolean wasClosed(ServiceUpgradeAttemptEntity attempt, String operation) {
        return ServiceUpgradePhase.CANCELLED.name().equals(attempt.getPhase())
                && attempt.getActiveServiceInstanceId() == null && operation.equals(attempt.getLastOperation());
    }

    private boolean reconciledBeforeDispatch(ServiceUpgradeAttemptEntity attempt, List<Map<String, Object>> history) {
        String commandId = attempt.getCommandId();
        if (StringUtils.isBlank(commandId) || !undispatchedUpgradeHistory(attempt, history, commandId)
                || !isCommandFenceEvent(history.getLast(), attempt, commandId, "RECONCILE_INTERRUPTED")) {
            return false;
        }
        ClusterServiceCommandEntity command = commandMapper.selectOne(new LambdaQueryWrapper<ClusterServiceCommandEntity>()
                .eq(ClusterServiceCommandEntity::getCommandId, commandId).last("FOR UPDATE"));
        return matchesCommand(attempt, command, CommandType.UPGRADE_SERVICE.getValue())
                && command.getCommandState() == CommandState.FAILED;
    }

    private static boolean matchesCommand(ServiceUpgradeAttemptEntity attempt, ClusterServiceCommandEntity command,
                                          int expectedType) {
        return command != null && Objects.equals(command.getServiceInstanceId(), attempt.getServiceInstanceId())
                && Objects.equals(command.getClusterId(), attempt.getClusterId())
                && StringUtils.equalsIgnoreCase(command.getServiceName(), attempt.getServiceName())
                && Objects.equals(command.getCommandType(), expectedType);
    }

    // 每次重试保留旧命令的登记及派发前收口事件。只有最后一次登记可以尚未收口。
    private boolean undispatchedUpgradeHistory(ServiceUpgradeAttemptEntity attempt, List<Map<String, Object>> history,
                                               String commandId) {
        Set<String> seen = new HashSet<>();
        String last = null;
        boolean open = false;
        for (Map<String, Object> event : history) {
            if (last == null && isPreparationEvent(event)) {
                continue;
            }
            if (event == null || !(event.get("commandId") instanceof String id) || StringUtils.isBlank(id)) {
                return false;
            }
            if (!open && isCommandFenceEvent(event, attempt, id, "COMMAND_FENCE_V1_REQUIRED") && seen.add(id)) {
                last = id;
                open = true;
            } else if (open && isCommandFenceEvent(event, attempt, last, "RECONCILE_INTERRUPTED")
                    && Boolean.TRUE.equals(event.get("beforeDispatch"))) {
                open = false;
            } else {
                return false;
            }
        }
        return last != null && last.equals(commandId);
    }

    private boolean isPreparationEvent(Map<String, Object> event) {
        if (event == null) {
            return false;
        }
        Object operation = event.get("operation");
        return "PREPARE_ADMISSION".equals(operation) || "INSPECT_SCHEMA".equals(operation)
                || "PREPARE_SNAPSHOT".equals(operation);
    }

    private void verifyIdleAttempt(ServiceUpgradeAttemptEntity attempt) {
        if (!Objects.equals(attempt.getServiceInstanceId(), attempt.getActiveServiceInstanceId())
                || hasPendingCommandForUpdate(attempt.getServiceInstanceId(), null)) {
            throw new BusinessException("尝试已失去占位或仍有在途命令，不能收口");
        }
    }

    private List<Map<String, Object>> undispatchedHistory(ServiceUpgradeAttemptEntity attempt) {
        Map<String, Object> nodes = UpgradeJson.fromJson(attempt.getNodeStateJson(), new TypeReference<>() {
        });
        List<Map<String, Object>> history = UpgradeJson.fromJson(attempt.getOperationHistoryJson(), new TypeReference<>() {
        });
        if (nodes != null && nodes.isEmpty() && history != null) {
            return history;
        }
        throw new BusinessException("节点回执存在操作记录或无法核对，保留实例占位");
    }

    private ServiceUpgradeAttemptEntity finishClosure(ServiceUpgradeAttemptEntity attempt, List<Map<String, Object>> history,
                                                      String operation, String result, String operator, String error) {
        assertExecutionLockConnectionHealthy();
        Date now = new Date();
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("operation", operation);
        event.put("result", result);
        event.put("operator", operator);
        event.put("recordedAt", now);
        event.put("previousPhase", attempt.getPhase());
        event.put("previousOperation", attempt.getLastOperation());
        event.put("previousResult", attempt.getLastResult());
        event.put("previousError", attempt.getLastError());
        if (StringUtils.isNotBlank(error)) {
            event.put("error", error);
        }
        history.add(event);

        String commandId = attempt.getCommandId();
        casUpdateExactlyOne(attempt.getUpgradeId(), attempt, update -> update
                .eq(ServiceUpgradeAttemptEntity::getActiveServiceInstanceId, attempt.getServiceInstanceId())
                .eq(ServiceUpgradeAttemptEntity::getPhase, attempt.getPhase())
                .isNull(commandId == null, ServiceUpgradeAttemptEntity::getCommandId)
                .eq(commandId != null, ServiceUpgradeAttemptEntity::getCommandId, commandId)
                .set(ServiceUpgradeAttemptEntity::getPhase, ServiceUpgradePhase.CANCELLED.name())
                .set(ServiceUpgradeAttemptEntity::getActiveServiceInstanceId, null)
                .set(ServiceUpgradeAttemptEntity::getCancelledBy, operator)
                .set(ServiceUpgradeAttemptEntity::getCancelledTime, now)
                .set(ServiceUpgradeAttemptEntity::getLastOperation, operation)
                .set(ServiceUpgradeAttemptEntity::getLastResult, result)
                .set(ServiceUpgradeAttemptEntity::getLastError, error)
                .set(ServiceUpgradeAttemptEntity::getOperationHistoryJson, UpgradeJson.toJson(history)),
                now, "收口前尝试状态或版本号已变化，拒绝释放实例占位");
        return findByUpgradeId(attempt.getUpgradeId());
    }

    private void casUpdate(String upgradeId, ServiceUpgradeAttemptEntity current,
                           Consumer<LambdaUpdateWrapper<ServiceUpgradeAttemptEntity>> changes, String failureMessage) {
        casUpdate(upgradeId, current, changes, Date::new, this::update, failureMessage);
    }

    private void casUpdatePendingDag(String upgradeId, ServiceUpgradeAttemptEntity current,
                                     Consumer<LambdaUpdateWrapper<ServiceUpgradeAttemptEntity>> changes, String failureMessage) {
        casUpdate(upgradeId, current, changes, Date::new, wrapper -> update(pendingDagWrite(wrapper)), failureMessage);
    }

    private void casUpdateExactlyOne(String upgradeId, ServiceUpgradeAttemptEntity current,
                                     Consumer<LambdaUpdateWrapper<ServiceUpgradeAttemptEntity>> changes,
                                     Date updateTime, String failureMessage) {
        casUpdate(upgradeId, current, changes, () -> updateTime,
                wrapper -> baseMapper.update(null, wrapper) == 1, failureMessage);
    }

    private void casUpdate(String upgradeId, ServiceUpgradeAttemptEntity current,
                           Consumer<LambdaUpdateWrapper<ServiceUpgradeAttemptEntity>> changes, Supplier<Date> updateTime,
                           Predicate<LambdaUpdateWrapper<ServiceUpgradeAttemptEntity>> write, String failureMessage) {
        int version = lockVersionOf(current);
        var wrapper = new LambdaUpdateWrapper<ServiceUpgradeAttemptEntity>()
                .eq(ServiceUpgradeAttemptEntity::getUpgradeId, upgradeId)
                .eq(ServiceUpgradeAttemptEntity::getLockVersion, version);
        changes.accept(wrapper);
        wrapper.set(ServiceUpgradeAttemptEntity::getLockVersion, version + 1)
                .set(ServiceUpgradeAttemptEntity::getUpdateTime, updateTime.get());
        if (!write.test(wrapper)) {
            throw new BusinessException(failureMessage);
        }
    }

    private <T> LambdaUpdateWrapper<T> pendingDagWrite(LambdaUpdateWrapper<T> update) {
        var identity = DsCommandDispatchContext.current();
        if (identity != null) {
            update.apply("EXISTS (SELECT 1 FROM t_ddh_cluster_service_command c WHERE c.command_id = {0} AND c.service_instance_id = {1} AND c.command_state IN (0,1))",
                    identity.commandId(), identity.serviceInstanceId());
        }
        return update;
    }

    private static String enrollCommandFence(ServiceUpgradeAttemptEntity attempt, String commandId) {
        if (StringUtils.isBlank(commandId)) {
            throw new BusinessException("协议登记缺少命令 ID");
        }
        List<Map<String, Object>> history = fenceHistory(attempt);
        history.add(fenceEvent(attempt, commandId, "COMMAND_FENCE_V1_REQUIRED"));
        return UpgradeJson.toJson(history);
    }

    private static Map<String, Object> fenceEvent(ServiceUpgradeAttemptEntity attempt, String commandId, String operation) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("operation", operation);
        event.put("commandId", commandId);
        event.put("upgradeId", attempt.getUpgradeId());
        event.put("clusterId", attempt.getClusterId());
        event.put("serviceInstanceId", attempt.getServiceInstanceId());
        event.put("protocolVersion", 1);
        event.put("recordedAt", new Date());
        return event;
    }

    private static List<Map<String, Object>> fenceHistory(ServiceUpgradeAttemptEntity attempt) {
        List<Map<String, Object>> history = UpgradeJson.fromJson(attempt.getOperationHistoryJson(), new TypeReference<>() {
        });
        if (history == null) {
            throw new BusinessException("命令协议登记历史缺失");
        }
        return history;
    }

    private static boolean isBeforeDispatchEvent(Map<String, Object> event, ServiceUpgradeAttemptEntity attempt, String commandId) {
        return isCommandFenceEvent(event, attempt, commandId, "COMMAND_FENCE_V1_REQUIRED")
                || isCommandFenceEvent(event, attempt, commandId, "INSTALL_SCHEMA_PREFLIGHT")
                || (isCommandFenceEvent(event, attempt, commandId, "RECONCILE_INTERRUPTED")
                        && Boolean.TRUE.equals(event.get("beforeDispatch")));
    }

    private static boolean isCommandFenceEvent(Map<String, Object> event, ServiceUpgradeAttemptEntity attempt, String commandId,
                                               String operation) {
        return event != null && operation.equals(event.get("operation"))
                && Objects.equals(event.get("protocolVersion"), 1)
                && Objects.equals(event.get("upgradeId"), attempt.getUpgradeId())
                && Objects.equals(event.get("commandId"), commandId)
                && Objects.equals(event.get("clusterId"), attempt.getClusterId())
                && Objects.equals(event.get("serviceInstanceId"), attempt.getServiceInstanceId());
    }

    private void requireExecutionLock(Integer serviceInstanceId) {
        ExecutionLock lock = executionLock.get();
        if (lock == null || !Objects.equals(lock.name(), executionLockName(serviceInstanceId))) {
            throw new ExecutionLockAcquireException("当前线程未持有服务实例执行锁");
        }
    }

    /**
     * Checks the MySQL session lock at phase boundaries. Configure MySQL {@code wait_timeout}
     * above the longest interval between checks, including time spent waiting for a Worker RPC.
     */
    private void assertExecutionLockConnectionHealthy() {
        ExecutionLock lock = executionLock.get();
        if (lock == null) {
            throw new ExecutionLockAcquireException("当前线程未持有服务实例执行锁");
        }
        try (PreparedStatement statement = lock.connection().prepareStatement("SELECT IS_USED_LOCK(?) = CONNECTION_ID()")) {
            statement.setString(1, lock.name());
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next() || result.getInt(1) != 1 || result.wasNull()) {
                    throw new ExecutionLockLostException("服务实例执行锁连接已失效");
                }
            }
        } catch (SQLException e) {
            throw new ExecutionLockLostException("无法校验服务实例执行锁会话", e);
        }
    }

    private static String executionLockName(Integer serviceInstanceId) {
        if (serviceInstanceId == null) {
            throw new BusinessException("服务实例执行锁缺少实例 ID");
        }
        return LOCK_PREFIX + serviceInstanceId;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> stringMap(Object value) {
        return value instanceof Map<?, ?> raw ? (Map<String, Object>) raw : new LinkedHashMap<>();
    }

    private record ExecutionLock(Connection connection, String name) {
    }

    private record SourceRoleIdentity(Integer id, String name, String hostname, String roleType, Integer roleGroupId) {
    }
}
