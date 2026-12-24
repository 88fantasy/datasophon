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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datasophon.common.Constants;
import com.datasophon.common.model.DsCommandIdentity;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.grpc.api.ServiceSourceVersionRange;
import com.datasophon.grpc.api.ServiceUpgradeOperation;
import com.datasophon.grpc.api.ServiceUpgradeReply;
import com.datasophon.grpc.api.ServiceUpgradeRequest;
import com.datasophon.grpc.api.ServiceUpgradeResult;

import java.io.IOException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.slf4j.LoggerFactory;

import io.grpc.Context;

class DsSchemaMigrationTest {

    static {
        URL url = DsSchemaMigrationTest.class.getClassLoader().getResource("common-test.properties");
        if (url != null) {
            System.setProperty("commonPropertiesLocation", url.getPath());
        }
    }

    @Test
    void emptyInstallAdmissionIsReadOnlyAndRejectsAnyExistingTable(@TempDir Path receiptRoot) throws Exception {
        for (boolean empty : List.of(true, false)) {
            var command = new com.datasophon.common.command.GenerateServiceConfigCommand();
            command.setDsCommandIdentity(new com.datasophon.common.model.DsCommandIdentity(5, 17, "upgrade", "command"));
            command.setExpectedPackageSha256("a".repeat(64));
            var generator = new com.datasophon.common.model.Generators();
            generator.setFilename("env.sh");
            java.util.List<com.datasophon.common.model.ServiceConfig> configs = new java.util.ArrayList<>();
            for (var entry : Map.of("databaseUrl", "jdbc:mysql://host/db", "username", "user", "password", "secret").entrySet()) {
                var config = new com.datasophon.common.model.ServiceConfig();
                config.setName(entry.getKey());
                config.setValue(entry.getValue());
                configs.add(config);
            }
            command.setCofigFileMap(Map.of(generator, configs));
            DsSchemaMigration migration = migration((settings, expected, action) -> {
                assertThat(settings.url()).isEqualTo("jdbc:mysql://host/db?autoReconnect=false&autoReconnectForPools=false");
                assertThat(settings.username()).isEqualTo("user");
                return action.execute(schemaConnection(empty ? List.of() : List.of("unrelated_table"), List.of()), "b".repeat(64));
            }, receiptRoot);
            var reply = migration.inspectEmptyInstall(command, LoggerFactory.getLogger(getClass()), () -> false);
            assertThat(reply.getResult()).isEqualTo(empty ? ServiceUpgradeResult.SCHEMA_EMPTY : ServiceUpgradeResult.REJECTED);
            assertThat(reply.getDetail()).doesNotContain("secret");
        }
    }

    @Test
    void missingProcessReceiptReturnsUncertainAndBlocksTheDatabaseAfterRestart(@TempDir Path receiptRoot) throws Exception {
        Path sourceDir = installedProgram("3.4.1");
        String fingerprint = "b".repeat(64);
        DsSchemaMigration.DatabaseAccess database = (settings, expected, operation) -> operation.execute(
                schemaConnectionUnchecked(coreTables(), "3.4.1"), fingerprint);
        DsSchemaMigration migration = new DsSchemaMigration(
                installDir -> settings(), database,
                (name, sha, installDir, version, id, logger) -> stagedPackage(receiptRoot, installDir, version),
                (target, configDir, settings, timeoutSeconds, cancelled, observer) -> {
                    observer.started(new DsSchemaMigration.ProcessIdentity(98765L, 1000L));
                    try (var receipts = Files.list(receiptRoot.resolve(".ds-schema-upgrades"))) {
                        for (Path receipt : receipts.filter(path -> path.toString().endsWith(".properties")).toList()) {
                            Files.delete(receipt);
                        }
                    }
                    return new DsSchemaMigration.ScriptOutcome(true, false, -1);
                }, new DsSchemaMigration.ReceiptStore(receiptRoot));
        ServiceUpgradeRequest mutation = migrationRequest("3.4.1", "3.4.1").toBuilder()
                .setUpgradeId("lost-process-receipt")
                .setCurrentInstallDir(sourceDir.getFileName().toString())
                .clearBlockedSourceRanges().build();

        ServiceUpgradeReply result = assertTimeoutPreemptively(Duration.ofSeconds(3),
                () -> migration.execute(mutation, LoggerFactory.getLogger(getClass())));
        assertThat(result.getResult()).isEqualTo(ServiceUpgradeResult.INDETERMINATE);
        assertThat(result.getDetail()).contains("receipt could not be read");
        DsSchemaMigration rebuilt = readOnlyMigration(database, new DsSchemaMigration.ReceiptStore(receiptRoot));
        assertThat(rebuilt.verifyInstalledSchema(sourceDir.toFile(), LoggerFactory.getLogger(getClass())).isSuccess())
                .isFalse();
        ServiceUpgradeReply quiescence = rebuilt.execute(
                quiescenceRequest(sourceDir.getFileName().toString(), mutation.getUpgradeId(), true),
                LoggerFactory.getLogger(getClass()));
        assertThat(quiescence.getResult()).isEqualTo(ServiceUpgradeResult.INDETERMINATE);
    }

    private final List<Path> installDirectories = new ArrayList<>();

