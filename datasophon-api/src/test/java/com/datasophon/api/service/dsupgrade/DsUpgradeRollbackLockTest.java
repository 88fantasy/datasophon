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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.dao.mapper.ClusterServiceInstanceMapper;
import com.datasophon.dao.mapper.cmd.ClusterServiceCommandMapper;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

class DsUpgradeRollbackLockTest {

    @Test
    void concurrentConfirmationIsRejectedUntilTheSessionLockIsReleased() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        AtomicBoolean locked = new AtomicBoolean();
        when(dataSource.getConnection()).thenAnswer(invocation -> lockConnection(locked, false));
        DsUpgradeAttemptStore store = store(dataSource);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        CompletableFuture<String> first = CompletableFuture.supplyAsync(() -> store.withRollbackExecutionLock(17, () -> {
            entered.countDown();
            try {
                assertThat(finish.await(3, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
            return "first";
        }));
        try {
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            AtomicBoolean secondRan = new AtomicBoolean();
            assertThatThrownBy(() -> store.withRollbackExecutionLock(17, () -> secondRan.getAndSet(true)))
                    .isInstanceOf(BusinessException.class).hasMessageContaining("拒绝并发确认");
            assertThat(secondRan).isFalse();
        } finally {
            finish.countDown();
        }
        assertThat(first.get(3, TimeUnit.SECONDS)).isEqualTo("first");
        assertThat(locked).isFalse();
        assertThat(store.withRollbackExecutionLock(17, () -> "retry")).isEqualTo("retry");
    }

    @Test
    void lostSessionOwnershipBlocksTheNextMetadataSideEffect() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection connection = lockConnection(new AtomicBoolean(), true);
        when(dataSource.getConnection()).thenReturn(connection);
        DsUpgradeAttemptStore store = store(dataSource);
        AtomicBoolean deletionRan = new AtomicBoolean();

        assertThatThrownBy(() -> store.withRollbackExecutionLock(17, () -> {
            store.rollbackMetadata(() -> deletionRan.set(true));
            return null;
        })).isInstanceOf(BusinessException.class).hasMessageContaining("执行锁已失效");
        assertThat(deletionRan).isFalse();
    }

    @Test
    void metadataReceiptFailureRollsBackTheDeletionTransaction() {
        PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
        TransactionStatus status = mock(TransactionStatus.class);
        when(manager.getTransaction(any())).thenReturn(status);
        ProxyFactory factory = new ProxyFactory(store(mock(DataSource.class)));
        factory.setProxyTargetClass(true);
        factory.addAdvice(new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource()));
        DsUpgradeAttemptStore proxy = (DsUpgradeAttemptStore) factory.getProxy();

        assertThatThrownBy(() -> proxy.rollbackMetadata(() -> {
            throw new BusinessException("receipt write failed");
        })).hasMessage("receipt write failed");
        verify(manager).rollback(status);
        verify(manager, never()).commit(status);
    }

    private static DsUpgradeAttemptStore store(DataSource dataSource) {
        return new DsUpgradeAttemptStore(mock(ClusterServiceInstanceMapper.class),
                mock(ClusterServiceCommandMapper.class), dataSource);
    }

    private static Connection lockConnection(AtomicBoolean locked, boolean ownershipLost) throws Exception {
        Connection connection = mock(Connection.class);
        when(connection.prepareStatement("SELECT GET_LOCK(?, 0)")).thenAnswer(invocation -> {
            PreparedStatement statement = mock(PreparedStatement.class);
            when(statement.executeQuery()).thenAnswer(call -> row(locked.compareAndSet(false, true) ? 1 : 0));
            return statement;
        });
        when(connection.prepareStatement("SELECT RELEASE_LOCK(?)")).thenAnswer(invocation -> {
            PreparedStatement statement = mock(PreparedStatement.class);
            when(statement.executeQuery()).thenAnswer(call -> row(locked.getAndSet(false) ? 1 : 0));
            return statement;
        });
        when(connection.prepareStatement("SELECT CONNECTION_ID(), IS_USED_LOCK(?)")).thenAnswer(invocation -> {
            PreparedStatement statement = mock(PreparedStatement.class);
            ResultSet result = mock(ResultSet.class);
            when(result.next()).thenReturn(true, false);
            when(result.getLong(1)).thenReturn(123L);
            when(result.getLong(2)).thenReturn(ownershipLost ? 456L : 123L);
            when(statement.executeQuery()).thenReturn(result);
            return statement;
        });
        return connection;
    }

    private static ResultSet row(int value) throws Exception {
        ResultSet result = mock(ResultSet.class);
        when(result.next()).thenReturn(true, false);
        when(result.getInt(1)).thenReturn(value);
        return result;
    }
}
