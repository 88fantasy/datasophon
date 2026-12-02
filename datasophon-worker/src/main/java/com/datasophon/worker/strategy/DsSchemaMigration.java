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

import com.datasophon.common.Constants;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.grpc.api.DsSourceVersionRange;
import com.datasophon.grpc.api.DsUpgradeOperation;
import com.datasophon.grpc.api.DsUpgradeReply;
import com.datasophon.grpc.api.DsUpgradeRequest;
import com.datasophon.grpc.api.DsUpgradeResult;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.slf4j.Logger;

public final class DsSchemaMigration {

    private static final String RECEIPT_DIRECTORY = ".ds-schema-upgrades";

    private static final long ENV_READ_TIMEOUT_SECONDS = 10L;

    private static final long MIGRATION_TIMEOUT_SECONDS = 180L;

    private static final long PROCESS_EXIT_TIMEOUT_SECONDS = 5L;

    private static final long PACKAGE_STAGING_TIMEOUT_SECONDS = 600L;

    private static final String LOCK_NAME_PREFIX = "ds-schema:";

    private static final Pattern VERSION_PATTERN = Pattern.compile("(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)");

    private static final String READ_DATASOURCE_ENV = "source /etc/profile >/dev/null 2>&1 || exit $?; "
            + "unset SPRING_DATASOURCE_URL SPRING_DATASOURCE_USERNAME SPRING_DATASOURCE_PASSWORD JAVA_HOME; "
            + "source \"$1\" >/dev/null 2>&1 || exit $?; "
            + "printf '%s\\0%s\\0%s\\0%s\\0' \"$SPRING_DATASOURCE_URL\" "
            + "\"$SPRING_DATASOURCE_USERNAME\" \"$SPRING_DATASOURCE_PASSWORD\" \"$JAVA_HOME\"";

    private final EnvironmentResolver environmentResolver;

    private final DatabaseAccess databaseAccess;

    private final TargetPackageStager packageStager;

    private final SchemaScriptRunner scriptRunner;

    private final ReceiptStore receiptStore;

    public DsSchemaMigration() {
        this(DsSchemaMigration::readEnvironment, new JdbcDatabaseAccess(), DsSchemaPackage::stage,
                DsSchemaMigration::runUpgradeScript, new ReceiptStore(Path.of(Constants.INSTALL_PATH)));
    }

    DsSchemaMigration(EnvironmentResolver environmentResolver, DatabaseAccess databaseAccess,
                      TargetPackageStager packageStager, SchemaScriptRunner scriptRunner, ReceiptStore receiptStore) {
        this.environmentResolver = environmentResolver;
        this.databaseAccess = databaseAccess;
        this.packageStager = packageStager;
        this.scriptRunner = scriptRunner;
        this.receiptStore = receiptStore;
    }

    /** No package, hook, target-directory write or schema script is permitted in this admission check. */
    public DsUpgradeReply inspectEmptyInstall(com.datasophon.common.command.GenerateServiceConfigCommand command,
                                              Logger logger, BooleanSupplier cancelled) {
        var identity = command.getDsCommandIdentity();
        try {
            Map<String, String> values = new java.util.HashMap<>();
            if (command.getCofigFileMap() == null) {
                throw new IllegalArgumentException("Missing resolved configuration");
            }
            command.getCofigFileMap().values().forEach(configs -> configs.forEach(config -> {
                String name = config.getOriginalName() == null ? config.getName() : config.getOriginalName();
                if (Set.of("databaseUrl", "username", "password").contains(name)) {
                    if (!(config.getValue() instanceof String value) || value.contains("${")) {
                        throw new IllegalArgumentException("Unresolved database configuration");
                    }
                    String old = values.putIfAbsent(name, value);
                    if (old != null && !old.equals(value)) {
                        throw new IllegalArgumentException("Conflicting database configuration");
                    }
                }
            }));
            if (values.size() != 3 || values.get("databaseUrl").isBlank() || values.get("username").isBlank()) {
                throw new IllegalArgumentException("Missing database configuration");
            }
            DataSourceSettings settings = new DataSourceSettings(values.get("databaseUrl"), values.get("username"), values.get("password"), "");
            return withReadySchema(settings, "", identity.upgradeId(), command.getExpectedPackageSha256(), (connection, fingerprint) -> {
                if (cancelled.getAsBoolean()) {
                    return reply(identity.upgradeId(), DsUpgradeResult.REJECTED, null, fingerprint,
                            command.getExpectedPackageSha256(), "empty database admission was cancelled");
                }
                boolean empty = readTableNames(connection).isEmpty();
                return reply(identity.upgradeId(), empty ? DsUpgradeResult.SCHEMA_EMPTY : DsUpgradeResult.REJECTED, null, fingerprint,
                        command.getExpectedPackageSha256(), empty ? "dedicated empty database verified before installation"
                                : "installation requires a dedicated empty database; no service mutation was dispatched");
            });
        } catch (Exception e) {
            logger.warn("DS empty database admission could not be verified ({})", e.getClass().getSimpleName());
            return reply(identity == null ? "" : identity.upgradeId(), DsUpgradeResult.INDETERMINATE, null, null,
                    command.getExpectedPackageSha256(), "empty database admission is unconfirmed; no install action was performed");
        }
    }

    public DsUpgradeReply execute(DsUpgradeRequest request, Logger logger) {
        return execute(request, logger, () -> false);
    }

    public DsUpgradeReply execute(DsUpgradeRequest request, Logger logger, BooleanSupplier cancelled) {
        RequestSpec spec;
        try {
            spec = validateRequest(request);
        } catch (RequestValidationException e) {
            logger.warn("Rejected DolphinScheduler schema operation: {}", e.getMessage());
            return reply(request == null ? "" : request.getUpgradeId(), DsUpgradeResult.REJECTED,
                    null, null, null, e.getMessage());
        }

        if (cancelled.getAsBoolean()) {
            return reply(spec.upgradeId(), DsUpgradeResult.REJECTED, null, null, spec.packageSha256(),
                    "schema operation was cancelled before execution");
        }
        try {
            return switch (spec.operation()) {
                case INSPECT_SCHEMA -> inspectSchema(spec, logger, cancelled);
                case VERIFY_MIGRATION_QUIESCENCE -> verifyMigrationQuiescence(spec, cancelled);
                case INITIALIZE_SCHEMA -> initializeSchema(spec, logger, cancelled);
                case MIGRATE_SCHEMA -> migrateSchema(spec, logger, cancelled);
                case VERIFY_SCHEMA -> verifySchema(spec, logger, cancelled);
                default -> reply(spec.upgradeId(), DsUpgradeResult.REJECTED, null, null, null,
                        "operation is not implemented by the Worker schema executor");
            };
        } catch (RequestValidationException e) {
            return rejected(spec, null, e.getMessage());
        } catch (LockUnavailableException e) {
            logger.warn("DolphinScheduler schema lock is held; operation remains indeterminate");
            return reply(spec.upgradeId(), DsUpgradeResult.INDETERMINATE, null, e.fingerprint(),
                    spec.packageSha256(), "DolphinScheduler schema lock is not available");
        } catch (FingerprintMismatchException e) {
            logger.error("DolphinScheduler schema fingerprint does not match the request");
            return reply(spec.upgradeId(), DsUpgradeResult.REJECTED, null, e.actualFingerprint(),
                    spec.packageSha256(), "DolphinScheduler schema fingerprint changed");
        } catch (LockReleaseException e) {
            logger.error("DolphinScheduler schema lock could not be confirmed released");
            return reply(spec.upgradeId(), DsUpgradeResult.INDETERMINATE, null, e.fingerprint(),
                    spec.packageSha256(), "DolphinScheduler schema lock release is uncertain");
        } catch (Exception e) {
            logger.error("DolphinScheduler schema operation failed ({})", e.getClass().getSimpleName());
            boolean receiptUnreadable = false;
            try {
                Receipt prior = receiptStore.read(spec.upgradeId());
                if (prior != null && prior.scriptStarted()) {
                    return reply(spec.upgradeId(), DsUpgradeResult.INDETERMINATE, null, prior.fingerprint(),
                            spec.packageSha256(), "schema operation failed after the official script started");
                }
            } catch (IOException receiptError) {
                logger.error("DolphinScheduler schema receipt could not be read after failure");
                receiptUnreadable = true;
            }
            if (spec.operation() == DsUpgradeOperation.VERIFY_MIGRATION_QUIESCENCE
                    || receiptUnreadable && isMutation(spec.operation())) {
                return reply(spec.upgradeId(), DsUpgradeResult.INDETERMINATE, null, null,
                        spec.packageSha256(), spec.operation() == DsUpgradeOperation.VERIFY_MIGRATION_QUIESCENCE
                                ? "migration quiescence could not be confirmed"
                                : "schema mutation state could not be confirmed; do not retry automatically");
            }
            return reply(spec.upgradeId(), DsUpgradeResult.REJECTED, null, null, spec.packageSha256(),
                    "DolphinScheduler schema operation failed before the official script started");
        }
    }

    public ExecResult verifyInstalledSchema(File installDir, Logger logger) {
        try {
            Path path = validateInstalledDirectory(installDir.toPath());
            String installedVersion = readInstalledVersion(path);
            Version expectedVersion = Version.parse(installedVersion);
            DataSourceSettings settings = environmentResolver.resolve(path);
            DsUpgradeReply result = withReadySchema(settings, null, "", "",
                    (connection, fingerprint) -> verifyDatabaseVersion(connection, fingerprint, "",
                            expectedVersion, "", DsUpgradeResult.SCHEMA_VERIFIED));
            if (result.getResult() == DsUpgradeResult.SCHEMA_VERIFIED) {
                return ExecResult.success("DolphinScheduler schema verified at installed version " + installedVersion);
            }
            return ExecResult.error(result.getDetail());
        } catch (Exception e) {
            logger.error("Cannot verify DolphinScheduler schema before role start ({})", e.getClass().getSimpleName());
            return ExecResult.error("无法验证 DolphinScheduler 元数据库，已阻止角色启动");
        }
    }

