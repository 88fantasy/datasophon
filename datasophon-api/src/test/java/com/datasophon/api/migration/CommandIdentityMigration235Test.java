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

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

class CommandIdentityMigration235Test {

    @TempDir
    Path resources;

    private final String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
    private final JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(url, "sa", ""));

    @AfterEach
    void close() {
        jdbc.execute("SHUTDOWN");
    }

    @Test
    void emptyDatabaseAndSecondStartup() throws Exception {
        include("2.3.5");
        include("2.3.6");
        migrateTwice();
        assertThat(history()).containsExactly("2.3.5", "2.3.6");
    }

    @Test
    void preserves233DataAcrossUpgradeAndSecondStartup() throws Exception {
        jdbc.execute("CREATE TABLE t_ddh_frame_service (id INT PRIMARY KEY, frame_id INT, service_name VARCHAR(64), service_version VARCHAR(64))");
        jdbc.update("INSERT INTO t_ddh_frame_service VALUES (1, 1, 'DS', '3.4.3')");
        include("2.3.3");
        start();
        jdbc.update("UPDATE t_ddh_frame_service SET meta_path = '3.4.3'");
        jdbc.update("""
                INSERT INTO t_ddh_service_upgrade_attempt
                  (upgrade_id, command_id, cluster_id, service_instance_id, service_name, upgrade_mode, operation_kind,
                   target_frame_service_id, target_program_version, target_ddl_md5, target_package_sha256, target_install_dir,
                   stable_link, prepared_by, prepared_time, phase, create_time, update_time)
                VALUES ('upgrade', 'owner', 5, 17, 'DS', 'STATEFUL_FULL_STOP', 'UPGRADE', 1, '3.4.3', 'ddl',
                        'sha', 'ds-3.4.3', 'ds', 'admin', CURRENT_TIMESTAMP, 'PREPARED', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """);
        assertThat(history()).containsExactly("2.3.3");
        var original = jdbc.queryForList("SELECT * FROM t_ddh_service_upgrade_attempt");

        include("2.3.5");
        include("2.3.6");
        migrateTwice();

        assertThat(history()).containsExactly("2.3.3", "2.3.5", "2.3.6");
        assertThat(jdbc.queryForList("SELECT * FROM t_ddh_service_upgrade_attempt")).isEqualTo(original);
        assertThat(jdbc.queryForObject("SELECT meta_path FROM t_ddh_frame_service", String.class)).isEqualTo("3.4.3");
    }

    private void migrateTwice() throws Exception {
        start();
        String insert = """
                INSERT INTO t_ddh_logical_command
                  (command_id, host_command_id, cluster_id, service_instance_id, service_name, service_role_name, hostname,
                   operation_type, payload_digest, latest_attempt_id, status, create_time, update_time)
                VALUES (?, 'subtask', 5, 17, 'DS', 'ApiServer', 'node', 'CONFIGURE_SERVICE_ROLE', ?, 'a',
                        'DISPATCHING', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """;
        jdbc.update(insert, "c", "a".repeat(64));
        String attempt = "INSERT INTO t_ddh_command_attempt VALUES ('a', ?, 'DISPATCHING', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)";
        jdbc.update(attempt, "c");
        start();
        assertThat(jdbc.queryForObject("""
                SELECT a.status FROM t_ddh_command_attempt a JOIN t_ddh_logical_command c ON a.command_id = c.command_id
                WHERE c.command_id = 'c' AND a.attempt_id = 'a' AND c.latest_attempt_id = a.attempt_id
                """, String.class)).isEqualTo("DISPATCHING");
        assertThatThrownBy(() -> jdbc.update(insert, "other", "a".repeat(64))).isInstanceOf(DuplicateKeyException.class);
        assertThatThrownBy(() -> jdbc.update(attempt, "c")).isInstanceOf(DuplicateKeyException.class);
        assertThatThrownBy(() -> jdbc.update(attempt.replace("'a'", "'b'"), "missing")).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jdbc.queryForList("SELECT index_name FROM information_schema.indexes", String.class))
                .contains("idx_command_target", "idx_command_owner", "idx_attempt_command", "idx_attempt_status");
    }

    private java.util.List<String> history() {
        return jdbc.queryForList("SELECT version FROM migration_history WHERE success = 1 ORDER BY version", String.class);
    }

    private void include(String version) throws Exception {
        Path ddl = Path.of("db/migration", version, "V" + version + "__DDL.sql");
        Files.createDirectories(resources.resolve(ddl).getParent());
        Files.copy(Path.of("src/main/resources").resolve(ddl), resources.resolve(ddl));
    }

    // Isolate the version set without changing user.dir, production migration discovery or parallel tickets.
    private void start() throws Exception {
        var migration = new DatabaseMigration(jdbc);
        ReflectionTestUtils.setField(migration, "url", url);
        ReflectionTestUtils.setField(migration, "username", "sa");
        ReflectionTestUtils.setField(migration, "password", "");
        Thread thread = Thread.currentThread();
        ClassLoader previous = thread.getContextClassLoader();
        try (var loader = new URLClassLoader(new URL[]{resources.toUri().toURL()}, previous) {
            @Override
            public URL getResource(String name) {
                return name.startsWith("db/migration") ? findResource(name) : super.getResource(name);
            }
        }) {
            thread.setContextClassLoader(loader);
            migration.migration();
        } finally {
            thread.setContextClassLoader(previous);
        }
    }
}
