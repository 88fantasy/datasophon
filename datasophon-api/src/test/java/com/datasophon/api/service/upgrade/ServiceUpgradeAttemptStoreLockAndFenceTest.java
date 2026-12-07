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

package com.datasophon.api.service.upgrade;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore.ExecutionLockAcquireException;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore.ExecutionLockBusyException;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore.ExecutionLockLostException;
import com.datasophon.api.service.upgrade.impl.ServiceUpgradeAttemptStoreImpl;
import com.datasophon.dao.mapper.ClusterServiceInstanceMapper;
import com.datasophon.dao.mapper.ClusterServiceRoleInstanceMapper;
import com.datasophon.dao.mapper.FrameServiceMapper;
import com.datasophon.dao.mapper.cmd.ClusterServiceCommandMapper;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionInterceptor;

class ServiceUpgradeAttemptStoreLockAndFenceTest {

    private static final String ACQUIRE = "SELECT GET_LOCK(?, 0)";
    private static final String PROBE = "SELECT IS_USED_LOCK(?) = CONNECTION_ID()";
    private static final String RELEASE = "SELECT RELEASE_LOCK(?)";

    private final DataSource source = mock(DataSource.class);
    private final ServiceUpgradeAttemptStoreImpl store = new ServiceUpgradeAttemptStoreImpl(
            mock(ClusterServiceInstanceMapper.class), mock(ClusterServiceCommandMapper.class),
            mock(ClusterServiceRoleInstanceMapper.class), mock(FrameServiceMapper.class), source);

    @Test
    void connectionFailurePreventsActionAndReturnsItsPermit() throws Exception {
        SQLException failure = new SQLException("fixture connection limit");
        when(source.getConnection()).thenThrow(failure);
        Runnable action = mock(Runnable.class);
        for (int i = 0; i < 20; i++) {
            assertThatThrownBy(() -> store.withExecutionLock(17, () -> {
                action.run();
                return null;
            })).isExactlyInstanceOf(ExecutionLockAcquireException.class).hasCause(failure);
        }
        verify(action, never()).run();
    }

    @Test
    void busyLockPreventsActionAndClosesTheSession() throws Exception {
        Connection connection = mock(Connection.class);
        respond(connection, ACQUIRE, 0);
        when(source.getConnection()).thenReturn(connection);
        Runnable action = mock(Runnable.class);

        assertThatThrownBy(() -> store.withExecutionLock(17, () -> {
            action.run();
            return null;
        })).isInstanceOf(ExecutionLockBusyException.class);

        verify(action, never()).run();
        verify(connection, never()).prepareStatement(RELEASE);
        verify(connection).close();
    }

    @Test
    void releaseFailureIsSuppressedOnTheOriginalActionFailure() throws Exception {
        Connection connection = mock(Connection.class);
        respond(connection, ACQUIRE, 1);
        SQLException releaseFailure = new SQLException("fixture release interrupted");
        when(connection.prepareStatement(RELEASE)).thenThrow(releaseFailure);
        when(source.getConnection()).thenReturn(connection);
        AssertionError actionFailure = new AssertionError("fixture action failed");

        assertThatThrownBy(() -> store.withExecutionLock(17, () -> {
            throw actionFailure;
        })).isSameAs(actionFailure);
        assertThat(actionFailure.getSuppressed()).singleElement().satisfies(suppressed -> {
            assertThat(suppressed).isInstanceOf(ExecutionLockLostException.class).hasCause(releaseFailure);
        });
        verify(connection).close();
    }

    @Test
    void lostSessionStopsActionAndSkipsReleaseQuery() throws Exception {
        Connection connection = mock(Connection.class);
        respond(connection, ACQUIRE, 1);
        respond(connection, PROBE, 0);
        when(source.getConnection()).thenReturn(connection);

        assertThatThrownBy(() -> store.withExecutionLock(17, () -> {
            store.assertExecutionLockHeld(17);
            return null;
        })).isInstanceOf(ExecutionLockLostException.class);

        verify(connection, never()).prepareStatement(RELEASE);
        verify(connection).close();
    }

