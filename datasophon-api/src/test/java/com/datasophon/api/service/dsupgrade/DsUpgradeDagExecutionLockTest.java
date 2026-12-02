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
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT.  IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package com.datasophon.api.service.dsupgrade;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.ClusterInfoService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.service.ClusterServiceRoleInstanceWebuisService;
import com.datasophon.api.service.FrameServiceRoleService;
import com.datasophon.api.service.FrameServiceService;
import com.datasophon.api.service.host.ClusterHostService;
import com.datasophon.common.enums.CommandType;
import com.datasophon.dao.entity.cmd.ClusterServiceCommandEntity;
import com.datasophon.dao.enums.CommandState;
import com.datasophon.dao.mapper.ClusterServiceInstanceMapper;
import com.datasophon.dao.mapper.ClusterServiceRoleInstanceMapper;
import com.datasophon.dao.mapper.FrameServiceMapper;
import com.datasophon.dao.mapper.cmd.ClusterServiceCommandMapper;

import org.apache.ibatis.builder.MapperBuilderAssistant;

import java.util.concurrent.atomic.AtomicBoolean;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;

class DsUpgradeDagExecutionLockTest {

    @Test
    void executionHoldsTheSameSessionLockUsedByRollback() throws Exception {
        Fixture fixture = new Fixture(CommandState.RUNNING, false);
        AtomicBoolean executed = new AtomicBoolean();

        fixture.service.executeWithInstanceLock(17, "dag-command", CommandType.UPGRADE_SERVICE, () -> {
            fixture.store.assertExecutionLockHeld(17);
            assertThat(fixture.locked).isTrue();
            executed.set(true);
        });

        assertThat(executed).isTrue();
        assertThat(fixture.locked).isFalse();
    }

    @Test
    void terminalCommandCannotDispatchAgain() throws Exception {
        Fixture fixture = new Fixture(CommandState.FAILED, false);
        Runnable operation = mock(Runnable.class);

        assertThatThrownBy(() -> fixture.service.executeWithInstanceLock(17, "dag-command", CommandType.UPGRADE_SERVICE, operation))
                .isInstanceOf(BusinessException.class).hasMessageContaining("拒绝重放");

        verifyNoInteractions(operation);
        assertThat(fixture.locked).isFalse();
    }

    @Test
    void waitCommandRequiresSuccessfulCompareAndSetBeforeDispatch() throws Exception {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "dag-execution-test"),
                ClusterServiceCommandEntity.class);
        Fixture fixture = new Fixture(CommandState.WAIT, false);
        when(fixture.commands.update(isNull(), any())).thenReturn(0);
        Runnable operation = mock(Runnable.class);

        assertThatThrownBy(() -> fixture.service.executeWithInstanceLock(17, "dag-command", CommandType.UPGRADE_SERVICE, operation))
                .hasMessageContaining("命令状态已变化");

        verify(fixture.commands).update(isNull(), any());
        verifyNoInteractions(operation);
        assertThat(fixture.locked).isFalse();
    }

    @Test
    void lostSqlSessionRemainsAnUnreconciledExecutionFailure() throws Exception {
        Fixture fixture = new Fixture(CommandState.RUNNING, true);
        Runnable operation = mock(Runnable.class);

        assertThatThrownBy(() -> fixture.service.executeWithInstanceLock(17, "dag-command", CommandType.UPGRADE_SERVICE, operation))
                .isInstanceOf(DsUpgradeAttemptStore.ExecutionLockException.class).hasMessageContaining("执行锁已失效");

        verifyNoInteractions(fixture.commands, operation);
        assertThat(fixture.locked).isFalse();
    }

    private static final class Fixture {

        private final AtomicBoolean locked = new AtomicBoolean();
        private final ClusterServiceCommandMapper commands = mock(ClusterServiceCommandMapper.class);
        private final DsUpgradeAttemptStore store;
        private final DsUpgradeService service;

        private Fixture(CommandState state, boolean ownershipLost) throws Exception {
            DataSource dataSource = mock(DataSource.class);
            var connection = DsUpgradeRollbackLockTest.lockConnection(locked, ownershipLost);
            when(dataSource.getConnection()).thenReturn(connection);
            store = spy(new DsUpgradeAttemptStore(mock(ClusterServiceInstanceMapper.class), commands,
                    mock(ClusterServiceRoleInstanceMapper.class), mock(FrameServiceMapper.class), dataSource));
            doReturn(null).when(store).findActive(17);
            if (!ownershipLost) {
                ClusterServiceCommandEntity command = new ClusterServiceCommandEntity();
                command.setCommandId("dag-command");
                command.setServiceInstanceId(17);
                command.setServiceName("DS");
                command.setCommandType(CommandType.UPGRADE_SERVICE.getValue());
                command.setCommandState(state);
                when(commands.selectOne(any())).thenReturn(command);
            }
            service = new DsUpgradeService(store, mock(ClusterServiceInstanceService.class),
                    mock(ClusterServiceRoleInstanceService.class), mock(ClusterInfoService.class),
                    mock(FrameServiceService.class), mock(FrameServiceRoleService.class), mock(ClusterHostService.class),
                    mock(WorkerCallAdapter.class), mock(ClusterServiceRoleInstanceWebuisService.class));
        }
    }
}
