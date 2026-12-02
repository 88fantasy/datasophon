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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class ServiceUpgradeMigration235Test {

    @Test
    void shouldMigrateExistingDsUpgradeAttemptLosslesslyAndIdempotently() throws Exception {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:service_upgrade_235;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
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

        jdbc.execute(Files.readString(migrations.resolve("2.3.5/V2.3.5__DDL.sql")));
        String dml = Files.readString(migrations.resolve("2.3.5/V2.3.5__DML.sql"));
        jdbc.execute(dml);
        // Re-running DML must remain idempotent.
        jdbc.execute(dml);

        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM t_ddh_service_upgrade_attempt", Integer.class);
        assertThat(count).isEqualTo(1);

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT service_name, upgrade_mode, phase, lock_version, target_program_version, accepted_by "
                        + "FROM t_ddh_service_upgrade_attempt WHERE upgrade_id = 'd3516e6849a743268283af06ecb44034'");
        assertThat(row.get("service_name")).isEqualTo("DS");
        assertThat(row.get("upgrade_mode")).isEqualTo("STATEFUL_FULL_STOP");
        assertThat(row.get("phase")).isEqualTo("SUCCEEDED");
        assertThat(((Number) row.get("lock_version")).intValue()).isEqualTo(0);
        assertThat(row.get("target_program_version")).isEqualTo("3.4.3");
        assertThat(row.get("accepted_by")).isEqualTo("admin");

        // Legacy table remains intact.
        Integer legacyCount = jdbc.queryForObject("SELECT COUNT(*) FROM t_ddh_ds_upgrade_attempt", Integer.class);
        assertThat(legacyCount).isEqualTo(1);
    }
}
