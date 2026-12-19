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
import com.datasophon.common.model.ServiceUpgradePolicy;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.common.utils.SemanticVersionUtils;
import com.datasophon.common.utils.Sha256Utils;
import com.datasophon.grpc.api.ServiceSourceVersionRange;
import com.datasophon.grpc.api.ServiceUpgradeOperation;
import com.datasophon.grpc.api.ServiceUpgradeReply;
import com.datasophon.grpc.api.ServiceUpgradeRequest;
import com.datasophon.grpc.api.ServiceUpgradeResult;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import org.slf4j.Logger;

import io.grpc.Context;

/** Orchestrates DolphinScheduler schema inspection, initialization, migration, and quiescence checks. */
public final class DsSchemaMigration {

    private static final int DEFAULT_MIGRATION_TIMEOUT_SECONDS = 180;
    private static final long PACKAGE_STAGING_TIMEOUT_SECONDS = 600L;

    private final EnvironmentResolver environmentResolver;

    private final DatabaseAccess databaseAccess;

    private final TargetPackageStager packageStager;

    private final SchemaScriptRunner scriptRunner;

    private final DsSchemaReceiptStore receiptStore;

    public DsSchemaMigration() {
        this(DsProcessTreeRunner::readEnvironment, new DsMySqlLockSession(), DsSchemaPackage::stage,
                DsProcessTreeRunner::runUpgradeScript, new ReceiptStore(Path.of(Constants.INSTALL_PATH)));
    }

    DsSchemaMigration(EnvironmentResolver environmentResolver, DatabaseAccess databaseAccess,
                      TargetPackageStager packageStager, SchemaScriptRunner scriptRunner,
                      DsSchemaReceiptStore receiptStore) {
        this.environmentResolver = environmentResolver;
        this.databaseAccess = databaseAccess;
        this.packageStager = packageStager;
        this.scriptRunner = scriptRunner;
        this.receiptStore = receiptStore;
    }

