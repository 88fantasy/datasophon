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

package com.datasophon.api.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.apache.ibatis.jdbc.ScriptRunner;

import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

class ServiceUpgradeMigration233Test {

    private static final Path DDL = Path.of("src/main/resources/db/migration/2.3.3/V2.3.3__DDL.sql");

    private DriverManagerDataSource dataSource;
    private JdbcTemplate jdbc;
    private DatabaseMigration migration;

    @BeforeEach
    void createBaseline() {
        String url = "jdbc:h2:mem:upgrade233-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        dataSource = new DriverManagerDataSource(url, "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                CREATE TABLE t_ddh_frame_service (
                    id INT PRIMARY KEY, frame_id INT, service_name VARCHAR(64), service_version VARCHAR(64)
                )
                """);
        jdbc.execute("""
                CREATE TABLE migration_history (
                    version VARCHAR(128) PRIMARY KEY, execute_user VARCHAR(128),
                    execute_date TIMESTAMP, success TINYINT
                )
                """);
        jdbc.execute("CREATE TABLE t_ddh_cluster_service_role_instance (id INT PRIMARY KEY, service_role_state INT)");
        jdbc.update("INSERT INTO migration_history VALUES ('2.3.2', 'admin', CURRENT_TIMESTAMP, 1)");
        jdbc.update("INSERT INTO t_ddh_frame_service VALUES (21, 1, 'DS', '3.4.1')");

        migration = new DatabaseMigration(jdbc);
        ReflectionTestUtils.setField(migration, "url", url);
        ReflectionTestUtils.setField(migration, "username", "sa");
        ReflectionTestUtils.setField(migration, "password", "");
    }

    @Test
    void migratesFrom232AndReplaysTheCompleteDdl() throws Exception {
        migration.migration();

        assertThat(jdbc.queryForList("SELECT version FROM migration_history WHERE success = 1 ORDER BY version", String.class))
                .containsExactly("2.3.2", "2.3.3", "2.3.4", "2.3.5", "2.3.6");
        assertThat(jdbc.queryForList("""
                SELECT index_name FROM information_schema.indexes
                WHERE table_name = 't_ddh_service_upgrade_attempt'
                """, String.class))
                .anyMatch(name -> name.startsWith("uk_srv_upgrade_attempt_id_INDEX_"))
                .anyMatch(name -> name.startsWith("uk_srv_upgrade_active_instance_INDEX_"))
                .contains("idx_srv_upgrade_instance");
        jdbc.update("""
                INSERT INTO t_ddh_service_upgrade_attempt (
                    upgrade_id, cluster_id, service_instance_id, service_name, upgrade_mode, operation_kind,
                    target_frame_service_id, target_program_version, target_ddl_md5, target_package_sha256,
                    target_install_dir, stable_link, prepared_by, prepared_time, phase, create_time, update_time,
                    recovery_command_id
                ) VALUES (
                    'attempt-1', 1, 29, 'DS', 'STATEFUL_FULL_STOP', 'UPGRADE',
                    21, '3.4.3', 'ddl-md5', 'package-sha', 'ds-3.4.3', 'ds', 'admin',
                    CURRENT_TIMESTAMP, 'PREPARED', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, 'recovery-1'
                )
                """);
        assertThat(jdbc.queryForObject("SELECT meta_path FROM t_ddh_frame_service WHERE id = 21", String.class)).isEmpty();
        jdbc.update("UPDATE t_ddh_frame_service SET meta_path = '3.4.1' WHERE id = 21");

        replayDdl();

        assertThat(jdbc.queryForObject("SELECT recovery_command_id FROM t_ddh_service_upgrade_attempt WHERE upgrade_id = 'attempt-1'", String.class))
                .isEqualTo("recovery-1");
        assertThat(jdbc.queryForObject("SELECT meta_path FROM t_ddh_frame_service WHERE id = 21", String.class)).isEqualTo("3.4.1");
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO t_ddh_frame_service (id, frame_id, service_name, service_version)
                VALUES (22, 1, 'DS', '3.4.1')
                """)).isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    void commandLookupsHaveIndependentIndexesAndResumeAfterPartialCreation() throws Exception {
        migration.migration();
        assertCommandIndexes();
        jdbc.execute("DROP INDEX idx_srv_upgrade_operator_stop");
        replayDdl();
        assertCommandIndexes();
    }

    private void assertCommandIndexes() {
        assertThat(jdbc.queryForList("""
                SELECT CONCAT(index_name, '.', column_name) FROM information_schema.index_columns
                WHERE table_name = 't_ddh_service_upgrade_attempt'
                  AND index_name IN ('idx_srv_upgrade_command', 'idx_srv_upgrade_operator_stop')
                """, String.class))
                .containsExactlyInAnyOrder("idx_srv_upgrade_command.command_id", "idx_srv_upgrade_operator_stop.operator_stop_command_id");
    }

    @Test
    void rejectsIncompatibleCommandIndexOnReplay() throws Exception {
        String ddl = Files.readString(DDL);
        jdbc.execute(ddl.substring(0, ddl.indexOf(';')));
        jdbc.execute("CREATE INDEX idx_srv_upgrade_command ON t_ddh_service_upgrade_attempt (service_instance_id)");

        assertThatThrownBy(this::replayDdl).isInstanceOf(SQLException.class)
                .hasMessageContaining("Incompatible definition of t_ddh_service_upgrade_attempt.idx_srv_upgrade_command");
    }

    @Test
    void resumesAfterTheTableAndUniqueIndexWereCommitted() throws Exception {
        String ddl = Files.readString(DDL);
        try (var connection = dataSource.getConnection()) {
            var runner = runner(connection);
            // Simulate an interruption just before the third DDL statement.
            runner.runScript(new StringReader(ddl.substring(0, ddl.lastIndexOf("ALTER TABLE"))));
        }

        migration.migration();

        assertThat(jdbc.queryForObject("SELECT meta_path FROM t_ddh_frame_service WHERE id = 21", String.class)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT success FROM migration_history WHERE version = '2.3.3'", Integer.class)).isEqualTo(1);
    }

    @Test
    void rejectsDuplicateFrameServiceVersionsWithoutRemovingRows() {
        jdbc.update("INSERT INTO t_ddh_frame_service VALUES (22, 1, 'DS', '3.4.1')");

        assertThatThrownBy(migration::migration).hasMessageContaining("Migration break at version  2.3.3");

        assertThat(jdbc.queryForList("SELECT id FROM t_ddh_frame_service ORDER BY id", Integer.class)).containsExactly(21, 22);
        assertThat(jdbc.queryForObject("SELECT success FROM migration_history WHERE version = '2.3.3'", Integer.class)).isZero();
    }

    @Test
    void rejectsAnIncompatibleMetaPath() {
        jdbc.execute("ALTER TABLE t_ddh_frame_service ADD COLUMN meta_path INT");

        assertThatThrownBy(this::replayDdl).isInstanceOf(SQLException.class)
                .hasMessageContaining("Incompatible definition of t_ddh_frame_service.meta_path");
    }

    @Test
    void rejectsANonUniqueIndexWithTheExpectedName() {
        jdbc.execute("CREATE INDEX uk_frame_service_version ON t_ddh_frame_service (frame_id, service_name, service_version)");

        assertThatThrownBy(this::replayDdl).isInstanceOf(SQLException.class)
                .hasMessageContaining("Incompatible definition of t_ddh_frame_service.uk_frame_service_version");
    }

    private void replayDdl() throws Exception {
        try (var connection = dataSource.getConnection(); var reader = Files.newBufferedReader(DDL)) {
            UpgradeSchemaMigration.runDdlOrScript(DDL.getFileName().toString(), connection, runner(connection), reader);
        }
    }

    private static ScriptRunner runner(Connection connection) {
        ScriptRunner runner = new ScriptRunner(connection);
        runner.setStopOnError(true);
        runner.setLogWriter(null);
        return runner;
    }
}
