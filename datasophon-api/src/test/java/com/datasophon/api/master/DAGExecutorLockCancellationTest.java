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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datasophon.api.dag.model.NodeDefinition;
import com.datasophon.api.dag.repo.SimpleDAGRepository;
import com.datasophon.api.hook.ServiceHookDispatcher;
import com.datasophon.api.master.recovery.CommandDagRunner;
import com.datasophon.api.master.strategy.ServiceLifecycleStrategy;
import com.datasophon.api.master.strategy.ServiceRoleExecutor;
import com.datasophon.api.service.cmd.ClusterServiceCommandHostCommandService;
import com.datasophon.api.service.cmd.ClusterServiceCommandHostService;
import com.datasophon.api.service.cmd.ClusterServiceCommandService;
import com.datasophon.api.service.dag.DAGService;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore;
import com.datasophon.common.command.dag.DAGExecCommand;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.model.ServiceNode;
import com.datasophon.common.utils.JacksonUtils;
import com.datasophon.dao.entity.cmd.ClusterServiceCommandEntity;
import com.datasophon.dao.entity.cmd.ClusterServiceCommandHostCommandEntity;
import com.datasophon.dao.entity.cmd.ClusterServiceCommandHostEntity;
import com.datasophon.dao.enums.CommandState;
import com.datasophon.dao.enums.dag.NodeStatus;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper;
import com.baomidou.mybatisplus.extension.conditions.update.LambdaUpdateChainWrapper;

class DAGExecutorLockCancellationTest {

    @Test
    void failureWithoutHostCommandsStillUpdatesMainCommandWithoutAnEmptyInClause() throws Exception {
        assertStates(new IllegalStateException("dispatch rejected"), List.of(CommandState.FAILED, CommandState.CANCEL));
    }

    @Test
    void acquireFailureFailsCurrentCommandAndCancelsUndispatchedDependents() throws Exception {
        assertStates(new ServiceUpgradeAttemptStore.ExecutionLockAcquireException("connect failed"),
                List.of(CommandState.FAILED, CommandState.CANCEL));
    }

    @Test
    void busyLockFailsCurrentCommandAndCancelsUndispatchedDependents() throws Exception {
        assertStates(new ServiceUpgradeAttemptStore.ExecutionLockBusyException(),
                List.of(CommandState.FAILED, CommandState.CANCEL));
    }

    @Test
    void lostLockRetainsCurrentCommandButCancelsUndispatchedDependents() throws Exception {
        assertStates(new ServiceRoleExecutor.ServiceRoleExecException("lost",
                new ServiceUpgradeAttemptStore.ExecutionLockLostException("session closed")),
                List.of(CommandState.CANCEL));
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static void assertStates(RuntimeException failure, List<CommandState> expected) throws Exception {
        ServiceNode upgrading = node("DS", "upgrading", CommandType.UPGRADE_SERVICE);
        ServiceNode dependent = node("HIVE", "dependent", CommandType.START_SERVICE);
        SimpleDAGRepository repository = repository(List.of(upgrading, dependent), List.of(new int[]{0, 1}));
        ServiceLifecycleStrategy strategy = strategy("DS");
        doThrow(failure).when(strategy).execute(any(ServiceNode.class));
        ServiceRoleExecutor roleExecutor = mock(ServiceRoleExecutor.class);
        ClusterServiceCommandHostCommandService hostCommands = mock(ClusterServiceCommandHostCommandService.class);
        ClusterServiceCommandHostService commandHosts = mock(ClusterServiceCommandHostService.class);
        ClusterServiceCommandService commands = mock(ClusterServiceCommandService.class);
        LambdaQueryChainWrapper<ClusterServiceCommandHostEntity> query = mock(LambdaQueryChainWrapper.class, RETURNS_SELF);
        when(commandHosts.lambdaQuery()).thenReturn(query);
        when(query.eq(any(), any())).thenReturn(query);
        when(query.select(any(com.baomidou.mybatisplus.core.toolkit.support.SFunction.class))).thenReturn(query);
        when(query.list()).thenReturn(List.of());
        LambdaUpdateChainWrapper<ClusterServiceCommandHostEntity> hostUpdate = mock(LambdaUpdateChainWrapper.class, RETURNS_SELF);
        when(commandHosts.lambdaUpdate()).thenReturn(hostUpdate);
        when(hostUpdate.eq(any(), any())).thenReturn(hostUpdate);
        when(hostUpdate.in(any(com.baomidou.mybatisplus.core.toolkit.support.SFunction.class), any(java.util.Collection.class))).thenReturn(hostUpdate);
        when(hostUpdate.set(any(), any())).thenReturn(hostUpdate);
        when(hostUpdate.update()).thenReturn(true);
        LambdaUpdateChainWrapper<ClusterServiceCommandHostCommandEntity> roleUpdate = mock(LambdaUpdateChainWrapper.class, RETURNS_SELF);
        when(hostCommands.lambdaUpdate()).thenReturn(roleUpdate);
        when(roleUpdate.in(any(com.baomidou.mybatisplus.core.toolkit.support.SFunction.class), any(java.util.Collection.class))).thenReturn(roleUpdate);
        when(roleUpdate.set(any(), any())).thenReturn(roleUpdate);
        when(roleUpdate.update()).thenReturn(true);
        LambdaUpdateChainWrapper<ClusterServiceCommandEntity> commandUpdate = mock(LambdaUpdateChainWrapper.class, RETURNS_SELF);
        when(commands.lambdaUpdate()).thenReturn(commandUpdate);
        when(commandUpdate.eq(any(), any())).thenReturn(commandUpdate);
        when(commandUpdate.in(any(com.baomidou.mybatisplus.core.toolkit.support.SFunction.class), any(java.util.Collection.class))).thenReturn(commandUpdate);
        when(commandUpdate.update()).thenReturn(true);
        java.util.ArrayList<CommandState> observed = new java.util.ArrayList<>();
        doAnswer(inv -> {
            observed.add(inv.getArgument(1));
            return commandUpdate;
        }).when(commandUpdate).set(any(), any());
        DAGExecutor executor = new DAGExecutor(dagService(repository), hostCommands, commandHosts, commands,
                mock(ServiceHookDispatcher.class), List.of(strategy), roleExecutor, mock(ServiceUpgradeAttemptStore.class), mock(CommandDagRunner.class));
        executor.execDAG(command());
        assertThat(repository.getNodeById("0").getStatus()).isEqualTo(NodeStatus.FAILED);
        assertThat(repository.getNodeById("1").getStatus()).isEqualTo(NodeStatus.CANCEL);
        assertThat(observed).containsExactlyElementsOf(expected);
        verify(roleExecutor, never()).execute(any(ServiceNode.class));
        // The missing host rows must not produce an empty IN () update.
        verify(hostCommands, never()).lambdaUpdate();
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

    private static SimpleDAGRepository repository(List<ServiceNode> nodes, List<int[]> edges) {
        List<Object> configs = nodes.stream().map(JacksonUtils::write).map(value -> (Object) value).toList();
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