    private DsUpgradeReply inspectSchema(RequestSpec spec, Logger logger, BooleanSupplier cancelled) throws Exception {
        Receipt prior = receiptStore.read(spec.upgradeId());
        if (prior != null && !prior.scriptStarted()
                && !("REJECTED".equals(prior.state()) && prior.processExited())) {
            return reply(spec.upgradeId(), DsUpgradeResult.INDETERMINATE, null, prior.fingerprint(),
                    prior.packageSha256(), "prior schema launch intent has no confirmed process receipt");
        }
        if (prior != null && prior.scriptStarted() && !prior.processExited()) {
            if (isRecordedProcessAlive(prior)) {
                return reply(spec.upgradeId(), DsUpgradeResult.INDETERMINATE, null, prior.fingerprint(),
                        prior.packageSha256(), "prior schema script process is still running");
            }
            prior = prior.withProcessExited(true);
            receiptStore.write(prior);
        }

        Path installDir = resolveInstallDirectory(spec.currentInstallDir(), true);
        verifySourceProgramVersion(installDir, spec.sourceProgramVersion());
        DataSourceSettings settings = environmentResolver.resolve(installDir);
        if (cancelled.getAsBoolean()) {
            return reply(spec.upgradeId(), DsUpgradeResult.REJECTED, null, null, null,
                    "schema inspection was cancelled before database access");
        }
        return withReadySchema(settings, spec.expectedFingerprint(), spec.upgradeId(), spec.packageSha256(),
                (connection, fingerprint) -> {
            if (cancelled.getAsBoolean()) {
                return reply(spec.upgradeId(), DsUpgradeResult.REJECTED, null, fingerprint, null,
                        "schema inspection was cancelled before database read");
            }
            SchemaSnapshot snapshot = inspectSupportedDatabase(connection);
            if (!snapshot.known()) {
                return reply(spec.upgradeId(), DsUpgradeResult.REJECTED, null, fingerprint, null,
                        snapshot.detail());
            }
            if (snapshot.empty()) {
                return reply(spec.upgradeId(), DsUpgradeResult.SCHEMA_EMPTY, null, fingerprint, null,
                        "DolphinScheduler database is empty");
            }
            return reply(spec.upgradeId(), DsUpgradeResult.SCHEMA_VERSION_READ, snapshot.version(), fingerprint,
                    null, "DolphinScheduler schema version was read under the schema lock");
        });
    }

    private DsUpgradeReply verifyMigrationQuiescence(RequestSpec spec, BooleanSupplier cancelled) throws Exception {
        Receipt prior;
        try {
            prior = receiptStore.read(spec.upgradeId());
        } catch (IOException e) {
            return reply(spec.upgradeId(), DsUpgradeResult.INDETERMINATE, null, spec.expectedFingerprint(),
                    spec.packageSha256(), "schema migration receipt is unreadable; quiescence is unconfirmed");
        }
        if (spec.schemaMutationDispatched()) {
            if (prior == null) {
                return reply(spec.upgradeId(), DsUpgradeResult.INDETERMINATE, null, spec.expectedFingerprint(),
                        spec.packageSha256(), "schema mutation was dispatched without a readable Worker receipt");
            }
            if (!prior.matchesQuiescence(spec)) {
                return rejected(spec, prior.fingerprint(), "schema migration receipt does not match the dispatched attempt");
            }
            if (!migrationReceiptConfirmsExit(prior)) {
                return reply(spec.upgradeId(), DsUpgradeResult.INDETERMINATE, null, prior.fingerprint(),
                        spec.packageSha256(), "schema migration process exit is not confirmed");
            }
        } else if (prior != null && !(prior.matchesQuiescence(spec)
                && "REJECTED".equals(prior.state()) && !prior.scriptStarted() && prior.processExited())) {
            return rejected(spec, prior.fingerprint(),
                    "schema mutation was not dispatched but its Worker receipt is not an untouched rejection");
        }

        Path installDir = resolveInstallDirectory(spec.currentInstallDir(), true);
        verifySourceProgramVersion(installDir, spec.sourceProgramVersion());
        DataSourceSettings settings = environmentResolver.resolve(installDir);
        if (cancelled.getAsBoolean()) {
            return reply(spec.upgradeId(), DsUpgradeResult.REJECTED, null, null, spec.packageSha256(),
                    "migration quiescence check was cancelled before database access");
        }
        return databaseAccess.withLock(settings, spec.expectedFingerprint(), (connection, fingerprint) -> {
            if (cancelled.getAsBoolean()) {
                return reply(spec.upgradeId(), DsUpgradeResult.REJECTED, null, fingerprint,
                        spec.packageSha256(), "migration quiescence check was cancelled before database read");
            }
            String pending = receiptStore.pendingMigration(fingerprint);
            if (pending != null) {
                if (!pending.equals(pendingIdentity(spec.upgradeId(), settings.username()))
                        || !spec.schemaMutationDispatched()) {
                    return migrationPending(spec.upgradeId(), fingerprint, spec.packageSha256());
                }
                if (!migrationConnectionsClosed(connection, settings.username())) {
                    return reply(spec.upgradeId(), DsUpgradeResult.INDETERMINATE, null, fingerprint,
                            spec.packageSha256(), "schema migration database session exit is not confirmed");
                }
                receiptStore.clearPending(fingerprint);
            }
            SchemaSnapshot snapshot;
            try {
                snapshot = inspectSupportedDatabase(connection);
            } catch (Exception e) {
                snapshot = SchemaSnapshot.unknown("DolphinScheduler schema structure/version could not be read");
            }
            String detail = snapshot.known() && !snapshot.empty()
                    ? "schema migration is quiescent; current schema version is " + snapshot.version()
                    : "schema migration is quiescent; schema structure/version is unverified: " + snapshot.detail();
            return reply(spec.upgradeId(), DsUpgradeResult.MIGRATION_QUIESCENT,
                    snapshot.known() && !snapshot.empty() ? snapshot.version() : null,
                    fingerprint, spec.packageSha256(), detail);
        });
    }

    private boolean migrationReceiptConfirmsExit(Receipt receipt) throws IOException {
        if (!receipt.scriptStarted()) {
            return "REJECTED".equals(receipt.state()) && receipt.processExited();
        }
        if (!receipt.processExited()) {
            if (isRecordedProcessAlive(receipt)) {
                return false;
            }
            receipt = receipt.withProcessExited(true);
            receiptStore.write(receipt);
        }
        return receipt.processExited();
    }

    private DsUpgradeReply initializeSchema(RequestSpec spec, Logger logger, BooleanSupplier cancelled) throws Exception {
        requireSupportedTargetVersion(spec.targetVersion());
        DsUpgradeReply priorResult = existingMutationAttempt(spec, logger, cancelled);
        if (priorResult != null) {
            return priorResult;
        }
        Path targetDir = resolveInstallDirectory(spec.targetInstallDir(), true);
        String installedVersion = readInstalledVersion(targetDir);
        if (!sameVersion(installedVersion, spec.targetVersion())) {
            return rejected(spec, null, "installed target package version does not match the request");
        }
        DataSourceSettings settings = environmentResolver.resolve(targetDir);
        verifyConfiguredJava(settings.javaHome());
        try (DsSchemaPackage.StagedPackage target = stageTarget(spec, logger, cancelled)) {
            if (cancelled.getAsBoolean()) {
                return reply(spec.upgradeId(), DsUpgradeResult.REJECTED, null, null, spec.packageSha256(),
                        "schema initialization was cancelled after package staging");
            }
            return runSchemaScript(spec, targetDir, settings, target, null, DsUpgradeResult.SCHEMA_INITIALIZED,
                    logger, cancelled);
        }
    }

    private DsUpgradeReply migrateSchema(RequestSpec spec, Logger logger, BooleanSupplier cancelled) throws Exception {
        requireSupportedTargetVersion(spec.targetVersion());
        DsUpgradeReply priorResult = existingMutationAttempt(spec, logger, cancelled);
        if (priorResult != null) {
            return priorResult;
        }
        validateSourceRange(spec);
        requireSupportedSourceVersion(spec.sourceSchemaVersion());
        Path currentDir = resolveInstallDirectory(spec.currentInstallDir(), true);
        verifySourceProgramVersion(currentDir, spec.sourceProgramVersion());
        DataSourceSettings settings = environmentResolver.resolve(currentDir);
        verifyConfiguredJava(settings.javaHome());
        try (DsSchemaPackage.StagedPackage target = stageTarget(spec, logger, cancelled)) {
            if (cancelled.getAsBoolean()) {
                return reply(spec.upgradeId(), DsUpgradeResult.REJECTED, null, null, spec.packageSha256(),
                        "schema migration was cancelled after package staging");
            }
            return runSchemaScript(spec, currentDir, settings, target, spec.sourceSchemaVersion(),
                    DsUpgradeResult.SCHEMA_MIGRATED, logger, cancelled);
        }
    }

