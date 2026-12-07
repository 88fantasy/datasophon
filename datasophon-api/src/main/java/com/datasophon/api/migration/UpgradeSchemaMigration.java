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

import static java.util.Map.entry;

import org.apache.ibatis.jdbc.ScriptRunner;

import java.io.Reader;
import java.io.StringReader;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** Verifies committed DDL before resuming the upgrade ledger and versioned metadata migrations. */
final class UpgradeSchemaMigration {

    private static final String ATTEMPT_TABLE = "t_ddh_service_upgrade_attempt";
    private static final String FRAME_TABLE = "t_ddh_frame_service";
    private static final String VERSION_INDEX = "uk_frame_service_version";
    private static final List<String> VERSION_INDEX_COLUMNS = List.of("frame_id", "service_name", "service_version");

    // Frozen structure from V2.3.5__DDL.sql, also checked after a resumed CREATE TABLE.
    private static final Map<String, Column> ATTEMPT_COLUMNS = Map.ofEntries(
            entry("id", new Column("bigint", 0, false, null, true)),
            entry("upgrade_id", new Column("varchar", 64, false, null, false)),
            entry("cluster_id", new Column("int", 0, false, null, false)),
            entry("service_instance_id", new Column("int", 0, false, null, false)),
            entry("active_service_instance_id", new Column("int", 0, true, null, false)),
            entry("service_name", new Column("varchar", 64, false, null, false)),
            entry("upgrade_mode", new Column("varchar", 32, false, null, false)),
            entry("operation_kind", new Column("varchar", 16, false, null, false)),
            entry("command_id", new Column("varchar", 64, true, null, false)),
            entry("operator_stop_command_id", new Column("varchar", 64, true, null, false)),
            entry("source_frame_service_id", new Column("int", 0, true, null, false)),
            entry("source_ddl_md5", new Column("varchar", 64, true, null, false)),
            entry("target_frame_service_id", new Column("int", 0, false, null, false)),
            entry("source_program_version", new Column("varchar", 32, true, null, false)),
            entry("source_schema_version", new Column("varchar", 32, true, null, false)),
            entry("observed_schema_version", new Column("varchar", 32, true, null, false)),
            entry("target_program_version", new Column("varchar", 32, false, null, false)),
            entry("target_ddl_md5", new Column("varchar", 64, false, null, false)),
            entry("target_package_sha256", new Column("char", 64, false, null, false)),
            entry("current_install_dir", new Column("varchar", 255, true, null, false)),
            entry("target_install_dir", new Column("varchar", 255, false, null, false)),
            entry("stable_link", new Column("varchar", 64, false, null, false)),
            entry("schema_fingerprint", new Column("varchar", 512, true, null, false)),
            entry("backup_reference", new Column("varchar", 512, true, null, false)),
            entry("backup_recoverability_confirmed", new Column("tinyint", 1, false, "0", false)),
            entry("backup_confirmed_by", new Column("varchar", 128, true, null, false)),
            entry("backup_confirmed_time", new Column("datetime", 3, true, null, false)),
            entry("drain_confirmed", new Column("tinyint", 1, false, "0", false)),
            entry("prepared_by", new Column("varchar", 128, false, null, false)),
            entry("prepared_time", new Column("datetime", 3, false, null, false)),
            entry("rollback_stop_confirmed_by", new Column("varchar", 128, true, null, false)),
            entry("rollback_stop_confirmed_time", new Column("datetime", 3, true, null, false)),
            entry("backup_restore_confirmed_by", new Column("varchar", 128, true, null, false)),
            entry("backup_restore_confirmed_time", new Column("datetime", 3, true, null, false)),
            entry("accepted_by", new Column("varchar", 128, true, null, false)),
            entry("accepted_time", new Column("datetime", 3, true, null, false)),
            entry("cancelled_by", new Column("varchar", 128, true, null, false)),
            entry("cancelled_time", new Column("datetime", 3, true, null, false)),
            entry("reconciled_by", new Column("varchar", 128, true, null, false)),
            entry("reconciled_time", new Column("datetime", 3, true, null, false)),
            entry("phase", new Column("varchar", 64, false, null, false)),
            entry("lock_version", new Column("int", 0, false, "0", false)),
            entry("last_operation", new Column("varchar", 64, true, null, false)),
            entry("last_result", new Column("varchar", 64, true, null, false)),
            entry("last_error", new Column("text", 0, true, null, false)),
            entry("last_receipt_json", new Column("longtext", 0, true, null, false)),
            entry("role_snapshot_json", new Column("longtext", 0, true, null, false)),
            entry("node_state_json", new Column("longtext", 0, true, null, false)),
            entry("node_plan_json", new Column("longtext", 0, true, null, false)),
            entry("merged_config_json", new Column("longtext", 0, true, null, false)),
            entry("operation_history_json", new Column("longtext", 0, true, null, false)),
            entry("create_time", new Column("datetime", 3, false, null, false)),
            entry("update_time", new Column("datetime", 3, false, null, false)));

