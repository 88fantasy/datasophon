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
import java.sql.SQLException;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class ServiceUpgradeMigration238Test {

    @Test
    void replaysCommittedAlterAndPreservesRecoveryIdentity() throws Exception {
        var source = source();
        try (var connection = source.getConnection(); var statement = connection.createStatement()) {
            statement.execute(Files.readString(Path.of("src/main/resources/db/migration/2.3.5/V2.3.5__DDL.sql")));
            ScriptRunner runner = new ScriptRunner(connection);
            runner.setStopOnError(true);
            runner.setLogWriter(null);
            UpgradeSchemaMigration.runDdlOrScript("V2.3.8__DDL.sql", connection, runner, new StringReader(Files.readString(Path.of("src/main/resources/db/migration/2.3.8/V2.3.8__DDL.sql"))));
            statement.execute("ALTER TABLE t_ddh_service_upgrade_attempt ADD COLUMN fixture int DEFAULT 7");
            UpgradeSchemaMigration.runDdlOrScript("V2.3.8__DDL.sql", connection, runner, new StringReader(Files.readString(Path.of("src/main/resources/db/migration/2.3.8/V2.3.8__DDL.sql"))));
            try (var columns = connection.getMetaData().getColumns(connection.getCatalog(), null, "t_ddh_service_upgrade_attempt", "recovery_command_id")) {
                assertThat(columns.next()).isTrue();
                assertThat(columns.getInt("COLUMN_SIZE")).isEqualTo(64);
                assertThat(columns.getInt("NULLABLE")).isEqualTo(1);
            }
        }
    }

    @Test
    void rejectsIncompatibleExistingColumn() throws Exception {
        for (String definition : new String[]{"int", "varchar(64) NOT NULL", "varchar(63)", "varchar(64) DEFAULT 'unsafe'"}) {
            try (var connection = source().getConnection(); var statement = connection.createStatement()) {
                statement.execute("CREATE TABLE t_ddh_service_upgrade_attempt (operator_stop_command_id varchar(64), recovery_command_id " + definition + ")");
                ScriptRunner runner = new ScriptRunner(connection);
                runner.setStopOnError(true);
                assertThatThrownBy(() -> UpgradeSchemaMigration.runDdlOrScript("V2.3.8__DDL.sql", connection, runner,
                        new StringReader(Files.readString(Path.of("src/main/resources/db/migration/2.3.8/V2.3.8__DDL.sql")))))
                        .isInstanceOf(SQLException.class).hasMessageContaining("Incompatible definition");
            }
        }
    }

    private DriverManagerDataSource source() {
        return new DriverManagerDataSource("jdbc:h2:mem:upgrade238-" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE", "sa", "");
    }
}
