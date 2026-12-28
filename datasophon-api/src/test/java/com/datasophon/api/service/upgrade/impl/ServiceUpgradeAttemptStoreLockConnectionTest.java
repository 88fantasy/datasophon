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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;

import com.datasophon.dao.mapper.ClusterServiceInstanceMapper;
import com.datasophon.dao.mapper.ClusterServiceRoleInstanceMapper;
import com.datasophon.dao.mapper.FrameServiceMapper;
import com.datasophon.dao.mapper.cmd.ClusterServiceCommandMapper;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.zaxxer.hikari.HikariDataSource;

class ServiceUpgradeAttemptStoreLockConnectionTest {

    @Test
    void lockSessionsDoNotConsumeBusinessPoolSlots() throws Exception {
        try (HikariDataSource pool = new HikariDataSource()) {
            pool.setJdbcUrl("jdbc:h2:mem:lock-connection-test;MODE=MySQL");
            pool.setUsername("sa");
            pool.setPassword(UUID.randomUUID().toString());
            pool.setMaximumPoolSize(1);
            pool.setConnectionTimeout(1000);
            ServiceUpgradeAttemptStoreImpl store = store(pool);

            // 三个会话同时存活，任一锁连接占用唯一的池槽位都会导致业务借用超时。
            try (
                    Connection firstLock = store.openLockConnection();
                    Connection secondLock = store.openLockConnection();
                    Connection business = pool.getConnection()) {
                assertThat(new int[]{sessionId(firstLock), sessionId(secondLock), sessionId(business)})
                        .doesNotHaveDuplicates();
                assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isEqualTo(1);
            }
            assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();
        }
    }

    private int sessionId(Connection connection) throws SQLException {
        try (var statement = connection.createStatement(); var result = statement.executeQuery("SELECT SESSION_ID()")) {
            assertThat(result.next()).isTrue();
            return result.getInt(1);
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "30000")
    void mysqlLockUsesPrivateCopyOfDriverPropertiesWithTimeoutDefaults(String socketTimeout) throws Exception {
        try (HikariDataSource pool = new HikariDataSource(); var driver = mockStatic(DriverManager.class)) {
            String url = "jdbc:mysql://localhost/upgrade";
            pool.setJdbcUrl(url);
            if (socketTimeout != null) {
                pool.addDataSourceProperty("socketTimeout", socketTimeout);
            }
            Properties original = new Properties();
            original.putAll(pool.getDataSourceProperties());
            Properties expected = new Properties();
            expected.setProperty("socketTimeout", socketTimeout == null ? "15000" : socketTimeout);
            expected.setProperty("connectTimeout", "5000");
            expected.setProperty("tcpKeepAlive", "true");
            Connection physical = mock(Connection.class);
            driver.when(() -> DriverManager.getConnection(url, expected)).thenReturn(physical);

            try (Connection lock = store(pool).openLockConnection()) {
                assertThat(lock).isSameAs(physical);
            }
            assertThat(pool.getDataSourceProperties()).isEqualTo(original);
        }
    }

    @Test
    void missingJdbcUrlFailsWithoutBorrowingFromPool() {
        try (HikariDataSource pool = new HikariDataSource()) {
            assertThatThrownBy(() -> store(pool).openLockConnection())
                    .isInstanceOf(SQLException.class).hasMessageContaining("JDBC URL");
            assertThat(pool.getHikariPoolMXBean()).isNull();
        }
    }

    private ServiceUpgradeAttemptStoreImpl store(HikariDataSource pool) {
        return new ServiceUpgradeAttemptStoreImpl(
                mock(ClusterServiceInstanceMapper.class), mock(ClusterServiceCommandMapper.class),
                mock(ClusterServiceRoleInstanceMapper.class), mock(FrameServiceMapper.class), pool);
    }
}
