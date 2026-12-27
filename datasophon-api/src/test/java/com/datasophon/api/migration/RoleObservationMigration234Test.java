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

import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

class RoleObservationMigration234Test {

    private static final String ROLES = "t_ddh_cluster_service_role_instance";
    private final String url = "jdbc:h2:mem:roles-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
    private final JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(url, "sa", ""));

    RoleObservationMigration234Test() {
        jdbc.execute("CREATE TABLE " + ROLES + " (id INT PRIMARY KEY, service_role_state INT, update_time DATETIME)");
        jdbc.execute("CREATE TABLE migration_history (version VARCHAR(128) PRIMARY KEY, execute_user VARCHAR(128), execute_date TIMESTAMP, success TINYINT)");
        jdbc.update("INSERT INTO migration_history VALUES ('2.3.3', 'admin', CURRENT_TIMESTAMP, 1)");
    }

    @AfterEach
    void close() {
        jdbc.execute("SHUTDOWN");
    }

    private void start() {
        DatabaseMigration migration = new DatabaseMigration(jdbc);
        ReflectionTestUtils.setField(migration, "url", url);
        ReflectionTestUtils.setField(migration, "username", "sa");
        ReflectionTestUtils.setField(migration, "password", "");
        migration.migration();
        assertThat(jdbc.queryForList("SELECT version FROM migration_history WHERE success = 1 ORDER BY version", String.class))
                .containsExactly("2.3.3", "2.3.4", "2.3.5", "2.3.6");
    }

    @Test
    void emptyRoleTableCanRestartAndStillAcceptOldInserts() {
        start();
        start();
        jdbc.update("INSERT INTO " + ROLES + " (id) VALUES (1)");
        assertUnobserved();
    }

    @Test
    void existingRowsKeepTheirStateAndNeverBorrowUpdateTime() {
        jdbc.update("INSERT INTO " + ROLES + " VALUES (1, 1, '2020-01-01'), (2, 2, '2021-01-01')");
        start();
        start();
        assertThat(jdbc.queryForList("SELECT service_role_state FROM " + ROLES + " ORDER BY id", Integer.class)).containsExactly(1, 2);
        assertUnobserved();
    }

    @Test
    void resumesCommittedColumnsAndDoesNotRewriteCompletedObservations() {
        jdbc.execute("ALTER TABLE " + ROLES + " ADD COLUMN last_reliable_time DATETIME(3)");
        jdbc.update("INSERT INTO " + ROLES + " (id, service_role_state) VALUES (1, 2)");
        jdbc.update("INSERT INTO migration_history VALUES ('2.3.4', 'admin', CURRENT_TIMESTAMP, 0)");
        start();
        assertUnobserved();
        jdbc.update("UPDATE " + ROLES + " SET probe_seq=5, observation_seq=4, last_probe_status='UNKNOWN', "
                + "last_probe_reason='PROCESS_TIMEOUT', last_reliable_time='2022-01-01 00:00:00.123'");
        jdbc.update("DELETE FROM migration_history WHERE version > '2.3.4'");
        jdbc.update("UPDATE migration_history SET success=0 WHERE version='2.3.4'");
        start();
        start();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + ROLES + " WHERE probe_seq=5 AND observation_seq=4 "
                + "AND last_probe_status='UNKNOWN' AND last_probe_reason='PROCESS_TIMEOUT' "
                + "AND last_reliable_time='2022-01-01 00:00:00.123'", Integer.class)).isOne();
    }

    @Test
    void incompatibleExistingColumnFailsClosedAndCanResumeAfterRepair() {
        jdbc.execute("ALTER TABLE " + ROLES + " ADD COLUMN last_probe_reason VARCHAR(4)");
        assertThatThrownBy(this::start).hasMessageContaining("Migration break at version  2.3.4");
        assertThat(jdbc.queryForObject("SELECT success FROM migration_history WHERE version='2.3.4'", Integer.class)).isZero();
        jdbc.execute("ALTER TABLE " + ROLES + " ALTER COLUMN last_probe_reason VARCHAR(64)");
        start();
    }

    private void assertUnobserved() {
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + ROLES + " WHERE last_reliable_time IS NOT NULL "
                + "OR last_probe_status IS NOT NULL OR last_probe_reason IS NOT NULL "
                + "OR probe_seq IS NOT NULL OR observation_seq IS NOT NULL", Integer.class)).isZero();
    }
}