    private DsUpgradeReply verifySchema(RequestSpec spec, Logger logger, BooleanSupplier cancelled) throws Exception {
        requireSupportedTargetVersion(spec.targetVersion());
        Path targetDir = resolveInstallDirectory(spec.targetInstallDir(), true);
        String installedVersion = readInstalledVersion(targetDir);
        if (!sameVersion(installedVersion, spec.targetVersion())) {
            return rejected(spec, null, "installed target package version does not match the request");
        }
        DataSourceSettings settings = environmentResolver.resolve(targetDir);
        try (DsSchemaPackage.StagedPackage target = stageTarget(spec, logger, cancelled)) {
            if (cancelled.getAsBoolean()) {
                return reply(spec.upgradeId(), DsUpgradeResult.REJECTED, null, null, spec.packageSha256(),
                        "schema verification was cancelled after package staging");
            }
            if (!sameVersion(target.version(), spec.targetVersion())) {
                return rejected(spec, null, "target package version does not match the request");
            }
            return withReadySchema(settings, spec.expectedFingerprint(), spec.upgradeId(), spec.packageSha256(),
                    (connection, fingerprint) -> {
                if (cancelled.getAsBoolean()) {
                    return reply(spec.upgradeId(), DsUpgradeResult.REJECTED, null, fingerprint,
                            spec.packageSha256(), "schema verification was cancelled after acquiring the database lock");
                }
                return verifyDatabaseVersion(connection, fingerprint, spec.upgradeId(), spec.targetVersion(),
                        spec.packageSha256(), DsUpgradeResult.SCHEMA_VERIFIED);
            });
        }
    }

    private DsUpgradeReply runSchemaScript(RequestSpec spec, Path configDir, DataSourceSettings settings,
            DsSchemaPackage.StagedPackage target, Version expectedSourceVersion, DsUpgradeResult successResult,
            Logger logger, BooleanSupplier cancelled) throws Exception {
        DsUpgradeReply result = withReadySchema(settings, spec.expectedFingerprint(), spec.upgradeId(), spec.packageSha256(),
                (connection, fingerprint) -> {
            if (cancelled.getAsBoolean()) {
                return reply(spec.upgradeId(), DsUpgradeResult.REJECTED, null, fingerprint, spec.packageSha256(),
                        "schema operation was cancelled after acquiring the database lock");
            }
            SchemaSnapshot before = inspectSupportedDatabase(connection);
            if (!before.known()) {
                return rejected(spec, fingerprint, before.detail());
            }
            if (successResult == DsUpgradeResult.SCHEMA_INITIALIZED) {
                if (!before.empty()) {
                    return before.version() != null && sameVersion(before.version(), spec.targetVersion())
                            ? reply(spec.upgradeId(), DsUpgradeResult.INDETERMINATE, before.version(), fingerprint,
                                    spec.packageSha256(), "target schema exists without a successful Worker receipt")
                            : rejected(spec, fingerprint, "schema initialization requires a dedicated empty database");
                }
            } else {
                if (before.empty()) {
                    return rejected(spec, fingerprint, "source schema version does not match the request");
                }
                if (sameVersion(before.version(), spec.targetVersion())) {
                    return reply(spec.upgradeId(), DsUpgradeResult.INDETERMINATE, before.version(), fingerprint,
                            spec.packageSha256(), "target schema exists without a successful Worker receipt");
                }
                if (!sameVersion(before.version(), expectedSourceVersion)) {
                    return rejected(spec, fingerprint, "source schema version does not match the request");
                }
            }

            Receipt receipt = Receipt.inProgress(spec, fingerprint);
            receiptStore.write(receipt);
            receiptStore.reserve(fingerprint, pendingIdentity(spec.upgradeId(), settings.username()));
            requireLockHeld(connection, lockName(fingerprint));
            ScriptOutcome outcome;
            AtomicBoolean receiptUpdateFailed = new AtomicBoolean();
            try {
                outcome = scriptRunner.run(target, configDir, settings, cancelled, new ProcessObserver() {
                    @Override
                    public void started(ProcessIdentity process) throws Exception {
                        receiptStore.write(receipt.withProcess(process.pid(), process.startEpochMillis()));
                    }

                    @Override
                    public void observed(Set<ProcessIdentity> processes) throws Exception {
                        Receipt current = receiptStore.read(spec.upgradeId());
                        if (current != null && current.scriptStarted()) {
                            try {
                                receiptStore.write(current.withProcessTree(processes));
                            } catch (IOException e) {
                                receiptUpdateFailed.set(true);
                                logger.error("DolphinScheduler schema process tree receipt update failed");
                                throw e;
                            }
                        }
                    }
                });
            } catch (Exception e) {
                Receipt current = receiptStore.read(spec.upgradeId());
                if (current != null) {
                    receiptStore.write(current.withState("INDETERMINATE", false));
                }
                return reply(spec.upgradeId(), DsUpgradeResult.INDETERMINATE, null, fingerprint,
                        spec.packageSha256(), "schema script result is uncertain; do not retry automatically");
            }
            Receipt current = receiptStore.read(spec.upgradeId());
            if (current == null) {
                logger.error("DolphinScheduler schema receipt is missing; retaining the durable database guard");
                return reply(spec.upgradeId(), DsUpgradeResult.INDETERMINATE, null, fingerprint,
                        spec.packageSha256(), "schema script receipt could not be read");
            }
            if (!outcome.started()) {
                receiptStore.write(current.withState("REJECTED", true));
                receiptStore.clearPending(fingerprint);
                return rejected(spec, fingerprint, "schema script could not be started");
            }
            if (!current.scriptStarted()) {
                return reply(spec.upgradeId(), DsUpgradeResult.INDETERMINATE, null, fingerprint,
                        spec.packageSha256(), "schema script started without durable process identity");
            }
            if (!outcome.processExited()) {
                current = awaitRecordedProcesses(current);
                if (current != null) {
                    receiptStore.write(current.withState("INDETERMINATE", current.processExited()));
                }
                return reply(spec.upgradeId(), DsUpgradeResult.INDETERMINATE, null, fingerprint,
                        spec.packageSha256(), "schema script process did not exit; do not retry automatically");
            }
            current = current.withProcessExited(true);
            receiptStore.write(current);
            if (receiptUpdateFailed.get()) {
                receiptStore.write(current.withState("INDETERMINATE", true));
                return reply(spec.upgradeId(), DsUpgradeResult.INDETERMINATE, null, fingerprint,
                        spec.packageSha256(), "schema script exited but its process tree receipt was incomplete");
            }
            if (outcome.exitCode() != 0) {
                receiptStore.write(current.withState("INDETERMINATE", true));
                return reply(spec.upgradeId(), DsUpgradeResult.INDETERMINATE, null, fingerprint,
                        spec.packageSha256(), "schema script failed after execution began; do not retry automatically");
            }
            try {
                requireLockHeld(connection, lockName(fingerprint));
            } catch (SQLException e) {
                receiptStore.write(current.withState("INDETERMINATE", true));
                return reply(spec.upgradeId(), DsUpgradeResult.INDETERMINATE, null, fingerprint,
                        spec.packageSha256(), "schema lock ownership could not be confirmed after the official script");
            }

            SchemaSnapshot after;
            try {
                after = inspectSupportedDatabase(connection);
            } catch (Exception e) {
                receiptStore.write(current.withState("INDETERMINATE", true));
                return reply(spec.upgradeId(), DsUpgradeResult.INDETERMINATE, null, fingerprint,
                        spec.packageSha256(), "schema script completed but database verification failed");
            }
            if (!after.known() || after.empty() || !sameVersion(after.version(), spec.targetVersion())) {
                receiptStore.write(current.withState("INDETERMINATE", true));
                return reply(spec.upgradeId(), DsUpgradeResult.INDETERMINATE, after.version(), fingerprint,
                        spec.packageSha256(), "schema script completed but target schema was not verified: "
                                + after.detail());
            }
            receiptStore.write(current.withState("VERIFIED", true).withSchemaVersion(after.version()));
            receiptStore.clearPending(fingerprint);
            return reply(spec.upgradeId(), successResult, after.version(), fingerprint, spec.packageSha256(),
                    "official DolphinScheduler schema script completed and target schema was verified");
        });
        if (result.getResult() == successResult) {
            Receipt completed = receiptStore.read(spec.upgradeId());
            if (completed == null) {
                return reply(spec.upgradeId(), DsUpgradeResult.INDETERMINATE, result.getSchemaVersion(),
                        result.getSchemaFingerprint(), spec.packageSha256(),
                        "schema was verified but the durable Worker receipt is missing");
            }
            receiptStore.write(completed.withState("COMPLETED", true));
        }
        return result;
    }

    private DsUpgradeReply existingMutationAttempt(RequestSpec spec, Logger logger, BooleanSupplier cancelled) throws Exception {
        Receipt prior = receiptStore.read(spec.upgradeId());
        if (prior == null) {
            return null;
        }
        if (!prior.matches(spec)) {
            return rejected(spec, prior.fingerprint(), "upgrade_id is already bound to different schema inputs");
        }
        if ("COMPLETED".equals(prior.state())) {
            return verifyCompletedAttempt(spec, prior, logger, cancelled);
        }
        DsUpgradeResult result = "REJECTED".equals(prior.state())
                ? DsUpgradeResult.REJECTED : DsUpgradeResult.INDETERMINATE;
        return reply(spec.upgradeId(), result, prior.schemaVersion(), prior.fingerprint(), prior.packageSha256(),
                "this upgrade_id has a prior result and will not run the schema script again");
    }

