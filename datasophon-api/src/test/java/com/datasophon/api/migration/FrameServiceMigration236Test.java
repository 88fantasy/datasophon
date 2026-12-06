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

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class FrameServiceMigration236Test {

    @Test
    void resumesAfterIndexCreationAndPreservesFrameServiceIdsAndVersionUniqueness() throws Exception {
        String url = "jdbc:h2:mem:frame_service_236;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(url, "sa", ""));
        jdbc.execute("""
                CREATE TABLE t_ddh_frame_service (
                    id INT PRIMARY KEY, frame_id INT, service_name VARCHAR(32), service_version VARCHAR(32)
                )
                """);
        ServiceUpgradeMigration235Test.recordAppliedVersion(jdbc, "2.3.5");
        // The committed index survives a crash between the two ALTER statements.
        jdbc.execute("ALTER TABLE t_ddh_frame_service ADD UNIQUE KEY uk_frame_service_version (frame_id, service_name, service_version)");
        Path migrations = Path.of("src/main/resources/db/migration");
        jdbc.execute(Files.readString(migrations.resolve("2.3.3/V2.3.3__DDL.sql")));
        jdbc.execute(Files.readString(migrations.resolve("2.3.5/V2.3.5__DDL.sql")));
        jdbc.update("INSERT INTO t_ddh_frame_service VALUES (21, 1, 'DS', '3.4.1')");

        DatabaseMigration migration = ServiceUpgradeMigration235Test.migration(jdbc, url);

        migration.migration();
        assertThat(jdbc.queryForObject("SELECT meta_path FROM t_ddh_frame_service WHERE id = 21", String.class))
                .isEmpty();
        jdbc.update("UPDATE t_ddh_frame_service SET meta_path = '3.4.1' WHERE id = 21");
        migration.migration();

        assertThat(jdbc.queryForObject("SELECT meta_path FROM t_ddh_frame_service WHERE id = 21", String.class))
                .isEqualTo("3.4.1");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM migration_history WHERE version = '2.3.6' AND success = 1",
                Integer.class)).isEqualTo(1);
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO t_ddh_frame_service (id, frame_id, service_name, service_version)
                VALUES (22, 1, 'DS', '3.4.1')
                """)).isInstanceOf(DuplicateKeyException.class);
        jdbc.update("""
                INSERT INTO t_ddh_frame_service (id, frame_id, service_name, service_version, meta_path)
                VALUES (23, 1, 'DS', '3.4.3', '3.4.3')
                """);
        assertThat(jdbc.queryForList("SELECT id FROM t_ddh_frame_service ORDER BY id", Integer.class))
                .containsExactly(21, 23);
    }
}
