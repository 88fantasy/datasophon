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

import org.apache.ibatis.jdbc.ScriptRunner;

import java.io.BufferedReader;
import java.io.Reader;
import java.io.StringReader;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

/** Verifies committed DDL before resuming the upgrade migration. */
final class UpgradeSchemaMigration {

    private static final String FRAME_TABLE = "t_ddh_frame_service";
    private static final String ATTEMPT_TABLE = "t_ddh_service_upgrade_attempt";
    private static final String ROLE_TABLE = "t_ddh_cluster_service_role_instance";
    private static final String VERSION_INDEX = "uk_frame_service_version";
    private static final List<String> VERSION_INDEX_COLUMNS = List.of("frame_id", "service_name", "service_version");

    private UpgradeSchemaMigration() {
    }

    static void runDdlOrScript(String filename, Connection connection, ScriptRunner runner, Reader reader) throws SQLException {
        if (!"V2.3.3__DDL.sql".equals(filename) && !"V2.3.4__DDL.sql".equals(filename)) {
            runner.runScript(reader);
            return;
        }

        // Drop diagnostic SQL in line comments before splitting the migration statements.
        String sql = new BufferedReader(reader).lines()
                .filter(line -> !line.stripLeading().startsWith("--"))
                .collect(Collectors.joining("\n"));
        String[] statements = sql.strip().split(";");
        if (statements.length != 5) {
            throw new SQLException("Expected five DDL statements in " + filename);
        }

        if ("V2.3.4__DDL.sql".equals(filename)) {
            ensureRoleColumn(connection, runner, statements[0], "last_reliable_time", Types.TIMESTAMP, 3);
            ensureRoleColumn(connection, runner, statements[1], "last_probe_status", Types.VARCHAR, 16);
            ensureRoleColumn(connection, runner, statements[2], "last_probe_reason", Types.VARCHAR, 64);
            ensureRoleColumn(connection, runner, statements[3], "probe_seq", Types.BIGINT, 0);
            ensureRoleColumn(connection, runner, statements[4], "observation_seq", Types.BIGINT, 0);
            return;
        }

        runner.runScript(new StringReader(statements[0] + ";"));
        // MySQL commits each ALTER independently, so resume only the missing changes.
        ensureIndex(connection, runner, statements[1], FRAME_TABLE, VERSION_INDEX, true, VERSION_INDEX_COLUMNS);
        if (!hasMetaPath(connection)) {
            runner.runScript(new StringReader(statements[2] + ";"));
            if (!hasMetaPath(connection)) {
                throw new SQLException("Missing column " + FRAME_TABLE + ".meta_path after migration");
            }
        }
        ensureIndex(connection, runner, statements[3], ATTEMPT_TABLE, "idx_srv_upgrade_command", false, List.of("command_id"));
        ensureIndex(connection, runner, statements[4], ATTEMPT_TABLE, "idx_srv_upgrade_operator_stop", false, List.of("operator_stop_command_id"));
    }

    private static void ensureRoleColumn(Connection connection, ScriptRunner runner, String sql,
                                         String name, int type, int size) throws SQLException {
        if (!hasRoleColumn(connection, name, type, size)) {
            runner.runScript(new StringReader(sql + ";"));
            if (!hasRoleColumn(connection, name, type, size)) {
                throw new SQLException("Missing column " + ROLE_TABLE + "." + name + " after migration");
            }
        }
    }

    private static boolean hasRoleColumn(Connection connection, String name, int type, int size) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        boolean upper = metadata.storesUpperCaseIdentifiers();
        String table = upper ? ROLE_TABLE.toUpperCase(Locale.ROOT) : ROLE_TABLE;
        String column = upper ? name.toUpperCase(Locale.ROOT) : name;
        try (ResultSet columns = metadata.getColumns(connection.getCatalog(), null, table, column)) {
            while (columns.next()) {
                if (table.equals(columns.getString("TABLE_NAME")) && column.equals(columns.getString("COLUMN_NAME"))) {
                    if (columns.getInt("DATA_TYPE") != type
                            || columns.getInt("NULLABLE") != DatabaseMetaData.columnNullable
                            || columns.getString("COLUMN_DEF") != null
                            || (type == Types.TIMESTAMP && !hasTimestampPrecision(columns, size))
                            || (type == Types.VARCHAR && columns.getInt("COLUMN_SIZE") != size)) {
                        throw incompatible(ROLE_TABLE, name);
                    }
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasTimestampPrecision(ResultSet columns, int precision) throws SQLException {
        int digits = columns.getInt("DECIMAL_DIGITS");
        // Connector/J may report only the display width (yyyy-MM-dd HH:mm:ss.SSS) for DATETIME.
        return columns.wasNull() ? columns.getInt("COLUMN_SIZE") == 20 + precision : digits == precision;
    }

    private static void ensureIndex(Connection connection, ScriptRunner runner, String sql, String table,
                                    String index, boolean unique, List<String> columns) throws SQLException {
        if (!hasIndex(connection, table, index, unique, columns)) {
            runner.runScript(new StringReader(sql + ";"));
            if (!hasIndex(connection, table, index, unique, columns)) {
                throw new SQLException("Missing index " + table + "." + index + " after migration");
            }
        }
    }

    private static boolean hasMetaPath(Connection connection) throws SQLException {
        try (ResultSet columns = connection.getMetaData().getColumns(connection.getCatalog(), null, FRAME_TABLE, "meta_path")) {
            while (columns.next()) {
                if (FRAME_TABLE.equals(columns.getString("TABLE_NAME")) && "meta_path".equals(columns.getString("COLUMN_NAME"))) {
                    String defaultValue = columns.getString("COLUMN_DEF");
                    if (columns.getInt("DATA_TYPE") != Types.VARCHAR || columns.getInt("COLUMN_SIZE") != 255
                            || columns.getInt("NULLABLE") != DatabaseMetaData.columnNoNulls
                            || (!"".equals(defaultValue) && !"''".equals(defaultValue))) {
                        throw incompatible(FRAME_TABLE, "meta_path");
                    }
                    return true;
                }
            }
            return false;
        }
    }

    private static boolean hasIndex(Connection connection, String table, String index, boolean unique, List<String> columns) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        boolean h2 = "H2".equals(metadata.getDatabaseProductName());
        int matched = 0;
        try (ResultSet indexes = metadata.getIndexInfo(connection.getCatalog(), null, table, false, false)) {
            while (indexes.next()) {
                String name = indexes.getString("INDEX_NAME");
                if (index.equals(name) || (h2 && unique && name != null && name.startsWith(index + "_INDEX_"))) {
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
}
