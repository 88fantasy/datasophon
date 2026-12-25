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

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntSupplier;

import org.h2.jdbcx.JdbcDataSource;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;

/** Database and advisory lock setup for upgrade tests. */
public final class UpgradeStoreFixtures {
    static final String ACQUIRE = "SELECT GET_LOCK(?, 0)";
    static final String PROBE = "SELECT IS_USED_LOCK(?) = CONNECTION_ID()";
    static final String RELEASE = "SELECT RELEASE_LOCK(?)";

    private UpgradeStoreFixtures() {
    }

    public static void initTableInfo(String resource, Class<?>... entities) {
        var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), resource);
        for (var entity : entities) {
            TableInfoHelper.initTableInfo(assistant, entity);
        }
    }

    static JdbcDataSource database(String name) {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + name + "-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        return db;
    }

    static SqlSessionFactory sessionFactory(JdbcDataSource db, boolean springTransactions, Class<?>... mappers) {
        var cfg = new MybatisConfiguration();
        cfg.setEnvironment(new Environment("test",
                springTransactions ? new SpringManagedTransactionFactory() : new JdbcTransactionFactory(), db));
        for (var mapper : mappers) {
            cfg.addMapper(mapper);
        }
        return new MybatisSqlSessionFactoryBuilder().build(cfg);
    }

    static Connection lockConnection(AtomicBoolean held) throws SQLException {
        var connection = mock(Connection.class);
        when(connection.prepareStatement(ACQUIRE)).thenAnswer(inv -> lockResult(() -> held.compareAndSet(false, true) ? 1 : 0));
        when(connection.prepareStatement(PROBE)).thenAnswer(inv -> lockResult(() -> held.get() ? 1 : 0));
        when(connection.prepareStatement(RELEASE)).thenAnswer(inv -> lockResult(() -> held.compareAndSet(true, false) ? 1 : 0));
        return connection;
    }

    static PreparedStatement lockResult(IntSupplier result) throws SQLException {
        var statement = mock(PreparedStatement.class);
        var rows = mock(ResultSet.class);
        when(statement.executeQuery()).thenReturn(rows);
        when(rows.next()).thenReturn(true, false);
        when(rows.getInt(1)).thenAnswer(inv -> result.getAsInt());
        return statement;
    }
}
