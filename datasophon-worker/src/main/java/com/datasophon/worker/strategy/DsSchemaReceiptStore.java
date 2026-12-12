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

import com.datasophon.common.utils.Sha256Utils;
import com.datasophon.grpc.api.ServiceUpgradeOperation;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;

/** Durable disk-backed receipt store and pending guard files for DS schema migrations. */
class DsSchemaReceiptStore {

    static final String RECEIPT_DIRECTORY = ".ds-schema-upgrades";

    private final Path receiptRoot;

    DsSchemaReceiptStore(Path installRoot) {
        this.receiptRoot = installRoot.toAbsolutePath().normalize().resolve(RECEIPT_DIRECTORY);
    }

    void reserve(String fingerprint, String identity) throws IOException {
        ensureReceiptDirectory();
        Files.writeString(pendingPath(fingerprint), identity, StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE, StandardOpenOption.SYNC);
        forceReceiptDirectory();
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
        forceReceiptDirectory();
    }

    private Path pendingPath(String fingerprint) throws IOException {
        if (!Sha256Utils.isValidHex(fingerprint)) {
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
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            properties.store(bytes, "DolphinScheduler schema operation receipt; contains no credentials");
            try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes.toByteArray());
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                try {
                    channel.force(true);
                } catch (UnsupportedOperationException ignored) {
                    // 个别文件系统不能对普通文件做 fsync。
                }
            }
            try {
                Files.move(temp, receiptPath(receipt.upgradeId()), StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, receiptPath(receipt.upgradeId()), StandardCopyOption.REPLACE_EXISTING);
            }
            forceReceiptDirectory();
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private void forceReceiptDirectory() throws IOException {
        try {
            DsCommandExecutionJournal.forceDirectory(receiptRoot);
        } catch (UnsupportedOperationException ignored) {
            // 非 POSIX 文件系统无法对目录做 fsync。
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
        String name = Sha256Utils.sha256Hex(upgradeId.getBytes(StandardCharsets.UTF_8));
        return receiptRoot.resolve(name + ".properties");
    }

    record Receipt(String upgradeId, int clusterId, int serviceInstanceId, String operation,
            String fingerprint, String sourceProgramVersion, String sourceVersion, String targetVersion,
            String targetPackage, String packageSha256, String state, boolean scriptStarted, boolean processExited,
            long pid, long processStartEpochMillis, Set<DsSchemaMigration.ProcessIdentity> processes, String schemaVersion) {

        static Receipt inProgress(DsSchemaMigration.RequestSpec spec, String fingerprint) {
            return new Receipt(spec.upgradeId(), spec.clusterId(), spec.serviceInstanceId(), spec.operation().name(),
                    fingerprint, spec.sourceProgramVersion(),
                    spec.sourceSchemaVersion() == null ? "" : spec.sourceSchemaVersion().toString(),
                    spec.targetVersion().toString(), spec.targetPackage(), spec.packageSha256(), "IN_PROGRESS", false,
                    false, 0, 0, Set.of(), "");
        }

        boolean matches(DsSchemaMigration.RequestSpec spec) {
            return clusterId == spec.clusterId() && serviceInstanceId == spec.serviceInstanceId()
                    && operation.equals(spec.operation().name())
                    && sourceProgramVersion.equals(spec.sourceProgramVersion())
                    && sourceVersion.equals(spec.sourceSchemaVersion() == null ? "" : spec.sourceSchemaVersion().toString())
                    && targetVersion.equals(spec.targetVersion().toString())
                    && targetPackage.equals(spec.targetPackage()) && packageSha256.equals(spec.packageSha256())
                    && (spec.expectedFingerprint().isEmpty() || fingerprint.equals(spec.expectedFingerprint()));
        }

        boolean matchesQuiescence(DsSchemaMigration.RequestSpec spec) {
            return upgradeId.equals(spec.upgradeId()) && clusterId == spec.clusterId()
                    && serviceInstanceId == spec.serviceInstanceId()
                    && operation.equals(ServiceUpgradeOperation.MIGRATE_SCHEMA.name())
                    && sourceProgramVersion.equals(spec.sourceProgramVersion())
                    && packageSha256.equals(spec.packageSha256())
                    && fingerprint.equalsIgnoreCase(spec.expectedFingerprint());
        }

        Receipt withProcess(long processId, long startEpochMillis) {
            Set<DsSchemaMigration.ProcessIdentity> recorded = new HashSet<>(processes);
            recorded.add(new DsSchemaMigration.ProcessIdentity(processId, startEpochMillis));
            return new Receipt(upgradeId, clusterId, serviceInstanceId, operation, fingerprint, sourceProgramVersion,
                    sourceVersion, targetVersion, targetPackage, packageSha256, "IN_PROGRESS", true, false,
                    processId, startEpochMillis, Set.copyOf(recorded), schemaVersion);
        }

        Receipt withProcessTree(Set<DsSchemaMigration.ProcessIdentity> observed) {
            Set<DsSchemaMigration.ProcessIdentity> recorded = new HashSet<>(processes);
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
                    .map(DsSchemaMigration.ProcessIdentity::serialized)
                    .sorted()
                    .reduce((left, right) -> left + "," + right)
                    .orElse(""));
            properties.setProperty("schemaVersion", schemaVersion);
            return properties;
        }

        static Receipt from(Properties properties) throws IOException {
            try {
                long pid = Long.parseLong(properties.getProperty("pid"));
                long startEpochMillis = Long.parseLong(properties.getProperty("processStartEpochMillis"));
                Set<DsSchemaMigration.ProcessIdentity> processes = parseProcessIdentities(properties.getProperty("processes", ""));
                if (processes.isEmpty() && pid > 0) {
                    processes = Set.of(new DsSchemaMigration.ProcessIdentity(pid, startEpochMillis));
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

        private static Set<DsSchemaMigration.ProcessIdentity> parseProcessIdentities(String value) throws IOException {
            Set<DsSchemaMigration.ProcessIdentity> processes = new HashSet<>();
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
                    processes.add(new DsSchemaMigration.ProcessIdentity(Long.parseLong(fields[0]), Long.parseLong(fields[1])));
                } catch (NumberFormatException e) {
                    throw new IOException("DolphinScheduler schema process receipt is invalid", e);
                }
            }
            return processes;
        }
    }
}