    private DsUpgradeReply verifyCompletedAttempt(RequestSpec spec, Receipt receipt, Logger logger,
            BooleanSupplier cancelled) throws Exception {
        Path configDir = spec.operation() == DsUpgradeOperation.INITIALIZE_SCHEMA
                ? resolveInstallDirectory(spec.targetInstallDir(), true)
                : resolveInstallDirectory(spec.currentInstallDir(), true);
        DataSourceSettings settings = environmentResolver.resolve(configDir);
        try (DsSchemaPackage.StagedPackage target = stageTarget(spec, logger, cancelled)) {
            if (!receipt.fingerprint().equals(spec.expectedFingerprint().isEmpty()
                    ? receipt.fingerprint() : spec.expectedFingerprint())) {
                return rejected(spec, receipt.fingerprint(), "schema fingerprint does not match the completed attempt");
            }
            return withReadySchema(settings, receipt.fingerprint(), spec.upgradeId(), spec.packageSha256(),
                    (connection, fingerprint) -> {
                if (cancelled.getAsBoolean()) {
                    return reply(spec.upgradeId(), DsUpgradeResult.REJECTED, null, fingerprint,
                            spec.packageSha256(), "schema verification was cancelled after acquiring the database lock");
                }
                SchemaSnapshot snapshot = inspectSupportedDatabase(connection);
                if (!snapshot.known() || snapshot.empty() || !sameVersion(snapshot.version(), spec.targetVersion())) {
                    return reply(spec.upgradeId(), DsUpgradeResult.REJECTED, snapshot.version(), fingerprint,
                            spec.packageSha256(), snapshot.known()
                                    ? "completed schema no longer matches the verified target"
                                    : snapshot.detail());
                }
                return reply(spec.upgradeId(), "INITIALIZE_SCHEMA".equals(receipt.operation())
                        ? DsUpgradeResult.SCHEMA_INITIALIZED : DsUpgradeResult.SCHEMA_MIGRATED,
                        snapshot.version(), fingerprint, spec.packageSha256(),
                        "successful schema operation was revalidated from its durable receipt");
            });
        }
    }

    private DsSchemaPackage.StagedPackage stageTarget(RequestSpec spec, Logger logger, BooleanSupplier cancelled)
            throws Exception {
        if (cancelled.getAsBoolean()) {
            throw new InterruptedException("schema package staging was cancelled");
        }
        AtomicInteger state = new AtomicInteger();
        AtomicReference<DsSchemaPackage.StagedPackage> stagedPackage = new AtomicReference<>();
        AtomicReference<Exception> failure = new AtomicReference<>();
        CountDownLatch completed = new CountDownLatch(1);
        Thread stagingThread = new Thread(() -> {
            DsSchemaPackage.StagedPackage staged = null;
            try {
                staged = packageStager.stage(spec.targetPackage(), spec.packageSha256(), spec.targetInstallDir(),
                        spec.targetVersion().toString(), spec.upgradeId(), logger);
                stagedPackage.set(staged);
                if (!state.compareAndSet(0, 1)) {
                    stagedPackage.set(null);
                    staged.close();
                }
            } catch (Exception e) {
                failure.set(e);
                state.compareAndSet(0, 2);
            } finally {
                completed.countDown();
            }
        }, "ds-schema-package-stage");
        stagingThread.setDaemon(true);
        stagingThread.start();

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(PACKAGE_STAGING_TIMEOUT_SECONDS);
        while (!completed.await(1L, TimeUnit.SECONDS)) {
            if (cancelled.getAsBoolean() || System.nanoTime() >= deadline) {
                if (state.compareAndSet(0, 3)) {
                    stagingThread.interrupt();
                    throw new IOException(cancelled.getAsBoolean()
                            ? "DolphinScheduler target package staging was cancelled"
                            : "DolphinScheduler target package staging exceeded its 600 second limit");
                }
            }
        }
        if (state.get() == 1) {
            return stagedPackage.get();
        }
        if (state.get() == 2) {
            throw failure.get();
        }
        throw new IOException("DolphinScheduler target package staging was cancelled");
    }

    private static DsUpgradeReply verifyDatabaseVersion(Connection connection, String fingerprint, String upgradeId,
            Version expectedVersion, String packageSha256, DsUpgradeResult result) throws SQLException {
        SchemaSnapshot snapshot = inspectSupportedDatabase(connection);
        if (!snapshot.known() || snapshot.empty() || !sameVersion(snapshot.version(), expectedVersion)) {
            return reply(upgradeId, DsUpgradeResult.REJECTED, snapshot.version(), fingerprint, packageSha256,
                    snapshot.known() ? "installed DolphinScheduler version does not match the database schema"
                            : snapshot.detail());
        }
        return reply(upgradeId, result, snapshot.version(), fingerprint, packageSha256,
                "DolphinScheduler package and database schema versions match");
    }

    private DsUpgradeReply withReadySchema(DataSourceSettings settings, String expectedFingerprint, String upgradeId,
            String packageSha256, DatabaseOperation operation) throws Exception {
        return databaseAccess.withLock(settings, expectedFingerprint, (connection, fingerprint) -> {
            if (receiptStore.pendingMigration(fingerprint) != null) {
                return migrationPending(upgradeId, fingerprint, packageSha256);
            }
            return operation.execute(connection, fingerprint);
        });
    }

    private static DsUpgradeReply migrationPending(String upgradeId, String fingerprint, String packageSha256) {
        return reply(upgradeId, DsUpgradeResult.INDETERMINATE, null, fingerprint, packageSha256,
                "a prior schema migration for this database still requires reconciliation");
    }

    private static String pendingIdentity(String upgradeId, String username) {
        return upgradeId + "\n" + username;
    }