    /** No package, hook, target-directory write or schema script is permitted in this admission check. */
    public ServiceUpgradeReply inspectEmptyInstall(com.datasophon.common.command.GenerateServiceConfigCommand command,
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
            DataSourceSettings settings = new DataSourceSettings(
                    values.get("databaseUrl"), values.get("username"), values.get("password"), "");
            return withReadySchema(settings, "", identity.upgradeId(), command.getExpectedPackageSha256(),
                    (connection, fingerprint) -> {
                        if (cancelled.getAsBoolean()) {
                            return reply(identity.upgradeId(), ServiceUpgradeResult.REJECTED, null, fingerprint,
                                    command.getExpectedPackageSha256(), "empty database admission was cancelled");
                        }
                        boolean empty = DsMySqlLockSession.readTableNames(connection).isEmpty();
                        return reply(identity.upgradeId(), empty ? ServiceUpgradeResult.SCHEMA_EMPTY : ServiceUpgradeResult.REJECTED,
                                null, fingerprint, command.getExpectedPackageSha256(),
                                empty ? "dedicated empty database verified before installation"
                                        : "installation requires a dedicated empty database; no service mutation was dispatched");
                    });
        } catch (Exception e) {
            logger.warn("DS empty database admission could not be verified ({})", e.getClass().getSimpleName());
            return reply(identity == null ? "" : identity.upgradeId(), ServiceUpgradeResult.INDETERMINATE, null, null,
                    command.getExpectedPackageSha256(), "empty database admission is unconfirmed; no install action was performed");
        }
    }

    public ServiceUpgradeReply execute(ServiceUpgradeRequest request, Logger logger) {
        return execute(request, logger, () -> false);
    }

    public ServiceUpgradeReply execute(ServiceUpgradeRequest request, Logger logger, BooleanSupplier cancelled) {
        return execute(request, logger, cancelled, () -> {});
    }

    /** Reports process exit for this failed migration invocation after persisting its receipt. */
    public ServiceUpgradeReply execute(ServiceUpgradeRequest request, Logger logger, BooleanSupplier cancelled,
                                  Runnable onFailedMigrationExit) {
        RequestSpec spec;
        try {
            spec = validateRequest(request);
        } catch (RequestValidationException e) {
            logger.warn("Rejected DolphinScheduler schema operation: {}", e.getMessage());
            return reply(request == null ? "" : request.getUpgradeId(), ServiceUpgradeResult.REJECTED,
                    null, null, null, e.getMessage());
        }

        if (cancelled.getAsBoolean()) {
            return reply(spec.upgradeId(), ServiceUpgradeResult.REJECTED, null, null, spec.packageSha256(),
                    "schema operation was cancelled before execution");
        }
        AtomicBoolean processExited = new AtomicBoolean();
        AtomicBoolean failedExitNotified = new AtomicBoolean();
        Runnable notifyFailedExit = () -> {
            if (processExited.get() && failedExitNotified.compareAndSet(false, true)) {
                onFailedMigrationExit.run();
            }
        };
        try {
            return switch (spec.operation()) {
                case INSPECT_SCHEMA -> inspectSchema(spec, cancelled);
                case VERIFY_MIGRATION_QUIESCENCE -> verifyMigrationQuiescence(spec, cancelled);
                case INITIALIZE_SCHEMA -> initializeSchema(spec, logger, cancelled, notifyFailedExit, processExited);
                case MIGRATE_SCHEMA -> migrateSchema(spec, logger, cancelled, notifyFailedExit, processExited);
                case VERIFY_SCHEMA -> verifySchema(spec, logger, cancelled);
                default -> reply(spec.upgradeId(), ServiceUpgradeResult.REJECTED, null, null, null,
                        "operation is not implemented by the Worker schema executor");
            };
        } catch (RequestValidationException e) {
            return rejected(spec, null, e.getMessage());
        } catch (DsMySqlLockSession.LockUnavailableException e) {
            logger.warn("DolphinScheduler schema lock is held; operation remains indeterminate");
            return reply(spec.upgradeId(), ServiceUpgradeResult.INDETERMINATE, null, e.fingerprint(),
                    spec.packageSha256(), "DolphinScheduler schema lock is not available");
        } catch (DsMySqlLockSession.FingerprintMismatchException e) {
            logger.error("DolphinScheduler schema fingerprint does not match the request");
            return reply(spec.upgradeId(), ServiceUpgradeResult.REJECTED, null, e.actualFingerprint(),
                    spec.packageSha256(), "DolphinScheduler schema fingerprint changed");
        } catch (DsMySqlLockSession.LockReleaseException e) {
            logger.error("DolphinScheduler schema lock could not be confirmed released");
            notifyFailedExit.run();
            return reply(spec.upgradeId(), ServiceUpgradeResult.INDETERMINATE, null, e.fingerprint(),
                    spec.packageSha256(), "DolphinScheduler schema lock release is uncertain");
        } catch (Exception e) {
            logger.error("DolphinScheduler schema operation failed ({})", e.getClass().getSimpleName());
            boolean receiptUnreadable = false;
            try {
                DsSchemaReceiptStore.Receipt prior = receiptStore.read(spec.upgradeId());
                if (prior != null && prior.scriptStarted()) {
                    if (prior.processExited()) {
                        processExited.set(true);
                    }
                    notifyFailedExit.run();
                    return reply(spec.upgradeId(), ServiceUpgradeResult.INDETERMINATE, null, prior.fingerprint(),
                            spec.packageSha256(), "schema operation failed after the official script started");
                }
            } catch (IOException receiptError) {
                logger.error("DolphinScheduler schema receipt could not be read after failure");
                receiptUnreadable = true;
            }
            if (spec.operation() == ServiceUpgradeOperation.VERIFY_MIGRATION_QUIESCENCE
                    || (receiptUnreadable && isMutation(spec.operation()))) {
                notifyFailedExit.run();
                return reply(spec.upgradeId(), ServiceUpgradeResult.INDETERMINATE, null, null,
                        spec.packageSha256(), spec.operation() == ServiceUpgradeOperation.VERIFY_MIGRATION_QUIESCENCE
                                ? "migration quiescence could not be confirmed"
                                : "schema mutation state could not be confirmed; do not retry automatically");
            }
            return reply(spec.upgradeId(), ServiceUpgradeResult.REJECTED, null, null, spec.packageSha256(),
                    "DolphinScheduler schema operation failed before the official script started");
        }
    }

    public ExecResult verifyInstalledSchema(File installDir, Logger logger) {
        try {
            Path path = validateInstalledDirectory(installDir.toPath());
            String installedVersion = readInstalledVersion(path);
            Version expectedVersion = Version.parse(installedVersion);
            DataSourceSettings settings = environmentResolver.resolve(path);
            ServiceUpgradeReply result = databaseAccess.withStartupLock(settings, requireReadySchema("", "",
                    (connection, fingerprint) -> verifyDatabaseVersion(connection, fingerprint, "",
                            expectedVersion, "", ServiceUpgradeResult.SCHEMA_VERIFIED)));
            if (Context.current().isCancelled() || Thread.currentThread().isInterrupted()) {
                return ExecResult.error("DolphinScheduler 角色启动已取消");
            }
            if (result.getResult() == ServiceUpgradeResult.SCHEMA_VERIFIED) {
                return ExecResult.success("DolphinScheduler schema verified at installed version " + installedVersion);
            }
            return ExecResult.error(result.getDetail());
        } catch (Exception e) {
            logger.error("Cannot verify DolphinScheduler schema before role start ({})", e.getClass().getSimpleName());
            return ExecResult.error("无法验证 DolphinScheduler 元数据库，已阻止角色启动");
        }
    }

    private ServiceUpgradeReply inspectSchema(RequestSpec spec, BooleanSupplier cancelled) throws Exception {
        DsSchemaReceiptStore.Receipt prior = receiptStore.read(spec.upgradeId());
        if (prior != null && !prior.scriptStarted()
                && !("REJECTED".equals(prior.state()) && prior.processExited())) {
            return reply(spec.upgradeId(), ServiceUpgradeResult.INDETERMINATE, null, prior.fingerprint(),
                    prior.packageSha256(), "prior schema launch intent has no confirmed process receipt");
        }
        if (prior != null && prior.scriptStarted() && !prior.processExited()) {
            if (DsProcessTreeRunner.isRecordedProcessAlive(prior)) {
                return reply(spec.upgradeId(), ServiceUpgradeResult.INDETERMINATE, null, prior.fingerprint(),
                        prior.packageSha256(), "prior schema script process is still running");
            }
            prior = prior.withProcessExited(true);
            receiptStore.write(prior);
        }

        Path installDir = resolveInstallDirectory(spec.currentInstallDir(), true);
        verifySourceProgramVersion(installDir, spec.sourceProgramVersion());
        DataSourceSettings settings = environmentResolver.resolve(installDir);
        if (cancelled.getAsBoolean()) {
            return reply(spec.upgradeId(), ServiceUpgradeResult.REJECTED, null, null, null,
                    "schema inspection was cancelled before database access");
        }
        return withReadySchema(settings, spec.expectedFingerprint(), spec.upgradeId(), spec.packageSha256(),
                (connection, fingerprint) -> {
                    if (cancelled.getAsBoolean()) {
                        return reply(spec.upgradeId(), ServiceUpgradeResult.REJECTED, null, fingerprint, null,
                                "schema inspection was cancelled before database read");
                    }
                    DsMySqlLockSession.SchemaSnapshot snapshot = DsMySqlLockSession.inspectSupportedDatabase(connection);
                    if (!snapshot.known()) {
                        return reply(spec.upgradeId(), ServiceUpgradeResult.REJECTED, null, fingerprint, null,
                                snapshot.detail());
                    }
                    if (snapshot.empty()) {
                        return reply(spec.upgradeId(), ServiceUpgradeResult.SCHEMA_EMPTY, null, fingerprint, null,
                                "DolphinScheduler database is empty");
                    }
                    return reply(spec.upgradeId(), ServiceUpgradeResult.SCHEMA_VERSION_READ, snapshot.version(), fingerprint,
                            null, "DolphinScheduler schema version was read under the schema lock");
                });
    }

    private ServiceUpgradeReply verifyMigrationQuiescence(RequestSpec spec, BooleanSupplier cancelled) throws Exception {
        DsSchemaReceiptStore.Receipt prior;
        try {
            prior = receiptStore.read(spec.upgradeId());
        } catch (IOException e) {
            return reply(spec.upgradeId(), ServiceUpgradeResult.INDETERMINATE, null, spec.expectedFingerprint(),
                    spec.packageSha256(), "schema migration receipt is unreadable; quiescence is unconfirmed");
        }
        if (spec.schemaMutationDispatched()) {
            if (prior == null) {
                return reply(spec.upgradeId(), ServiceUpgradeResult.INDETERMINATE, null, spec.expectedFingerprint(),
                        spec.packageSha256(), "schema mutation was dispatched without a readable Worker receipt");
            }
            if (!prior.matchesQuiescence(spec)) {
                return rejected(spec, prior.fingerprint(), "schema migration receipt does not match the dispatched attempt");
            }
            if (!migrationReceiptConfirmsExit(prior)) {
                return reply(spec.upgradeId(), ServiceUpgradeResult.INDETERMINATE, null, prior.fingerprint(),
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
            return reply(spec.upgradeId(), ServiceUpgradeResult.REJECTED, null, null, spec.packageSha256(),
                    "migration quiescence check was cancelled before database access");
        }
        return databaseAccess.withLock(settings, spec.expectedFingerprint(), (connection, fingerprint) -> {
            if (cancelled.getAsBoolean()) {
                return reply(spec.upgradeId(), ServiceUpgradeResult.REJECTED, null, fingerprint,
                        spec.packageSha256(), "migration quiescence check was cancelled before database read");
            }
            String pending = receiptStore.pendingMigration(fingerprint);
            if (pending != null) {
                if (!pending.equals(pendingIdentity(spec.upgradeId(), settings.username()))
                        || !spec.schemaMutationDispatched()) {
                    return migrationPending(spec.upgradeId(), fingerprint, spec.packageSha256());
                }
                if (!DsMySqlLockSession.migrationConnectionsClosed(connection, settings.username())) {
                    return reply(spec.upgradeId(), ServiceUpgradeResult.INDETERMINATE, null, fingerprint,
                            spec.packageSha256(), "schema migration database session exit is not confirmed");
                }
                receiptStore.clearPending(fingerprint);
            }
            DsMySqlLockSession.SchemaSnapshot snapshot;
            try {
                snapshot = DsMySqlLockSession.inspectSupportedDatabase(connection);
            } catch (Exception e) {
                snapshot = DsMySqlLockSession.SchemaSnapshot.unknown("DolphinScheduler schema structure/version could not be read");
            }
            String detail = snapshot.known() && !snapshot.empty()
                    ? "schema migration is quiescent; current schema version is " + snapshot.version()
                    : "schema migration is quiescent; schema structure/version is unverified: " + snapshot.detail();
            return reply(spec.upgradeId(), ServiceUpgradeResult.MIGRATION_QUIESCENT,
                    snapshot.known() && !snapshot.empty() ? snapshot.version() : null,
                    fingerprint, spec.packageSha256(), detail);
        });
    }

    private boolean migrationReceiptConfirmsExit(DsSchemaReceiptStore.Receipt receipt) throws IOException {
        if (!receipt.scriptStarted()) {
            return "REJECTED".equals(receipt.state()) && receipt.processExited();
        }
        if (!receipt.processExited()) {
            if (DsProcessTreeRunner.isRecordedProcessAlive(receipt)) {
                return false;
            }
            receipt = receipt.withProcessExited(true);
            receiptStore.write(receipt);
        }
        return receipt.processExited();
    }

    private ServiceUpgradeReply initializeSchema(RequestSpec spec, Logger logger, BooleanSupplier cancelled,
                                           Runnable onFailedMigrationExit, AtomicBoolean processExited) throws Exception {
        requireSupportedTargetVersion(spec.targetVersion());
        ServiceUpgradeReply priorResult = existingMutationAttempt(spec, logger, cancelled);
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
                return reply(spec.upgradeId(), ServiceUpgradeResult.REJECTED, null, null, spec.packageSha256(),
                        "schema initialization was cancelled after package staging");
            }
            return runSchemaScript(spec, targetDir, settings, target, null, ServiceUpgradeResult.SCHEMA_INITIALIZED,
                    logger, cancelled, onFailedMigrationExit, processExited);
        }
    }

    private ServiceUpgradeReply migrateSchema(RequestSpec spec, Logger logger, BooleanSupplier cancelled,
                                        Runnable onFailedMigrationExit, AtomicBoolean processExited) throws Exception {
        requireSupportedTargetVersion(spec.targetVersion());
        ServiceUpgradeReply priorResult = existingMutationAttempt(spec, logger, cancelled);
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
                return reply(spec.upgradeId(), ServiceUpgradeResult.REJECTED, null, null, spec.packageSha256(),
                        "schema migration was cancelled after package staging");
            }
            return runSchemaScript(spec, currentDir, settings, target, spec.sourceSchemaVersion(),
                    ServiceUpgradeResult.SCHEMA_MIGRATED, logger, cancelled, onFailedMigrationExit, processExited);
        }
    }

    private ServiceUpgradeReply verifySchema(RequestSpec spec, Logger logger, BooleanSupplier cancelled) throws Exception {
        requireSupportedTargetVersion(spec.targetVersion());
        Path targetDir = resolveInstallDirectory(spec.targetInstallDir(), true);
        String installedVersion = readInstalledVersion(targetDir);
        if (!sameVersion(installedVersion, spec.targetVersion())) {
            return rejected(spec, null, "installed target package version does not match the request");
        }
        DataSourceSettings settings = environmentResolver.resolve(targetDir);
        try (DsSchemaPackage.StagedPackage target = stageTarget(spec, logger, cancelled)) {
            if (cancelled.getAsBoolean()) {
                return reply(spec.upgradeId(), ServiceUpgradeResult.REJECTED, null, null, spec.packageSha256(),
                        "schema verification was cancelled after package staging");
            }
            if (!sameVersion(target.version(), spec.targetVersion())) {
                return rejected(spec, null, "target package version does not match the request");
            }
            return withReadySchema(settings, spec.expectedFingerprint(), spec.upgradeId(), spec.packageSha256(),
                    (connection, fingerprint) -> {
                        if (cancelled.getAsBoolean()) {
                            return reply(spec.upgradeId(), ServiceUpgradeResult.REJECTED, null, fingerprint,
                                    spec.packageSha256(), "schema verification was cancelled after acquiring the database lock");
                        }
                        return verifyDatabaseVersion(connection, fingerprint, spec.upgradeId(), spec.targetVersion(),
                                spec.packageSha256(), ServiceUpgradeResult.SCHEMA_VERIFIED);
                    });
        }
    }

    private ServiceUpgradeReply runSchemaScript(RequestSpec spec, Path configDir, DataSourceSettings settings,
            DsSchemaPackage.StagedPackage target, Version expectedSourceVersion, ServiceUpgradeResult successResult,
            Logger logger, BooleanSupplier cancelled, Runnable onFailedMigrationExit,
            AtomicBoolean processExited) throws Exception {
        Runnable markFailedMigrationExit = () -> {
            processExited.set(true);
            onFailedMigrationExit.run();
        };
        ServiceUpgradeReply result = withReadySchema(settings, spec.expectedFingerprint(), spec.upgradeId(), spec.packageSha256(),
                (connection, fingerprint) -> {
                    if (cancelled.getAsBoolean()) {
                        return reply(spec.upgradeId(), ServiceUpgradeResult.REJECTED, null, fingerprint, spec.packageSha256(),
                                "schema operation was cancelled after acquiring the database lock");
                    }
                    DsMySqlLockSession.SchemaSnapshot before = DsMySqlLockSession.inspectSupportedDatabase(connection);
                    if (!before.known()) {
                        return rejected(spec, fingerprint, before.detail());
                    }
                    if (successResult == ServiceUpgradeResult.SCHEMA_INITIALIZED) {
                        if (!before.empty()) {
                            return before.version() != null && sameVersion(before.version(), spec.targetVersion())
                                    ? reply(spec.upgradeId(), ServiceUpgradeResult.INDETERMINATE, before.version(), fingerprint,
                                            spec.packageSha256(), "target schema exists without a successful Worker receipt")
                                    : rejected(spec, fingerprint, "schema initialization requires a dedicated empty database");
                        }
                    } else {
                        if (before.empty()) {
                            return rejected(spec, fingerprint, "source schema version does not match the request");
                        }
                        if (sameVersion(before.version(), spec.targetVersion())) {
                            return reply(spec.upgradeId(), ServiceUpgradeResult.INDETERMINATE, before.version(), fingerprint,
                                    spec.packageSha256(), "target schema exists without a successful Worker receipt");
                        }
                        if (!sameVersion(before.version(), expectedSourceVersion)) {
                            return rejected(spec, fingerprint, "source schema version does not match the request");
                        }
                    }

                    DsSchemaReceiptStore.Receipt receipt = DsSchemaReceiptStore.Receipt.inProgress(spec, fingerprint);
                    receiptStore.write(receipt);
                    receiptStore.reserve(fingerprint, pendingIdentity(spec.upgradeId(), settings.username()));
                    DsMySqlLockSession.requireLockHeld(connection, DsMySqlLockSession.lockName(fingerprint));
                    ScriptOutcome outcome;
                    AtomicBoolean receiptUpdateFailed = new AtomicBoolean();
                    try {
                        outcome = scriptRunner.run(target, configDir, settings, spec.migrationTimeoutSeconds(), cancelled, new ProcessObserver() {
                            @Override
                            public void started(ProcessIdentity process) throws Exception {
                                receiptStore.write(receipt.withProcess(process.pid(), process.startEpochMillis()));
                            }

                            @Override
                            public void observed(Set<ProcessIdentity> processes) throws Exception {
                                DsSchemaReceiptStore.Receipt current = receiptStore.read(spec.upgradeId());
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

                            @Override
                            public void observationFailed() {
                                receiptUpdateFailed.set(true);
                            }
                        });
                    } catch (Exception e) {
                        DsSchemaReceiptStore.Receipt current = receiptStore.read(spec.upgradeId());
                        if (current != null) {
                            receiptStore.write(current.withState("INDETERMINATE", false));
                        }
                        return reply(spec.upgradeId(), ServiceUpgradeResult.INDETERMINATE, null, fingerprint,
                                spec.packageSha256(), "schema script result is uncertain; do not retry automatically");
                    }
                    DsSchemaReceiptStore.Receipt current = receiptStore.read(spec.upgradeId());
                    if (current == null) {
                        logger.error("DolphinScheduler schema receipt is missing; retaining the durable database guard");
                        if (outcome.processExited()) {
                            markFailedMigrationExit.run();
                        }
                        return reply(spec.upgradeId(), ServiceUpgradeResult.INDETERMINATE, null, fingerprint,
                                spec.packageSha256(), "schema script receipt could not be read");
                    }
                    if (!outcome.started()) {
                        receiptStore.write(current.withState("REJECTED", true));
                        receiptStore.clearPending(fingerprint);
                        return rejected(spec, fingerprint, "schema script could not be started");
                    }
                    if (!current.scriptStarted()) {
                        if (outcome.processExited()) {
                            markFailedMigrationExit.run();
                        }
                        return reply(spec.upgradeId(), ServiceUpgradeResult.INDETERMINATE, null, fingerprint,
                                spec.packageSha256(), "schema script started without durable process identity");
                    }
                    if (!outcome.processExited()) {
                        current = DsProcessTreeRunner.awaitRecordedProcesses(receiptStore, current);
                        boolean confirmedExit = current != null && current.processExited();
                        if (confirmedExit) {
                            processExited.set(true);
                        }
                        if (current != null) {
                            receiptStore.write(current.withState("INDETERMINATE", current.processExited()));
                        }
                        if (confirmedExit) {
                            markFailedMigrationExit.run();
                        }
                        return reply(spec.upgradeId(), ServiceUpgradeResult.INDETERMINATE, null, fingerprint,
                                spec.packageSha256(), "schema script process did not exit; do not retry automatically");
                    }
                    processExited.set(true);
                    current = current.withProcessExited(true);
                    receiptStore.write(current);
                    if (receiptUpdateFailed.get()) {
                        receiptStore.write(current.withState("INDETERMINATE", true));
                        onFailedMigrationExit.run();
                        return reply(spec.upgradeId(), ServiceUpgradeResult.INDETERMINATE, null, fingerprint,
                                spec.packageSha256(), "schema script exited but its process tree receipt was incomplete");
                    }
                    if (outcome.exitCode() != 0) {
                        receiptStore.write(current.withState("INDETERMINATE", true));
                        onFailedMigrationExit.run();
                        return reply(spec.upgradeId(), ServiceUpgradeResult.INDETERMINATE, null, fingerprint,
                                spec.packageSha256(), "schema script failed after execution began; do not retry automatically");
                    }
                    try {
                        DsMySqlLockSession.requireLockHeld(connection, DsMySqlLockSession.lockName(fingerprint));
                    } catch (SQLException e) {
                        receiptStore.write(current.withState("INDETERMINATE", true));
                        onFailedMigrationExit.run();
                        return reply(spec.upgradeId(), ServiceUpgradeResult.INDETERMINATE, null, fingerprint,
                                spec.packageSha256(), "schema lock ownership could not be confirmed after the official script");
                    }

                    DsMySqlLockSession.SchemaSnapshot after;
                    try {
                        after = DsMySqlLockSession.inspectSupportedDatabase(connection);
                    } catch (Exception e) {
                        receiptStore.write(current.withState("INDETERMINATE", true));
                        onFailedMigrationExit.run();
                        return reply(spec.upgradeId(), ServiceUpgradeResult.INDETERMINATE, null, fingerprint,
                                spec.packageSha256(), "schema script completed but database verification failed");
                    }
                    if (!after.known() || after.empty() || !sameVersion(after.version(), spec.targetVersion())) {
                        receiptStore.write(current.withState("INDETERMINATE", true));
                        onFailedMigrationExit.run();
                        return reply(spec.upgradeId(), ServiceUpgradeResult.INDETERMINATE, after.version(), fingerprint,
                                spec.packageSha256(), "schema script completed but target schema was not verified: "
                                        + after.detail());
                    }
                    receiptStore.write(current.withState("VERIFIED", true).withSchemaVersion(after.version()));
                    receiptStore.clearPending(fingerprint);
                    return reply(spec.upgradeId(), successResult, after.version(), fingerprint, spec.packageSha256(),
                            "official DolphinScheduler schema script completed and target schema was verified");
                });
        if (result.getResult() == successResult) {
            processExited.set(true);
            DsSchemaReceiptStore.Receipt completed = receiptStore.read(spec.upgradeId());
            if (completed == null) {
                onFailedMigrationExit.run();
                return reply(spec.upgradeId(), ServiceUpgradeResult.INDETERMINATE, result.getSchemaVersion(),
                        result.getSchemaFingerprint(), spec.packageSha256(),
                        "schema was verified but the durable Worker receipt is missing");
            }
            try {
                receiptStore.write(completed.withState("COMPLETED", true));
            } catch (IOException e) {
                onFailedMigrationExit.run();
                return reply(spec.upgradeId(), ServiceUpgradeResult.INDETERMINATE, result.getSchemaVersion(),
                        result.getSchemaFingerprint(), spec.packageSha256(),
                        "schema was verified but the durable Worker receipt could not be completed");
            }
        }
        return result;
    }

    private ServiceUpgradeReply existingMutationAttempt(RequestSpec spec, Logger logger, BooleanSupplier cancelled) throws Exception {
        DsSchemaReceiptStore.Receipt prior = receiptStore.read(spec.upgradeId());
        if (prior == null) {
            return null;
        }
        if (!prior.matches(spec)) {
            return rejected(spec, prior.fingerprint(), "upgrade_id is already bound to different schema inputs");
        }
        if ("COMPLETED".equals(prior.state()) || ("VERIFIED".equals(prior.state()) && prior.processExited())) {
            ServiceUpgradeReply verified = verifyCompletedAttempt(spec, prior, logger, cancelled);
            if ("VERIFIED".equals(prior.state()) && (verified.getResult() == ServiceUpgradeResult.SCHEMA_INITIALIZED
                    || verified.getResult() == ServiceUpgradeResult.SCHEMA_MIGRATED)) {
                receiptStore.write(prior.withState("COMPLETED", true).withSchemaVersion(verified.getSchemaVersion()));
            }
            return verified;
        }
        ServiceUpgradeResult result = "REJECTED".equals(prior.state())
                ? ServiceUpgradeResult.REJECTED : ServiceUpgradeResult.INDETERMINATE;
        return reply(spec.upgradeId(), result, prior.schemaVersion(), prior.fingerprint(), prior.packageSha256(),
                "this upgrade_id has a prior result and will not run the schema script again");
    }

    private ServiceUpgradeReply verifyCompletedAttempt(RequestSpec spec, DsSchemaReceiptStore.Receipt receipt, Logger logger,
            BooleanSupplier cancelled) throws Exception {
        Path configDir = spec.operation() == ServiceUpgradeOperation.INITIALIZE_SCHEMA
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
                            return reply(spec.upgradeId(), ServiceUpgradeResult.REJECTED, null, fingerprint,
                                    spec.packageSha256(), "schema verification was cancelled after acquiring the database lock");
                        }
                        DsMySqlLockSession.SchemaSnapshot snapshot = DsMySqlLockSession.inspectSupportedDatabase(connection);
                        if (!snapshot.known() || snapshot.empty() || !sameVersion(snapshot.version(), spec.targetVersion())) {
                            return reply(spec.upgradeId(), ServiceUpgradeResult.REJECTED, snapshot.version(), fingerprint,
                                    spec.packageSha256(), snapshot.known()
                                            ? "completed schema no longer matches the verified target"
                                            : snapshot.detail());
                        }
                        return reply(spec.upgradeId(), "INITIALIZE_SCHEMA".equals(receipt.operation())
                                ? ServiceUpgradeResult.SCHEMA_INITIALIZED : ServiceUpgradeResult.SCHEMA_MIGRATED,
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

    private static ServiceUpgradeReply verifyDatabaseVersion(Connection connection, String fingerprint, String upgradeId,
            Version expectedVersion, String packageSha256, ServiceUpgradeResult result) throws SQLException {
        DsMySqlLockSession.SchemaSnapshot snapshot = DsMySqlLockSession.inspectSupportedDatabase(connection);
        if (!snapshot.known() || snapshot.empty() || !sameVersion(snapshot.version(), expectedVersion)) {
            return reply(upgradeId, ServiceUpgradeResult.REJECTED, snapshot.version(), fingerprint, packageSha256,
                    snapshot.known() ? "installed DolphinScheduler version does not match the database schema"
                            : snapshot.detail());
        }
        return reply(upgradeId, result, snapshot.version(), fingerprint, packageSha256,
                "DolphinScheduler package and database schema versions match");
    }

    private ServiceUpgradeReply withReadySchema(DataSourceSettings settings, String expectedFingerprint, String upgradeId,
            String packageSha256, DatabaseOperation operation) throws Exception {
        return databaseAccess.withLock(settings, expectedFingerprint, requireReadySchema(upgradeId, packageSha256, operation));
    }

    private DatabaseOperation requireReadySchema(String upgradeId, String packageSha256, DatabaseOperation operation) {
        return (connection, fingerprint) -> {
            if (receiptStore.pendingMigration(fingerprint) != null) {
                return migrationPending(upgradeId, fingerprint, packageSha256);
            }
            return operation.execute(connection, fingerprint);
        };
    }

    private static ServiceUpgradeReply migrationPending(String upgradeId, String fingerprint, String packageSha256) {
        return reply(upgradeId, ServiceUpgradeResult.INDETERMINATE, null, fingerprint, packageSha256,
                "a prior schema migration for this database still requires reconciliation");
    }

    private static String pendingIdentity(String upgradeId, String username) {
        return upgradeId + "\n" + username;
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

    private static RequestSpec validateRequest(ServiceUpgradeRequest request) throws RequestValidationException {
        if (request == null || request.getOperation() == ServiceUpgradeOperation.UNRECOGNIZED
                || request.getOperation() == ServiceUpgradeOperation.SERVICE_UPGRADE_OPERATION_UNSPECIFIED) {
            throw new RequestValidationException("operation is missing or unknown");
        }
        if (request.getUpgradeId().isBlank() || !request.getUpgradeId().matches("[A-Za-z0-9._:-]{1,128}")) {
            throw new RequestValidationException("upgrade_id is missing or invalid");
        }
        if (request.getClusterId() <= 0 || request.getServiceInstanceId() <= 0) {
            throw new RequestValidationException("cluster_id and service_instance_id are required");
        }
        ServiceUpgradeOperation operation = request.getOperation();
        int timeout = request.getMigrationTimeoutSeconds();
        if (timeout == 0) {
            timeout = DEFAULT_MIGRATION_TIMEOUT_SECONDS;
        } else if (!ServiceUpgradePolicy.validMigrationTimeout(timeout)) {
            throw new RequestValidationException("migration_timeout_seconds must be between 60 and 86400");
        }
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
                if (!expectedFingerprint.isEmpty() && !Sha256Utils.isValidHex(expectedFingerprint)) {
                    throw new RequestValidationException("expected_schema_fingerprint is invalid");
                }
            }
            case VERIFY_MIGRATION_QUIESCENCE -> {
                requireInstallDir(currentDir, "current_install_dir");
                parseRequiredVersion(sourceProgramVersion, "source_program_version");
                if (!Sha256Utils.isValidHex(packageSha)) {
                    throw new RequestValidationException("target_package_sha256 is required");
                }
                if (!Sha256Utils.isValidHex(expectedFingerprint)) {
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
                if (!Sha256Utils.isValidHex(expectedFingerprint)) {
                    throw new RequestValidationException("expected_schema_fingerprint is required");
                }
                for (ServiceSourceVersionRange range : request.getBlockedSourceRangesList()) {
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
                if (!Sha256Utils.isValidHex(expectedFingerprint)) {
                    throw new RequestValidationException("expected_schema_fingerprint is required");
                }
            }
            default -> throw new RequestValidationException("operation is not a schema operation");
        }

        return new RequestSpec(operation, request.getUpgradeId(), request.getClusterId(),
                request.getServiceInstanceId(), currentDir, targetDir, sourceProgramVersion, sourceVersion, targetVersion,
                packageName, packageSha, expectedFingerprint, request.getSchemaMutationDispatched(), minimumSource,
                List.copyOf(blockedRanges), timeout);
    }

    private static void requireInstallDir(String value, String field) throws RequestValidationException {
        if (!DsSchemaPackage.isInstallDirName(value)) {
            throw new RequestValidationException(field + " must be a single directory name");
        }
    }

    private static void requirePackage(String packageName, String sha256) throws RequestValidationException {
        if (!DsSchemaPackage.isFileName(packageName) || !Sha256Utils.isValidHex(sha256)) {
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

    private static boolean isMutation(ServiceUpgradeOperation operation) {
        return operation == ServiceUpgradeOperation.INITIALIZE_SCHEMA
                || operation == ServiceUpgradeOperation.MIGRATE_SCHEMA;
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

    private static ServiceUpgradeReply rejected(RequestSpec spec, String fingerprint, String detail) {
        return reply(spec.upgradeId(), ServiceUpgradeResult.REJECTED, null, fingerprint, spec.packageSha256(), detail);
    }

    private static ServiceUpgradeReply reply(String upgradeId, ServiceUpgradeResult result, String schemaVersion,
            String fingerprint, String packageSha256, String detail) {
        ServiceUpgradeReply.Builder builder = ServiceUpgradeReply.newBuilder()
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

    static Map<String, String> schemaScriptEnvironment(DataSourceSettings settings, Path configDir) {
        return DsProcessTreeRunner.schemaScriptEnvironment(settings, configDir);
    }

    static boolean terminateProcessTree(Process process) {
        return DsProcessTreeRunner.terminateProcessTree(process);
    }

    @FunctionalInterface
    interface EnvironmentResolver {
        DataSourceSettings resolve(Path installDir) throws Exception;
    }

    @FunctionalInterface
    interface DatabaseAccess {
        ServiceUpgradeReply withLock(DataSourceSettings settings, String expectedFingerprint, DatabaseOperation operation)
                throws Exception;

        default ServiceUpgradeReply withStartupLock(DataSourceSettings settings, DatabaseOperation operation) throws Exception {
            return withLock(settings, null, operation);
        }
    }

    @FunctionalInterface
    interface DatabaseOperation {
        ServiceUpgradeReply execute(Connection connection, String fingerprint) throws Exception;
    }

    @FunctionalInterface
    interface TargetPackageStager {
        DsSchemaPackage.StagedPackage stage(String packageName, String sha256, String installDirName,
                String version, String upgradeId, Logger logger) throws Exception;
    }

    @FunctionalInterface
    interface SchemaScriptRunner {
        ScriptOutcome run(DsSchemaPackage.StagedPackage target, Path configDir, DataSourceSettings settings,
                int timeoutSeconds, BooleanSupplier cancelled, ProcessObserver observer) throws Exception;
    }

    interface ProcessObserver {
        void started(ProcessIdentity process) throws Exception;

        default void observed(Set<ProcessIdentity> processes) throws Exception {
        }

        default void observationFailed() {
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
            url = DsMySqlLockSession.lockSafeJdbcUrl(url);
        }

        @Override
        public String toString() {
            return "DataSourceSettings[<redacted>]";
        }
    }

    static final class ReceiptStore extends DsSchemaReceiptStore {

        ReceiptStore(Path installRoot) {
            super(installRoot);
        }
    }

    record RequestSpec(ServiceUpgradeOperation operation, String upgradeId, int clusterId, int serviceInstanceId,
            String currentInstallDir, String targetInstallDir, String sourceProgramVersion,
            Version sourceSchemaVersion, Version targetVersion, String targetPackage, String packageSha256,
            String expectedFingerprint, boolean schemaMutationDispatched, Version minimumSourceVersion,
            List<VersionRange> blockedSourceRanges, int migrationTimeoutSeconds) {
    }

    private record VersionRange(Version minimumInclusive, Version maximumExclusive, String reason) {
    }

    record Version(int major, int minor, int patch) implements Comparable<Version> {

        static Version parse(String value) throws RequestValidationException {
            try {
                int[] parts = SemanticVersionUtils.parse(value);
                return new Version(parts[0], parts[1], parts[2]);
            } catch (IllegalArgumentException e) {
                throw new RequestValidationException("version is not canonical");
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

    private static final class RequestValidationException extends Exception {

        RequestValidationException(String message) {
            super(message);
        }
    }
}