    private UpgradeSchemaMigration() {
    }

    static void runDdlOrScript(String filename, Connection connection, ScriptRunner runner, Reader reader) throws SQLException {
        if ("V2.3.5__DDL.sql".equals(filename)) {
            runner.runScript(reader);
            verifyAttemptTable(connection);
        } else if ("V2.3.6__DDL.sql".equals(filename)) {
            // MySQL commits each ALTER independently, so resume only the missing changes.
            if (!hasIndex(connection, FRAME_TABLE, VERSION_INDEX, true, VERSION_INDEX_COLUMNS)) {
                runner.runScript(new StringReader("""
                        ALTER TABLE t_ddh_frame_service
                            ADD UNIQUE KEY uk_frame_service_version (frame_id, service_name, service_version);
                        """));
                requireIndex(connection, FRAME_TABLE, VERSION_INDEX, true, VERSION_INDEX_COLUMNS);
            }
            if (!hasMetaPath(connection)) {
                runner.runScript(new StringReader("""
                        ALTER TABLE t_ddh_frame_service
                            ADD COLUMN meta_path varchar(255) NOT NULL DEFAULT '' COMMENT '元数据相对版本路径，空串表示平铺根目录';
                        """));
                if (!hasMetaPath(connection)) {
                    throw new SQLException("Missing column " + FRAME_TABLE + ".meta_path after migration");
                }
            }
        } else if ("V2.3.8__DDL.sql".equals(filename)) {
            if (!hasRecoveryCommandId(connection)) {
                runner.runScript(reader);
                if (!hasRecoveryCommandId(connection)) {
                    throw new SQLException("Missing column " + ATTEMPT_TABLE + ".recovery_command_id after migration");
                }
            }
        } else {
            runner.runScript(reader);
        }
    }

    private static boolean hasRecoveryCommandId(Connection connection) throws SQLException {
        try (ResultSet columns = connection.getMetaData().getColumns(connection.getCatalog(), null, ATTEMPT_TABLE, "recovery_command_id")) {
            while (columns.next()) {
                if (ATTEMPT_TABLE.equals(columns.getString("TABLE_NAME")) && "recovery_command_id".equals(columns.getString("COLUMN_NAME"))) {
                    if (!new Column("varchar", 64, true, null, false).matches(columns)) {
                        throw incompatible(ATTEMPT_TABLE, "recovery_command_id");
                    }
                    return true;
                }
            }
            return false;
        }
    }

    private static void verifyAttemptTable(Connection connection) throws SQLException {
        Map<String, Column> expected = new LinkedHashMap<>(ATTEMPT_COLUMNS);
        try (ResultSet columns = connection.getMetaData().getColumns(connection.getCatalog(), null, ATTEMPT_TABLE, null)) {
            while (columns.next()) {
                if (!ATTEMPT_TABLE.equals(columns.getString("TABLE_NAME"))) {
                    continue;
                }
                String name = columns.getString("COLUMN_NAME");
                Column column = expected.remove(name);
                if (column == null || !column.matches(columns)) {
                    throw incompatible(ATTEMPT_TABLE, name);
                }
            }
        }
        if (!expected.isEmpty()) {
            throw new SQLException("Missing columns in " + ATTEMPT_TABLE + ": " + expected.keySet());
        }
        if ("MySQL".equals(connection.getMetaData().getDatabaseProductName())) {
            verifyMySqlStorageAndFlagTypes(connection);
        }
        List<String> primaryKey = new ArrayList<>();
        try (ResultSet keys = connection.getMetaData().getPrimaryKeys(connection.getCatalog(), null, ATTEMPT_TABLE)) {
            while (keys.next()) {
                primaryKey.add(keys.getString("COLUMN_NAME"));
            }
        }
        if (!primaryKey.equals(List.of("id"))) {
            throw incompatible(ATTEMPT_TABLE, "primary key");
        }
        requireIndex(connection, ATTEMPT_TABLE, "uk_srv_upgrade_attempt_id", true, List.of("upgrade_id"));
        requireIndex(connection, ATTEMPT_TABLE, "uk_srv_upgrade_active_instance", true, List.of("active_service_instance_id"));
        requireIndex(connection, ATTEMPT_TABLE, "idx_srv_upgrade_instance", false, List.of("service_instance_id", "create_time"));
    }

