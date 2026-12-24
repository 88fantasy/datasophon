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

package com.datasophon.worker.strategy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

class DsMySqlLockSessionTest {

    @Test
    void releaseFailureKeepsTheOperationFailureAsSuppressed() throws Exception {
        Connection connection = mock(Connection.class);
        Statement identityQuery = mock(Statement.class);
        when(connection.createStatement()).thenReturn(identityQuery);
        ResultSet identity = integerRow(0);
        when(identity.getString(1)).thenReturn("test-uuid");
        when(identity.getString(2)).thenReturn("3306");
        when(identity.getString(3)).thenReturn("ds_test");
        when(identityQuery.executeQuery(anyString())).thenReturn(identity);

        PreparedStatement acquire = mock(PreparedStatement.class);
        when(connection.prepareStatement("SELECT GET_LOCK(?, ?)")).thenReturn(acquire);
        ResultSet acquired = integerRow(1);
        when(acquire.executeQuery()).thenReturn(acquired);
        SQLException releaseError = new SQLException("release failed");
        when(connection.prepareStatement("SELECT RELEASE_LOCK(?)")).thenThrow(releaseError);
        SQLException operationError = new SQLException("operation failed");
        var settings = new DsSchemaMigration.DataSourceSettings("jdbc:mysql://127.0.0.1:3306/ds_test", "", "", "");

        try (var driver = mockStatic(DriverManager.class)) {
            driver.when(() -> DriverManager.getConnection(eq(settings.url()), any(Properties.class))).thenReturn(connection);
            assertThatThrownBy(() -> new DsMySqlLockSession().withLock(settings, null, (session, fingerprint) -> {
                throw operationError;
            })).isInstanceOf(DsMySqlLockSession.LockReleaseException.class)
                    .hasCause(releaseError)
                    .satisfies(error -> assertThat(error.getSuppressed()).containsExactly(operationError));
            verify(acquire).setInt(2, 0);
        }
    }

    @Test
    void caseSensitiveCatalogIgnoresADifferentlyCasedSession() throws Exception {
        Connection connection = processList("DolphinScheduler", 0, "dolphinscheduler");

        assertThat(DsMySqlLockSession.migrationConnectionsClosed(connection, "ds_user")).isTrue();
    }

    @Test
    void caseInsensitiveCatalogTreatsTheLowercasedSessionAsStillOpen() throws Exception {
        for (int mode : List.of(1, 2)) {
            Connection connection = processList("DolphinScheduler", mode, "dolphinscheduler");

            assertThat(DsMySqlLockSession.migrationConnectionsClosed(connection, "ds_user"))
                    .as("lower_case_table_names=%s", mode)
                    .isFalse();
        }
    }

    @Test
    void expiredKeepaliveReportsALostSchemaLock() throws Exception {
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet resultSet = mock(ResultSet.class);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getLong(1)).thenReturn(5L);
        when(resultSet.getLong(2)).thenReturn(9L);
        when(resultSet.wasNull()).thenReturn(false);
        DsMySqlLockSession.bindKeepalive(connection, "ds-schema-lock");
        try {
            DsMySqlLockSession.pulseKeepalive();
            verify(connection, never()).prepareStatement(anyString());

            DsMySqlLockSession.expireKeepalive();
            assertThatThrownBy(DsMySqlLockSession::pulseKeepalive)
                    .isInstanceOf(SQLException.class)
                    .hasMessageContaining("not held");
        } finally {
            DsMySqlLockSession.clearKeepalive();
        }
    }

    private static Connection processList(String catalog, int lowerCaseTableNames, String otherDatabase) throws Exception {
        Connection connection = mock(Connection.class);
        when(connection.getCatalog()).thenReturn(catalog);
        when(connection.createStatement()).thenAnswer(invocation -> {
            Statement statement = mock(Statement.class);
            when(statement.executeQuery(anyString())).thenAnswer(query -> {
                String sql = query.getArgument(0);
                if (sql.contains("lower_case_table_names")) {
                    return integerRow(lowerCaseTableNames);
                }
                if (sql.contains("PROCESSLIST")) {
                    return processRows(otherDatabase);
                }
                throw new SQLException("unexpected SQL: " + sql);
            });
            return statement;
        });
        return connection;
    }

    private static ResultSet integerRow(int value) throws SQLException {
        ResultSet resultSet = mock(ResultSet.class);
        when(resultSet.next()).thenReturn(true, false);
        when(resultSet.getInt(1)).thenReturn(value);
        when(resultSet.wasNull()).thenReturn(false);
        return resultSet;
    }

    private static ResultSet processRows(String otherDatabase) throws SQLException {
        List<Map<String, Object>> rows = List.of(
                Map.of("lock_session", 1, "USER", "ds_user", "DB", "DolphinScheduler"),
                Map.of("lock_session", 0, "USER", "ds_user", "DB", otherDatabase));
        ResultSet resultSet = mock(ResultSet.class);
        AtomicInteger index = new AtomicInteger(-1);
        when(resultSet.next()).thenAnswer(invocation -> index.incrementAndGet() < rows.size());
        when(resultSet.getInt("lock_session")).thenAnswer(invocation -> (Integer) rows.get(index.get()).get("lock_session"));
        when(resultSet.getString(anyString())).thenAnswer(invocation -> (String) rows.get(index.get()).get(invocation.getArgument(0)));
        return resultSet;
    }
}
