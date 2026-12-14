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

package com.datasophon.worker.strategy;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

final class Ds343SchemaValidator {

    private static final String VERSION = "3.4.3";

    private Ds343SchemaValidator() {
    }

    static boolean supports(String version) {
        return VERSION.equals(version);
    }

    static boolean matches(Connection connection) throws SQLException {
        ColumnDefinition missedFirePolicy = readMissedFirePolicy(connection);
        boolean submitTimeIndexMatches = indexMatches(connection, "t_ds_task_instance", "idx_project_submit_time",
                List.of(new IndexColumn("project_code", "A"), new IndexColumn("submit_time", "D")));
        boolean startTimeIndexMatches = indexMatches(connection, "t_ds_workflow_instance", "idx_project_start_time",
                List.of(new IndexColumn("project_code", "A"), new IndexColumn("start_time", "D")));
        return missedFirePolicy != null && missedFirePolicy.matchesTarget()
                && submitTimeIndexMatches && startTimeIndexMatches;
    }

    private static ColumnDefinition readMissedFirePolicy(Connection connection) throws SQLException {
        String query = "SELECT DATA_TYPE, IS_NULLABLE, COLUMN_DEFAULT FROM information_schema.COLUMNS "
                + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND COLUMN_NAME = ?";
        try (PreparedStatement statement = connection.prepareStatement(query)) {
            statement.setString(1, "t_ds_schedules");
            statement.setString(2, "missed_fire_policy");
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    return null;
                }
                return new ColumnDefinition(resultSet.getString("DATA_TYPE"), resultSet.getString("IS_NULLABLE"),
                        resultSet.getString("COLUMN_DEFAULT"));
            }
        }
    }

    private static boolean indexMatches(Connection connection, String tableName, String indexName,
                                        List<IndexColumn> expected) throws SQLException {
        return readIndexColumns(connection, tableName, indexName).equals(expected);
    }

    private static List<IndexColumn> readIndexColumns(Connection connection, String tableName, String indexName) throws SQLException {
        String query = "SELECT COLUMN_NAME, SEQ_IN_INDEX, COLLATION, NON_UNIQUE, SUB_PART "
                + "FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE() "
                + "AND TABLE_NAME = ? AND INDEX_NAME = ? ORDER BY SEQ_IN_INDEX";
        List<IndexColumn> columns = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(query)) {
            statement.setString(1, tableName);
            statement.setString(2, indexName);
            try (ResultSet resultSet = statement.executeQuery()) {
                int expectedPosition = 1;
                while (resultSet.next()) {
                    if (resultSet.getInt("SEQ_IN_INDEX") != expectedPosition++
                            || resultSet.getInt("NON_UNIQUE") != 1 || resultSet.getObject("SUB_PART") != null) {
                        return List.of();
                    }
                    columns.add(new IndexColumn(resultSet.getString("COLUMN_NAME").toLowerCase(Locale.ROOT),
                            resultSet.getString("COLLATION")));
                }
            }
        }
        return columns;
    }

    private record IndexColumn(String name, String direction) {
    }

    private record ColumnDefinition(String dataType, String nullable, String defaultValue) {

        boolean matchesTarget() {
            return "tinyint".equalsIgnoreCase(dataType) && "NO".equalsIgnoreCase(nullable)
                    && "2".equals(defaultValue);
        }
    }
}
