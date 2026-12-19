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

import com.datasophon.common.utils.SemanticVersionUtils;
import com.datasophon.common.utils.Sha256Utils;
import com.datasophon.grpc.api.ServiceUpgradeReply;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** Manages MySQL session advisory locks, database fingerprinting, and schema inspection. */
final class DsMySqlLockSession implements DsSchemaMigration.DatabaseAccess {

    // Only overlapping role startup checks may wait. Schema mutations must still fail fast.
    private static final int STARTUP_LOCK_WAIT_SECONDS = 3;
    private static final String LOCK_NAME_PREFIX = "ds-schema:";

    static final long KEEPALIVE_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(15);

    private static final ThreadLocal<Keepalive> KEEPALIVE = new ThreadLocal<>();

    @Override
    public ServiceUpgradeReply withLock(DsSchemaMigration.DataSourceSettings settings, String expectedFingerprint,
                                        DsSchemaMigration.DatabaseOperation operation) throws Exception {
        return withLock(settings, expectedFingerprint, 0, operation);
    }

    @Override
    public ServiceUpgradeReply withStartupLock(DsSchemaMigration.DataSourceSettings settings,
                                               DsSchemaMigration.DatabaseOperation operation) throws Exception {
        return withLock(settings, null, STARTUP_LOCK_WAIT_SECONDS, operation);
    }

    private ServiceUpgradeReply withLock(DsSchemaMigration.DataSourceSettings settings, String expectedFingerprint,
                                         int waitSeconds, DsSchemaMigration.DatabaseOperation operation) throws Exception {
        try (Connection connection = openConnection(settings)) {
            String fingerprint = readFingerprint(connection);
            if (expectedFingerprint != null && !expectedFingerprint.isBlank()
                    && !expectedFingerprint.equalsIgnoreCase(fingerprint)) {
                throw new FingerprintMismatchException(fingerprint);
            }
            String lockName = lockName(fingerprint);
            if (!acquireLock(connection, lockName, waitSeconds)) {
                throw new LockUnavailableException(fingerprint);
            }
            Keepalive keepalive = new Keepalive(connection, lockName);
            KEEPALIVE.set(keepalive);
            ServiceUpgradeReply result = null;
            Exception operationFailure = null;
            try {
                result = operation.execute(connection, fingerprint);
                if (keepalive.lost.get()) {
                    throw new LockUnavailableException(fingerprint);
                }
            } catch (Exception e) {
                operationFailure = e;
            } finally {
                KEEPALIVE.remove();
            }
            try {
                releaseLock(connection, lockName);
            } catch (Exception e) {
                LockReleaseException releaseFailure = new LockReleaseException(fingerprint, e);
                if (operationFailure != null) {
                    releaseFailure.addSuppressed(operationFailure);
                }
                throw releaseFailure;
            }
            if (operationFailure != null) {
                throw operationFailure;
            }
            return result;
        }
    }

    static String lockName(String fingerprint) {
        int digestLength = 64 - LOCK_NAME_PREFIX.length();
        return LOCK_NAME_PREFIX + fingerprint.substring(0, digestLength);
    }

    static void bindKeepalive(Connection connection, String lockName) {
        KEEPALIVE.set(new Keepalive(connection, lockName));
    }

    static void clearKeepalive() {
        KEEPALIVE.remove();
    }

    static void expireKeepalive() {
        Keepalive keepalive = KEEPALIVE.get();
        if (keepalive != null) {
            keepalive.lastPulse.set(System.nanoTime() - KEEPALIVE_INTERVAL_NANOS);
        }
    }

    /** Same-thread pulse used by the schema script poll loop. Never call this from another thread. */
    static void pulseKeepalive() throws SQLException {
        Keepalive keepalive = KEEPALIVE.get();
        if (keepalive == null) {
            return;
        }
        long now = System.nanoTime();
        if (now - keepalive.lastPulse.get() < KEEPALIVE_INTERVAL_NANOS) {
            return;
        }
        keepalive.lastPulse.set(now);
        try {
            requireLockHeld(keepalive.connection, keepalive.lockName);
        } catch (SQLException e) {
            keepalive.lost.set(true);
            throw e;
        }
    }

