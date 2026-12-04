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

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.datasophon.api.dag.model.NodeDefinition;
import com.datasophon.api.dag.repo.SimpleDAGRepository;
import com.datasophon.api.hook.ServiceHookDispatcher;
import com.datasophon.api.master.strategy.ServiceLifecycleStrategy;
import com.datasophon.api.master.strategy.ServiceRoleExecutor;
import com.datasophon.api.service.cmd.ClusterServiceCommandHostCommandService;
import com.datasophon.api.service.cmd.ClusterServiceCommandHostService;
import com.datasophon.api.service.cmd.ClusterServiceCommandService;
import com.datasophon.api.service.dag.DAGService;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore.ExecutionLockBusyException;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore.ExecutionLockException;
import com.datasophon.common.command.dag.DAGExecCommand;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.model.ServiceNode;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.dao.entity.cmd.ClusterServiceCommandEntity;
import com.datasophon.dao.entity.cmd.ClusterServiceCommandHostCommandEntity;
import com.datasophon.dao.entity.cmd.ClusterServiceCommandHostEntity;
import com.datasophon.dao.enums.dag.NodeStatus;

import java.util.Collection;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.alibaba.fastjson2.JSON;
import com.baomidou.mybatisplus.core.toolkit.support.SFunction;
import com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper;
import com.baomidou.mybatisplus.extension.conditions.update.LambdaUpdateChainWrapper;

class DAGExecutorLifecycleRoutingTest {

    @Test
    void zeroMatchingStrategiesUseDefaultRoleExecutor() throws Exception {
        ServiceNode node = node("HIVE", "first", CommandType.START_SERVICE);
        SimpleDAGRepository repository = repository(List.of(node), List.of());
        ServiceRoleExecutor roleExecutor = mock(ServiceRoleExecutor.class);
        ServiceLifecycleStrategy strategy = strategy("DS");
        DAGExecutor executor = executor(repository, roleExecutor, List.of(strategy));

        executor.execDAG(command());

        verify(roleExecutor).execute(any(ServiceNode.class));
    }

    @Test
    void oneMatchingStrategyReceivesDagNode() throws Exception {
        ServiceNode node = node("DS", "first", CommandType.START_SERVICE);
        SimpleDAGRepository repository = repository(List.of(node), List.of());
        ServiceRoleExecutor roleExecutor = mock(ServiceRoleExecutor.class);
        ServiceLifecycleStrategy strategy = strategy("DS");
        DAGExecutor executor = executor(repository, roleExecutor, List.of(strategy));

        executor.execDAG(command());

        verify(strategy).execute(any(ServiceNode.class));
        verify(roleExecutor, never()).execute(any(ServiceNode.class));
    }

    @Test
    void multipleMatchingStrategiesFailNodeWithoutExecutingEitherStrategy() throws Exception {
        ServiceNode node = node("DS", "first", CommandType.START_SERVICE);
        SimpleDAGRepository repository = repository(List.of(node), List.of());
        ServiceRoleExecutor roleExecutor = mock(ServiceRoleExecutor.class);
        ServiceLifecycleStrategy first = strategy("DS");
        ServiceLifecycleStrategy second = strategy("DS");
        DAGExecutor executor = executor(repository, roleExecutor, List.of(first, second));

        executor.execDAG(command());

        verify(first, never()).execute(any(ServiceNode.class));
        verify(second, never()).execute(any(ServiceNode.class));
        verify(roleExecutor, never()).execute(any(ServiceNode.class));
        org.assertj.core.api.Assertions.assertThat(repository.getNodeById("0").getStatus())
                .isEqualTo(NodeStatus.FAILED);
    }

    @Test
    void failedNodeBlocksDependentLifecycleDispatch() throws Exception {
        ServiceNode first = node("HIVE", "first", CommandType.START_SERVICE);
        ServiceNode dependent = node("DS", "dependent", CommandType.START_SERVICE);
        SimpleDAGRepository repository = repository(List.of(first, dependent), List.of(new int[]{0, 1}));
        ServiceRoleExecutor roleExecutor = mock(ServiceRoleExecutor.class);
        doThrow(new ServiceRoleExecutor.ServiceRoleExecException("first node failed"))
                .when(roleExecutor).execute(any(ServiceNode.class));
        ServiceLifecycleStrategy strategy = strategy("DS");
        DAGExecutor executor = executor(repository, roleExecutor, List.of(strategy));

        executor.execDAG(command());

        verify(roleExecutor).execute(any(ServiceNode.class));
        verify(strategy, never()).execute(any(ServiceNode.class));
        org.assertj.core.api.Assertions.assertThat(repository.getNodeById("0").getStatus())
                .isEqualTo(NodeStatus.FAILED);
        org.assertj.core.api.Assertions.assertThat(repository.getNodeById("1").getStatus())
                .isEqualTo(NodeStatus.CANCEL);
    }

