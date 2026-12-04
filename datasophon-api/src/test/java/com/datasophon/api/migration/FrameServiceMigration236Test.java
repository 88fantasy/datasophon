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

import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

class FrameServiceMigration236Test {

    @Test
    void preservesFrameServiceIdsAndAllowsOnlyDistinctVersionsAfterRepeatMigration() {
        String url = "jdbc:h2:mem:frame_service_236;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(url, "sa", ""));
        jdbc.execute("""
                CREATE TABLE t_ddh_frame_service (
                    id INT PRIMARY KEY, frame_id INT, service_name VARCHAR(32), service_version VARCHAR(32)
                )
                """);
        jdbc.execute("""
                CREATE TABLE migration_history (
                    version VARCHAR(128) PRIMARY KEY, execute_user VARCHAR(128),
                    execute_date TIMESTAMP, success TINYINT
                )
                """);
        jdbc.update("INSERT INTO migration_history VALUES ('2.3.5', 'admin', CURRENT_TIMESTAMP, 1)");
        jdbc.update("INSERT INTO t_ddh_frame_service VALUES (21, 1, 'DS', '3.4.1')");

        DatabaseMigration migration = new DatabaseMigration(jdbc);
        ReflectionTestUtils.setField(migration, "url", url);
        ReflectionTestUtils.setField(migration, "username", "sa");
        ReflectionTestUtils.setField(migration, "password", "");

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
