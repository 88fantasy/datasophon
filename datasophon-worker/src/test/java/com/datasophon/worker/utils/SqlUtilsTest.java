package com.datasophon.worker.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;

import org.junit.jupiter.api.Test;

class SqlUtilsTest {

    @Test
    void executesBatchInOrderAndLeavesTheCallersConnectionOpen() throws SQLException {
        try (var connection = DriverManager.getConnection("jdbc:h2:mem:tables;MODE=MySQL")) {
            assertTrue(SqlUtils.getTableList(connection).isEmpty());
            SqlUtils.executeBatch(connection, List.of("CREATE TABLE sample(id INT PRIMARY KEY)",
                    "INSERT INTO sample VALUES (1)", "UPDATE sample SET id = 7 WHERE id = 1"));
            assertEquals(List.of("SAMPLE"), SqlUtils.getTableList(connection));
            assertThrows(SQLException.class, () -> SqlUtils.executeBatch(connection, List.of("INSERT INTO sample VALUES (7)")));
            assertFalse(connection.isClosed());
            try (var statement = connection.createStatement(); var rows = statement.executeQuery("SELECT id FROM sample")) {
                assertTrue(rows.next());
                assertEquals(7, rows.getInt(1));
                assertFalse(rows.next());
            }
        }
    }
}