    @Test
    void executionLockFailureLeavesCommandLedgerForTheOwnerOrReconciliation() throws Exception {
        for (RuntimeException failure : List.of(new ExecutionLockBusyException(),
                new ServiceRoleExecutor.ServiceRoleExecException("角色操作中断", new ExecutionLockException("DS 实例执行锁已失效")))) {
            ServiceNode upgrading = node("DS", "upgrading", CommandType.UPGRADE_SERVICE);
            ServiceNode dependent = node("HIVE", "dependent", CommandType.START_SERVICE);
            SimpleDAGRepository repository = repository(List.of(upgrading, dependent), List.of(new int[]{0, 1}));
            ServiceLifecycleStrategy strategy = strategy("DS");
            doThrow(failure).when(strategy).execute(any(ServiceNode.class));
            ServiceRoleExecutor roleExecutor = mock(ServiceRoleExecutor.class);
            ClusterServiceCommandHostCommandService hostCommands = mock(ClusterServiceCommandHostCommandService.class);
            ClusterServiceCommandHostService commandHosts = mock(ClusterServiceCommandHostService.class);
            ClusterServiceCommandService commands = mock(ClusterServiceCommandService.class);
            DAGExecutor executor = new DAGExecutor(dagService(repository), hostCommands, commandHosts, commands,
                    mock(ServiceHookDispatcher.class), List.of(strategy), roleExecutor,
                    mock(ServiceUpgradeAttemptStore.class));

            executor.execDAG(command());

            verify(strategy).execute(any(ServiceNode.class));
            verifyNoInteractions(hostCommands, commandHosts, commands, roleExecutor);
        }
    }

    @Test
    void boundUpgradeWithoutMatchingStrategyFailsInsteadOfRoleExecutor() throws Exception {
        ServiceNode upgrading = node("HIVE", "cmd-upgrade", CommandType.UPGRADE_SERVICE);
        SimpleDAGRepository repository = repository(List.of(upgrading), List.of());
        ServiceRoleExecutor roleExecutor = mock(ServiceRoleExecutor.class);
        ServiceUpgradeAttemptStore attempts = mock(ServiceUpgradeAttemptStore.class);
        when(attempts.findByCommandId("cmd-upgrade")).thenReturn(new ServiceUpgradeAttemptEntity());
        DAGExecutor executor = executor(repository, roleExecutor, List.of(strategy("DS")), attempts);

        executor.execDAG(command());

        verify(roleExecutor, never()).execute(any(ServiceNode.class));
        verify(attempts, never()).findActive(any());
        org.assertj.core.api.Assertions.assertThat(repository.getNodeById("0").getStatus())
                .isEqualTo(NodeStatus.FAILED);
    }

    @Test
    void unboundUpgradeStillUsesRoleExecutor() throws Exception {
        ServiceNode upgrading = node("HIVE", "legacy-cmd", CommandType.UPGRADE_SERVICE);
        SimpleDAGRepository repository = repository(List.of(upgrading), List.of());
        ServiceRoleExecutor roleExecutor = mock(ServiceRoleExecutor.class);
        ServiceUpgradeAttemptStore attempts = mock(ServiceUpgradeAttemptStore.class);
        when(attempts.findByCommandId("legacy-cmd")).thenReturn(null);
        DAGExecutor executor = executor(repository, roleExecutor, List.of(strategy("DS")), attempts);

        executor.execDAG(command());

        verify(roleExecutor).execute(any(ServiceNode.class));
        verify(attempts, never()).findActive(any());
    }

    private static DAGExecutor executor(SimpleDAGRepository repository, ServiceRoleExecutor roleExecutor,
                                        List<ServiceLifecycleStrategy> strategies) {
        return executor(repository, roleExecutor, strategies, mock(ServiceUpgradeAttemptStore.class));
    }

    private static DAGExecutor executor(SimpleDAGRepository repository, ServiceRoleExecutor roleExecutor,
                                        List<ServiceLifecycleStrategy> strategies,
                                        ServiceUpgradeAttemptStore attempts) {
        DAGService dagService = dagService(repository);
        ClusterServiceCommandHostCommandService hostCommands = mock(ClusterServiceCommandHostCommandService.class);
        ClusterServiceCommandHostService commandHosts = mock(ClusterServiceCommandHostService.class);
        ClusterServiceCommandService commands = mock(ClusterServiceCommandService.class);
        allowCommandStateUpdates(hostCommands, commandHosts, commands);
        return new DAGExecutor(dagService, hostCommands, commandHosts, commands,
                mock(ServiceHookDispatcher.class), strategies, roleExecutor, attempts);
    }