    @AfterEach
    void removeInstallFixtures() throws IOException {
        for (Path installDir : installDirectories) {
            if (Files.exists(installDir, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                try (var paths = Files.walk(installDir)) {
                    for (Path path : paths.sorted((left, right) -> right.compareTo(left)).toList()) {
                        Files.deleteIfExists(path);
                    }
                }
            }
        }
        installDirectories.clear();
    }

    @Test
    void inspectRequiresSourceProgramVersionAndMarkerBeforeDatabaseAccess(@TempDir Path receiptRoot) throws Exception {
        Path installDir = installedProgram("3.4.1");
        AtomicInteger databaseCalls = new AtomicInteger();
        DsSchemaMigration migration = migration((settings, expected, operation) -> {
            databaseCalls.incrementAndGet();
            return null;
        }, receiptRoot);

        ServiceUpgradeReply missingVersion = migration.execute(inspectRequest(installDir.getFileName().toString(), ""),
                LoggerFactory.getLogger(getClass()));
        ServiceUpgradeReply mismatchedMarker = migration.execute(
                inspectRequest(installDir.getFileName().toString(), "3.4.3"), LoggerFactory.getLogger(getClass()));

        assertThat(missingVersion.getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
        assertThat(mismatchedMarker.getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
        assertThat(mismatchedMarker.getDetail()).contains("source program version");
        assertThat(databaseCalls).hasValue(0);
    }

    @Test
    void inspectReturnsEmptyOnlyForAnEmptyDatabaseAndBindsFingerprint(@TempDir Path receiptRoot) throws Exception {
        Path installDir = installedProgram("3.4.1");
        Connection connection = schemaConnection(List.of(), List.of());
        String fingerprint = "a".repeat(64);
        DsSchemaMigration migration = migration((settings, expected, operation) -> {
            assertThat(settings.url()).contains("autoReconnect=false");
            assertThat(expected).isEmpty();
            return operation.execute(connection, fingerprint);
        }, receiptRoot);

        ServiceUpgradeReply reply = migration.execute(
                inspectRequest(installDir.getFileName().toString(), "3.4.1"), LoggerFactory.getLogger(getClass()));

        assertThat(reply.getResult()).isEqualTo(ServiceUpgradeResult.SCHEMA_EMPTY);
        assertThat(reply.getSchemaFingerprint()).isEqualTo(fingerprint);
    }

    @Test
    void inspectRejectsVersionTableWithZeroOrMultipleRows(@TempDir Path receiptRoot) throws Exception {
        Path installDir = installedProgram("3.4.1");
        DsSchemaMigration migration = migration((settings, expected, operation) -> operation.execute(schemaConnection(coreTables(), List.of()), "b".repeat(64)), receiptRoot);

        ServiceUpgradeReply zeroRows = migration.execute(
                inspectRequest(installDir.getFileName().toString(), "3.4.1"), LoggerFactory.getLogger(getClass()));

        assertThat(zeroRows.getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
        assertThat(zeroRows.getDetail()).contains("exactly one schema version row");
    }

    @Test
    void inspectRejectsMultipleVersionRowsRatherThanTakingLatest(@TempDir Path receiptRoot) throws Exception {
        Path installDir = installedProgram("3.4.1");
        Statement statement = mock(Statement.class);
        ResultSet tableRows = rows(coreTables().stream().map(table -> Map.<String, Object>of("_1", table)).toList());
        ResultSet versionRows = rows(List.of(Map.of("_1", "3.4.1"), Map.of("_1", "3.4.0")));
        when(statement.executeQuery("SHOW TABLES")).thenReturn(tableRows);
        when(statement.executeQuery("SELECT version FROM t_ds_version ORDER BY id DESC LIMIT 2"))
                .thenReturn(versionRows);
        Connection connection = mock(Connection.class);
        when(connection.getCatalog()).thenReturn("dolphinscheduler_test");
        when(connection.createStatement()).thenReturn(statement);
        DsSchemaMigration migration = migration((settings, expected, operation) -> operation.execute(connection, "c".repeat(64)), receiptRoot);

        ServiceUpgradeReply reply = migration.execute(
                inspectRequest(installDir.getFileName().toString(), "3.4.1"), LoggerFactory.getLogger(getClass()));

        assertThat(reply.getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
        verify(statement).executeQuery("SELECT version FROM t_ds_version ORDER BY id DESC LIMIT 2");
    }

    @Test
    void inspectAcceptsExactlyOneVersionRow(@TempDir Path receiptRoot) throws Exception {
        Path installDir = installedProgram("3.4.1");
        DsSchemaMigration migration = migration((settings, expected, operation) -> operation.execute(schemaConnection(coreTables(), List.of("3.4.1")), "e".repeat(64)), receiptRoot);

        ServiceUpgradeReply reply = migration.execute(
                inspectRequest(installDir.getFileName().toString(), "3.4.1"), LoggerFactory.getLogger(getClass()));

        assertThat(reply.getResult()).isEqualTo(ServiceUpgradeResult.SCHEMA_VERSION_READ);
        assertThat(reply.getSchemaVersion()).isEqualTo("3.4.1");
    }

    @Test
    void inspectAppliesTheLegacyRuleToBothSupportedVersions(@TempDir Path receiptRoot) throws Exception {
        for (String version : List.of("3.4.1", "3.4.2")) {
            Path installDir = installedProgram(version);
            DsSchemaMigration migration = migration((settings, expected, operation) -> operation.execute(
                    schemaConnection(coreTables(), List.of(version)), "f".repeat(64)), receiptRoot);

            ServiceUpgradeReply reply = migration.execute(
                    inspectRequest(installDir.getFileName().toString(), version), LoggerFactory.getLogger(getClass()));

            assertThat(reply.getResult()).isEqualTo(ServiceUpgradeResult.SCHEMA_VERSION_READ);
            assertThat(reply.getSchemaVersion()).isEqualTo(version);
        }
    }

    @Test
    void inspectRejectsPartialLegacyAndUnsupportedVersionStructures(@TempDir Path receiptRoot) throws Exception {
        Path legacyProgram = installedProgram("3.4.1");
        Path unsupportedProgram = installedProgram("3.3.9");
        AtomicInteger databaseCalls = new AtomicInteger();
        Connection partialLegacyConnection = schemaConnection(coreTables(), List.of("3.4.1"), true);
        Connection unsupportedConnection = schemaConnection(coreTables(), List.of("3.3.9"));
        DsSchemaMigration migration = new DsSchemaMigration(
                installDir -> settings(),
                (settings, expected, operation) -> {
                    Connection connection = databaseCalls.incrementAndGet() == 1
                            ? partialLegacyConnection
                            : unsupportedConnection;
                    return operation.execute(connection, "a".repeat(64));
                },
                (packageName, sha256, installDir, version, upgradeId, logger) -> {
                    throw new AssertionError("inspection must not stage a package");
                },
                (target, configDir, settings, timeoutSeconds, cancelled, observer) -> {
                    throw new AssertionError("inspection must not execute a script");
                },
                new DsSchemaMigration.ReceiptStore(receiptRoot));

        ServiceUpgradeReply partialLegacy = migration.execute(
                inspectRequest(legacyProgram.getFileName().toString(), "3.4.1"), LoggerFactory.getLogger(getClass()));
        ServiceUpgradeReply unsupported = migration.execute(
                inspectRequest(unsupportedProgram.getFileName().toString(), "3.3.9"), LoggerFactory.getLogger(getClass()));

        assertThat(partialLegacy.getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
        assertThat(partialLegacy.getDetail()).contains("partial or contains 3.4.3 migration markers");
        assertThat(unsupported.getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
        assertThat(unsupported.getDetail()).contains("3.3.9", "no supported structure validator");
        assertThat(databaseCalls).hasValue(2);
    }

    @Test
    void workerDeathBeforeProcessReceiptKeepsInspectAndQuiescenceIndeterminate(@TempDir Path receiptRoot) throws Exception {
        Path sourceDir = installedProgram("3.4.1");
        String upgradeId = "worker-dies-before-pid";
        AtomicReference<Process> launchedProcess = new AtomicReference<>();
        AtomicInteger scriptRuns = new AtomicInteger();
        DsSchemaMigration.ReceiptStore receiptStore = new DsSchemaMigration.ReceiptStore(receiptRoot);
        DsSchemaMigration migration = new DsSchemaMigration(
                installDir -> settings(),
                (settings, expected, operation) -> operation.execute(
                        schemaConnectionUnchecked(coreTables(), "3.4.1"), "b".repeat(64)),
                (packageName, sha256, installDir, version, id, logger) -> stagedPackage(receiptRoot, installDir, version),
                (target, configDir, settings, timeoutSeconds, cancelled, observer) -> {
                    scriptRuns.incrementAndGet();
                    Process process = new ProcessBuilder("/bin/sleep", "30").start();
                    launchedProcess.set(process);
                    try {
                        throw new SimulatedWorkerDeath();
                    } finally {
                        terminateProcess(process);
                    }
                },
                receiptStore);
        ServiceUpgradeRequest mutation = migrationRequest("3.4.1", "3.4.1").toBuilder()
                .setUpgradeId(upgradeId)
                .setCurrentInstallDir(sourceDir.getFileName().toString())
                .clearBlockedSourceRanges()
                .build();

        try {
            assertThatThrownBy(() -> migration.execute(mutation, LoggerFactory.getLogger(getClass())))
                    .isInstanceOf(SimulatedWorkerDeath.class);
            assertThat(launchedProcess.get()).isNotNull();
            assertThat(launchedProcess.get().isAlive()).isFalse();

            DsSchemaMigration rebuilt = readOnlyMigration(
                    (settings, expected, operation) -> operation.execute(
                            schemaConnectionUnchecked(coreTables(), "3.4.1"), "b".repeat(64)),
                    receiptStore);
            ServiceUpgradeReply inspection = rebuilt.execute(
                    inspectRequest(sourceDir.getFileName().toString(), "3.4.1").toBuilder()
                            .setUpgradeId(upgradeId)
                            .build(),
                    LoggerFactory.getLogger(getClass()));
            ServiceUpgradeReply quiescence = rebuilt.execute(
                    quiescenceRequest(sourceDir.getFileName().toString(), upgradeId, true),
                    LoggerFactory.getLogger(getClass()));

            assertThat(inspection.getResult()).isEqualTo(ServiceUpgradeResult.INDETERMINATE);
            assertThat(quiescence.getResult()).isEqualTo(ServiceUpgradeResult.INDETERMINATE);
            assertThat(rebuilt.verifyInstalledSchema(sourceDir.toFile(), LoggerFactory.getLogger(getClass()))
                    .isSuccess()).isFalse();
            assertThat(scriptRuns).hasValue(1);
        } finally {
            Process process = launchedProcess.get();
            if (process != null && process.isAlive()) {
                terminateProcess(process);
            }
        }
    }

    @Test
    void quiescenceAcceptsExitedPartialMigrationWhileInspectStillRejectsIt(@TempDir Path receiptRoot) throws Exception {
        Path sourceDir = installedProgram("3.4.1");
        String upgradeId = "partial-migration-exited";
        AtomicReference<String> version = new AtomicReference<>("3.4.1");
        AtomicBoolean targetShape = new AtomicBoolean();
        Connection connection = mutableSchemaConnection(version, targetShape);
        DsSchemaMigration.ReceiptStore receiptStore = new DsSchemaMigration.ReceiptStore(receiptRoot);
        DsSchemaMigration migration = new DsSchemaMigration(
                installDir -> settings(),
                (settings, expected, operation) -> operation.execute(connection, "b".repeat(64)),
                (packageName, sha256, installDir, targetVersion, id, logger) -> stagedPackage(receiptRoot, installDir, targetVersion),
                (target, configDir, settings, timeoutSeconds, cancelled, observer) -> {
                    observer.started(new DsSchemaMigration.ProcessIdentity(98765L, 1000L));
                    version.set("3.4.3");
                    return new DsSchemaMigration.ScriptOutcome(true, true, 1);
                },
                receiptStore);
        ServiceUpgradeRequest mutation = migrationRequest("3.4.1", "3.4.1").toBuilder()
                .setUpgradeId(upgradeId)
                .setCurrentInstallDir(sourceDir.getFileName().toString())
                .clearBlockedSourceRanges()
                .build();
        ServiceUpgradeReply failedMigration = migration.execute(mutation, LoggerFactory.getLogger(getClass()));
        DsSchemaMigration rebuilt = readOnlyMigration(
                (settings, expected, operation) -> operation.execute(connection, "b".repeat(64)), receiptStore);

        Statement statement = connection.createStatement();
        String processList = "SELECT ID = CONNECTION_ID() AS lock_session, USER, DB FROM information_schema.PROCESSLIST";
        Map<String, Object> lockSession = Map.of("lock_session", 1, "USER", settings().username(),
                "DB", connection.getCatalog());
        ResultSet busySessions = rows(List.of(lockSession,
                Map.of("lock_session", 0, "USER", settings().username(), "DB", connection.getCatalog())));
        ResultSet quietSessions = rows(List.of(lockSession));
        doReturn(busySessions, quietSessions).when(statement).executeQuery(processList);
        ServiceUpgradeReply writerSessionStillOpen = rebuilt.execute(
                quiescenceRequest(sourceDir.getFileName().toString(), upgradeId, true),
                LoggerFactory.getLogger(getClass()));
        ServiceUpgradeReply quiescence = rebuilt.execute(
                quiescenceRequest(sourceDir.getFileName().toString(), upgradeId, true),
                LoggerFactory.getLogger(getClass()));
        ServiceUpgradeReply inspection = rebuilt.execute(
                inspectRequest(sourceDir.getFileName().toString(), "3.4.1").toBuilder()
                        .setUpgradeId(upgradeId)
                        .build(),
                LoggerFactory.getLogger(getClass()));
        ServiceUpgradeReply mismatchedAttempt = rebuilt.execute(
                quiescenceRequest(sourceDir.getFileName().toString(), upgradeId, true).toBuilder()
                        .setClusterId(9)
                        .build(),
                LoggerFactory.getLogger(getClass()));
        ServiceUpgradeReply mutationMarkedNotDispatched = rebuilt.execute(
                quiescenceRequest(sourceDir.getFileName().toString(), upgradeId, false),
                LoggerFactory.getLogger(getClass()));

        assertThat(failedMigration.getResult()).isEqualTo(ServiceUpgradeResult.INDETERMINATE);
        assertThat(writerSessionStillOpen.getResult()).isEqualTo(ServiceUpgradeResult.INDETERMINATE);
        assertThat(writerSessionStillOpen.getDetail()).contains("database session exit");
        assertThat(quiescence.getResult()).isEqualTo(ServiceUpgradeResult.MIGRATION_QUIESCENT);
        assertThat(quiescence.getDetail()).isNotBlank();
        assertThat(inspection.getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
        assertThat(mismatchedAttempt.getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
        assertThat(mutationMarkedNotDispatched.getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
    }

    @Test
    void quiescenceAcceptsMatchingExplicitRejectionBeforeScriptStart(@TempDir Path receiptRoot) throws Exception {
        Path sourceDir = installedProgram("3.4.1");
        String upgradeId = "script-not-started";
        Connection connection = schemaConnectionUnchecked(coreTables(), "3.4.1");
        DsSchemaMigration.ReceiptStore receiptStore = new DsSchemaMigration.ReceiptStore(receiptRoot);
        DsSchemaMigration migration = new DsSchemaMigration(
                installDir -> settings(),
                (settings, expected, operation) -> operation.execute(connection, "b".repeat(64)),
                (packageName, sha256, installDir, targetVersion, id, logger) -> stagedPackage(receiptRoot, installDir, targetVersion),
                (target, configDir, settings, timeoutSeconds, cancelled, observer) -> new DsSchemaMigration.ScriptOutcome(false, true, -1),
                receiptStore);
        ServiceUpgradeRequest mutation = migrationRequest("3.4.1", "3.4.1").toBuilder()
                .setUpgradeId(upgradeId)
                .setCurrentInstallDir(sourceDir.getFileName().toString())
                .clearBlockedSourceRanges()
                .build();
        ServiceUpgradeReply rejectedBeforeStart = migration.execute(mutation, LoggerFactory.getLogger(getClass()));
        DsSchemaMigration rebuilt = readOnlyMigration(
                (settings, expected, operation) -> operation.execute(connection, "b".repeat(64)), receiptStore);

        ServiceUpgradeReply quiescence = rebuilt.execute(
                quiescenceRequest(sourceDir.getFileName().toString(), upgradeId, false),
                LoggerFactory.getLogger(getClass()));

        assertThat(rejectedBeforeStart.getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
        assertThat(quiescence.getResult()).isEqualTo(ServiceUpgradeResult.MIGRATION_QUIESCENT);
    }

    @Test
    void quiescenceRequiresDispatchPresenceAndMigrationReceiptWhenDispatched(@TempDir Path receiptRoot) throws Exception {
        Path sourceDir = installedProgram("3.4.1");
        AtomicInteger databaseCalls = new AtomicInteger();
        DsSchemaMigration migration = readOnlyMigration((settings, expected, operation) -> {
            databaseCalls.incrementAndGet();
            return operation.execute(schemaConnection(List.of(), List.of()), "b".repeat(64));
        }, new DsSchemaMigration.ReceiptStore(receiptRoot));
        ServiceUpgradeRequest missingDispatchState = quiescenceRequest(
                sourceDir.getFileName().toString(), "no-migration-receipt", null);
        ServiceUpgradeRequest dispatchedWithoutReceipt = quiescenceRequest(
                sourceDir.getFileName().toString(), "no-migration-receipt", true);

        ServiceUpgradeReply missingState = migration.execute(missingDispatchState, LoggerFactory.getLogger(getClass()));
        ServiceUpgradeReply missingReceipt = migration.execute(dispatchedWithoutReceipt, LoggerFactory.getLogger(getClass()));

        assertThat(missingState.getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
        assertThat(missingReceipt.getResult()).isEqualTo(ServiceUpgradeResult.INDETERMINATE);
        assertThat(databaseCalls).hasValue(0);
    }

    @Test
    void quiescenceWithExplicitNoDispatchNeedsNoReceiptAndStillChecksDatabaseLock(
                                                                                  @TempDir Path receiptRoot) throws Exception {
        Path sourceDir = installedProgram("3.4.1");
        AtomicInteger databaseCalls = new AtomicInteger();
        DsSchemaMigration migration = readOnlyMigration((settings, expected, operation) -> {
            databaseCalls.incrementAndGet();
            assertThat(expected).isEqualTo("b".repeat(64));
            return operation.execute(schemaConnection(List.of(), List.of()), "b".repeat(64));
        }, new DsSchemaMigration.ReceiptStore(receiptRoot));

        ServiceUpgradeReply reply = migration.execute(
                quiescenceRequest(sourceDir.getFileName().toString(), "not-dispatched", false),
                LoggerFactory.getLogger(getClass()));

        assertThat(reply.getResult()).isEqualTo(ServiceUpgradeResult.MIGRATION_QUIESCENT);
        assertThat(reply.getSchemaVersion()).isEmpty();
        assertThat(databaseCalls).hasValue(1);
    }

    @Test
    void quiescenceRejectsAnInProgressMigrationWithALiveRecordedProcess(@TempDir Path receiptRoot) throws Exception {
        Path sourceDir = installedProgram("3.4.1");
        String upgradeId = "recorded-writer-running";
        AtomicReference<Process> runningProcess = new AtomicReference<>();
        DsSchemaMigration.ReceiptStore receiptStore = new DsSchemaMigration.ReceiptStore(receiptRoot);
        DsSchemaMigration migration = new DsSchemaMigration(
                installDir -> settings(),
                (settings, expected, operation) -> operation.execute(
                        schemaConnectionUnchecked(coreTables(), "3.4.1"), "b".repeat(64)),
                (packageName, sha256, installDir, version, id, logger) -> stagedPackage(receiptRoot, installDir, version),
                (target, configDir, settings, timeoutSeconds, cancelled, observer) -> {
                    Process process = new ProcessBuilder("/bin/sleep", "30").start();
                    runningProcess.set(process);
                    observer.started(new DsSchemaMigration.ProcessIdentity(process.pid(),
                            process.toHandle().info().startInstant().orElseThrow().toEpochMilli()));
                    throw new IOException("simulated Worker interruption after recording the writer");
                },
                receiptStore);
        ServiceUpgradeRequest mutation = migrationRequest("3.4.1", "3.4.1").toBuilder()
                .setUpgradeId(upgradeId)
                .setCurrentInstallDir(sourceDir.getFileName().toString())
                .clearBlockedSourceRanges()
                .build();

        try {
            ServiceUpgradeReply failedMigration = migration.execute(mutation, LoggerFactory.getLogger(getClass()));
            DsSchemaMigration rebuilt = readOnlyMigration(
                    (settings, expected, operation) -> operation.execute(
                            schemaConnectionUnchecked(coreTables(), "3.4.1"), "b".repeat(64)),
                    receiptStore);
            ServiceUpgradeReply quiescence = rebuilt.execute(
                    quiescenceRequest(sourceDir.getFileName().toString(), upgradeId, true),
                    LoggerFactory.getLogger(getClass()));

            assertThat(failedMigration.getResult()).isEqualTo(ServiceUpgradeResult.INDETERMINATE);
            assertThat(runningProcess.get()).isNotNull();
            assertThat(runningProcess.get().isAlive()).isTrue();
            assertThat(quiescence.getResult()).isEqualTo(ServiceUpgradeResult.INDETERMINATE);
        } finally {
            Process process = runningProcess.get();
            if (process != null && process.isAlive()) {
                terminateProcess(process);
            }
        }
    }

    @Test
    void invalidTimeoutIsRejectedBeforeExternalWork(@TempDir Path receiptRoot) {
        AtomicInteger calls = new AtomicInteger();
        var migration = new DsSchemaMigration(dir -> {
            calls.incrementAndGet();
            return settings();
        }, (settings, fingerprint, operation) -> {
            throw new AssertionError("unexpected database access");
        }, (name, sha, dir, version, id, logger) -> {
            throw new AssertionError("unexpected package staging");
        }, (target, configDir, settings, timeoutSeconds, cancelled, observer) -> {
            throw new AssertionError("unexpected schema mutation");
        }, new DsSchemaMigration.ReceiptStore(receiptRoot));
        for (var op : List.of(ServiceUpgradeOperation.INITIALIZE_SCHEMA, ServiceUpgradeOperation.MIGRATE_SCHEMA)) {
            for (int seconds : List.of(-1, 59, 86401)) {
                var request = migrationRequest("3.4.1", "3.4.1").toBuilder().setOperation(op)
                        .setMigrationTimeoutSeconds(seconds).build();
                var reply = migration.execute(request, LoggerFactory.getLogger(getClass()));
                assertThat(reply.getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
                assertThat(reply.getDetail()).contains("migration_timeout_seconds");
                assertThat(calls).hasValue(0);
            }
        }
    }

    @Test
    void unsupportedMigrationSourceOrTargetRejectsBeforeAnyExternalWork(@TempDir Path receiptRoot) {
        AtomicInteger environmentCalls = new AtomicInteger();
        AtomicInteger packageCalls = new AtomicInteger();
        AtomicInteger databaseCalls = new AtomicInteger();
        AtomicInteger scriptRuns = new AtomicInteger();
        DsSchemaMigration migration = new DsSchemaMigration(
                installDir -> {
                    environmentCalls.incrementAndGet();
                    return settings();
                },
                (settings, expected, operation) -> {
                    databaseCalls.incrementAndGet();
                    throw new AssertionError("unsupported schema version must be rejected before database access");
                },
                (packageName, sha256, installDir, version, upgradeId, logger) -> {
                    packageCalls.incrementAndGet();
                    throw new AssertionError("unsupported schema version must be rejected before package staging");
                },
                (target, configDir, settings, timeoutSeconds, cancelled, observer) -> {
                    scriptRuns.incrementAndGet();
                    throw new AssertionError("unsupported schema version must not execute the official script");
                },
                new DsSchemaMigration.ReceiptStore(receiptRoot));

        ServiceUpgradeReply unsupportedSource = migration.execute(migrationRequest("3.3.9", "3.3.9"),
                LoggerFactory.getLogger(getClass()));
        ServiceUpgradeReply unsupportedTarget = migration.execute(migrationRequest("3.4.1", "3.4.1").toBuilder()
                .setTargetVersion("3.4.2")
                .build(), LoggerFactory.getLogger(getClass()));

        assertThat(unsupportedSource.getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
        assertThat(unsupportedSource.getDetail()).contains("source schema version", "3.3.9", "no supported structure validator");
        assertThat(unsupportedTarget.getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
        assertThat(unsupportedTarget.getDetail()).contains("target schema version", "3.4.2", "no supported structure validator");
        assertThat(environmentCalls).hasValue(0);
        assertThat(packageCalls).hasValue(0);
        assertThat(databaseCalls).hasValue(0);
        assertThat(scriptRuns).hasValue(0);
    }

    @Test
    void partialLegacySourceRejectsBeforeScriptAndReceiptCreation(@TempDir Path receiptRoot) throws Exception {
        Path sourceDir = installedProgram("3.4.1");
        AtomicInteger scriptRuns = new AtomicInteger();
        Connection connection = schemaConnection(coreTables(), List.of("3.4.1"), true);
        DsSchemaMigration migration = new DsSchemaMigration(
                installDir -> settings(),
                (settings, expected, operation) -> operation.execute(connection, "b".repeat(64)),
                (packageName, sha256, installDir, version, upgradeId, logger) -> stagedPackage(receiptRoot, installDir, version),
                (target, configDir, settings, timeoutSeconds, cancelled, observer) -> {
                    scriptRuns.incrementAndGet();
                    throw new AssertionError("partial source schema must not execute the official script");
                },
                new DsSchemaMigration.ReceiptStore(receiptRoot));

        ServiceUpgradeReply reply = migration.execute(migrationRequest("3.4.1", "3.4.1").toBuilder()
                .setCurrentInstallDir(sourceDir.getFileName().toString())
                .clearBlockedSourceRanges()
                .build(), LoggerFactory.getLogger(getClass()));

        assertThat(reply.getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
        assertThat(reply.getDetail()).contains("partial or contains 3.4.3 migration markers");
        assertThat(scriptRuns).hasValue(0);
        assertThat(receiptRoot.resolve(".ds-schema-upgrades")).doesNotExist();
    }

    @Test
    void blockedSourceRangeRejectsBeforeEnvironmentPackageOrDatabase(@TempDir Path receiptRoot) {
        AtomicInteger environmentCalls = new AtomicInteger();
        AtomicInteger packageCalls = new AtomicInteger();
        AtomicInteger databaseCalls = new AtomicInteger();
        DsSchemaMigration migration = new DsSchemaMigration(
                installDir -> {
                    environmentCalls.incrementAndGet();
                    return settings();
                },
                (settings, expected, operation) -> {
                    databaseCalls.incrementAndGet();
                    return null;
                },
                (packageName, sha256, installDir, version, upgradeId, logger) -> {
                    packageCalls.incrementAndGet();
                    throw new AssertionError("blocked source version must not stage a package");
                },
                (target, configDir, settings, timeoutSeconds, cancelled, observer) -> {
                    throw new AssertionError("blocked source version must not execute the script");
                },
                new DsSchemaMigration.ReceiptStore(receiptRoot));

        ServiceUpgradeReply reply = migration.execute(migrationRequest("3.1.9", "3.4.1"),
                LoggerFactory.getLogger(getClass()));

        assertThat(reply.getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
        assertThat(reply.getDetail()).contains("blocked");
        assertThat(environmentCalls).hasValue(0);
        assertThat(packageCalls).hasValue(0);
        assertThat(databaseCalls).hasValue(0);
    }

    @Test
    void successfulMigrationIsRecordedAndSameAttemptRevalidatesWithoutRerunningScript(@TempDir Path receiptRoot) throws Exception {
        assertSuccessfulMigrationAndReentry("3.4.1", receiptRoot);
    }

    @Test
    void secondSupportedSourceAlsoMigratesAndReentersWithoutRerunningScript(@TempDir Path receiptRoot) throws Exception {
        assertSuccessfulMigrationAndReentry("3.4.2", receiptRoot);
    }

    private void assertSuccessfulMigrationAndReentry(String sourceVersion, Path receiptRoot) throws Exception {
        Path sourceDir = installedProgram(sourceVersion);
        AtomicReference<String> version = new AtomicReference<>(sourceVersion);
        AtomicBoolean targetShape = new AtomicBoolean();
        AtomicBoolean lockHeld = new AtomicBoolean();
        AtomicInteger packageStages = new AtomicInteger();
        AtomicInteger scriptRuns = new AtomicInteger();
        Connection connection = mutableSchemaConnection(version, targetShape);
        DsSchemaMigration.ReceiptStore receiptStore = new DsSchemaMigration.ReceiptStore(receiptRoot);
        DsSchemaMigration migration = new DsSchemaMigration(
                installDir -> settings(),
                (settings, expected, operation) -> {
                    assertThat(lockHeld).isFalse();
                    lockHeld.set(true);
                    try {
                        return operation.execute(connection, "b".repeat(64));
                    } finally {
                        lockHeld.set(false);
                    }
                },
                (packageName, sha256, installDir, targetVersion, upgradeId, logger) -> {
                    packageStages.incrementAndGet();
                    return stagedPackage(receiptRoot, installDir, targetVersion);
                },
                (target, configDir, settings, timeoutSeconds, cancelled, observer) -> {
                    assertThat(timeoutSeconds).isEqualTo(86400);
                    scriptRuns.incrementAndGet();
                    observer.started(new DsSchemaMigration.ProcessIdentity(98765L, 1000L));
                    version.set("3.4.3");
                    targetShape.set(true);
                    return new DsSchemaMigration.ScriptOutcome(true, true, 0);
                },
                receiptStore);
        ServiceUpgradeRequest request = migrationRequest(sourceVersion, sourceVersion).toBuilder()
                .setCurrentInstallDir(sourceDir.getFileName().toString())
                .setMigrationTimeoutSeconds(86400)
                .clearBlockedSourceRanges()
                .build();

        ServiceUpgradeReply first = migration.execute(request, LoggerFactory.getLogger(getClass()));
        ServiceUpgradeReply repeated = migration.execute(request, LoggerFactory.getLogger(getClass()));

        assertThat(first.getResult()).isEqualTo(ServiceUpgradeResult.SCHEMA_MIGRATED);
        assertThat(first.getSchemaVersion()).isEqualTo("3.4.3");
        assertThat(first.getSchemaFingerprint()).isEqualTo("b".repeat(64));
        assertThat(first.getTargetPackageSha256()).isEqualTo("a".repeat(64));
        assertThat(repeated.getResult()).isEqualTo(ServiceUpgradeResult.SCHEMA_MIGRATED);
        assertThat(scriptRuns).hasValue(1);
        assertThat(packageStages).hasValue(2);
        assertThat(lockHeld).isFalse();
        try (var receipts = Files.list(receiptRoot.resolve(".ds-schema-upgrades"))) {
            assertThat(receipts.filter(path -> path.getFileName().toString().endsWith(".properties")).count())
                    .isEqualTo(1L);
        }
    }

    @Test
    void targetSchemaVerificationFailureIsIndeterminateAndNeverRerunsScript(@TempDir Path receiptRoot) throws Exception {
        Path sourceDir = installedProgram("3.4.1");
        AtomicReference<String> version = new AtomicReference<>("3.4.1");
        AtomicBoolean targetShape = new AtomicBoolean();
        AtomicInteger packageStages = new AtomicInteger();
        AtomicInteger scriptRuns = new AtomicInteger();
        Connection connection = mutableSchemaConnection(version, targetShape);
        ServiceUpgradeRequest request = migrationRequest("3.4.1", "3.4.1").toBuilder()
                .setCurrentInstallDir(sourceDir.getFileName().toString())
                .clearBlockedSourceRanges()
                .build();
        DsSchemaMigration migration = new DsSchemaMigration(
                installDir -> settings(),
                (settings, expected, operation) -> operation.execute(connection, "b".repeat(64)),
                (packageName, sha256, installDir, targetVersion, upgradeId, logger) -> {
                    packageStages.incrementAndGet();
                    return stagedPackage(receiptRoot, installDir, targetVersion);
                },
                (target, configDir, settings, timeoutSeconds, cancelled, observer) -> {
                    scriptRuns.incrementAndGet();
                    observer.started(new DsSchemaMigration.ProcessIdentity(98766L, 1000L));
                    version.set("3.4.3");
                    return new DsSchemaMigration.ScriptOutcome(true, true, 0);
                },
                new DsSchemaMigration.ReceiptStore(receiptRoot));

        ServiceUpgradeReply first = migration.execute(request, LoggerFactory.getLogger(getClass()));
        ServiceUpgradeReply repeated = migration.execute(request, LoggerFactory.getLogger(getClass()));

        assertThat(first.getResult()).isEqualTo(ServiceUpgradeResult.INDETERMINATE);
        assertThat(first.getDetail()).contains("target schema was not verified", "expected column and index structure");
        assertThat(repeated.getResult()).isEqualTo(ServiceUpgradeResult.INDETERMINATE);
        assertThat(packageStages).hasValue(1);
        assertThat(scriptRuns).hasValue(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void failedMigrationAllowsRevocationOnlyAfterConfirmedProcessExit(boolean exited, @TempDir Path receiptRoot) throws Exception {
        Path sourceDir = installedProgram("3.4.1");
        Connection connection = mutableSchemaConnection(new AtomicReference<>("3.4.1"), new AtomicBoolean());
        ServiceUpgradeRequest request = migrationRequest("3.4.1", "3.4.1").toBuilder()
                .setCurrentInstallDir(sourceDir.getFileName().toString())
                .setCommandId("migration-command")
                .build();
        DsCommandIdentity identity = new DsCommandIdentity(request.getClusterId(), request.getServiceInstanceId(),
                request.getUpgradeId(), request.getCommandId());
        DsCommandExecutionJournal journal = new DsCommandExecutionJournal(receiptRoot.resolve("commands"));
        journal.open(identity);
        Process live = exited ? null : startSleep("30");
        try {
            long pid = exited ? 98766L : live.pid();
            long start = exited ? 1000L
                    : live.toHandle().info().startInstant()
                            .map(instant -> instant.toEpochMilli()).orElse(0L);
            DsSchemaMigration migration = new DsSchemaMigration(
                    installDir -> settings(),
                    (settings, expected, operation) -> operation.execute(connection, "b".repeat(64)),
                    (packageName, sha256, installDir, targetVersion, upgradeId, logger) -> stagedPackage(receiptRoot, installDir, targetVersion),
                    (target, configDir, settings, timeoutSeconds, cancelled, observer) -> {
                        assertThat(timeoutSeconds).isEqualTo(180);
                        observer.started(new DsSchemaMigration.ProcessIdentity(pid, start));
                        return new DsSchemaMigration.ScriptOutcome(true, exited, -1);
                    },
                    new DsSchemaMigration.ReceiptStore(receiptRoot));

            AtomicBoolean exitRecorded = new AtomicBoolean();
            ServiceUpgradeReply result = journal.execute(identity,
                    () -> migration.execute(request, LoggerFactory.getLogger(getClass()), () -> false,
                            () -> exitRecorded.set(true)),
                    reply -> exitRecorded.get());

            assertThat(result.getResult()).isEqualTo(ServiceUpgradeResult.INDETERMINATE);
            assertThat(journal.revokeAndVerify(identity)).isEqualTo(exited);
            assertThatThrownBy(() -> journal.execute(identity, () -> "replayed", ignored -> true))
                    .hasMessageContaining("revoked");
        } finally {
            if (live != null) {
                terminateProcess(live);
            }
        }
    }

    @Test
    void initializeSchemaNonZeroExitRecordsFailedMigrationExit(@TempDir Path receiptRoot) throws Exception {
        Path targetDir = installedProgram("3.4.3");
        Connection connection = schemaConnection(List.of(), List.of());
        ServiceUpgradeRequest request = ServiceUpgradeRequest.newBuilder()
                .setOperation(ServiceUpgradeOperation.INITIALIZE_SCHEMA)
                .setUpgradeId("initialize-343")
                .setClusterId(1)
                .setServiceInstanceId(2)
                .setTargetInstallDir(targetDir.getFileName().toString())
                .setTargetVersion("3.4.3")
                .setTargetPackage("apache-dolphinscheduler-3.4.3-bin.tar.gz")
                .setTargetPackageSha256("a".repeat(64))
                .setExpectedSchemaFingerprint("b".repeat(64))
                .setMigrationTimeoutSeconds(60)
                .setCommandId("initialize-command")
                .build();
        DsCommandIdentity identity = new DsCommandIdentity(request.getClusterId(), request.getServiceInstanceId(),
                request.getUpgradeId(), request.getCommandId());
        DsCommandExecutionJournal journal = new DsCommandExecutionJournal(receiptRoot.resolve("commands"));
        journal.open(identity);
        DsSchemaMigration migration = new DsSchemaMigration(
                installDir -> settings(),
                (settings, expected, operation) -> operation.execute(connection, "b".repeat(64)),
                (packageName, sha256, installDir, targetVersion, upgradeId, logger) -> stagedPackage(receiptRoot, installDir, targetVersion),
                (target, configDir, settings, timeoutSeconds, cancelled, observer) -> {
                    assertThat(timeoutSeconds).isEqualTo(60);
                    observer.started(new DsSchemaMigration.ProcessIdentity(98766L, 1000L));
                    return new DsSchemaMigration.ScriptOutcome(true, true, 1);
                },
                new DsSchemaMigration.ReceiptStore(receiptRoot));

        AtomicBoolean exitRecorded = new AtomicBoolean();
        ServiceUpgradeReply result = journal.execute(identity,
                () -> migration.execute(request, LoggerFactory.getLogger(getClass()), () -> false, () -> exitRecorded.set(true)),
                reply -> exitRecorded.get());

        assertThat(result.getResult()).isEqualTo(ServiceUpgradeResult.INDETERMINATE);
        assertThat(exitRecorded).isTrue();
        assertThat(journal.revokeAndVerify(identity)).isTrue();
        assertThatThrownBy(() -> journal.execute(identity, () -> "replayed", ignored -> true))
                .hasMessageContaining("revoked");
    }

    @Test
    void unverifiedTargetSchemaRecordsFailedMigrationExit(@TempDir Path receiptRoot) throws Exception {
        Path sourceDir = installedProgram("3.4.1");
        AtomicReference<String> version = new AtomicReference<>("3.4.1");
        Connection connection = mutableSchemaConnection(version, new AtomicBoolean());
        ServiceUpgradeRequest request = migrationRequest("3.4.1", "3.4.1").toBuilder()
                .setCurrentInstallDir(sourceDir.getFileName().toString())
                .clearBlockedSourceRanges()
                .build();
        DsSchemaMigration migration = new DsSchemaMigration(
                installDir -> settings(),
                (settings, expected, operation) -> operation.execute(connection, "b".repeat(64)),
                (packageName, sha256, installDir, targetVersion, upgradeId, logger) -> stagedPackage(receiptRoot, installDir, targetVersion),
                (target, configDir, settings, timeoutSeconds, cancelled, observer) -> {
                    observer.started(new DsSchemaMigration.ProcessIdentity(98766L, 1000L));
                    version.set("3.4.3");
                    return new DsSchemaMigration.ScriptOutcome(true, true, 0);
                },
                new DsSchemaMigration.ReceiptStore(receiptRoot));
        AtomicBoolean exitRecorded = new AtomicBoolean();

        ServiceUpgradeReply reply = migration.execute(request, LoggerFactory.getLogger(getClass()), () -> false,
                () -> exitRecorded.set(true));

        assertThat(reply.getResult()).isEqualTo(ServiceUpgradeResult.INDETERMINATE);
        assertThat(reply.getDetail()).contains("target schema was not verified");
        assertThat(exitRecorded).isTrue();
    }

    @Test
    void lostSchemaLockAfterExitRecordsFailedMigrationExit(@TempDir Path receiptRoot) throws Exception {
        AtomicBoolean exitRecorded = new AtomicBoolean();
        ServiceUpgradeReply reply = runInitialize(receiptRoot, lockLostOnSecondCheck(), (target, configDir, settings, timeoutSeconds, cancelled, observer) -> {
            observer.started(new DsSchemaMigration.ProcessIdentity(98766L, 1000L));
            return new DsSchemaMigration.ScriptOutcome(true, true, 0);
        }, exitRecorded, null);

        assertThat(reply.getResult()).isEqualTo(ServiceUpgradeResult.INDETERMINATE);
        assertThat(reply.getDetail()).contains("schema lock ownership could not be confirmed");
        assertThat(exitRecorded).isTrue();
    }

    @Test
    void awaitConfirmedProcessExitClearsActiveEvenWhenTheRunnerStillReportsRunning(@TempDir Path receiptRoot) throws Exception {
        AtomicBoolean exitRecorded = new AtomicBoolean();
        ServiceUpgradeReply reply = runInitialize(receiptRoot, schemaConnection(List.of(), List.of()),
                (target, configDir, settings, timeoutSeconds, cancelled, observer) -> {
                    observer.started(new DsSchemaMigration.ProcessIdentity(98766L, 1000L));
                    return new DsSchemaMigration.ScriptOutcome(true, false, -1);
                }, exitRecorded, null);

        assertThat(reply.getResult()).isEqualTo(ServiceUpgradeResult.INDETERMINATE);
        assertThat(reply.getDetail()).contains("schema script process did not exit");
        assertThat(exitRecorded).isTrue();
    }

    @Test
    void confirmedExitReceiptWriteFailureStillNotifiesFailedExit(@TempDir Path receiptRoot) throws Exception {
        AtomicBoolean exitRecorded = new AtomicBoolean();
        AtomicBoolean scriptRan = new AtomicBoolean();
        DsSchemaReceiptStore store = new DsSchemaReceiptStore(receiptRoot) {
            @Override
            synchronized void write(Receipt receipt) throws IOException {
                if ("INDETERMINATE".equals(receipt.state()) && receipt.processExited()) {
                    throw new IOException("confirmed exit receipt failed");
                }
                super.write(receipt);
            }
        };
        Connection connection = schemaConnection(List.of(), List.of());
        ServiceUpgradeReply reply = runInitialize(receiptRoot, connection, (target, configDir, settings, timeoutSeconds, cancelled, observer) -> {
            scriptRan.set(true);
            observer.started(new DsSchemaMigration.ProcessIdentity(999_999_999L, 1000L));
            return new DsSchemaMigration.ScriptOutcome(true, false, -1);
        }, exitRecorded, store);

        assertThat(scriptRan).as("detail=%s", reply.getDetail()).isTrue();
        assertThat(exitRecorded).as("detail=%s", reply.getDetail()).isTrue();
        assertThat(reply.getResult()).isEqualTo(ServiceUpgradeResult.INDETERMINATE);
        assertThat(reply.getDetail()).contains("schema operation failed after the official script started");
    }

    @Test
    void verifiedExitedReceiptBecomesCompletedWhenTheSchemaStillMatches(@TempDir Path receiptRoot) throws Exception {
        ServiceUpgradeReply reply = rerunVerifiedReceipt(receiptRoot, "verified-ok", true);

        assertThat(reply.getResult()).isEqualTo(ServiceUpgradeResult.SCHEMA_MIGRATED);
        assertThat(reply.getSchemaVersion()).isEqualTo("3.4.3");
        assertThat(new DsSchemaReceiptStore(receiptRoot).read("verified-ok").state()).isEqualTo("COMPLETED");
    }

    @Test
    void verifiedExitedReceiptStaysVerifiedWhenRecheckRejectsTheSchema(@TempDir Path receiptRoot) throws Exception {
        ServiceUpgradeReply reply = rerunVerifiedReceipt(receiptRoot, "verified-bad", false);

        assertThat(reply.getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
        assertThat(new DsSchemaReceiptStore(receiptRoot).read("verified-bad").state()).isEqualTo("VERIFIED");
    }

    private ServiceUpgradeReply rerunVerifiedReceipt(Path receiptRoot, String upgradeId, boolean targetMatches) throws Exception {
        Path sourceDir = installedProgram("3.4.1");
        String fingerprint = "b".repeat(64);
        DsSchemaReceiptStore store = new DsSchemaReceiptStore(receiptRoot);
        store.write(new DsSchemaReceiptStore.Receipt(upgradeId, 1, 2, "MIGRATE_SCHEMA", fingerprint, "3.4.1", "3.4.1",
                "3.4.3", "apache-dolphinscheduler-3.4.3-bin.tar.gz", "a".repeat(64), "VERIFIED", true, true, 0L, 0L,
                Set.of(), "3.4.3"));
        AtomicInteger scripts = new AtomicInteger();
        Connection connection = mutableSchemaConnection(new AtomicReference<>("3.4.3"), new AtomicBoolean(targetMatches));
        ServiceUpgradeRequest request = migrationRequest("3.4.1", "3.4.1").toBuilder()
                .setUpgradeId(upgradeId)
                .setCurrentInstallDir(sourceDir.getFileName().toString())
                .clearBlockedSourceRanges()
                .build();
        DsSchemaMigration migration = new DsSchemaMigration(
                installDir -> settings(),
                (settings, expected, operation) -> operation.execute(connection, expected),
                (packageName, sha256, installDir, targetVersion, id, logger) -> stagedPackage(receiptRoot, installDir, targetVersion),
                (target, configDir, settings, timeoutSeconds, cancelled, observer) -> {
                    scripts.incrementAndGet();
                    throw new AssertionError("a verified receipt must not run the schema script");
                },
                store);
        ServiceUpgradeReply reply = migration.execute(request, LoggerFactory.getLogger(getClass()), () -> false, () -> {
            throw new AssertionError("rechecking a verified receipt is not a failed exit");
        });
        assertThat(scripts).hasValue(0);
        return reply;
    }

    @Test
    void missingCompletedReceiptAfterVerifiedExitClearsActive(@TempDir Path receiptRoot) throws Exception {
        AtomicReference<String> version = new AtomicReference<>("3.4.1");
        AtomicBoolean targetShape = new AtomicBoolean();
        Connection connection = mutableSchemaConnection(version, targetShape);
        AtomicBoolean exitRecorded = new AtomicBoolean();
        ServiceUpgradeReply reply = runSuccessfulMigration(receiptRoot, exitRecorded, version, targetShape,
                new DsSchemaReceiptStore(receiptRoot) {
                    private boolean verified;

                    @Override
                    synchronized void write(Receipt receipt) throws IOException {
                        if ("VERIFIED".equals(receipt.state())) {
                            verified = true;
                        }
                        super.write(receipt);
                    }

                    @Override
                    synchronized Receipt read(String upgradeId) throws IOException {
                        if (verified) {
                            return null;
                        }
                        return super.read(upgradeId);
                    }
                }, (settings, expected, operation) -> operation.execute(connection, "b".repeat(64)));

        assertThat(reply.getResult()).isEqualTo(ServiceUpgradeResult.INDETERMINATE);
        assertThat(reply.getDetail()).contains("durable Worker receipt is missing");
        assertThat(exitRecorded).isTrue();
    }

    @Test
    void completedReceiptWriteFailureAfterVerifiedExitClearsActive(@TempDir Path receiptRoot) throws Exception {
        AtomicReference<String> version = new AtomicReference<>("3.4.1");
        AtomicBoolean targetShape = new AtomicBoolean();
        Connection connection = mutableSchemaConnection(version, targetShape);
        AtomicBoolean exitRecorded = new AtomicBoolean();
        ServiceUpgradeReply reply = runSuccessfulMigration(receiptRoot, exitRecorded, version, targetShape,
                new DsSchemaReceiptStore(receiptRoot) {
                    @Override
                    synchronized void write(Receipt receipt) throws IOException {
                        if ("COMPLETED".equals(receipt.state())) {
                            throw new IOException("completed receipt failed");
                        }
                        super.write(receipt);
                    }
                }, (settings, expected, operation) -> operation.execute(connection, "b".repeat(64)));

        assertThat(reply.getResult()).isEqualTo(ServiceUpgradeResult.INDETERMINATE);
        assertThat(exitRecorded).isTrue();
    }

    @Test
    void lockReleaseFailureAfterVerifiedExitClearsActive(@TempDir Path receiptRoot) throws Exception {
        AtomicReference<String> version = new AtomicReference<>("3.4.1");
        AtomicBoolean targetShape = new AtomicBoolean();
        Connection connection = mutableSchemaConnection(version, targetShape);
        AtomicBoolean exitRecorded = new AtomicBoolean();
        ServiceUpgradeReply reply = runSuccessfulMigration(receiptRoot, exitRecorded, version, targetShape,
                new DsSchemaMigration.ReceiptStore(receiptRoot), (settings, expected, operation) -> {
                    operation.execute(connection, "b".repeat(64));
                    throw new DsMySqlLockSession.LockReleaseException("b".repeat(64), new SQLException("release failed"));
                });

        assertThat(reply.getResult()).isEqualTo(ServiceUpgradeResult.INDETERMINATE);
        assertThat(reply.getDetail()).contains("schema lock release is uncertain");
        assertThat(exitRecorded).isTrue();
    }

    @Test
    void databaseInspectionFailureAfterExitRecordsFailedMigrationExit(@TempDir Path receiptRoot) throws Exception {
        AtomicBoolean scriptDone = new AtomicBoolean();
        Connection connection = schemaConnection(List.of(), List.of());
        Statement statement = mock(Statement.class);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery(anyString())).thenAnswer(invocation -> {
            if (scriptDone.get()) {
                throw new SQLException("inspect failed");
            }
            String sql = invocation.getArgument(0);
            if ("SHOW TABLES".equals(sql) || sql.startsWith("SELECT version FROM t_ds_version")) {
                return rows(List.of());
            }
            throw new SQLException("unexpected SQL: " + sql);
        });
        AtomicBoolean exitRecorded = new AtomicBoolean();

        ServiceUpgradeReply reply = runInitialize(receiptRoot, connection, (target, configDir, settings, timeoutSeconds, cancelled, observer) -> {
            observer.started(new DsSchemaMigration.ProcessIdentity(98766L, 1000L));
            scriptDone.set(true);
            return new DsSchemaMigration.ScriptOutcome(true, true, 0);
        }, exitRecorded, null);

        assertThat(reply.getResult()).isEqualTo(ServiceUpgradeResult.INDETERMINATE);
        assertThat(reply.getDetail()).contains("database verification failed");
        assertThat(exitRecorded).isTrue();
    }

    @Test
    void incompleteProcessReceiptAfterExitRecordsFailedMigrationExit(@TempDir Path receiptRoot) throws Exception {
        AtomicBoolean exitRecorded = new AtomicBoolean();
        ServiceUpgradeReply reply = runInitialize(receiptRoot, schemaConnection(List.of(), List.of()),
                (target, configDir, settings, timeoutSeconds, cancelled, observer) -> {
                    observer.started(new DsSchemaMigration.ProcessIdentity(98766L, 1000L));
                    try {
                        observer.observed(Set.of(new DsSchemaMigration.ProcessIdentity(98767L, 1001L)));
                    } catch (IOException expected) {
                        assertThat(expected).hasMessageContaining("receipt update failed");
                    }
                    return new DsSchemaMigration.ScriptOutcome(true, true, 0);
                }, exitRecorded, new ThirdWriteFails(receiptRoot));

        assertThat(reply.getResult()).isEqualTo(ServiceUpgradeResult.INDETERMINATE);
        assertThat(reply.getDetail()).contains("process tree receipt was incomplete");
        assertThat(exitRecorded).isTrue();
    }

    @Test
    void processObservationPublishesOnlyNewIdentitiesAndDoesNotEscape() throws Exception {
        Set<DsSchemaMigration.ProcessIdentity> recorded = new HashSet<>();
        DsSchemaMigration.ProcessIdentity starter = new DsSchemaMigration.ProcessIdentity(10L, 1000L);
        recorded.add(starter);
        AtomicInteger observed = new AtomicInteger();
        AtomicInteger failed = new AtomicInteger();
        DsSchemaMigration.ProcessObserver observer = new DsSchemaMigration.ProcessObserver() {
            @Override
            public void started(DsSchemaMigration.ProcessIdentity process) {
            }

            @Override
            public void observed(Set<DsSchemaMigration.ProcessIdentity> processes) throws IOException {
                if (observed.incrementAndGet() == 2) {
                    throw new IOException("receipt");
                }
            }

            @Override
            public void observationFailed() {
                failed.incrementAndGet();
            }
        };

        DsProcessTreeRunner.publishNewProcessIdentities(recorded, Set.of(starter), observer);
        DsProcessTreeRunner.publishNewProcessIdentities(recorded,
                Set.of(starter, new DsSchemaMigration.ProcessIdentity(11L, 1001L)), observer);
        DsProcessTreeRunner.publishNewProcessIdentities(recorded,
                Set.of(starter, new DsSchemaMigration.ProcessIdentity(11L, 1001L),
                        new DsSchemaMigration.ProcessIdentity(12L, 1002L)),
                observer);

        assertThat(observed).hasValue(2);
        assertThat(failed).hasValue(1);
        assertThat(DsProcessTreeRunner.OBSERVATION_POLL_MILLIS).isEqualTo(250L);
        var script = DsProcessTreeRunner.class.getDeclaredField("READ_DATASOURCE_ENV");
        script.setAccessible(true);
        assertThat(script.get(null).toString()).startsWith("source /etc/profile >/dev/null 2>&1 || true;");
    }

    @Test
    void reusedProcessGroupIdWithADifferentStartTimeIsNotTheRecordedMigration() {
        DsSchemaMigration.ProcessIdentity recordedProcess = new DsSchemaMigration.ProcessIdentity(50L, 1000L);
        DsSchemaReceiptStore.Receipt receipt = new DsSchemaReceiptStore.Receipt("upgrade", 1, 2, "MIGRATE_SCHEMA",
                "f".repeat(64), "3.4.1", "3.4.1", "3.4.3", "pkg", "a".repeat(64), "IN_PROGRESS", true, false,
                50L, 1000L, Set.of(recordedProcess), "");

        assertThat(DsProcessTreeRunner.recordedProcessGroupStillAlive(
                Set.of(new DsSchemaMigration.ProcessIdentity(50L, 2000L)), receipt)).isFalse();
        assertThat(DsProcessTreeRunner.recordedProcessGroupStillAlive(Set.of(recordedProcess), receipt)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void scriptDeadlineAndCancellationTerminateTheObservedProcess(boolean cancel) throws Exception {
        Process process = startSleep("30");
        try {
            long start = System.nanoTime();
            var outcome = assertTimeoutPreemptively(Duration.ofSeconds(8),
                    () -> DsProcessTreeRunner.watchUpgradeProcess(process, 0L, cancel ? 180 : 1, () -> cancel,
                            ignored -> {
                            }, (pgid, tree) -> {
                            }));
            if (!cancel) {
                assertThat(System.nanoTime() - start).isGreaterThanOrEqualTo(TimeUnit.SECONDS.toNanos(1));
            }
            assertThat(outcome.started()).isTrue();
            assertThat(outcome.processExited()).isTrue();
            assertThat(outcome.exitCode()).isEqualTo(-1);
            assertThat(process.isAlive()).isFalse();
        } finally {
            terminateProcess(process);
        }
    }

    @Test
    void procCollectionFailureLeavesTheSchemaScriptRunningAndMarksObservationFailed() {
        Process process = startSleep("1");
        try {
            AtomicInteger failed = new AtomicInteger();
            DsSchemaMigration.ProcessObserver observer = new DsSchemaMigration.ProcessObserver() {
                @Override
                public void started(DsSchemaMigration.ProcessIdentity ignored) {
                }

                @Override
                public void observationFailed() {
                    failed.incrementAndGet();
                }
            };
            DsSchemaMigration.ScriptOutcome outcome = assertTimeoutPreemptively(Duration.ofSeconds(10),
                    () -> DsProcessTreeRunner.watchUpgradeProcess(process, process.pid(), 180, () -> false, observer,
                            (processGroupId, processTree) -> {
                                throw new IOException("proc scan failed");
                            }));

            assertThat(failed.get()).isPositive();
            assertThat(outcome.started()).isTrue();
            assertThat(outcome.processExited()).isTrue();
            assertThat(outcome.exitCode()).isZero();
            assertThat(process.isAlive()).isFalse();
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    @Test
    void unregisteredSameGroupChildStaysAliveUntilTheLeaderIdentityIsReused() {
        DsSchemaMigration.ProcessIdentity recordedProcess = new DsSchemaMigration.ProcessIdentity(50L, 1000L);
        DsSchemaReceiptStore.Receipt receipt = new DsSchemaReceiptStore.Receipt("upgrade", 1, 2, "MIGRATE_SCHEMA",
                "f".repeat(64), "3.4.1", "3.4.1", "3.4.3", "pkg", "a".repeat(64), "IN_PROGRESS", true, false,
                50L, 1000L, Set.of(recordedProcess), "");

        assertThat(DsProcessTreeRunner.recordedProcessGroupStillAlive(
                Set.of(new DsSchemaMigration.ProcessIdentity(51L, 1050L)), receipt)).isTrue();
        assertThat(DsProcessTreeRunner.recordedProcessGroupStillAlive(
                Set.of(new DsSchemaMigration.ProcessIdentity(50L, 9999L),
                        new DsSchemaMigration.ProcessIdentity(51L, 9999L)),
                receipt)).isFalse();
    }

    @Test
    void startupGateUsesTheDedicated343StructureRule(@TempDir Path receiptRoot) throws Exception {
        Path installDir = installedProgram("3.4.3");
        AtomicReference<String> version = new AtomicReference<>("3.4.3");
        AtomicBoolean targetShape = new AtomicBoolean();
        Connection connection = mutableSchemaConnection(version, targetShape);
        DsSchemaMigration migration = new DsSchemaMigration(
                ignored -> settings(),
                (settings, expected, operation) -> operation.execute(connection, "b".repeat(64)),
                (packageName, sha256, targetDir, targetVersion, upgradeId, logger) -> {
                    throw new AssertionError("startup verification must not stage a package");
                },
                (target, configDir, settings, timeoutSeconds, cancelled, observer) -> {
                    throw new AssertionError("startup verification must not execute a script");
                },
                new DsSchemaMigration.ReceiptStore(receiptRoot));

        var rejected = migration.verifyInstalledSchema(installDir.toFile(), LoggerFactory.getLogger(getClass()));
        targetShape.set(true);
        var accepted = migration.verifyInstalledSchema(installDir.toFile(), LoggerFactory.getLogger(getClass()));

        assertThat(rejected.isSuccess()).isFalse();
        assertThat(rejected.getExecOut()).contains("expected column and index structure");
        assertThat(accepted.isSuccess()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2})
    void schemaLocksDistinguishDatabasesOnTheSameServerAccordingToCatalogCaseRules(int mode) throws Exception {
        String first = schemaLockName("Ds_Test", mode);
        assertThat(first).startsWith("ds-schema:").hasSize(64);
        assertThat(schemaLockName("Ds_Test", mode)).isEqualTo(first);
        assertThat(schemaLockName("Ds_Other", mode)).isNotEqualTo(first);
        String lowerCase = schemaLockName("ds_test", mode);
        if (mode == 0) {
            assertThat(lowerCase).isNotEqualTo(first);
        } else {
            assertThat(lowerCase).isEqualTo(first);
        }
    }

    private String schemaLockName(String database, int mode) throws Exception {
        var session = startupSession(seconds -> true, database, mode);
        try (var driver = mockStatic(DriverManager.class)) {
            driver.when(() -> DriverManager.getConnection(anyString(), any(Properties.class))).thenReturn(session.connection());
            new DsMySqlLockSession().withLock(settings(), null, (connection, fingerprint) -> ServiceUpgradeReply.getDefaultInstance());
        }
        var name = ArgumentCaptor.forClass(String.class);
        verify(session.acquire()).setString(eq(1), name.capture());
        verify(session.release()).setString(1, name.getValue());
        return name.getValue();
    }

    @Test
    void startupWaitsForAnotherSessionToFinishCheckingTheSameSchema(@TempDir Path receiptRoot) throws Exception {
        Path installed = installedProgram("3.4.3");
        var migration = migration(new DsMySqlLockSession(), receiptRoot);
        var contended = new CountDownLatch(1);
        var released = new CountDownLatch(1);
        var holder = startupSession(seconds -> true);
        when(holder.release().executeQuery()).thenAnswer(invocation -> {
            released.countDown();
            return lockResult(true);
        });
        var contender = startupSession(seconds -> {
            contended.countDown();
            return seconds > 0 && released.await(seconds, TimeUnit.SECONDS);
        });

        var second = new FutureTask<>(() -> verifyStartup(migration, installed, contender));
        try (var executor = Executors.newSingleThreadExecutor(); var driver = mockStatic(DriverManager.class)) {
            driver.when(() -> DriverManager.getConnection(anyString(), any(Properties.class))).thenReturn(holder.connection());
            new DsMySqlLockSession().withLock(settings(), null, (connection, fingerprint) -> {
                executor.execute(second);
                assertThat(contended.await(10, TimeUnit.SECONDS)).isTrue();
                return ServiceUpgradeReply.getDefaultInstance();
            });
            assertThat(second.get(10, TimeUnit.SECONDS).isSuccess()).as("startup after short contention").isTrue();
            verify(contender.release()).executeQuery();
            var lockName = ArgumentCaptor.forClass(String.class);
            verify(holder.acquire()).setString(eq(1), lockName.capture());
            assertThat(lockName.getValue()).startsWith("ds-schema:");
            verify(contender.acquire()).setString(1, lockName.getValue());
            verify(contender.acquire()).setInt(2, 3);
            verify(holder.connection()).close();
            verify(contender.connection()).close();
        }
    }

    @Test
    void startupLockTimeoutRejectsWithoutReleasingAnotherSessionLock(@TempDir Path receiptRoot) throws Exception {
        var busy = startupSession(seconds -> false);
        var result = verifyStartup(migration(new DsMySqlLockSession(), receiptRoot), installedProgram("3.4.3"), busy);
        assertThat(result.isSuccess()).isFalse();
        verify(busy.acquire()).setInt(2, 3);
        verify(busy.release(), never()).executeQuery();
        verify(busy.connection()).close();
    }

    @Test
    void startupCancelledWhileWaitingReleasesLockAndDoesNotStart(@TempDir Path receiptRoot) throws Exception {
        try (var context = Context.current().withCancellation()) {
            var session = startupSession(seconds -> {
                context.cancel(null);
                return true;
            });
            var result = context.call(() -> verifyStartup(migration(new DsMySqlLockSession(), receiptRoot),
                    installedProgram("3.4.3"), session));
            assertThat(result.isSuccess()).isFalse();
            assertThat(result.getExecOut()).contains("取消");
            verify(session.release()).executeQuery();
            verify(session.connection()).close();
        }
    }

    @Test
    void startupStillRejectsDifferentInstalledVersionAfterLockAcquisition(@TempDir Path receiptRoot) throws Exception {
        var session = startupSession(seconds -> true);
        var result = verifyStartup(migration(new DsMySqlLockSession(), receiptRoot), installedProgram("3.4.1"), session);
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getExecOut()).contains("does not match the database schema");
        verify(session.release()).executeQuery();
    }

    @Test
    void startupRejectsFailedLockReleaseEvenWithMatchingVersion(@TempDir Path receiptRoot) throws Exception {
        var session = startupSession(seconds -> true);
        var failed = lockResult(false);
        when(session.release().executeQuery()).thenReturn(failed);
        var result = verifyStartup(migration(new DsMySqlLockSession(), receiptRoot), installedProgram("3.4.3"), session);
        assertThat(result.isSuccess()).isFalse();
        verify(session.release()).executeQuery();
        verify(session.connection()).close();
    }

    private ExecResult verifyStartup(DsSchemaMigration migration, Path installed, StartupSession session) {
        try (var driver = mockStatic(DriverManager.class)) {
            driver.when(() -> DriverManager.getConnection(anyString(), any(Properties.class))).thenReturn(session.connection());
            return migration.verifyInstalledSchema(installed.toFile(), LoggerFactory.getLogger(getClass()));
        }
    }

    @FunctionalInterface
    private interface AcquireLock {
        boolean acquire(int seconds) throws InterruptedException;
    }

    private record StartupSession(Connection connection, PreparedStatement acquire, PreparedStatement release) {
    }

    private static StartupSession startupSession(AcquireLock acquire) throws Exception {
        return startupSession(acquire, "dolphinscheduler_test", 0);
    }

    private static StartupSession startupSession(AcquireLock acquire, String database, int mode) throws Exception {
        Connection connection = mutableSchemaConnection(new AtomicReference<>("3.4.3"), new AtomicBoolean(true));
        ResultSet identity = mock(ResultSet.class);
        when(identity.next()).thenReturn(true);
        when(identity.getString(1)).thenReturn("test-server");
        when(identity.getString(2)).thenReturn("3306");
        when(identity.getString(3)).thenReturn(database);
        when(identity.getInt(4)).thenReturn(mode);
        Statement statement = connection.createStatement();
        doReturn(identity).when(statement).executeQuery(
                "SELECT @@server_uuid, @@port, DATABASE(), @@lower_case_table_names");
        PreparedStatement get = mock(PreparedStatement.class);
        doReturn(get).when(connection).prepareStatement("SELECT GET_LOCK(?, ?)");
        var wait = new AtomicInteger();
        doAnswer(invocation -> {
            wait.set(invocation.getArgument(1));
            return null;
        }).when(get).setInt(eq(2), anyInt());
        when(get.executeQuery()).thenAnswer(invocation -> lockResult(acquire.acquire(wait.get())));
        PreparedStatement unlock = mock(PreparedStatement.class);
        doReturn(unlock).when(connection).prepareStatement("SELECT RELEASE_LOCK(?)");
        var released = lockResult(true);
        when(unlock.executeQuery()).thenReturn(released);
        return new StartupSession(connection, get, unlock);
    }

    private static ResultSet lockResult(boolean success) throws SQLException {
        ResultSet result = mock(ResultSet.class);
        when(result.next()).thenReturn(true);
        when(result.getInt(1)).thenReturn(success ? 1 : 0);
        return result;
    }

    @Test
    void startupRejectsBrokenColumnOrIndexDefinitions(@TempDir Path receiptRoot) throws Exception {
        Path installed = installedProgram("3.4.3");
        Connection valid = mutableSchemaConnection(new AtomicReference<>("3.4.3"), new AtomicBoolean(true));
        DsSchemaMigration validMigration = migration((settings, expected, operation) -> operation.execute(valid, "c".repeat(64)), receiptRoot);
        assertThat(validMigration.verifyInstalledSchema(installed.toFile(), LoggerFactory.getLogger(getClass())).isSuccess()).isTrue();
        for (String defect : List.of("wrong-default", "nullable", "wrong-type", "wrong-direction", "wrong-order", "missing-index")) {
            Connection connection = mutableSchemaConnection(new AtomicReference<>("3.4.3"), new AtomicBoolean(true), defect);
            DsSchemaMigration migration = migration((settings, expected, operation) -> operation.execute(connection, "c".repeat(64)), receiptRoot);
            var result = migration.verifyInstalledSchema(installed.toFile(), LoggerFactory.getLogger(getClass()));
            assertThat(result.isSuccess()).as("startup gate rejects %s", defect).isFalse();
            assertThat(result.getExecOut()).as("structure rule evaluated for %s", defect)
                    .contains("expected column and index structure");
        }
    }

    @Test
    void startupRejectsDirectSymlinkBeforeReadingDatabase(@TempDir Path receiptRoot) throws Exception {
        Path installed = installedProgram("3.4.3");
        Path link = installed.resolveSibling(installed.getFileName() + "-link");
        Files.createSymbolicLink(link, installed.getFileName());
        installDirectories.add(link);
        DsSchemaMigration migration = migration((settings, expected, operation) -> {
            throw new AssertionError("linked program directory must not reach the database");
        }, receiptRoot);
        assertThat(migration.verifyInstalledSchema(link.toFile(), LoggerFactory.getLogger(getClass())).isSuccess()).isFalse();
    }

    @Test
    void targetSchemaWithoutWorkerReceiptIsIndeterminateAndDoesNotRunScript(@TempDir Path receiptRoot) throws Exception {
        Path sourceDir = installedProgram("3.4.1");
        AtomicInteger scriptRuns = new AtomicInteger();
        Connection connection = mutableSchemaConnection(new AtomicReference<>("3.4.3"), new AtomicBoolean(true));
        DsSchemaMigration migration = new DsSchemaMigration(
                installDir -> settings(),
                (settings, expected, operation) -> operation.execute(connection, "b".repeat(64)),
                (packageName, sha256, installDir, version, upgradeId, logger) -> stagedPackage(receiptRoot, installDir, version),
                (target, configDir, settings, timeoutSeconds, cancelled, observer) -> {
                    scriptRuns.incrementAndGet();
                    return new DsSchemaMigration.ScriptOutcome(true, true, 0);
                },
                new DsSchemaMigration.ReceiptStore(receiptRoot));

        ServiceUpgradeReply reply = migration.execute(migrationRequest("3.4.1", "3.4.1").toBuilder()
                .setCurrentInstallDir(sourceDir.getFileName().toString())
                .clearBlockedSourceRanges()
                .build(), LoggerFactory.getLogger(getClass()));

        assertThat(reply.getResult()).isEqualTo(ServiceUpgradeResult.INDETERMINATE);
        assertThat(reply.getDetail()).contains("without a successful Worker receipt");
        assertThat(scriptRuns).hasValue(0);
    }

    @Test
    void invalidOrMismatchedPackageShaRejectsBeforeScriptExecution(@TempDir Path receiptRoot) throws Exception {
        Path sourceDir = installedProgram("3.4.1");
        AtomicInteger packageStages = new AtomicInteger();
        AtomicInteger databaseCalls = new AtomicInteger();
        AtomicInteger scriptRuns = new AtomicInteger();
        DsSchemaMigration migration = new DsSchemaMigration(
                installDir -> settings(),
                (settings, expected, operation) -> {
                    databaseCalls.incrementAndGet();
                    return null;
                },
                (packageName, sha256, installDir, version, upgradeId, logger) -> {
                    packageStages.incrementAndGet();
                    throw new IOException("DolphinScheduler target package SHA-256 does not match");
                },
                (target, configDir, settings, timeoutSeconds, cancelled, observer) -> {
                    scriptRuns.incrementAndGet();
                    return new DsSchemaMigration.ScriptOutcome(true, true, 0);
                },
                new DsSchemaMigration.ReceiptStore(receiptRoot));
        ServiceUpgradeRequest validRequest = migrationRequest("3.4.1", "3.4.1").toBuilder()
                .setCurrentInstallDir(sourceDir.getFileName().toString())
                .clearBlockedSourceRanges()
                .build();

        ServiceUpgradeReply invalidSha = migration.execute(validRequest.toBuilder()
                .setTargetPackageSha256("not-a-sha")
                .build(), LoggerFactory.getLogger(getClass()));
        ServiceUpgradeReply mismatch = migration.execute(validRequest, LoggerFactory.getLogger(getClass()));

        assertThat(invalidSha.getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
        assertThat(mismatch.getResult()).isEqualTo(ServiceUpgradeResult.REJECTED);
        assertThat(packageStages).hasValue(1);
        assertThat(databaseCalls).hasValue(0);
        assertThat(scriptRuns).hasValue(0);
    }

    @Test
    void scriptEnvironmentIgnoresInheritedDatabaseAndJvmOverrides() {
        DsSchemaMigration.DataSourceSettings settings = settings();
        Map<String, String> environment = DsSchemaMigration.schemaScriptEnvironment(settings, Path.of("/tmp/ds-config"));

        assertThat(environment).containsOnlyKeys("PATH", "DOLPHINSCHEDULER_HOME", "DOCKER", "DATABASE", "JAVA_HOME",
                "SPRING_DATASOURCE_URL", "SPRING_DATASOURCE_USERNAME", "SPRING_DATASOURCE_PASSWORD",
                "SPRING_DATASOURCE_DRIVER_CLASS_NAME");
        assertThat(environment.get("JAVA_HOME")).isEqualTo(settings.javaHome());
        assertThat(environment.get("DATABASE")).isEqualTo("mysql");
        assertThat(environment.get("SPRING_DATASOURCE_URL")).isEqualTo(settings.url());
        assertThat(environment.get("DOLPHINSCHEDULER_HOME")).isEqualTo("/tmp/ds-config");
    }

    @Test
    void dataSourceDescriptionDoesNotExposeConnectionDetails() {
        var settings = new DsSchemaMigration.DataSourceSettings("jdbc:mysql://private-db:3306/ds", "db-user", "test-secret", "/opt/jdk");
        assertThat(settings.toString()).contains("DataSourceSettings", "<redacted>")
                .doesNotContain("private-db", "db-user", "test-secret");
        assertThat(settings.password()).isEqualTo("test-secret");
    }

    @Test
    void jdbcUrlForcesReconnectOffAndRejectsMultiHostEndpoints() {
        DsSchemaMigration.DataSourceSettings safe = new DsSchemaMigration.DataSourceSettings(
                "jdbc:mysql://db01:3306/ds?autoReconnect=true&autoReconnectForPools=true&useUnicode=true",
                "ds", "secret", "/opt/jdk8");

        assertThat(safe.url()).contains("autoReconnect=false", "autoReconnectForPools=false", "useUnicode=true");
        assertThat(safe.url()).doesNotContain("autoReconnect=true", "autoReconnectForPools=true");
        assertThatThrownBy(() -> new DsSchemaMigration.DataSourceSettings(
                "jdbc:mysql://db01:3306,db02:3306/ds", "ds", "secret", "/opt/jdk8"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DsSchemaMigration.DataSourceSettings(
                "jdbc:mysql://db01:3306/ds?user=other", "ds", "secret", "/opt/jdk8"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void schemaLockRemainsHeldUntilRecordedWriterProcessExits(@TempDir Path receiptRoot) throws Exception {
        Path sourceDir = installedProgram("3.4.1");
        AtomicBoolean lockHeld = new AtomicBoolean();
        AtomicReference<Process> writer = new AtomicReference<>();
        AtomicInteger scriptRuns = new AtomicInteger();
        DsSchemaMigration migration = new DsSchemaMigration(
                installDir -> settings(),
                (settings, expected, operation) -> {
                    lockHeld.set(true);
                    try {
                        return operation.execute(schemaConnectionUnchecked(coreTables(), "3.4.1"), "d".repeat(64));
                    } finally {
                        lockHeld.set(false);
                    }
                },
                (packageName, sha256, installDir, version, upgradeId, logger) -> {
                    Path root = Files.createTempDirectory(receiptRoot, "stage-");
                    Path packageRoot = root.resolve(installDir);
                    Files.createDirectories(packageRoot.resolve("tools/sql/sql"));
                    Files.writeString(packageRoot.resolve("tools/sql/sql/soft_version"), version);
                    Path script = packageRoot.resolve("tools/bin/upgrade-schema.sh");
                    Files.createDirectories(script.getParent());
                    Files.writeString(script, "#!/usr/bin/env bash\nexit 0\n");
                    return new DsSchemaPackage.StagedPackage(root, packageRoot, script, version);
                },
                (target, configDir, settings, timeoutSeconds, cancelled, observer) -> {
                    scriptRuns.incrementAndGet();
                    Process process = new ProcessBuilder("/bin/sleep", "2").start();
                    writer.set(process);
                    observer.started(new DsSchemaMigration.ProcessIdentity(process.pid(),
                            process.toHandle().info().startInstant().orElseThrow().toEpochMilli()));
                    return new DsSchemaMigration.ScriptOutcome(true, false, -1);
                },
                new DsSchemaMigration.ReceiptStore(receiptRoot));

        CompletableFuture<ServiceUpgradeReply> result = CompletableFuture.supplyAsync(() -> migration.execute(
                migrationRequest("3.4.1", "3.4.1").toBuilder()
                        .setCurrentInstallDir(sourceDir.getFileName().toString())
                        .clearBlockedSourceRanges()
                        .build(),
                LoggerFactory.getLogger(getClass())));

        long lockDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (writer.get() == null && !result.isDone() && System.nanoTime() < lockDeadline) {
            Thread.sleep(25L);
        }
        assertThat(writer.get()).isNotNull();
        assertThat(lockHeld).isTrue();
        assertThat(writer.get().isAlive()).isTrue();
        ServiceUpgradeReply reply = result.get(4, TimeUnit.SECONDS);
        writer.get().waitFor();
        assertThat(scriptRuns).hasValue(1);
        assertThat(lockHeld).isFalse();
        assertThat(writer.get().isAlive()).isFalse();
        assertThat(reply.getResult()).isEqualTo(ServiceUpgradeResult.INDETERMINATE);
        assertThat(reply.getDetail()).contains("process did not exit");
    }

    @Test
    void terminateProcessTreeRecoversFromTransientGroupScanFailureAndRespectsTimeout() throws Exception {
        Process recoverable = new ProcessBuilder("/bin/sleep", "30").start();
        try {
            AtomicInteger rounds = new AtomicInteger();
            boolean stopped = DsProcessTreeRunner.terminateProcessTree(
                    recoverable, 0L, new java.util.HashSet<>(), pid -> {
                    },
                    (pgid, tree) -> {
                        if (rounds.incrementAndGet() == 1) {
                            throw new IOException("transient /proc failure");
                        }
                    }, 300L, 1000L);
            assertThat(stopped).isTrue();
            assertThat(recoverable.isAlive()).isFalse();
        } finally {
            recoverable.destroyForcibly();
        }

        Process stubborn = new ProcessBuilder("/bin/sleep", "30").start();
        try {
            long startNanos = System.nanoTime();
            boolean terminated = DsProcessTreeRunner.terminateProcessTree(
                    stubborn, 0L, new java.util.HashSet<>(), pid -> {
                    },
                    (pgid, tree) -> {
                        throw new IOException("persistent /proc failure");
                    }, 50L, 120L);
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            assertThat(terminated).isFalse();
            assertThat(elapsedMillis).isLessThan(3000L);
        } finally {
            stubborn.destroyForcibly();
            stubborn.waitFor(2, TimeUnit.SECONDS);
        }
    }

    @Test
    void processGroupMembersSkipsUnrelatedAccessDeniedStatWithoutSelfMatch(@TempDir Path procRoot) throws Exception {
        Path pidDir = Files.createDirectories(procRoot.resolve("4242"));
        Path stat = Files.writeString(pidDir.resolve("stat"), "4242 (sleep) S 1 100 100");
        java.nio.file.attribute.PosixFilePermissions.fromString("---------");
        Files.setPosixFilePermissions(stat, java.util.EnumSet.noneOf(java.nio.file.attribute.PosixFilePermission.class));
        try {
            assertThat(DsProcessTreeRunner.processGroupMembers(procRoot, 100L)).isEmpty();
        } finally {
            Files.setPosixFilePermissions(stat,
                    java.util.EnumSet.of(java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                            java.nio.file.attribute.PosixFilePermission.OWNER_WRITE));
        }
    }

    @Test
    void processGroupMembersSkipsAccessDeniedDirectoryThatDisappears(@TempDir Path procRoot) throws Exception {
        Path self = Files.createDirectories(procRoot.resolve("self"));
        Path pidDir = Files.createDirectories(procRoot.resolve("4242"));
        Path stat = Files.writeString(pidDir.resolve("stat"), "4242 (sleep) S 1 100 100");
        Files.setPosixFilePermissions(stat, java.util.EnumSet.noneOf(java.nio.file.attribute.PosixFilePermission.class));
        AtomicBoolean ownerLookup = new AtomicBoolean();
        try (MockedStatic<Files> files = mockStatic(Files.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
            files.when(() -> Files.getOwner(pidDir)).thenAnswer(invocation -> {
                ownerLookup.set(true);
                throw new NoSuchFileException(pidDir.toString());
            });
            try {
                assertThat(DsProcessTreeRunner.processGroupMembers(procRoot, 100L)).isEmpty();
            } finally {
                Files.setPosixFilePermissions(stat,
                        java.util.EnumSet.of(java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                                java.nio.file.attribute.PosixFilePermission.OWNER_WRITE));
            }
        }
        assertThat(ownerLookup).isTrue();
        assertThat(self).isDirectory();
    }

    @Test
    void schemaPackageResolvesUniqueMysqlConnectorGlobAndRejectsMissingOrAmbiguous(@TempDir Path installRoot) throws Exception {
        Path libDir = Files.createDirectories(installRoot.resolve("datasophon-worker/lib"));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> DsSchemaPackage.findWorkerMysqlConnector(installRoot))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("unavailable");

        Path jar1 = Files.writeString(libDir.resolve("mysql-connector-j-8.4.0.jar"), "jar");
        assertThat(DsSchemaPackage.findWorkerMysqlConnector(installRoot)).isEqualTo(jar1);

        Files.writeString(libDir.resolve("mysql-connector-j-9.0.0.jar"), "jar2");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> DsSchemaPackage.findWorkerMysqlConnector(installRoot))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("Multiple Worker MySQL Connector/J");
    }

    private DsSchemaMigration migration(DsSchemaMigration.DatabaseAccess databaseAccess, Path receiptRoot) {
        return new DsSchemaMigration(installDir -> settings(), databaseAccess,
                (packageName, sha256, installDir, version, upgradeId, logger) -> {
                    throw new AssertionError("schema inspection must not download a target package");
                },
                (target, configDir, settings, timeoutSeconds, cancelled, observer) -> {
                    throw new AssertionError("schema inspection must not execute a script");
                },
                new DsSchemaMigration.ReceiptStore(receiptRoot));
    }

    private DsSchemaMigration readOnlyMigration(DsSchemaMigration.DatabaseAccess databaseAccess,
                                                DsSchemaMigration.ReceiptStore receiptStore) {
        return new DsSchemaMigration(installDir -> settings(), databaseAccess,
                (packageName, sha256, installDir, version, upgradeId, logger) -> {
                    throw new AssertionError("read-only schema verification must not stage a package");
                },
                (target, configDir, settings, timeoutSeconds, cancelled, observer) -> {
                    throw new AssertionError("read-only schema verification must not execute a script");
                },
                receiptStore);
    }

    private Path installedProgram(String version) throws IOException {
        Path root = Path.of(Constants.INSTALL_PATH).toAbsolutePath().normalize();
        Files.createDirectories(root);
        Path installDir = Files.createTempDirectory(root, "b1-ds-source-");
        installDirectories.add(installDir);
        Path marker = installDir.resolve("tools/sql/sql/soft_version");
        Files.createDirectories(marker.getParent());
        Files.writeString(marker, version + "\n");
        return installDir;
    }

    private static DsSchemaMigration.DataSourceSettings settings() {
        return new DsSchemaMigration.DataSourceSettings("jdbc:mysql://db01:3306/dolphinscheduler?useUnicode=true",
                "ds_user", "secret", System.getProperty("java.home"));
    }

    private static ServiceUpgradeRequest inspectRequest(String currentDir, String sourceProgramVersion) {
        return ServiceUpgradeRequest.newBuilder()
                .setOperation(ServiceUpgradeOperation.INSPECT_SCHEMA)
                .setUpgradeId("inspect-343")
                .setClusterId(1)
                .setServiceInstanceId(2)
                .setCurrentInstallDir(currentDir)
                .setSourceProgramVersion(sourceProgramVersion)
                .build();
    }

    private static ServiceUpgradeRequest quiescenceRequest(String currentDir, String upgradeId, Boolean dispatched) {
        ServiceUpgradeRequest.Builder builder = ServiceUpgradeRequest.newBuilder()
                .setOperation(ServiceUpgradeOperation.VERIFY_MIGRATION_QUIESCENCE)
                .setUpgradeId(upgradeId)
                .setClusterId(1)
                .setServiceInstanceId(2)
                .setCurrentInstallDir(currentDir)
                .setSourceProgramVersion("3.4.1")
                .setTargetPackageSha256("a".repeat(64))
                .setExpectedSchemaFingerprint("b".repeat(64));
        if (dispatched != null) {
            builder.setSchemaMutationDispatched(dispatched);
        }
        return builder.build();
    }

    private static ServiceUpgradeRequest migrationRequest(String sourceSchemaVersion, String sourceProgramVersion) {
        ServiceUpgradeRequest.Builder builder = ServiceUpgradeRequest.newBuilder()
                .setOperation(ServiceUpgradeOperation.MIGRATE_SCHEMA)
                .setUpgradeId("migrate-343")
                .setClusterId(1)
                .setServiceInstanceId(2)
                .setCurrentInstallDir("old-ds")
                .setSourceProgramVersion(sourceProgramVersion)
                .setSourceSchemaVersion(sourceSchemaVersion)
                .setTargetInstallDir("new-ds")
                .setTargetVersion("3.4.3")
                .setTargetPackage("apache-dolphinscheduler-3.4.3-bin.tar.gz")
                .setTargetPackageSha256("a".repeat(64))
                .setExpectedSchemaFingerprint("b".repeat(64))
                .setMinimumSourceVersion("3.0.0")
                .addBlockedSourceRanges(ServiceSourceVersionRange.newBuilder()
                        .setMinimumInclusive("3.0.0")
                        .setMaximumExclusive("3.2.0")
                        .setReason("resource center rebuild")
                        .build());
        return builder.build();
    }

    private static void terminateProcess(Process process) throws InterruptedException {
        process.destroyForcibly();
        assertThat(process.waitFor(5, TimeUnit.SECONDS)).isTrue();
    }

    private static final class SimulatedWorkerDeath extends Error {

        private static final long serialVersionUID = 1L;
    }

    private ServiceUpgradeReply runSuccessfulMigration(Path receiptRoot, AtomicBoolean exitRecorded,
                                                       AtomicReference<String> version, AtomicBoolean targetShape,
                                                       DsSchemaReceiptStore receiptStore,
                                                       DsSchemaMigration.DatabaseAccess databaseAccess) throws Exception {
        Path sourceDir = installedProgram("3.4.1");
        ServiceUpgradeRequest request = migrationRequest("3.4.1", "3.4.1").toBuilder()
                .setCurrentInstallDir(sourceDir.getFileName().toString())
                .clearBlockedSourceRanges()
                .build();
        DsSchemaMigration migration = new DsSchemaMigration(
                installDir -> settings(),
                databaseAccess,
                (packageName, sha256, installDir, targetVersion, upgradeId, logger) -> stagedPackage(receiptRoot, installDir, targetVersion),
                (target, configDir, settings, timeoutSeconds, cancelled, observer) -> {
                    observer.started(new DsSchemaMigration.ProcessIdentity(98765L, 1000L));
                    version.set("3.4.3");
                    targetShape.set(true);
                    return new DsSchemaMigration.ScriptOutcome(true, true, 0);
                },
                receiptStore);
        return migration.execute(request, LoggerFactory.getLogger(getClass()), () -> false, () -> exitRecorded.set(true));
    }

    private static Process startSleep(String seconds) {
        try {
            return new ProcessBuilder("sleep", seconds).start();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private ServiceUpgradeReply runInitialize(Path receiptRoot, Connection connection, DsSchemaMigration.SchemaScriptRunner runner,
                                              AtomicBoolean exitRecorded, DsSchemaReceiptStore receiptStore) throws Exception {
        Path targetDir = installedProgram("3.4.3");
        ServiceUpgradeRequest request = ServiceUpgradeRequest.newBuilder()
                .setOperation(ServiceUpgradeOperation.INITIALIZE_SCHEMA)
                .setUpgradeId("initialize-343")
                .setClusterId(1)
                .setServiceInstanceId(2)
                .setTargetInstallDir(targetDir.getFileName().toString())
                .setTargetVersion("3.4.3")
                .setTargetPackage("apache-dolphinscheduler-3.4.3-bin.tar.gz")
                .setTargetPackageSha256("a".repeat(64))
                .setExpectedSchemaFingerprint("b".repeat(64))
                .setCommandId("initialize-command")
                .build();
        DsSchemaMigration migration = new DsSchemaMigration(
                installDir -> settings(),
                (settings, expected, operation) -> operation.execute(connection, "b".repeat(64)),
                (packageName, sha256, installDir, targetVersion, upgradeId, logger) -> stagedPackage(receiptRoot, installDir, targetVersion),
                runner,
                receiptStore == null ? new DsSchemaMigration.ReceiptStore(receiptRoot) : receiptStore);
        return migration.execute(request, LoggerFactory.getLogger(getClass()), () -> false, () -> exitRecorded.set(true));
    }

    private static Connection lockLostOnSecondCheck() throws Exception {
        Connection connection = schemaConnection(List.of(), List.of());
        AtomicInteger checks = new AtomicInteger();
        when(connection.prepareStatement(anyString())).thenAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            PreparedStatement prepared = mock(PreparedStatement.class);
            when(prepared.executeQuery()).thenAnswer(query -> {
                if (sql.contains("CONNECTION_ID()")) {
                    if (checks.incrementAndGet() > 1) {
                        throw new SQLException("lock lost");
                    }
                    return rows(List.of(Map.of("_1", 1, "_2", 1)));
                }
                return rows(List.of());
            });
            return prepared;
        });
        return connection;
    }

    private static final class ThirdWriteFails extends DsSchemaReceiptStore {
        private int writes;

        private ThirdWriteFails(Path installRoot) {
            super(installRoot);
        }

        @Override
        void write(DsSchemaReceiptStore.Receipt receipt) throws IOException {
            if (++writes == 3) {
                throw new IOException("receipt update failed");
            }
            super.write(receipt);
        }
    }

    private static Connection schemaConnection(List<String> tables, List<String> versions) throws Exception {
        return schemaConnection(tables, versions, false);
    }

    private static Connection schemaConnection(List<String> tables, List<String> versions,
                                               boolean candidateColumnExists) throws Exception {
        Connection connection = mock(Connection.class);
        when(connection.getCatalog()).thenReturn("dolphinscheduler_test");
        Statement statement = mock(Statement.class);
        when(connection.createStatement()).thenReturn(statement);
        ResultSet tableRows = rows(tables.stream().map(table -> Map.<String, Object>of("_1", table)).toList());
        ResultSet versionRows = rows(versions.stream().map(version -> Map.<String, Object>of("_1", version)).toList());
        when(statement.executeQuery("SHOW TABLES")).thenReturn(tableRows);
        when(statement.executeQuery("SELECT version FROM t_ds_version ORDER BY id DESC LIMIT 2"))
                .thenReturn(versionRows);
        when(connection.prepareStatement(anyString())).thenAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            PreparedStatement prepared = mock(PreparedStatement.class);
            ResultSet queryRows;
            if (sql.contains("CONNECTION_ID()")) {
                queryRows = rows(List.of(Map.of("_1", 1, "_2", 1)));
            } else if (candidateColumnExists && sql.contains("information_schema.COLUMNS")) {
                queryRows = rows(List.of(Map.of("_1", 1)));
            } else {
                queryRows = rows(List.of());
            }
            when(prepared.executeQuery()).thenReturn(queryRows);
            return prepared;
        });
        return connection;
    }

    private static Connection schemaConnectionUnchecked(List<String> tables, String version) throws Exception {
        return schemaConnection(tables, List.of(version));
    }

    private static Connection mutableSchemaConnection(AtomicReference<String> version, AtomicBoolean targetShape) throws Exception {
        return mutableSchemaConnection(version, targetShape, "");
    }

    private static Connection mutableSchemaConnection(AtomicReference<String> version, AtomicBoolean targetShape, String defect) throws Exception {
        Connection connection = mock(Connection.class);
        when(connection.getCatalog()).thenReturn("dolphinscheduler_test");
        Statement statement = mock(Statement.class);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery(anyString())).thenAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            if ("SHOW TABLES".equals(sql)) {
                return rows(coreTables().stream().map(table -> Map.<String, Object>of("_1", table)).toList());
            }
            if (sql.contains("@@lower_case_table_names")) {
                return rows(List.of(Map.of("_1", 0)));
            }
            if (sql.startsWith("SELECT version FROM t_ds_version")) {
                return rows(List.of(Map.of("_1", version.get())));
            }
            throw new IOException("unexpected SQL: " + sql);
        });
        when(connection.prepareStatement(anyString())).thenAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            PreparedStatement prepared = mock(PreparedStatement.class);
            Map<Integer, String> parameters = new HashMap<>();
            doAnswer(setString -> {
                parameters.put(setString.getArgument(0), setString.getArgument(1));
                return null;
            }).when(prepared).setString(anyInt(), anyString());
            when(prepared.executeQuery()).thenAnswer(query -> {
                if (sql.contains("CONNECTION_ID()")) {
                    return rows(List.of(Map.of("_1", 41, "_2", 41)));
                }
                if (sql.contains("information_schema.COLUMNS")) {
                    return targetShape.get()
                            ? rows(List.of(Map.of("DATA_TYPE", "wrong-type".equals(defect) ? "int" : "tinyint",
                                    "IS_NULLABLE", "nullable".equals(defect) ? "YES" : "NO",
                                    "COLUMN_DEFAULT", "wrong-default".equals(defect) ? "0" : "2")))
                            : rows(List.of());
                }
                if (sql.contains("information_schema.STATISTICS")) {
                    String indexName = parameters.get(2);
                    if (!targetShape.get() || ("missing-index".equals(defect) && "idx_project_start_time".equals(indexName))) {
                        return rows(List.of());
                    }
                    if (sql.startsWith("SELECT 1 FROM")) {
                        return rows(List.of(Map.of("_1", 1)));
                    }
                    String secondColumn = "idx_project_submit_time".equals(indexName) ? "submit_time" : "start_time";
                    return "wrong-order".equals(defect)
                            ? rows(List.of(indexRow(secondColumn, 1, "D"), indexRow("project_code", 2, "A")))
                            : rows(List.of(indexRow("project_code", 1, "A"),
                                    indexRow(secondColumn, 2, "wrong-direction".equals(defect) ? "A" : "D")));
                }
                throw new IOException("unexpected prepared SQL: " + sql);
            });
            return prepared;
        });
        return connection;
    }

    private static Map<String, Object> indexRow(String name, int position, String direction) {
        Map<String, Object> row = new HashMap<>();
        row.put("COLUMN_NAME", name);
        row.put("SEQ_IN_INDEX", position);
        row.put("COLLATION", direction);
        row.put("NON_UNIQUE", 1);
        row.put("SUB_PART", null);
        return row;
    }

    private static DsSchemaPackage.StagedPackage stagedPackage(Path stagingParent, String installDir, String version) throws IOException {
        Path stagingRoot = Files.createTempDirectory(stagingParent, "stage-");
        Path packageRoot = stagingRoot.resolve(installDir);
        Path script = packageRoot.resolve("tools/bin/upgrade-schema.sh");
        Files.createDirectories(script.getParent());
        Files.writeString(script, "#!/usr/bin/env bash\nexit 0\n");
        return new DsSchemaPackage.StagedPackage(stagingRoot, packageRoot, script, version);
    }

    private static ResultSet rows(List<Map<String, Object>> values) throws Exception {
        ResultSet resultSet = mock(ResultSet.class);
        AtomicInteger rowIndex = new AtomicInteger(-1);
        when(resultSet.next()).thenAnswer(invocation -> rowIndex.incrementAndGet() < values.size());
        when(resultSet.getString(anyString())).thenAnswer(invocation -> {
            Object value = values.get(rowIndex.get()).get(invocation.getArgument(0));
            return value == null ? null : value.toString();
        });
        when(resultSet.getString(1)).thenAnswer(invocation -> {
            Object value = values.get(rowIndex.get()).get("_1");
            return value == null ? null : value.toString();
        });
        when(resultSet.getLong(anyInt())).thenAnswer(invocation -> {
            Object value = values.get(rowIndex.get()).get("_" + invocation.getArgument(0));
            return value == null ? 0L : Long.parseLong(value.toString());
        });
        when(resultSet.getInt(anyString())).thenAnswer(invocation -> {
            Object value = values.get(rowIndex.get()).get(invocation.getArgument(0));
            return value == null ? 0 : Integer.parseInt(value.toString());
        });
        when(resultSet.getObject(anyString())).thenAnswer(invocation -> values.get(rowIndex.get()).get(invocation.getArgument(0)));
        when(resultSet.wasNull()).thenReturn(false);
        return resultSet;
    }

    private static List<String> coreTables() {
        return List.of("t_ds_version", "t_ds_schedules", "t_ds_task_instance", "t_ds_workflow_instance");
    }
}
