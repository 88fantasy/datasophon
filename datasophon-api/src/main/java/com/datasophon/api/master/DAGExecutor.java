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

package com.datasophon.api.master;

import com.datasophon.api.dag.DAGListener;
import com.datasophon.api.dag.NodeTask;
import com.datasophon.api.dag.RepoDAG;
import com.datasophon.api.dag.model.NodeDefinition;
import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.hook.ServiceHookDispatcher;
import com.datasophon.api.master.recovery.CommandDagRunner;
import com.datasophon.api.master.strategy.ServiceLifecycleStrategy;
import com.datasophon.api.master.strategy.ServiceRoleExecutor;
import com.datasophon.api.service.cmd.ClusterServiceCommandHostCommandService;
import com.datasophon.api.service.cmd.ClusterServiceCommandHostService;
import com.datasophon.api.service.cmd.ClusterServiceCommandService;
import com.datasophon.api.service.dag.DAGService;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore;
import com.datasophon.common.Constants;
import com.datasophon.common.command.dag.DAGExecCommand;
import com.datasophon.common.enums.HookType;
import com.datasophon.common.model.ServiceNode;
import com.datasophon.common.utils.JacksonUtils;
import com.datasophon.dao.entity.cmd.ClusterServiceCommandEntity;
import com.datasophon.dao.entity.cmd.ClusterServiceCommandHostCommandEntity;
import com.datasophon.dao.entity.cmd.ClusterServiceCommandHostEntity;
import com.datasophon.dao.enums.CommandState;

import org.apache.commons.lang3.exception.ExceptionUtils;

import java.util.Arrays;
import java.util.List;