    private static DAGService dagService(SimpleDAGRepository repository) {
        DAGService service = mock(DAGService.class);
        when(service.getNodeById(anyString())).thenAnswer(call -> repository.getNodeById(call.getArgument(0)));
        when(service.getDagById(anyString())).thenAnswer(call -> repository.getDagById(call.getArgument(0)));
        when(service.getNodesByDagId(anyString(), anyBoolean()))
                .thenAnswer(call -> repository.getNodesByDagId(call.getArgument(0), call.getArgument(1)));
        when(service.getEdgesByDagId(anyString())).thenAnswer(call -> repository.getEdgesByDagId(call.getArgument(0)));
        when(service.updateDagStatus(anyString(), any())).thenAnswer(call -> repository.updateDagStatus(
                call.getArgument(0), call.getArgument(1)));
        when(service.markNodesPending(anyString(), anyBoolean())).thenAnswer(call -> repository.markNodesPending(
                call.getArgument(0), call.getArgument(1)));
        doAnswer(call -> {
            repository.updateNode(call.getArgument(0));
            return null;
        }).when(service).updateNode(any(NodeDefinition.class));
        when(service.updateNodeStatus(anyString(), any())).thenAnswer(call -> repository.updateNodeStatus(
                call.getArgument(0), call.getArgument(1)));
        doAnswer(call -> {
            ((Runnable) call.getArgument(0)).run();
            return null;
        }).when(service).doInNewTransactional(any(Runnable.class));
        return service;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static void allowCommandStateUpdates(ClusterServiceCommandHostCommandService hostCommands,
                                                 ClusterServiceCommandHostService commandHosts,
                                                 ClusterServiceCommandService commands) {
        LambdaQueryChainWrapper<ClusterServiceCommandHostEntity> hostQuery = mock(LambdaQueryChainWrapper.class);
        when(commandHosts.lambdaQuery()).thenReturn(hostQuery);
        when(hostQuery.eq(any(), any())).thenReturn(hostQuery);
        when(hostQuery.select(any(SFunction.class))).thenReturn(hostQuery);
        when(hostQuery.list()).thenReturn(List.of());

        LambdaUpdateChainWrapper<ClusterServiceCommandHostCommandEntity> hostCommandUpdate =
                mock(LambdaUpdateChainWrapper.class);
        when(hostCommands.lambdaUpdate()).thenReturn(hostCommandUpdate);
        when(hostCommandUpdate.in(any(SFunction.class), any(Collection.class))).thenReturn(hostCommandUpdate);
        when(hostCommandUpdate.set(any(), any())).thenReturn(hostCommandUpdate);
        when(hostCommandUpdate.update()).thenReturn(true);

        LambdaUpdateChainWrapper<ClusterServiceCommandHostEntity> commandHostUpdate =
                mock(LambdaUpdateChainWrapper.class);
        when(commandHosts.lambdaUpdate()).thenReturn(commandHostUpdate);
        when(commandHostUpdate.eq(any(), any())).thenReturn(commandHostUpdate);
        when(commandHostUpdate.in(any(SFunction.class), any(Collection.class))).thenReturn(commandHostUpdate);
        when(commandHostUpdate.set(any(), any())).thenReturn(commandHostUpdate);
        when(commandHostUpdate.update()).thenReturn(true);

        LambdaUpdateChainWrapper<ClusterServiceCommandEntity> commandUpdate = mock(LambdaUpdateChainWrapper.class);
        when(commands.lambdaUpdate()).thenReturn(commandUpdate);
        when(commandUpdate.eq(any(), any())).thenReturn(commandUpdate);
        when(commandUpdate.in(any(SFunction.class), any(Collection.class))).thenReturn(commandUpdate);
        when(commandUpdate.set(any(), any())).thenReturn(commandUpdate);
        when(commandUpdate.update()).thenReturn(true);
    }

    private static SimpleDAGRepository repository(List<ServiceNode> nodes, List<int[]> edges) {
        List<Object> configs = nodes.stream().map(JSON::toJSONString).map(value -> (Object) value).toList();
        return new SimpleDAGRepository(configs, edges);
    }

    private static ServiceNode node(String serviceName, String commandId, CommandType commandType) {
        ServiceNode node = new ServiceNode();
        node.setServiceName(serviceName);
        node.setCommandId(commandId);
        node.setCommandType(commandType);
        return node;
    }

    private static ServiceLifecycleStrategy strategy(String serviceName) {
        ServiceLifecycleStrategy strategy = mock(ServiceLifecycleStrategy.class);
        when(strategy.supports(any(ServiceNode.class)))
                .thenAnswer(call -> serviceName.equals(((ServiceNode) call.getArgument(0)).getServiceName()));
        return strategy;
    }

    private static DAGExecCommand command() {
        DAGExecCommand command = new DAGExecCommand();
        command.setDagId(SimpleDAGRepository.DAG_ID);
        return command;
    }
}
