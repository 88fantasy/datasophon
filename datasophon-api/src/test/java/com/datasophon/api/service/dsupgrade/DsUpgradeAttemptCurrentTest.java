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
import static org.mockito.Mockito.mock;

import com.datasophon.dao.mapper.ClusterServiceInstanceMapper;
import com.datasophon.dao.mapper.ClusterServiceRoleInstanceMapper;
import com.datasophon.dao.mapper.DsUpgradeAttemptMapper;
import com.datasophon.dao.mapper.FrameServiceMapper;
import com.datasophon.dao.mapper.cmd.ClusterServiceCommandMapper;

import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.List;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;

class DsUpgradeAttemptCurrentTest {
    @Test
    void selectsActiveThenLatestUpgradeWithClusterAndInstanceIsolation() throws Exception {
        JdbcDataSource db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:ds-current-" + java.util.UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        try (Connection connection = db.getConnection(); var statement = connection.createStatement()) {
            Path migrations = Path.of("src/main/resources/db/migration");
            statement.execute(Files.readString(migrations.resolve("2.3.3/V2.3.3__DDL.sql")));
            // H2 requires separate statements for MySQL's multi-column ALTER TABLE.
            String alter = Files.readString(migrations.resolve("2.3.4/V2.3.4__DDL.sql"));
            for (String column : alter.substring(alter.indexOf("ADD COLUMN")).split(",\\s*\\n")) {
                statement.execute("ALTER TABLE t_ddh_ds_upgrade_attempt " + column);
            }
            insert(connection, 1, 5, 17, null, "UPGRADE", "SUCCEEDED");
            insert(connection, 2, 5, 17, 17, "UPGRADE", "AWAITING_ACCEPTANCE");
            insert(connection, 3, 5, 17, null, "UPGRADE", "ROLLED_BACK");
            insert(connection, 4, 6, 17, null, "UPGRADE", "SUCCEEDED");
            insert(connection, 5, 5, 18, 18, "UPGRADE", "AWAITING_ACCEPTANCE");
            insert(connection, 6, 5, 17, null, "INSTALL", "SUCCEEDED");
        }
        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.setEnvironment(new Environment("test", new JdbcTransactionFactory(), db));
        configuration.addMapper(DsUpgradeAttemptMapper.class);
        var factory = new MybatisSqlSessionFactoryBuilder().build(configuration);
        try (var session = factory.openSession()) {
            DsUpgradeAttemptStore store = new DsUpgradeAttemptStore(mock(ClusterServiceInstanceMapper.class),
                    mock(ClusterServiceCommandMapper.class), mock(ClusterServiceRoleInstanceMapper.class),
                    mock(FrameServiceMapper.class), db);
            ReflectionTestUtils.setField(store, "baseMapper", session.getMapper(DsUpgradeAttemptMapper.class));
            assertThat(store.findCurrentByInstance(5, 17).getUpgradeId()).isEqualTo("attempt-2");
            var summaries = store.findCurrentSummaries(5, List.of(17, 18, 99));
            assertThat(summaries).containsOnlyKeys(17, 18);
            assertThat(summaries.get(17).getPhase()).isEqualTo("AWAITING_ACCEPTANCE");
            assertThat(summaries.get(17).getActiveServiceInstanceId()).isEqualTo(17);
            assertThat(summaries.get(17).getTargetProgramVersion()).isEqualTo("3.4.3");
            assertThat(summaries.get(17).getPreparedBy()).isNull();
            assertThat(store.findCurrentSummaries(6, List.of(17, 18)).get(17).getPhase()).isEqualTo("SUCCEEDED");
            assertThat(store.findCurrentSummaries(5, List.of())).isEmpty();
            assertThat(store.findCurrentByInstance(6, 17).getUpgradeId()).isEqualTo("attempt-4");
            assertThat(store.findCurrentByInstance(5, 18).getUpgradeId()).isEqualTo("attempt-5");
            assertThat(store.findCurrentByInstance(6, 18)).isNull();
            assertThat(store.findCurrentByInstance(5, 99)).isNull();
            try (var connection = db.getConnection(); var statement = connection.createStatement()) {
                statement.execute("UPDATE t_ddh_ds_upgrade_attempt SET active_service_instance_id=NULL WHERE id=2");
            }
            session.clearCache();
            assertThat(store.findCurrentByInstance(5, 17).getUpgradeId()).isEqualTo("attempt-3");
            assertThat(store.findCurrentSummaries(5, List.of(17)).get(17).getPhase()).isEqualTo("ROLLED_BACK");
            try (var connection = db.getConnection()) {
                insert(connection, 7, 5, 17, 17, "INSTALL", "STARTING_TARGET");
            }
            session.clearCache();
            assertThat(store.findCurrentByInstance(5, 17).getUpgradeId()).isEqualTo("attempt-7");
            assertThat(store.findCurrentSummaries(5, List.of(17)).get(17).getOperationKind()).isEqualTo("INSTALL");
        }
    }

    private static void insert(Connection connection, int id, int clusterId, int instanceId,
                               Integer activeId, String operation, String phase) throws Exception {
        String sql = "INSERT INTO t_ddh_ds_upgrade_attempt "
                + "(id,upgrade_id,cluster_id,service_instance_id,active_service_instance_id,service_name,operation_kind,"
                + "target_frame_service_id,target_program_version,target_ddl_md5,target_package_sha256,"
                + "target_install_dir,stable_link,prepared_by,prepared_time,phase,create_time,update_time) "
                + "VALUES(?,?,?,?,?,'DS',?,21,'3.4.3','ddl',?,'ds-3.4.3','ds','admin',CURRENT_TIMESTAMP,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, id);
            statement.setString(2, "attempt-" + id);
            statement.setInt(3, clusterId);
            statement.setInt(4, instanceId);
            statement.setObject(5, activeId);
            statement.setString(6, operation);
            statement.setString(7, "a".repeat(64));
            statement.setString(8, phase);
            statement.executeUpdate();
        }
    }
}
