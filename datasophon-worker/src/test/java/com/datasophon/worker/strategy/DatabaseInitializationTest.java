package com.datasophon.worker.strategy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mockStatic;

import com.datasophon.common.utils.ExecResult;
import com.datasophon.common.utils.ShellUtils;
import com.datasophon.worker.utils.SqlUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

import org.bouncycastle.crypto.generators.OpenBSDBCrypt;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class DatabaseInitializationTest {

    @TempDir
    Path dir;

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void nacosSeedsOneAdminAndSkipsInitializedSchema(boolean withIdentity) throws Exception {
        Properties properties = nacosProperties();
        String identityKey = "nacos.core.auth.server.identity.value";
        if (!withIdentity) {
            properties.remove(identityKey);
        }
        String sql = Files.writeString(dir.resolve("schema.sql"), """
                CREATE TABLE config_info (id INT);
                CREATE TABLE users (username VARCHAR PRIMARY KEY, password VARCHAR, enabled INT);
                CREATE TABLE roles (username VARCHAR, role VARCHAR);
                """).toString();
        var strategy = new NacosMasterHandlerStrategy("NACOS", "NacosMaster");
        try (Connection connection = openNacos(properties)) {
            strategy.initializeDatabase(properties, sql);
            strategy.initializeDatabase(properties, sql);
            assertSingleSession(connection);
            try (
                    var statement = connection.createStatement();
                    var rows = statement.executeQuery("SELECT u.username, u.password, u.enabled, r.role FROM users u JOIN roles r ON u.username = r.username")) {
                assertTrue(rows.next());
                assertEquals("nacos", rows.getString(1));
                String hash = rows.getString(2);
                assertEquals(60, hash.length());
                assertTrue(hash.startsWith("$2a$10$"));
                assertTrue(OpenBSDBCrypt.checkPassword(hash, String.valueOf(properties.getProperty(identityKey)).toCharArray()));
                assertFalse(OpenBSDBCrypt.checkPassword(hash, "different".toCharArray()));
                assertEquals(1, rows.getInt(3));
                assertEquals("ROLE_ADMIN", rows.getString(4));
                assertFalse(rows.next());
            }
        }
    }

    @Test
    void nacosReleasesConnectionAfterFailedBatch() throws Exception {
        Properties properties = nacosProperties();
        String sql = Files.writeString(dir.resolve("invalid.sql"), "INSERT INTO missing VALUES (1);").toString();
        var strategy = new NacosMasterHandlerStrategy("NACOS", "NacosMaster");
        try (Connection connection = openNacos(properties)) {
            assertThrows(SQLException.class, () -> strategy.initializeDatabase(properties, sql));
            assertSingleSession(connection);
            assertTrue(SqlUtils.getTableList(connection).isEmpty());
        }
    }

    private Properties nacosProperties() {
        var properties = new Properties();
        properties.setProperty("db.url.0", "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        properties.setProperty("db.user.0", "sa");
        properties.setProperty("db.password.0", UUID.randomUUID().toString());
        properties.setProperty("nacos.core.auth.server.identity.value", UUID.randomUUID().toString());
        return properties;
    }

    private Connection openNacos(Properties properties) throws SQLException {
        return DriverManager.getConnection(properties.getProperty("db.url.0"), properties.getProperty("db.user.0"), properties.getProperty("db.password.0"));
    }

    @Test
    void hiveClosesProbeBeforeSchemaToolAndStopsIfItFails() throws Exception {
        String url = "jdbc:h2:mem:hive;MODE=MySQL";
        String password = UUID.randomUUID().toString();
        var config = hiveConfig(url, password);
        var strategy = new HiveMetaStoreHandlerStrategy("HIVE", "HiveMetaStore");
        try (
                Connection connection = DriverManager.getConnection(url, "sa", password);
                var shell = mockStatic(ShellUtils.class)) {
            shell.when(() -> ShellUtils.execShell(dir + "/bin/schematool -dbType mysql -initSchema")).thenAnswer(call -> {
                assertSingleSession(connection);
                return ExecResult.error("schema failed");
            });
            var result = strategy.initDb(dir.toString(), config.toString());
            assertFalse(result.isSuccess());
            assertEquals("schema failed", result.getExecOut());
            assertSingleSession(connection);
            SqlUtils.executeBatch(connection, List.of("CREATE TABLE VERSION (id INT)"));
            var alterFailure = strategy.initDb(dir.toString(), config.toString());
            assertFalse(alterFailure.isSuccess());
            assertTrue(alterFailure.getExecOut().contains("COLUMNS_V2"));
            assertSingleSession(connection);
            shell.verify(() -> ShellUtils.execShell(dir + "/bin/schematool -dbType mysql -initSchema"));
        }
    }

    @Test
    void hiveAltersExistingSchemaAndClosesBothConnections() throws Exception {
        String url = "jdbc:h2:mem:hiveReady;MODE=MySQL";
        String password = UUID.randomUUID().toString();
        var strategy = new HiveMetaStoreHandlerStrategy("HIVE", "HiveMetaStore");
        try (Connection connection = DriverManager.getConnection(url, "sa", password)) {
            SqlUtils.executeBatch(connection, List.of("CREATE TABLE VERSION (id INT)",
                    "CREATE TABLE COLUMNS_V2 (COMMENT VARCHAR, COLUMN_NAME VARCHAR)",
                    "CREATE TABLE TABLE_PARAMS (PARAM_VALUE VARCHAR)",
                    "CREATE TABLE PARTITION_PARAMS (PARAM_VALUE VARCHAR)",
                    "CREATE TABLE PARTITION_KEYS (PKEY_COMMENT VARCHAR)",
                    "CREATE TABLE INDEX_PARAMS (PARAM_VALUE VARCHAR)"));
            var result = strategy.initDb(dir.toString(), hiveConfig(url, password).toString());
            assertTrue(result.isSuccess());
            assertSingleSession(connection);
            try (
                    var statement = connection.createStatement();
                    var rows = statement.executeQuery("SELECT COLUMN_NAME, PARAM_VALUE FROM COLUMNS_V2 CROSS JOIN INDEX_PARAMS")) {
                assertEquals(767, rows.getMetaData().getPrecision(1));
                assertEquals(4000, rows.getMetaData().getPrecision(2));
            }
        }
    }

    private Path hiveConfig(String url, String password) throws Exception {
        return Files.writeString(dir.resolve("hive-site.xml"), """
                <configuration>
                    <property><name>javax.jdo.option.ConnectionURL</name><value>%s</value></property>
                    <property><name>javax.jdo.option.ConnectionUserName</name><value>sa</value></property>
                    <property><name>javax.jdo.option.ConnectionPassword</name><value>%s</value></property>
                </configuration>
                """.formatted(url, password));
    }

    private void assertSingleSession(Connection connection) throws SQLException {
        try (
                var statement = connection.createStatement();
                var sessions = statement.executeQuery("SELECT COUNT(*) FROM INFORMATION_SCHEMA.SESSIONS")) {
            assertTrue(sessions.next());
            assertEquals(1, sessions.getInt(1));
        }
    }
}