    private static void verifyMySqlStorageAndFlagTypes(Connection connection) throws SQLException {
        // Connector/J can report TINYINT(1) as BIT or BOOLEAN and cannot distinguish it from an actual BIT column.
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT COUNT(*) FROM information_schema.columns c
                JOIN information_schema.tables t ON t.table_schema = c.table_schema AND t.table_name = c.table_name
                WHERE c.table_schema = DATABASE() AND c.table_name = ? AND t.engine = 'InnoDB'
                  AND c.column_name IN ('drain_confirmed', 'backup_recoverability_confirmed') AND c.data_type = 'tinyint'
                """)) {
            query.setString(1, ATTEMPT_TABLE);
            try (ResultSet result = query.executeQuery()) {
                if (!result.next() || result.getInt(1) != 2) {
                    throw incompatible(ATTEMPT_TABLE, "engine or confirmation flag types");
                }
            }
        }
    }

    private static boolean hasMetaPath(Connection connection) throws SQLException {
        try (ResultSet columns = connection.getMetaData().getColumns(connection.getCatalog(), null, FRAME_TABLE, "meta_path")) {
            while (columns.next()) {
                if (FRAME_TABLE.equals(columns.getString("TABLE_NAME")) && "meta_path".equals(columns.getString("COLUMN_NAME"))) {
                    if (!new Column("varchar", 255, false, "", false).matches(columns)) {
                        throw incompatible(FRAME_TABLE, "meta_path");
                    }
                    return true;
                }
            }
            return false;
        }
    }

    private static void requireIndex(Connection connection, String table, String index, boolean unique, List<String> columns) throws SQLException {
        if (!hasIndex(connection, table, index, unique, columns)) {
            throw new SQLException("Missing index " + table + "." + index + " after migration");
        }
    }

    private static boolean hasIndex(Connection connection, String table, String index, boolean unique, List<String> columns) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        boolean h2 = "H2".equals(metadata.getDatabaseProductName());
        int matched = 0;
        try (ResultSet indexes = metadata.getIndexInfo(connection.getCatalog(), null, table, false, false)) {
            while (indexes.next()) {
                String name = indexes.getString("INDEX_NAME");
                if (index.equals(name) || (h2 && name != null && name.startsWith(index + "_INDEX_"))) {
                    int ordinal = indexes.getInt("ORDINAL_POSITION") - 1;
                    if (indexes.getBoolean("NON_UNIQUE") == unique || ordinal < 0 || ordinal >= columns.size()
                            || !columns.get(ordinal).equals(indexes.getString("COLUMN_NAME"))) {
                        throw incompatible(table, index);
                    }
                    matched++;
                }
            }
        }
        if (matched != 0 && matched != columns.size()) {
            throw incompatible(table, index);
        }
        return matched != 0;
    }

    private static SQLException incompatible(String table, String name) {
        return new SQLException("Incompatible definition of " + table + "." + name);
    }

    private record Column(String type, int width, boolean nullable, String defaultValue, boolean autoIncrement) {

        boolean matches(ResultSet column) throws SQLException {
            int jdbcType = column.getInt("DATA_TYPE");
            String typeName = column.getString("TYPE_NAME").toLowerCase(Locale.ROOT);
            int size = column.getInt("COLUMN_SIZE");
            String actualDefault = column.getString("COLUMN_DEF");
            if ("''".equals(actualDefault)) {
                actualDefault = "";
            } else if ("NULL".equals(actualDefault)) {
                actualDefault = null;
            }
            boolean typeMatches = switch (type) {
                case "bigint" -> jdbcType == Types.BIGINT;
                case "int" -> jdbcType == Types.INTEGER;
                case "varchar" -> jdbcType == Types.VARCHAR && size == width;
                case "char" -> jdbcType == Types.CHAR && size == width;
                case "tinyint" -> jdbcType == Types.TINYINT || jdbcType == Types.BIT || jdbcType == Types.BOOLEAN;
                // Connector/J's SHOW-based metadata only puts fractional precision in COLUMN_SIZE.
                case "datetime" -> jdbcType == Types.TIMESTAMP && ("datetime".equals(typeName)
                        ? size == 20 + width : column.getInt("DECIMAL_DIGITS") == width);
                case "text", "longtext" -> type.equals(typeName) || (jdbcType == Types.VARCHAR && size == 1_000_000_000);
                default -> throw new SQLException("Unsupported SQL type in upgrade migration: " + type);
            };
            int expectedNullability = nullable ? DatabaseMetaData.columnNullable : DatabaseMetaData.columnNoNulls;
            return typeMatches && !typeName.endsWith(" unsigned") && column.getInt("NULLABLE") == expectedNullability
                    && Objects.equals(defaultValue, actualDefault)
                    && autoIncrement == "YES".equals(column.getString("IS_AUTOINCREMENT"));
        }
    }
}