    static void requireLockHeld(Connection connection, String lockName) throws SQLException {
        String query = "SELECT CONNECTION_ID(), IS_USED_LOCK(?)";
        try (PreparedStatement statement = connection.prepareStatement(query)) {
            statement.setString(1, lockName);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    throw new SQLException("DolphinScheduler schema lock ownership is unavailable");
                }
                long connectionId = resultSet.getLong(1);
                long lockOwner = resultSet.getLong(2);
                if (resultSet.wasNull() || connectionId != lockOwner) {
                    throw new SQLException("DolphinScheduler schema lock is not held by this JDBC session");
                }
            }
        }
    }

    static boolean migrationConnectionsClosed(Connection connection, String username) throws SQLException {
        // The official script uses the same login. MySQL exposes its own account's sessions without PROCESS.
        int lowerCaseTableNames = readLowerCaseTableNames(connection);
        String catalog = normalizeCatalog(connection.getCatalog(), lowerCaseTableNames);
        try (
                Statement statement = connection.createStatement();
                ResultSet result = statement.executeQuery("SELECT ID = CONNECTION_ID() AS lock_session, USER, DB "
                        + "FROM information_schema.PROCESSLIST")) {
            boolean lockSessionVisible = false;
            while (result.next()) {
                String database = normalizeCatalog(result.getString("DB"), lowerCaseTableNames);
                if (result.getInt("lock_session") == 1) {
                    lockSessionVisible = username.equals(result.getString("USER")) && catalog != null
                            && catalog.equals(database);
                } else if (username.equals(result.getString("USER")) && (database == null || database.equals(catalog))) {
                    return false;
                }
            }
            return lockSessionVisible;
        }
    }

    static SchemaSnapshot inspectSupportedDatabase(Connection connection) throws SQLException {
        SchemaSnapshot snapshot = inspectDatabase(connection);
        if (!snapshot.known() || snapshot.empty()) {
            return snapshot;
        }
        if (DsLegacySchemaValidator.supports(snapshot.version())) {
            return DsLegacySchemaValidator.matches(connection) ? snapshot
                    : SchemaSnapshot.unknown("DolphinScheduler " + snapshot.version()
                            + " schema is partial or contains 3.4.3 migration markers");
        }
        if (Ds343SchemaValidator.supports(snapshot.version())) {
            return Ds343SchemaValidator.matches(connection) ? snapshot
                    : SchemaSnapshot.unknown("DolphinScheduler 3.4.3 schema does not match the expected column and index structure");
        }
        return SchemaSnapshot.unknown("DolphinScheduler schema version " + snapshot.version()
                + " has no supported structure validator");
    }

    static Set<String> readTableNames(Connection connection) throws SQLException {
        Set<String> names = new HashSet<>();
        try (
                Statement statement = connection.createStatement();
                ResultSet resultSet = statement.executeQuery("SHOW TABLES")) {
            while (resultSet.next()) {
                names.add(resultSet.getString(1).toLowerCase(Locale.ROOT));
            }
        }
        return names;
    }

    static String lockSafeJdbcUrl(String url) {
        String prefix = "jdbc:mysql://";
        if (url == null || !url.startsWith(prefix)) {
            throw new IllegalArgumentException("DolphinScheduler JDBC URL must use one MySQL endpoint");
        }
        int queryStart = url.indexOf('?');
        String endpoint = queryStart < 0 ? url : url.substring(0, queryStart);
        int pathStart = endpoint.indexOf('/', prefix.length());
        if (pathStart < 0) {
            throw new IllegalArgumentException("DolphinScheduler JDBC URL has no database name");
        }
        String authority = endpoint.substring(prefix.length(), pathStart);
        if (authority.isBlank() || authority.contains(",") || authority.contains("@")
                || authority.toLowerCase(Locale.ROOT).contains("address=")) {
            throw new IllegalArgumentException("DolphinScheduler JDBC URL must use one MySQL endpoint");
        }
        List<String> parameters = new ArrayList<>();
        boolean hasAutoReconnect = false;
        boolean hasPoolReconnect = false;
        if (queryStart >= 0) {
            for (String parameter : url.substring(queryStart + 1).split("&")) {
                if (parameter.isBlank()) {
                    continue;
                }
                String key = parameter.split("=", 2)[0];
                if ("user".equalsIgnoreCase(key) || "password".equalsIgnoreCase(key)) {
                    throw new IllegalArgumentException("DolphinScheduler JDBC credentials must be configured separately");
                }
                if ("autoReconnect".equalsIgnoreCase(key)) {
                    parameters.add("autoReconnect=false");
                    hasAutoReconnect = true;
                } else if ("autoReconnectForPools".equalsIgnoreCase(key)) {
                    parameters.add("autoReconnectForPools=false");
                    hasPoolReconnect = true;
                } else {
                    parameters.add(parameter);
                }
            }
        }
        if (!hasAutoReconnect) {
            parameters.add("autoReconnect=false");
        }
        if (!hasPoolReconnect) {
            parameters.add("autoReconnectForPools=false");
        }
        return endpoint + "?" + String.join("&", parameters);
    }

    private static SchemaSnapshot inspectDatabase(Connection connection) throws SQLException {
        if (connection.getCatalog() == null || connection.getCatalog().isBlank()) {
            return SchemaSnapshot.unknown("DolphinScheduler database catalog is unavailable");
        }
        Set<String> tables = readTableNames(connection);
        if (tables.isEmpty()) {
            return SchemaSnapshot.emptySnapshot();
        }
        if (!tables.containsAll(Set.of("t_ds_version", "t_ds_schedules", "t_ds_task_instance", "t_ds_workflow_instance"))) {
            return SchemaSnapshot.unknown("DolphinScheduler database is missing required core tables");
        }
        String version = readLatestVersion(connection);
        if (version == null) {
            return SchemaSnapshot.unknown("DolphinScheduler database must contain exactly one schema version row");
        }
        if (!SemanticVersionUtils.isValid(version)) {
            return SchemaSnapshot.unknown("DolphinScheduler database schema version is invalid");
        }
        return SchemaSnapshot.version(version);
    }

    private static String readLatestVersion(Connection connection) throws SQLException {
        try (
                Statement statement = connection.createStatement();
                ResultSet resultSet = statement.executeQuery("SELECT version FROM t_ds_version ORDER BY id DESC LIMIT 2")) {
            if (!resultSet.next()) {
                return null;
            }
            String version = resultSet.getString(1);
            return resultSet.next() ? null : version;
        }
    }

    private static String readFingerprint(Connection connection) throws SQLException {
        String query = "SELECT @@server_uuid, @@port, DATABASE(), @@lower_case_table_names";
        try (Statement statement = connection.createStatement(); ResultSet resultSet = statement.executeQuery(query)) {
            if (!resultSet.next()) {
                throw new SQLException("MySQL database identity is unavailable");
            }
            String serverUuid = resultSet.getString(1);
            String port = resultSet.getString(2);
            String database = resultSet.getString(3);
            int lowerCaseTableNames = resultSet.getInt(4);
            if (serverUuid == null || serverUuid.isBlank() || port == null || port.isBlank()
                    || database == null || database.isBlank() || resultSet.wasNull()
                    || lowerCaseTableNames < 0 || lowerCaseTableNames > 2) {
                throw new SQLException("MySQL database identity is incomplete");
            }
            String normalizedDatabase = normalizeCatalog(database, lowerCaseTableNames);
            String identity = serverUuid.trim().toLowerCase(Locale.ROOT) + "/" + port.trim() + "/"
                    + normalizedDatabase;
            return Sha256Utils.sha256Hex(identity.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static int readLowerCaseTableNames(Connection connection) throws SQLException {
        try (
                Statement statement = connection.createStatement();
                ResultSet resultSet = statement.executeQuery("SELECT @@lower_case_table_names")) {
            if (!resultSet.next()) {
                throw new SQLException("MySQL lower_case_table_names is unavailable");
            }
            int value = resultSet.getInt(1);
            if (resultSet.wasNull() || value < 0 || value > 2) {
                throw new SQLException("MySQL lower_case_table_names is invalid");
            }
            return value;
        }
    }

    private static String normalizeCatalog(String catalog, int lowerCaseTableNames) {
        if (catalog == null) {
            return null;
        }
        String trimmed = catalog.trim();
        return lowerCaseTableNames == 0 ? trimmed : trimmed.toLowerCase(Locale.ROOT);
    }

    private static final class Keepalive {

        private final Connection connection;

        private final String lockName;

        private final AtomicBoolean lost = new AtomicBoolean();

        private final AtomicLong lastPulse = new AtomicLong(System.nanoTime());

        private Keepalive(Connection connection, String lockName) {
            this.connection = connection;
            this.lockName = lockName;
        }
    }

    private static boolean acquireLock(Connection connection, String lockName, int waitSeconds) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT GET_LOCK(?, ?)")) {
            statement.setString(1, lockName);
            statement.setInt(2, waitSeconds);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() && resultSet.getInt(1) == 1;
            }
        }
    }

    private static void releaseLock(Connection connection, String lockName) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT RELEASE_LOCK(?)")) {
            statement.setString(1, lockName);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next() || resultSet.getInt(1) != 1) {
                    throw new SQLException("DolphinScheduler schema lock was not released");
                }
            }
        }
    }

    private static Connection openConnection(DsSchemaMigration.DataSourceSettings settings) throws SQLException {
        Properties properties = new Properties();
        properties.setProperty("user", settings.username());
        properties.setProperty("password", settings.password());
        properties.setProperty("connectTimeout", "5000");
        properties.setProperty("socketTimeout", "15000");
        properties.setProperty("autoReconnect", "false");
        return DriverManager.getConnection(settings.url(), properties);
    }

    record SchemaSnapshot(boolean known, boolean empty, String version, String detail) {

        static SchemaSnapshot unknown(String detail) {
            return new SchemaSnapshot(false, false, null, detail);
        }

        static SchemaSnapshot emptySnapshot() {
            return new SchemaSnapshot(true, true, null, "DolphinScheduler database is empty");
        }

        static SchemaSnapshot version(String version) {
            return new SchemaSnapshot(true, false, version, "DolphinScheduler database schema is supported");
        }
    }

    static final class LockUnavailableException extends Exception {

        private final String fingerprint;

        LockUnavailableException(String fingerprint) {
            this.fingerprint = fingerprint;
        }

        String fingerprint() {
            return fingerprint;
        }
    }

    static final class FingerprintMismatchException extends Exception {

        private final String actualFingerprint;

        FingerprintMismatchException(String actualFingerprint) {
            this.actualFingerprint = actualFingerprint;
        }

        String actualFingerprint() {
            return actualFingerprint;
        }
    }

    static final class LockReleaseException extends Exception {

        private final String fingerprint;

        LockReleaseException(String fingerprint, Throwable cause) {
            super(cause);
            this.fingerprint = fingerprint;
        }

        String fingerprint() {
            return fingerprint;
        }
    }
}
