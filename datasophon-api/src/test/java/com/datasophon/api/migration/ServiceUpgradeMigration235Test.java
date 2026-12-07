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

import org.apache.ibatis.jdbc.ScriptRunner;

import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

class ServiceUpgradeMigration235Test {

    @Test
    void acceptsAnExistingUpgradeLedgerWhenTheDdlUsesTabs() throws Exception {
        String url = "jdbc:h2:mem:service_upgrade_235_tabs;MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        DriverManagerDataSource dataSource = new DriverManagerDataSource(url, "sa", "");
        String ddl = Files.readString(Path.of("src/main/resources/db/migration/2.3.5/V2.3.5__DDL.sql"))
                .replace("    `", "\t`");

        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.execute(ddl);
            ScriptRunner runner = new ScriptRunner(connection);
            runner.setStopOnError(true);
            UpgradeSchemaMigration.runDdlOrScript("V2.3.5__DDL.sql", connection, runner, new StringReader(ddl));
            try (var rows = statement.executeQuery("SELECT COUNT(*) FROM t_ddh_service_upgrade_attempt")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).isZero();
            }
        }
    }

    @Test
    void shouldMigrateExistingDsUpgradeAttemptLosslesslyAndIdempotently() throws Exception {
        String url = "jdbc:h2:mem:service_upgrade_235;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        DriverManagerDataSource dataSource = new DriverManagerDataSource(url, "sa", "");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);

        Path migrations = Path.of("src/main/resources/db/migration");
        jdbc.execute(Files.readString(migrations.resolve("2.3.3/V2.3.3__DDL.sql")));
        String alter234 = Files.readString(migrations.resolve("2.3.4/V2.3.4__DDL.sql"));
        for (String column : alter234.substring(alter234.indexOf("ADD COLUMN")).split(",\\s*\\n")) {
            jdbc.execute("ALTER TABLE t_ddh_ds_upgrade_attempt " + column);
        }

        jdbc.update("""
                INSERT INTO t_ddh_ds_upgrade_attempt (
                    upgrade_id, cluster_id, service_instance_id, active_service_instance_id,
                    service_name, operation_kind, source_frame_service_id, target_frame_service_id,
                    source_program_version, target_program_version, target_ddl_md5, target_package_sha256,
                    current_install_dir, target_install_dir, stable_link,
                    backup_reference, backup_recoverability_confirmed, drain_confirmed,
                    prepared_by, prepared_time, accepted_by, accepted_time,
                    phase, create_time, update_time
                ) VALUES (
                    'd3516e6849a743268283af06ecb44034', 1, 29, NULL,
                    'DS', 'UPGRADE', 4, 21,
                    '3.4.1', '3.4.3', 'ddl-md5-21', '0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef',
                    'ds-3.4.1', 'ds-3.4.3', 'ds',
                    'backup-2026-11-29', 1, 1,
                    'admin', '2026-11-29 20:00:00.000', 'admin', '2026-11-29 20:39:58.000',
                    'SUCCEEDED', '2026-11-29 20:00:00.000', '2026-11-29 20:39:58.000'
                )
                """);
        // 迁移前仍在进行中的尝试：活动标记必须只留在新表，否则旧读路径会永久固定定义与实例
        jdbc.update("""
                INSERT INTO t_ddh_ds_upgrade_attempt (
                    upgrade_id, cluster_id, service_instance_id, active_service_instance_id,
                    service_name, operation_kind, source_frame_service_id, target_frame_service_id,
                    target_program_version, target_ddl_md5, target_package_sha256,
                    target_install_dir, stable_link, prepared_by, prepared_time,
                    phase, create_time, update_time
                ) VALUES (
                    'active-before-235', 1, 30, 30,
                    'DS', 'UPGRADE', 4, 21,
                    '3.4.3', 'ddl-md5-21', '0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef',
                    'ds-3.4.3', 'ds', 'admin', '2026-11-30 10:00:00.000',
                    'PREPARED', '2026-11-30 10:00:00.000', '2026-11-30 10:00:00.000'
                )
                """);

        jdbc.execute("""
                CREATE TABLE t_ddh_frame_service (
                    id INT PRIMARY KEY, frame_id INT, service_name VARCHAR(32), service_version VARCHAR(32)
                )
                """);
        // Model a crash after MySQL committed CREATE TABLE but before the copy or migration history write.
        jdbc.execute(Files.readString(migrations.resolve("2.3.5/V2.3.5__DDL.sql")));
        recordAppliedVersion(jdbc, "2.3.4");
        DatabaseMigration migration = migration(jdbc, url);
        migration.migration();
        migration.migration();
        assertThat(jdbc.queryForList("SELECT version FROM migration_history WHERE success = 1", String.class))
                .contains("2.3.5", "2.3.7", "2.3.8");

        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM t_ddh_service_upgrade_attempt", Integer.class);
        assertThat(count).isEqualTo(2);

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT service_name, upgrade_mode, phase, lock_version, target_program_version, accepted_by "
                        + "FROM t_ddh_service_upgrade_attempt WHERE upgrade_id = 'd3516e6849a743268283af06ecb44034'");
        assertThat(row.get("service_name")).isEqualTo("DS");
        assertThat(row.get("upgrade_mode")).isEqualTo("STATEFUL_FULL_STOP");
        assertThat(row.get("phase")).isEqualTo("SUCCEEDED");
        assertThat(((Number) row.get("lock_version")).intValue()).isEqualTo(0);
        assertThat(row.get("target_program_version")).isEqualTo("3.4.3");
        assertThat(row.get("accepted_by")).isEqualTo("admin");

        // Legacy rows remain, but the active marker now lives only in the generic table.
        Integer legacyCount = jdbc.queryForObject("SELECT COUNT(*) FROM t_ddh_ds_upgrade_attempt", Integer.class);
        assertThat(legacyCount).isEqualTo(2);
        Integer legacyActive = jdbc.queryForObject(
                "SELECT COUNT(*) FROM t_ddh_ds_upgrade_attempt WHERE active_service_instance_id IS NOT NULL", Integer.class);
        assertThat(legacyActive).isZero();
        Integer migratedActive = jdbc.queryForObject(
                "SELECT active_service_instance_id FROM t_ddh_service_upgrade_attempt WHERE upgrade_id = 'active-before-235'",
                Integer.class);
        assertThat(migratedActive).isEqualTo(30);
    }

    static void recordAppliedVersion(JdbcTemplate jdbc, String version) {
        jdbc.execute("""
                CREATE TABLE migration_history (
                    version VARCHAR(128) PRIMARY KEY, execute_user VARCHAR(128),
                    execute_date TIMESTAMP, success TINYINT
                )
                """);
        jdbc.update("INSERT INTO migration_history VALUES (?, 'admin', CURRENT_TIMESTAMP, 1)", version);
    }

    static DatabaseMigration migration(JdbcTemplate jdbc, String url) {
        DatabaseMigration migration = new DatabaseMigration(jdbc);
        ReflectionTestUtils.setField(migration, "url", url);
        ReflectionTestUtils.setField(migration, "username", "sa");
        ReflectionTestUtils.setField(migration, "password", "");
        return migration;
    }
}