    @Test
    void nestedAcquisitionPreservesTheOriginalSessionAndAnAbsentLockBlocksWrites() throws Exception {
        Connection connection = mock(Connection.class);
        respond(connection, ACQUIRE, 1);
        respond(connection, PROBE, 1);
        respond(connection, RELEASE, 1);
        when(source.getConnection()).thenReturn(connection);

        store.withExecutionLock(17, () -> {
            assertThatThrownBy(() -> store.withExecutionLock(18, () -> null)).isInstanceOf(ExecutionLockAcquireException.class);
            store.assertExecutionLockHeld(17);
            return null;
        });

        Runnable update = mock(Runnable.class);
        assertThatThrownBy(() -> store.rollbackMetadata(update)).isInstanceOf(ExecutionLockAcquireException.class);
        verify(update, never()).run();
        verify(source).getConnection();
        verify(connection).prepareStatement(RELEASE);
    }

    @Test
    void boundsConcurrentLockSessionsAndAllowsNewActionsAfterRelease() throws Exception {
        when(source.getConnection()).thenAnswer(invocation -> {
            Connection connection = mock(Connection.class);
            respond(connection, ACQUIRE, 1);
            respond(connection, RELEASE, 1);
            return connection;
        });
        CountDownLatch active = new CountDownLatch(16);
        CountDownLatch release = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var actions = new ArrayList<Future<Boolean>>();
            try {
                for (int instanceId = 1; instanceId <= 16; instanceId++) {
                    int id = instanceId;
                    actions.add(executor.submit(() -> store.withExecutionLock(id, () -> {
                        active.countDown();
                        try {
                            return release.await(10, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new AssertionError(e);
                        }
                    })));
                }
                assertThat(active.await(5, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> store.withExecutionLock(17, () -> true)).isInstanceOf(ExecutionLockBusyException.class);
                verify(source, times(16)).getConnection();
            } finally {
                release.countDown();
            }
            for (Future<Boolean> action : actions) {
                assertThat(action.get(5, TimeUnit.SECONDS)).isTrue();
            }
        }
        assertThat(store.withExecutionLock(17, () -> true)).isTrue();
        verify(source, times(17)).getConnection();
    }

    @Test
    void instanceAndRoleSnapshotWritesRequireAnExistingTransaction() throws Exception {
        ProxyFactory factory = new ProxyFactory(store);
        factory.addAdvice(new TransactionInterceptor(
                new DataSourceTransactionManager(source), new AnnotationTransactionAttributeSource()));
        ServiceUpgradeAttemptStore proxied = (ServiceUpgradeAttemptStore) factory.getProxy();
        Transactional lockTx = ServiceUpgradeAttemptStoreImpl.class
                .getMethod("lockServiceInstance", Integer.class)
                .getAnnotation(Transactional.class);
        Transactional snapshotTx = ServiceUpgradeAttemptStoreImpl.class
                .getMethod("updateRoleSnapshot", String.class, String.class)
                .getAnnotation(Transactional.class);

        assertAll(
                () -> assertThat(lockTx).isNotNull(),
                () -> assertThat(lockTx).isNotNull().extracting(Transactional::propagation).isEqualTo(Propagation.MANDATORY),
                () -> assertThatThrownBy(() -> proxied.lockServiceInstance(17))
                        .isInstanceOf(IllegalTransactionStateException.class),
                () -> assertThat(snapshotTx).isNotNull(),
                () -> assertThat(snapshotTx).isNotNull().extracting(Transactional::propagation)
                        .isEqualTo(Propagation.MANDATORY),
                () -> assertThatThrownBy(() -> proxied.updateRoleSnapshot("upgrade-1", "{}"))
                        .isInstanceOf(IllegalTransactionStateException.class));
    }

    private static void respond(Connection connection, String sql, int value) throws SQLException {
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet rows = mock(ResultSet.class);
        when(connection.prepareStatement(sql)).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(rows);
        when(rows.next()).thenReturn(true);
        when(rows.getInt(1)).thenReturn(value);
    }
}