    private static boolean migrationConnectionsClosed(Connection connection, String username) throws SQLException {
        // The official script uses the same login. MySQL exposes its own account's sessions without PROCESS.
        try (Statement statement = connection.createStatement();
                ResultSet result = statement.executeQuery("SELECT ID = CONNECTION_ID() AS lock_session, USER, DB "
                        + "FROM information_schema.PROCESSLIST")) {
            String catalog = connection.getCatalog();
            boolean lockSessionVisible = false;
            while (result.next()) {
                String database = result.getString("DB");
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
        try {
            Version.parse(version);
        } catch (RequestValidationException e) {
            return SchemaSnapshot.unknown("DolphinScheduler database schema version is invalid");
        }
        return SchemaSnapshot.version(version);
    }

    private static SchemaSnapshot inspectSupportedDatabase(Connection connection) throws SQLException {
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

    private static Set<String> readTableNames(Connection connection) throws SQLException {
        Set<String> names = new HashSet<>();
        try (Statement statement = connection.createStatement();
                ResultSet resultSet = statement.executeQuery("SHOW TABLES")) {
            while (resultSet.next()) {
                names.add(resultSet.getString(1).toLowerCase(Locale.ROOT));
            }
        }
        return names;
    }

    private static String readLatestVersion(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
                ResultSet resultSet = statement.executeQuery("SELECT version FROM t_ds_version ORDER BY id DESC LIMIT 2")) {
            if (!resultSet.next()) {
                return null;
            }
            String version = resultSet.getString(1);
            return resultSet.next() ? null : version;
        }
    }

    private static DataSourceSettings readEnvironment(Path installDir) throws IOException, InterruptedException {
        Path envFile = installDir.resolve("bin/env/dolphinscheduler_env.sh");
        if (!Files.isRegularFile(envFile)) {
            throw new IOException("DolphinScheduler environment file is missing");
        }
        ProcessBuilder builder = new ProcessBuilder("bash", "-c", READ_DATASOURCE_ENV, "ds-schema-env",
                envFile.toString());
        builder.directory(installDir.toFile());
        builder.redirectError(ProcessBuilder.Redirect.DISCARD);
        Process process = builder.start();
        if (!process.waitFor(ENV_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            terminateProcessTree(process);
            throw new IOException("DolphinScheduler environment resolution timed out");
        }
        byte[] output = process.getInputStream().readAllBytes();
        if (process.exitValue() != 0) {
            throw new IOException("DolphinScheduler environment resolution failed");
        }
        int[] separators = new int[4];
        int offset = 0;
        for (int index = 0; index < separators.length; index++) {
            separators[index] = indexOf(output, 0, offset);
            if (separators[index] < 0) {
                throw new IOException("DolphinScheduler datasource configuration is incomplete");
            }
            offset = separators[index] + 1;
        }
        if (separators[3] != output.length - 1) {
            throw new IOException("DolphinScheduler datasource configuration is incomplete");
        }
        String url = field(output, 0, separators[0]);
        String username = field(output, separators[0] + 1, separators[1]);
        String password = field(output, separators[1] + 1, separators[2]);
        String javaHome = field(output, separators[2] + 1, separators[3]);
        if (!url.startsWith("jdbc:mysql://") || username.isBlank() || javaHome.isBlank()) {
            throw new IOException("DolphinScheduler datasource or JAVA_HOME configuration is incomplete");
        }
        return new DataSourceSettings(url, username, password, javaHome);
    }

    private static String field(byte[] output, int from, int to) {
        return new String(output, from, to - from, StandardCharsets.UTF_8);
    }

    private static int indexOf(byte[] values, int value, int fromIndex) {
        for (int index = Math.max(fromIndex, 0); index < values.length; index++) {
            if ((values[index] & 0xff) == value) {
                return index;
            }
        }
        return -1;
    }

    private static Path resolveInstallDirectory(String name, boolean mustExist) throws IOException {
        if (!DsSchemaPackage.isInstallDirName(name)) {
            throw new IOException("DolphinScheduler install directory name is invalid");
        }
        Path root = Path.of(Constants.INSTALL_PATH).toAbsolutePath().normalize();
        Path candidate = root.resolve(name).normalize();
        if (!candidate.getParent().equals(root) || Files.isSymbolicLink(candidate)) {
            throw new IOException("DolphinScheduler install directory escapes the Worker root");
        }
        if (!mustExist) {
            return candidate;
        }
        Path realRoot = root.toRealPath();
        Path realCandidate = candidate.toRealPath();
        if (!realCandidate.startsWith(realRoot) || !Files.isDirectory(realCandidate)) {
            throw new IOException("DolphinScheduler install directory is unavailable");
        }
        return realCandidate;
    }

    private static Path validateInstalledDirectory(Path installDir) throws IOException {
        Path root = Path.of(Constants.INSTALL_PATH).toAbsolutePath().normalize().toRealPath();
        Path candidate = installDir.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(candidate) || !candidate.getParent().toRealPath().equals(root)) {
            throw new IOException("DolphinScheduler install directory must be a physical direct child");
        }
        Path realInstallDir = candidate.toRealPath();
        if (!realInstallDir.getParent().equals(root) || !Files.isDirectory(realInstallDir)) {
            throw new IOException("DolphinScheduler install directory is outside the Worker root");
        }
        return realInstallDir;
    }

    private static String readInstalledVersion(Path installDir) throws IOException, RequestValidationException {
        Path softVersion = installDir.resolve("tools/sql/sql/soft_version");
        if (!Files.isRegularFile(softVersion)) {
            throw new IOException("DolphinScheduler installed version marker is missing");
        }
        String version = Files.readString(softVersion).trim();
        Version.parse(version);
        return version;
    }

    private static void verifySourceProgramVersion(Path installDir, String expectedVersion) throws Exception {
        String installedVersion = readInstalledVersion(installDir);
        if (!sameVersion(installedVersion, Version.parse(expectedVersion))) {
            throw new RequestValidationException("installed DolphinScheduler source program version does not match");
        }
    }

    private static void verifyConfiguredJava(String javaHome) throws IOException {
        Path home = Path.of(javaHome);
        if (!home.isAbsolute() || !Files.isExecutable(home.resolve("bin/java"))) {
            throw new IOException("configured DolphinScheduler JAVA_HOME is unavailable");
        }
    }

    private static String lockSafeJdbcUrl(String url) {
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

    private static void validateSourceRange(RequestSpec spec) throws RequestValidationException {
        if (spec.sourceSchemaVersion().compareTo(spec.targetVersion()) >= 0) {
            throw new RequestValidationException("source schema version must be lower than the target");
        }
        if (spec.sourceSchemaVersion().compareTo(spec.minimumSourceVersion()) < 0) {
            throw new RequestValidationException("source schema version is below the supported minimum");
        }
        for (VersionRange range : spec.blockedSourceRanges()) {
            if (spec.sourceSchemaVersion().compareTo(range.minimumInclusive()) >= 0
                    && spec.sourceSchemaVersion().compareTo(range.maximumExclusive()) < 0) {
                throw new RequestValidationException("source schema version is blocked: " + range.reason());
            }
        }
    }

    private static void requireSupportedSourceVersion(Version version) throws RequestValidationException {
        String value = version.toString();
        if (!DsLegacySchemaValidator.supports(value)) {
            throw new RequestValidationException("source schema version has no supported structure validator: " + value);
        }
    }

    private static void requireSupportedTargetVersion(Version version) throws RequestValidationException {
        String value = version.toString();
        if (!Ds343SchemaValidator.supports(value)) {
            throw new RequestValidationException("target schema version has no supported structure validator: " + value);
        }
    }

    private static RequestSpec validateRequest(DsUpgradeRequest request) throws RequestValidationException {
        if (request == null || request.getOperation() == DsUpgradeOperation.UNRECOGNIZED
                || request.getOperation() == DsUpgradeOperation.DS_UPGRADE_OPERATION_UNSPECIFIED) {
            throw new RequestValidationException("operation is missing or unknown");
        }
        if (request.getUpgradeId().isBlank() || !request.getUpgradeId().matches("[A-Za-z0-9._:-]{1,128}")) {
            throw new RequestValidationException("upgrade_id is missing or invalid");
        }
        if (request.getClusterId() <= 0 || request.getServiceInstanceId() <= 0) {
            throw new RequestValidationException("cluster_id and service_instance_id are required");
        }
        DsUpgradeOperation operation = request.getOperation();
        String currentDir = request.getCurrentInstallDir();
        String targetDir = request.getTargetInstallDir();
        String sourceProgramVersion = request.getSourceProgramVersion();
        String packageName = request.getTargetPackage();
        String packageSha = request.getTargetPackageSha256().toLowerCase(Locale.ROOT);
        String expectedFingerprint = request.getExpectedSchemaFingerprint().toLowerCase(Locale.ROOT);
        Version sourceVersion = null;
        Version targetVersion = null;
        Version minimumSource = null;
        List<VersionRange> blockedRanges = new ArrayList<>();

        switch (operation) {
            case INSPECT_SCHEMA -> {
                requireInstallDir(currentDir, "current_install_dir");
                parseRequiredVersion(sourceProgramVersion, "source_program_version");
                if (!expectedFingerprint.isEmpty() && !isSha256(expectedFingerprint)) {
                    throw new RequestValidationException("expected_schema_fingerprint is invalid");
                }
            }
            case VERIFY_MIGRATION_QUIESCENCE -> {
                requireInstallDir(currentDir, "current_install_dir");
                parseRequiredVersion(sourceProgramVersion, "source_program_version");
                if (!isSha256(packageSha)) {
                    throw new RequestValidationException("target_package_sha256 is required");
                }
                if (!isSha256(expectedFingerprint)) {
                    throw new RequestValidationException("expected_schema_fingerprint is required");
                }
                if (!request.hasSchemaMutationDispatched()) {
                    throw new RequestValidationException("schema_mutation_dispatched must be explicitly set");
                }
            }
            case INITIALIZE_SCHEMA -> {
                requireInstallDir(targetDir, "target_install_dir");
                targetVersion = parseRequiredVersion(request.getTargetVersion(), "target_version");
                requirePackage(packageName, packageSha);
            }
            case MIGRATE_SCHEMA -> {
                requireInstallDir(currentDir, "current_install_dir");
                requireInstallDir(targetDir, "target_install_dir");
                parseRequiredVersion(sourceProgramVersion, "source_program_version");
                sourceVersion = parseRequiredVersion(request.getSourceSchemaVersion(), "source_schema_version");
                targetVersion = parseRequiredVersion(request.getTargetVersion(), "target_version");
                minimumSource = parseRequiredVersion(request.getMinimumSourceVersion(), "minimum_source_version");
                requirePackage(packageName, packageSha);
                if (!isSha256(expectedFingerprint)) {
                    throw new RequestValidationException("expected_schema_fingerprint is required");
                }
                for (DsSourceVersionRange range : request.getBlockedSourceRangesList()) {
                    Version minimum = parseRequiredVersion(range.getMinimumInclusive(), "blocked range minimum");
                    Version maximum = parseRequiredVersion(range.getMaximumExclusive(), "blocked range maximum");
                    if (minimum.compareTo(maximum) >= 0 || range.getReason().isBlank()) {
                        throw new RequestValidationException("blocked source version range is invalid");
                    }
                    blockedRanges.add(new VersionRange(minimum, maximum, range.getReason()));
                }
            }
            case VERIFY_SCHEMA -> {
                requireInstallDir(targetDir, "target_install_dir");
                targetVersion = parseRequiredVersion(request.getTargetVersion(), "target_version");
                requirePackage(packageName, packageSha);
                if (!isSha256(expectedFingerprint)) {
                    throw new RequestValidationException("expected_schema_fingerprint is required");
                }
            }
            default -> throw new RequestValidationException("operation is not a schema operation");
        }

        return new RequestSpec(operation, request.getUpgradeId(), request.getClusterId(),
                request.getServiceInstanceId(), currentDir, targetDir, sourceProgramVersion, sourceVersion, targetVersion, packageName,
                packageSha, expectedFingerprint, request.getSchemaMutationDispatched(), minimumSource,
                List.copyOf(blockedRanges));
    }

    private static void requireInstallDir(String value, String field) throws RequestValidationException {
        if (!DsSchemaPackage.isInstallDirName(value)) {
            throw new RequestValidationException(field + " must be a single directory name");
        }
    }

    private static void requirePackage(String packageName, String sha256) throws RequestValidationException {
        if (!DsSchemaPackage.isFileName(packageName) || !isSha256(sha256)) {
            throw new RequestValidationException("target_package or target_package_sha256 is invalid");
        }
    }

    private static Version parseRequiredVersion(String value, String field) throws RequestValidationException {
        try {
            return Version.parse(value);
        } catch (RequestValidationException e) {
            throw new RequestValidationException(field + " must be a numeric three-part version");
        }
    }

    private static boolean isSha256(String value) {
        return value != null && value.matches("(?i)[0-9a-f]{64}");
    }

    private static boolean isMutation(DsUpgradeOperation operation) {
        return operation == DsUpgradeOperation.INITIALIZE_SCHEMA
                || operation == DsUpgradeOperation.MIGRATE_SCHEMA;
    }

    private static boolean sameVersion(String actual, Version expected) {
        if (actual == null || expected == null) {
            return false;
        }
        try {
            return Version.parse(actual).compareTo(expected) == 0;
        } catch (RequestValidationException e) {
            return false;
        }
    }

    private static DsUpgradeReply rejected(RequestSpec spec, String fingerprint, String detail) {
        return reply(spec.upgradeId(), DsUpgradeResult.REJECTED, null, fingerprint, spec.packageSha256(), detail);
    }

    private static DsUpgradeReply reply(String upgradeId, DsUpgradeResult result, String schemaVersion,
            String fingerprint, String packageSha256, String detail) {
        DsUpgradeReply.Builder builder = DsUpgradeReply.newBuilder()
                .setUpgradeId(upgradeId == null ? "" : upgradeId)
                .setResult(result)
                .setDetail(detail == null ? "" : detail);
        if (schemaVersion != null) {
            builder.setSchemaVersion(schemaVersion);
        }
        if (fingerprint != null) {
            builder.setSchemaFingerprint(fingerprint);
        }
        if (packageSha256 != null) {
            builder.setTargetPackageSha256(packageSha256);
        }
        return builder.build();
    }

    private static boolean isRecordedProcessAlive(Receipt receipt) {
        Set<ProcessIdentity> processes = receipt.processes();
        if (processes.isEmpty() && receipt.scriptStarted()) {
            return true;
        }
        for (ProcessIdentity process : processes) {
            var handle = ProcessHandle.of(process.pid());
            if (handle.isEmpty() || !handle.get().isAlive()) {
                continue;
            }
            if (process.startEpochMillis() <= 0) {
                return true;
            }
            if (handle.get().info().startInstant().map(Instant::toEpochMilli)
                    .map(start -> start == process.startEpochMillis()).orElse(true)) {
                return true;
            }
        }
        if (receipt.pid() > 0) {
            if (!Files.isDirectory(Path.of("/proc"))) {
                return "Linux".equalsIgnoreCase(System.getProperty("os.name"));
            }
            try {
                return !processGroupMembers(receipt.pid()).isEmpty();
            } catch (IOException e) {
                return true;
            }
        }
        return false;
    }

    private Receipt awaitRecordedProcesses(Receipt receipt) {
        Receipt current = receipt;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(PROCESS_EXIT_TIMEOUT_SECONDS);
        while (System.nanoTime() < deadline) {
            try {
                current = receiptStore.read(receipt.upgradeId());
                if (current == null) {
                    return null;
                }
            } catch (IOException e) {
                return null;
            }
            if (current.scriptStarted() && !isRecordedProcessAlive(current)) {
                return current.withProcessExited(true);
            }
            sleepQuietly(250L);
        }
        return current.withProcessExited(false);
    }

    static ScriptOutcome runUpgradeScript(DsSchemaPackage.StagedPackage target, Path configDir,
            DataSourceSettings settings, BooleanSupplier cancelled, ProcessObserver observer) {
        Process process = null;
        Set<ProcessHandle> processTree = new HashSet<>();
        long processGroupId = 0;
        try {
            if (cancelled.getAsBoolean()) {
                return new ScriptOutcome(false, true, -1);
            }
            Path setsid = setsidPath();
            if (setsid == null || !Files.isDirectory(Path.of("/proc"))) {
                return new ScriptOutcome(false, true, -1);
            }
            ProcessBuilder builder = new ProcessBuilder(setsid.toString(), "bash", target.upgradeScript().toString());
            builder.directory(target.packageRoot().toFile());
            builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            builder.redirectError(ProcessBuilder.Redirect.DISCARD);
            Map<String, String> environment = schemaScriptEnvironment(settings, configDir);
            builder.environment().clear();
            builder.environment().putAll(environment);
            process = builder.start();
            ProcessHandle handle = process.toHandle();
            processGroupId = process.pid();
            long start = handle.info().startInstant().map(Instant::toEpochMilli).orElse(0L);
            observer.started(new ProcessIdentity(process.pid(), start));
            processTree.add(handle);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(MIGRATION_TIMEOUT_SECONDS);
            while (System.nanoTime() < deadline) {
                collectProcessGroupMembers(processGroupId, processTree);
                collectDescendants(handle, processTree);
                observer.observed(processIdentities(processTree));
                if (!anyAlive(handle, processTree)) {
                    return new ScriptOutcome(true, true, process.exitValue());
                }
                if (cancelled.getAsBoolean()) {
                    boolean exited = terminateProcessTree(process, processGroupId, processTree, observer);
                    return new ScriptOutcome(true, exited, -1);
                }
                if (handle.isAlive()) {
                    process.waitFor(100L, TimeUnit.MILLISECONDS);
                } else {
                    Thread.sleep(100L);
                }
            }
            boolean exited = terminateProcessTree(process, processGroupId, processTree, observer);
            return new ScriptOutcome(true, exited, -1);
        } catch (InterruptedException e) {
            boolean exited = true;
            if (process != null) {
                exited = terminateProcessTree(process, processGroupId, processTree, observer);
            }
            Thread.currentThread().interrupt();
            return new ScriptOutcome(process != null, exited, -1);
        } catch (Exception e) {
            boolean exited = true;
            if (process != null) {
                exited = terminateProcessTree(process, processGroupId, processTree, observer);
            }
            return new ScriptOutcome(process != null, exited, -1);
        }
    }

    static Map<String, String> isolatedScriptEnvironment(Map<String, String> inherited) {
        Map<String, String> environment = new HashMap<>();
        environment.put("PATH", "/usr/bin:/bin");
        return environment;
    }

    static Map<String, String> schemaScriptEnvironment(DataSourceSettings settings, Path configDir) {
        Map<String, String> environment = isolatedScriptEnvironment(System.getenv());
        environment.put("DOLPHINSCHEDULER_HOME", configDir.toAbsolutePath().normalize().toString());
        environment.put("DOCKER", "true");
        environment.put("DATABASE", "mysql");
        environment.put("JAVA_HOME", settings.javaHome());
        environment.put("SPRING_DATASOURCE_URL", settings.url());
        environment.put("SPRING_DATASOURCE_USERNAME", settings.username());
        environment.put("SPRING_DATASOURCE_PASSWORD", settings.password());
        environment.put("SPRING_DATASOURCE_DRIVER_CLASS_NAME", "com.mysql.cj.jdbc.Driver");
        return Map.copyOf(environment);
    }

    static boolean terminateProcessTree(Process process) {
        return terminateProcessTree(process, new HashSet<>(), new ProcessObserver() {
            @Override
            public void started(ProcessIdentity processIdentity) {
            }
        });
    }

    private static boolean terminateProcessTree(Process process, Set<ProcessHandle> descendants,
            ProcessObserver observer) {
        return terminateProcessTree(process, 0L, descendants, observer);
    }

    private static boolean terminateProcessTree(Process process, long processGroupId,
            Set<ProcessHandle> descendants, ProcessObserver observer) {
        ProcessHandle root = process.toHandle();
        collectDescendants(root, descendants);
        collectProcessGroupMembersIfAvailable(processGroupId, descendants);
        descendants.forEach(ProcessHandle::destroy);
        root.destroy();
        long gracefulDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (System.nanoTime() < gracefulDeadline) {
            collectDescendants(root, descendants);
            boolean groupScanComplete = collectProcessGroupMembersIfAvailable(processGroupId, descendants);
            if (groupScanComplete && !anyAlive(root, descendants)) {
                return true;
            }
            notifyProcessTree(observer, descendants);
            sleepQuietly(100L);
        }
        collectDescendants(root, descendants);
        collectProcessGroupMembersIfAvailable(processGroupId, descendants);
        descendants.forEach(handle -> {
            if (handle.isAlive()) {
                handle.destroyForcibly();
            }
        });
        if (root.isAlive()) {
            root.destroyForcibly();
        }
        long forceDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(PROCESS_EXIT_TIMEOUT_SECONDS);
        while (System.nanoTime() < forceDeadline) {
            collectDescendants(root, descendants);
            boolean groupScanComplete = collectProcessGroupMembersIfAvailable(processGroupId, descendants);
            if (groupScanComplete && !anyAlive(root, descendants)) {
                return true;
            }
            notifyProcessTree(observer, descendants);
            descendants.forEach(handle -> {
                if (handle.isAlive()) {
                    handle.destroyForcibly();
                }
            });
            sleepQuietly(250L);
        }
        return false;
    }

    private static Path setsidPath() {
        for (Path candidate : List.of(Path.of("/usr/bin/setsid"), Path.of("/bin/setsid"))) {
            if (Files.isExecutable(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    private static Set<ProcessIdentity> processGroupMembers(long processGroupId) throws IOException {
        Set<ProcessIdentity> members = new HashSet<>();
        if (processGroupId <= 0) {
            return members;
        }
        Path procRoot = Path.of("/proc");
        try (Stream<Path> processes = Files.list(procRoot)) {
            for (Path processDirectory : processes.toList()) {
                String name = processDirectory.getFileName().toString();
                if (!name.matches("[1-9][0-9]{0,18}")) {
                    continue;
                }
                long pid;
                try {
                    pid = Long.parseLong(name);
                } catch (NumberFormatException e) {
                    continue;
                }
                try {
                    String stat = Files.readString(processDirectory.resolve("stat"));
                    if (readProcessGroupId(stat) != processGroupId) {
                        continue;
                    }
                    ProcessHandle.of(pid).filter(ProcessHandle::isAlive).ifPresent(handle -> {
                        long start = handle.info().startInstant().map(Instant::toEpochMilli).orElse(0L);
                        members.add(new ProcessIdentity(pid, start));
                    });
                } catch (NoSuchFileException e) {
                    // Process exited while /proc was being enumerated.
                } catch (AccessDeniedException e) {
                    if (Files.getOwner(processDirectory).equals(Files.getOwner(procRoot.resolve("self")))) {
                        throw e;
                    }
                    // The official script and its Java subprocess run with the Worker's account.
                } catch (NumberFormatException e) {
                    throw new IOException("Linux process group information is invalid", e);
                }
            }
        }
        return members;
    }

    private static long readProcessGroupId(String stat) throws IOException {
        int commandEnd = stat.lastIndexOf(')');
        if (commandEnd < 0 || commandEnd + 1 >= stat.length()) {
            throw new IOException("Linux process information is incomplete");
        }
        String[] fields = stat.substring(commandEnd + 1).trim().split("\\s+");
        if (fields.length < 3) {
            throw new IOException("Linux process information is incomplete");
        }
        try {
            return Long.parseLong(fields[2]);
        } catch (NumberFormatException e) {
            throw new IOException("Linux process group id is invalid", e);
        }
    }

    private static void collectProcessGroupMembers(long processGroupId, Set<ProcessHandle> processTree)
            throws IOException {
        for (ProcessIdentity member : processGroupMembers(processGroupId)) {
            ProcessHandle.of(member.pid()).filter(ProcessHandle::isAlive).ifPresent(processTree::add);
        }
    }

    private static boolean collectProcessGroupMembersIfAvailable(long processGroupId,
            Set<ProcessHandle> processTree) {
        try {
            collectProcessGroupMembers(processGroupId, processTree);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static void notifyProcessTree(ProcessObserver observer, Set<ProcessHandle> processTree) {
        try {
            observer.observed(processIdentities(processTree));
        } catch (Exception e) {
            // Process termination remains mandatory even if a receipt update fails.
        }
    }

    private static Set<ProcessIdentity> processIdentities(Set<ProcessHandle> processTree) {
        Set<ProcessIdentity> identities = new HashSet<>();
        processTree.stream().filter(ProcessHandle::isAlive).forEach(handle -> {
            long startEpochMillis = handle.info().startInstant().map(Instant::toEpochMilli).orElse(0L);
            identities.add(new ProcessIdentity(handle.pid(), startEpochMillis));
        });
        return Set.copyOf(identities);
    }

    private static void collectDescendants(ProcessHandle root, Set<ProcessHandle> descendants) {
        root.descendants().forEach(descendants::add);
    }

    private static boolean anyAlive(ProcessHandle root, Set<ProcessHandle> descendants) {
        return root.isAlive() || descendants.stream().anyMatch(ProcessHandle::isAlive);
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            // The caller must finish cleanup before propagating interruption.
        }
    }

    private static String readFingerprint(Connection connection) throws SQLException, NoSuchAlgorithmException {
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
            String normalizedDatabase = lowerCaseTableNames == 0
                    ? database.trim() : database.trim().toLowerCase(Locale.ROOT);
            String identity = serverUuid.trim().toLowerCase(Locale.ROOT) + "/" + port.trim() + "/"
                    + normalizedDatabase;
            return hexSha256(identity.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String lockName(String fingerprint) {
        int digestLength = 64 - LOCK_NAME_PREFIX.length();
        return LOCK_NAME_PREFIX + fingerprint.substring(0, digestLength);
    }

    private static String hexSha256(byte[] input) throws NoSuchAlgorithmException {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(input);
        StringBuilder hex = new StringBuilder(digest.length * 2);
        for (byte value : digest) {
            hex.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        }
        return hex.toString();
    }

    private static boolean acquireLock(Connection connection, String lockName) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT GET_LOCK(?, 0)")) {
            statement.setString(1, lockName);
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

    private static void requireLockHeld(Connection connection, String lockName) throws SQLException {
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

    private static Connection openConnection(DataSourceSettings settings) throws SQLException {
        Properties properties = new Properties();
        properties.setProperty("user", settings.username());
        properties.setProperty("password", settings.password());
        properties.setProperty("connectTimeout", "5000");
        properties.setProperty("socketTimeout", "15000");
        properties.setProperty("autoReconnect", "false");
        return DriverManager.getConnection(settings.url(), properties);
    }

    @FunctionalInterface
    interface EnvironmentResolver {
        DataSourceSettings resolve(Path installDir) throws Exception;
    }

    @FunctionalInterface
    interface DatabaseAccess {
        DsUpgradeReply withLock(DataSourceSettings settings, String expectedFingerprint, DatabaseOperation operation)
                throws Exception;
    }

    @FunctionalInterface
    interface DatabaseOperation {
        DsUpgradeReply execute(Connection connection, String fingerprint) throws Exception;
    }

    @FunctionalInterface
    interface TargetPackageStager {
        DsSchemaPackage.StagedPackage stage(String packageName, String sha256, String installDirName,
                String version, String upgradeId, Logger logger) throws Exception;
    }

    @FunctionalInterface
    interface SchemaScriptRunner {
        ScriptOutcome run(DsSchemaPackage.StagedPackage target, Path configDir, DataSourceSettings settings,
                BooleanSupplier cancelled, ProcessObserver observer) throws Exception;
    }

    interface ProcessObserver {
        void started(ProcessIdentity process) throws Exception;

        default void observed(Set<ProcessIdentity> processes) throws Exception {
        }
    }

    record ProcessIdentity(long pid, long startEpochMillis) {

        String serialized() {
            return pid + ":" + startEpochMillis;
        }
    }

    record ScriptOutcome(boolean started, boolean processExited, int exitCode) {
    }

    record DataSourceSettings(String url, String username, String password, String javaHome) {

        DataSourceSettings {
            url = lockSafeJdbcUrl(url);
        }
    }

    private record RequestSpec(DsUpgradeOperation operation, String upgradeId, int clusterId, int serviceInstanceId,
            String currentInstallDir, String targetInstallDir, String sourceProgramVersion,
            Version sourceSchemaVersion, Version targetVersion, String targetPackage, String packageSha256,
            String expectedFingerprint, boolean schemaMutationDispatched, Version minimumSourceVersion,
            List<VersionRange> blockedSourceRanges) {
    }

    private record VersionRange(Version minimumInclusive, Version maximumExclusive, String reason) {
    }

    private record Version(int major, int minor, int patch) implements Comparable<Version> {

        static Version parse(String value) throws RequestValidationException {
            Matcher matcher = VERSION_PATTERN.matcher(value == null ? "" : value.trim());
            if (!matcher.matches()) {
                throw new RequestValidationException("version is not numeric");
            }
            try {
                Version version = new Version(Integer.parseInt(matcher.group(1)), Integer.parseInt(matcher.group(2)),
                        Integer.parseInt(matcher.group(3)));
                if (!version.toString().equals(value.trim())) {
                    throw new RequestValidationException("version is not canonical");
                }
                return version;
            } catch (NumberFormatException e) {
                throw new RequestValidationException("version is out of range");
            }
        }

        @Override
        public int compareTo(Version other) {
            int comparison = Integer.compare(major, other.major);
            if (comparison != 0) {
                return comparison;
            }
            comparison = Integer.compare(minor, other.minor);
            return comparison != 0 ? comparison : Integer.compare(patch, other.patch);
        }

        @Override
        public String toString() {
            return major + "." + minor + "." + patch;
        }
    }

    private record SchemaSnapshot(boolean known, boolean empty, String version, String detail) {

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

    private static final class JdbcDatabaseAccess implements DatabaseAccess {

        @Override
        public DsUpgradeReply withLock(DataSourceSettings settings, String expectedFingerprint,
                DatabaseOperation operation) throws Exception {
            try (Connection connection = openConnection(settings)) {
                String fingerprint = readFingerprint(connection);
                if (expectedFingerprint != null && !expectedFingerprint.isBlank()
                        && !expectedFingerprint.equalsIgnoreCase(fingerprint)) {
                    throw new FingerprintMismatchException(fingerprint);
                }
                String lockName = lockName(fingerprint);
                if (!acquireLock(connection, lockName)) {
                    throw new LockUnavailableException(fingerprint);
                }
                DsUpgradeReply result = null;
                Exception operationFailure = null;
                try {
                    result = operation.execute(connection, fingerprint);
                } catch (Exception e) {
                    operationFailure = e;
                }
                try {
                    releaseLock(connection, lockName);
                } catch (Exception e) {
                    throw new LockReleaseException(fingerprint, e);
                }
                if (operationFailure != null) {
                    throw operationFailure;
                }
                return result;
            }
        }
    }

    static final class ReceiptStore {

        private final Path receiptRoot;

        ReceiptStore(Path installRoot) {
            this.receiptRoot = installRoot.toAbsolutePath().normalize().resolve(RECEIPT_DIRECTORY);
        }

        void reserve(String fingerprint, String identity) throws IOException {
            ensureReceiptDirectory();
            Files.writeString(pendingPath(fingerprint), identity, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE, StandardOpenOption.SYNC);
        }

        String pendingMigration(String fingerprint) throws IOException {
            try {
                return Files.readString(pendingPath(fingerprint));
            } catch (NoSuchFileException e) {
                return null;
            }
        }

        void clearPending(String fingerprint) throws IOException {
            Files.deleteIfExists(pendingPath(fingerprint));
        }

        private Path pendingPath(String fingerprint) throws IOException {
            if (!isSha256(fingerprint)) {
                throw new IOException("schema fingerprint is invalid");
            }
            return receiptRoot.resolve("pending-" + fingerprint.toLowerCase(Locale.ROOT));
        }

        synchronized Receipt read(String upgradeId) throws IOException {
            Path path = receiptPath(upgradeId);
            if (!Files.isRegularFile(path)) {
                return null;
            }
            Properties properties = new Properties();
            try (InputStream input = Files.newInputStream(path)) {
                properties.load(input);
            }
            return Receipt.from(properties);
        }

        synchronized void write(Receipt receipt) throws IOException {
            ensureReceiptDirectory();
            Path temp = Files.createTempFile(receiptRoot, ".receipt-", ".tmp");
            try {
                Files.setPosixFilePermissions(temp, EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
                Properties properties = receipt.toProperties();
                try (OutputStream output = new BufferedOutputStream(Files.newOutputStream(temp))) {
                    properties.store(output, "DolphinScheduler schema operation receipt; contains no credentials");
                }
                try {
                    Files.move(temp, receiptPath(receipt.upgradeId()), StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(temp, receiptPath(receipt.upgradeId()), StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temp);
            }
        }

        private void ensureReceiptDirectory() throws IOException {
            Files.createDirectories(receiptRoot);
            try {
                Files.setPosixFilePermissions(receiptRoot,
                        EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                                PosixFilePermission.OWNER_EXECUTE));
            } catch (UnsupportedOperationException ignored) {
                // Worker targets POSIX systems; the temporary file remains private by its default mode.
            }
        }

        private Path receiptPath(String upgradeId) throws IOException {
            if (upgradeId == null || upgradeId.isBlank()) {
                throw new IOException("upgrade_id is missing");
            }
            try {
                String name = hexSha256(upgradeId.getBytes(StandardCharsets.UTF_8));
                return receiptRoot.resolve(name + ".properties");
            } catch (NoSuchAlgorithmException e) {
                throw new IOException("SHA-256 is unavailable", e);
            }
        }
    }

    private record Receipt(String upgradeId, int clusterId, int serviceInstanceId, String operation,
            String fingerprint, String sourceProgramVersion, String sourceVersion, String targetVersion,
            String targetPackage, String packageSha256, String state, boolean scriptStarted, boolean processExited,
            long pid, long processStartEpochMillis, Set<ProcessIdentity> processes, String schemaVersion) {

        static Receipt inProgress(RequestSpec spec, String fingerprint) {
            return new Receipt(spec.upgradeId(), spec.clusterId(), spec.serviceInstanceId(), spec.operation().name(),
                    fingerprint, spec.sourceProgramVersion(),
                    spec.sourceSchemaVersion() == null ? "" : spec.sourceSchemaVersion().toString(),
                    spec.targetVersion().toString(), spec.targetPackage(), spec.packageSha256(), "IN_PROGRESS", false,
                    false, 0, 0, Set.of(), "");
        }

        boolean matches(RequestSpec spec) {
            return clusterId == spec.clusterId() && serviceInstanceId == spec.serviceInstanceId()
                    && operation.equals(spec.operation().name())
                    && sourceProgramVersion.equals(spec.sourceProgramVersion())
                    && sourceVersion.equals(spec.sourceSchemaVersion() == null ? "" : spec.sourceSchemaVersion().toString())
                    && targetVersion.equals(spec.targetVersion().toString())
                    && targetPackage.equals(spec.targetPackage()) && packageSha256.equals(spec.packageSha256())
                    && (spec.expectedFingerprint().isEmpty() || fingerprint.equals(spec.expectedFingerprint()));
        }

        boolean matchesQuiescence(RequestSpec spec) {
            return upgradeId.equals(spec.upgradeId()) && clusterId == spec.clusterId()
                    && serviceInstanceId == spec.serviceInstanceId()
                    && operation.equals(DsUpgradeOperation.MIGRATE_SCHEMA.name())
                    && sourceProgramVersion.equals(spec.sourceProgramVersion())
                    && packageSha256.equals(spec.packageSha256())
                    && fingerprint.equalsIgnoreCase(spec.expectedFingerprint());
        }

        Receipt withProcess(long processId, long startEpochMillis) {
            Set<ProcessIdentity> recorded = new HashSet<>(processes);
            recorded.add(new ProcessIdentity(processId, startEpochMillis));
            return new Receipt(upgradeId, clusterId, serviceInstanceId, operation, fingerprint, sourceProgramVersion,
                    sourceVersion, targetVersion, targetPackage, packageSha256, "IN_PROGRESS", true, false,
                    processId, startEpochMillis, Set.copyOf(recorded), schemaVersion);
        }

        Receipt withProcessTree(Set<ProcessIdentity> observed) {
            Set<ProcessIdentity> recorded = new HashSet<>(processes);
            recorded.addAll(observed);
            return new Receipt(upgradeId, clusterId, serviceInstanceId, operation, fingerprint, sourceProgramVersion,
                    sourceVersion, targetVersion, targetPackage, packageSha256, state, scriptStarted, processExited,
                    pid, processStartEpochMillis, Set.copyOf(recorded), schemaVersion);
        }

        Receipt withProcessExited(boolean exited) {
            return new Receipt(upgradeId, clusterId, serviceInstanceId, operation, fingerprint, sourceProgramVersion,
                    sourceVersion, targetVersion, targetPackage, packageSha256, state, scriptStarted, exited, pid,
                    processStartEpochMillis, processes, schemaVersion);
        }

        Receipt withState(String nextState, boolean exited) {
            return new Receipt(upgradeId, clusterId, serviceInstanceId, operation, fingerprint, sourceProgramVersion,
                    sourceVersion, targetVersion, targetPackage, packageSha256, nextState, scriptStarted, exited, pid,
                    processStartEpochMillis, processes, schemaVersion);
        }

        Receipt withSchemaVersion(String version) {
            return new Receipt(upgradeId, clusterId, serviceInstanceId, operation, fingerprint, sourceProgramVersion,
                    sourceVersion, targetVersion, targetPackage, packageSha256, state, scriptStarted, processExited,
                    pid, processStartEpochMillis, processes, version);
        }

        Properties toProperties() {
            Properties properties = new Properties();
            properties.setProperty("upgradeId", upgradeId);
            properties.setProperty("clusterId", Integer.toString(clusterId));
            properties.setProperty("serviceInstanceId", Integer.toString(serviceInstanceId));
            properties.setProperty("operation", operation);
            properties.setProperty("fingerprint", fingerprint);
            properties.setProperty("sourceProgramVersion", sourceProgramVersion);
            properties.setProperty("sourceVersion", sourceVersion);
            properties.setProperty("targetVersion", targetVersion);
            properties.setProperty("targetPackage", targetPackage);
            properties.setProperty("packageSha256", packageSha256);
            properties.setProperty("state", state);
            properties.setProperty("scriptStarted", Boolean.toString(scriptStarted));
            properties.setProperty("processExited", Boolean.toString(processExited));
            properties.setProperty("pid", Long.toString(pid));
            properties.setProperty("processStartEpochMillis", Long.toString(processStartEpochMillis));
            properties.setProperty("processes", processes.stream()
                    .map(ProcessIdentity::serialized).sorted().reduce((left, right) -> left + "," + right).orElse(""));
            properties.setProperty("schemaVersion", schemaVersion);
            return properties;
        }

        static Receipt from(Properties properties) throws IOException {
            try {
                long pid = Long.parseLong(properties.getProperty("pid"));
                long startEpochMillis = Long.parseLong(properties.getProperty("processStartEpochMillis"));
                Set<ProcessIdentity> processes = parseProcessIdentities(properties.getProperty("processes", ""));
                if (processes.isEmpty() && pid > 0) {
                    processes = Set.of(new ProcessIdentity(pid, startEpochMillis));
                }
                return new Receipt(properties.getProperty("upgradeId"),
                        Integer.parseInt(properties.getProperty("clusterId")),
                        Integer.parseInt(properties.getProperty("serviceInstanceId")),
                        properties.getProperty("operation"), properties.getProperty("fingerprint"),
                        properties.getProperty("sourceProgramVersion", ""),
                        properties.getProperty("sourceVersion", ""), properties.getProperty("targetVersion"),
                        properties.getProperty("targetPackage"), properties.getProperty("packageSha256"),
                        properties.getProperty("state"), Boolean.parseBoolean(properties.getProperty("scriptStarted")),
                        Boolean.parseBoolean(properties.getProperty("processExited")),
                        pid, startEpochMillis, Set.copyOf(processes),
                        properties.getProperty("schemaVersion", ""));
            } catch (RuntimeException e) {
                throw new IOException("DolphinScheduler schema receipt is invalid", e);
            }
        }

        private static Set<ProcessIdentity> parseProcessIdentities(String value) throws IOException {
            Set<ProcessIdentity> processes = new HashSet<>();
            if (value.isBlank()) {
                return processes;
            }
            for (String entry : value.split(",")) {
                String[] fields = entry.split(":", -1);
                if (fields.length != 2 || !fields[0].matches("[1-9][0-9]{0,18}")
                        || !fields[1].matches("[0-9]{1,19}")) {
                    throw new IOException("DolphinScheduler schema process receipt is invalid");
                }
                try {
                    processes.add(new ProcessIdentity(Long.parseLong(fields[0]), Long.parseLong(fields[1])));
                } catch (NumberFormatException e) {
                    throw new IOException("DolphinScheduler schema process receipt is invalid", e);
                }
            }
            return processes;
        }
    }

    private static final class RequestValidationException extends Exception {

        RequestValidationException(String message) {
            super(message);
        }
    }

    private static final class LockUnavailableException extends Exception {

        private final String fingerprint;

        LockUnavailableException(String fingerprint) {
            this.fingerprint = fingerprint;
        }

        String fingerprint() {
            return fingerprint;
        }
    }

    private static final class FingerprintMismatchException extends Exception {

        private final String actualFingerprint;

        FingerprintMismatchException(String actualFingerprint) {
            this.actualFingerprint = actualFingerprint;
        }

        String actualFingerprint() {
            return actualFingerprint;
        }
    }

    private static final class LockReleaseException extends Exception {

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
