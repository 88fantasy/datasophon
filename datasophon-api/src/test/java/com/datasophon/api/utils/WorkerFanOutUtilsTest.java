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

package com.datasophon.api.utils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.datasophon.api.load.Application;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.common.Constants;
import com.datasophon.common.command.FileOperateCommand;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;

import java.util.List;
import java.util.TreeSet;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper;

class WorkerFanOutUtilsTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @SuppressWarnings("unchecked")
    void refreshesOnlyAfterSuccessfulWriteEvenOnExecutorFallback(boolean full) throws Exception {
        ClusterServiceRoleInstanceService roles = mock(ClusterServiceRoleInstanceService.class);
        LambdaQueryChainWrapper<ClusterServiceRoleInstanceEntity> query = mock(LambdaQueryChainWrapper.class, RETURNS_SELF);
        when(roles.lambdaQuery()).thenReturn(query);
        when(query.eq(any(), any())).thenReturn(query);
        when(query.list()).thenReturn(List.of(node("nn1"), node("nn2")));
        WorkerCallAdapter worker = mock(WorkerCallAdapter.class);
        when(worker.operateFile(eq("nn1"), any())).thenReturn(ExecResult.success());
        when(worker.operateFile(eq("nn2"), any())).thenReturn(ExecResult.error("write failed"));
        var refresh = List.of(Constants.INSTALL_PATH + "/hadoop/bin/hdfs", "dfsadmin", "-refreshNodes");
        when(worker.executeCmd("nn1", refresh)).thenReturn(ExecResult.error("refresh failed"));

        Executor executor = task -> {
            if (full) {
                throw new RejectedExecutionException();
            }
            task.run();
        };
        var hosts = new TreeSet<>(List.of("dn1", "dn2"));
        try (var application = mockStatic(Application.class)) {
            application.when(() -> Application.getBean(WorkerCallAdapter.class)).thenReturn(worker);
            application.when(() -> Application.getBean("masterExecutor", Executor.class)).thenReturn(executor);
            WorkerFanOutUtils.hdfsEcMethond(17, roles, hosts, "whitelist", "NameNode");
        }

        var files = ArgumentCaptor.forClass(FileOperateCommand.class);
        var order = inOrder(worker);
        order.verify(worker).operateFile(eq("nn1"), files.capture());
        order.verify(worker).executeCmd("nn1", refresh);
        order.verify(worker).operateFile(eq("nn2"), files.capture());
        verifyNoMoreInteractions(worker);
        assertThat(files.getAllValues()).allSatisfy(file -> {
            assertThat(file.getPath()).isEqualTo(Constants.INSTALL_PATH + "/hadoop/etc/hadoop/whitelist");
            assertThat(file.getLines()).containsExactly("dn1", "dn2");
        });
    }

    private static ClusterServiceRoleInstanceEntity node(String hostname) {
        var role = new ClusterServiceRoleInstanceEntity();
        role.setHostname(hostname);
        return role;
    }
}