import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 物理集群 DAG 执行器（Spring Service）。
 *
 * <p>合并原 {@code DAGExecActor}（业务逻辑）与 {@code DAGExecService}（@Async 包装），
 * 使用构造器注入代替 {@code SpringUtil.getBean()} 静态查找，便于测试和依赖追踪。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DAGExecutor {

    private final DAGService dagService;
    private final ClusterServiceCommandHostCommandService hostCommandService;
    private final ClusterServiceCommandHostService commandHostService;
    private final ClusterServiceCommandService commandService;
    private final ServiceHookDispatcher serviceHookDispatcher;
    private final List<ServiceLifecycleStrategy> serviceLifecycleStrategies;
    private final ServiceRoleExecutor serviceRoleExecutor;
    private final ServiceUpgradeAttemptStore serviceUpgradeAttemptStore;

    private final CommandDagRunner commandDagRunner;

    /** 异步执行物理集群 DAG 任务（替代原 {@code DAGExecActor.tell(cmd)}）。 */
    @Async("masterExecutor")
    public void execDAG(DAGExecCommand cmd) {
        try {
            RepoDAG dag = createMultiServiceDAG(cmd);
            // init above validates the persisted topology. A journaled graph must never enter markNodesPending.
            if (commandDagRunner.start(cmd.getDagId(), cmd.isRestart())) {
                return;
            }
            NodeTask task = nodeDef -> {
                ServiceNode serviceNode = JacksonUtils.read((String) nodeDef.getNodeConfig(), ServiceNode.class);
                List<ServiceLifecycleStrategy> matchingStrategies = serviceLifecycleStrategies.stream()
                        .filter(strategy -> strategy.supports(serviceNode)).toList();
                if (matchingStrategies.size() > 1) {
                    throw new BusinessException("多个服务级执行策略同时匹配该 DAG 节点");
                }
                if (matchingStrategies.isEmpty()) {
                    if (com.datasophon.common.enums.CommandType.UPGRADE_SERVICE.equals(serviceNode.getCommandType())
                            && serviceUpgradeAttemptStore.findByCommandId(serviceNode.getCommandId()) != null) {
                        throw new BusinessException("未找到匹配的升级执行策略，拒绝绕过升级状态机");
                    }
                    serviceRoleExecutor.execute(serviceNode);
                } else {
                    matchingStrategies.getFirst().execute(serviceNode);
                }
                return String.format("%s %s成功",
                        serviceNode.getCommandType().getCommandName(Constants.CN), serviceNode.getServiceName());
            };
            dag.exec(task, cmd.isRestart());
        } catch (Throwable e) {
            log.error("DAG execution failed for dagId={}: {}", cmd.getDagId(), e.getMessage(), e);
        }
    }

    private RepoDAG createMultiServiceDAG(DAGExecCommand cmd) {
        String dagId = cmd.getDagId();
        log.info("DAGExecutor 开始执行任务，id:{}", dagId);
        RepoDAG dag = new RepoDAG(dagService);
        dag.init(dagId, false);

        dag.registerListener(new DAGListener() {
            @Override
            public void onNodeSuccess(NodeDefinition node, String result) {
                ServiceNode serviceNode = JacksonUtils.read((String) node.getNodeConfig(), ServiceNode.class);
                if (com.datasophon.common.enums.CommandType.INSTALL_SERVICE.equals(serviceNode.getCommandType())) {
                    serviceHookDispatcher.dispatch(serviceNode, HookType.POST_INSTALL);
                }
            }

            @Override
            public void onNodeFail(NodeDefinition node, Throwable throwable) {
                boolean ignore = isExecutionLockFailure(throwable)
                        || (throwable instanceof ServiceRoleExecutor.ServiceRoleExecException
                                && throwable.getCause() == null);
                if (isExecutionLockFailure(throwable)) {
                    logLockFailureRetained(node, throwable);
                }
                if (!ignore) {
                    ServiceNode serviceNode = JacksonUtils.read((String) node.getNodeConfig(), ServiceNode.class);
                    log.info("更新{}{}的状态为{}",
                            serviceNode.getCommandType().getCommandName(Constants.CN),
                            serviceNode.getServiceName(), CommandState.FAILED);
                    updateCmdState(serviceNode, CommandState.FAILED);
                }
            }

            @Override
            public void onNodeCancel(NodeDefinition node, Throwable throwable) {
                ServiceNode serviceNode = JacksonUtils.read((String) node.getNodeConfig(), ServiceNode.class);
                log.info("更新{}{}的状态为{}",
                        serviceNode.getCommandType().getCommandName(Constants.CN),
                        serviceNode.getServiceName(), CommandState.CANCEL);
                updateCmdState(serviceNode, CommandState.CANCEL);
            }
        });
        return dag;
    }

    /** 锁失败时无法证明已派发的 Worker 调用是否退出，命令状态保持在途，交由升级面板「核对中断状态」收口。 */
    private static void logLockFailureRetained(NodeDefinition node, Throwable throwable) {
        ServiceNode serviceNode = JacksonUtils.read((String) node.getNodeConfig(), ServiceNode.class);
        log.warn("命令 {}（{}）执行锁失败，命令状态保持在途，需在升级面板执行「核对中断状态」收口: {}",
                serviceNode.getCommandId(), serviceNode.getServiceName(), throwable.getMessage());
    }

    private static boolean isExecutionLockFailure(Throwable throwable) {
        return ExceptionUtils.indexOfType(throwable,
                ServiceUpgradeAttemptStore.ExecutionLockLostException.class) >= 0;
    }

    private void updateCmdState(ServiceNode serviceNode, CommandState commandState) {
        List<String> hostCmdIds = commandHostService.lambdaQuery()
                .eq(ClusterServiceCommandHostEntity::getCommandId, serviceNode.getCommandId())
                .select(ClusterServiceCommandHostEntity::getCommandHostId).list().stream()
                .map(ClusterServiceCommandHostEntity::getCommandHostId).toList();
        if (!hostCmdIds.isEmpty()) {
            hostCommandService.lambdaUpdate()
                    .in(ClusterServiceCommandHostCommandEntity::getCommandHostId, hostCmdIds)
                    .in(ClusterServiceCommandHostCommandEntity::getCommandState, Arrays.asList(CommandState.WAIT, CommandState.RUNNING))
                    .set(ClusterServiceCommandHostCommandEntity::getCommandState, commandState).update();
        }
        commandHostService.lambdaUpdate()
                .eq(ClusterServiceCommandHostEntity::getCommandId, serviceNode.getCommandId())
                .in(ClusterServiceCommandHostEntity::getCommandState, Arrays.asList(CommandState.WAIT, CommandState.RUNNING))
                .set(ClusterServiceCommandHostEntity::getCommandState, commandState).update();
        commandService.lambdaUpdate()
                .eq(ClusterServiceCommandEntity::getCommandId, serviceNode.getCommandId())
                .in(ClusterServiceCommandEntity::getCommandState, Arrays.asList(CommandState.WAIT, CommandState.RUNNING))
                .set(ClusterServiceCommandEntity::getCommandState, commandState).update();
    }
}
