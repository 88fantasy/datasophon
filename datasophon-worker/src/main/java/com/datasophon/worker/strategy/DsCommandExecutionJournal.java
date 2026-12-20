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

import com.datasophon.common.model.DsCommandIdentity;
import com.datasophon.grpc.api.ServiceNodeKind;
import com.datasophon.grpc.api.ServiceRecoveryStage;
import com.datasophon.grpc.api.ServiceUpgradeRequest;

import java.io.Closeable;
import java.io.IOException;
import java.io.StringWriter;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;

import cn.hutool.crypto.SecureUtil;

/** Durable revocation of RPC chains; it does not prove that daemon or migration processes have stopped. */
public final class DsCommandExecutionJournal {
    public static final class RejectedException extends IOException {
        public RejectedException(String message) {
            super(message);
        }
    }

    private static final ConcurrentHashMap<Path, ReentrantLock> CONTROL_LOCKS = new ConcurrentHashMap<>();
    private static final Set<Path> HELD_EXECUTIONS = ConcurrentHashMap.newKeySet();

    private final Path root;

    public DsCommandExecutionJournal(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    /** Register support durably before the Manager dispatches any mutation for this command. */
    public void open(DsCommandIdentity identity) throws Exception {
        Path directory = directory(identity);
        withControlLock(directory, () -> {
            bind(directory, identity);
            rejectRevoked(directory);
            if (Files.exists(directory.resolve("recovery-grant.properties"), LinkOption.NOFOLLOW_LINKS)) {
                throw new RejectedException("Command directory is reserved for recovery");
            }
            if (Files.exists(directory.resolve("active"), LinkOption.NOFOLLOW_LINKS)) {
                throw new RejectedException("DS command has prior active execution evidence");
            }
            Path enrolled = directory.resolve("enrolled");
            if (!Files.exists(enrolled, LinkOption.NOFOLLOW_LINKS)) {
                writeNew(enrolled, binding(identity));
            }
            if (!enrolled(directory, identity)) {
                throw new RejectedException("Invalid DS command enrollment");
            }
            return null;
        });
    }

    public <T> T execute(DsCommandIdentity identity, Callable<T> action, Predicate<T> exitConfirmed) throws Exception {
        Path directory = directory(identity);
        try (var lock = tryExecutionLock(directory)) {
            if (lock == null) {
                throw new IOException("DS command RPC chain is busy");
            }
            withControlLock(directory, () -> {
                bind(directory, identity);
                rejectRevoked(directory);
                if (Files.exists(directory.resolve("recovery-grant.properties"), LinkOption.NOFOLLOW_LINKS) || !enrolled(directory, identity)) {
                    throw new RejectedException("DS command requires ordinary durable enrollment before execution");
                }
                if (Files.exists(directory.resolve("active"), LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("DS command has uncertain prior execution evidence");
                }
                writeNew(directory.resolve("active"), binding(identity));
                return null;
            });
            T result = action.call();
            // Retain evidence when an external child may still be alive.
            if (exitConfirmed.test(result)) {
                withControlLock(directory, () -> {
                    bind(directory, identity);
                    Files.deleteIfExists(directory.resolve("active"));
                    forceDirectory(directory);
                    return null;
                });
            }
            return result;
        }
    }

    /** Revoke first, then test whether every admitted chain has a confirmed exit. */
    public boolean revokeAndVerify(DsCommandIdentity identity) throws Exception {
        Path directory = directory(identity);
        return withControlLock(directory, () -> {
            bind(directory, identity);
            Path revoked = directory.resolve("revoked");
            if (!Files.exists(revoked, LinkOption.NOFOLLOW_LINKS)) {
                writeNew(revoked, binding(identity));
            }
            if (Files.isSymbolicLink(revoked) || !Files.readString(revoked).equals(binding(identity))) {
                throw new IOException("Invalid DS command revocation identity");
            }
            try (var lock = tryExecutionLock(directory)) {
                return enrolled(directory, identity) && lock != null
                        && !Files.exists(directory.resolve("active"), LinkOption.NOFOLLOW_LINKS);
            }
        });
    }

    public record RecoveryGrantSpec(String originalCommandId, String operatorStopCommandId, String serviceName,
                                    String targetPackageSha256, ServiceNodeKind nodeKind, String currentInstallDir,
                                    String targetInstallDir, String stableLink, List<String> pinnedSourceRoles,
                                    List<String> pinnedTargetRoles, String nodePlanDigest) {
        public RecoveryGrantSpec {
            pinnedSourceRoles = sortedRoles(pinnedSourceRoles);
            pinnedTargetRoles = sortedRoles(pinnedTargetRoles);
            if (originalCommandId == null || !originalCommandId.matches("[A-Za-z0-9_-]{1,128}")
                    || operatorStopCommandId == null || (!operatorStopCommandId.isEmpty() && !operatorStopCommandId.matches("[A-Za-z0-9_-]{1,128}"))
                    || serviceName == null || !serviceName.matches("[A-Za-z0-9_-]{1,64}")
                    || targetPackageSha256 == null || !targetPackageSha256.matches("[a-fA-F0-9]{64}")
                    || nodePlanDigest == null || !nodePlanDigest.matches("[a-fA-F0-9]{64}")
                    || (nodeKind != ServiceNodeKind.EXISTING && nodeKind != ServiceNodeKind.ADDED)
                    || !component(targetInstallDir) || !component(stableLink)
                    || (nodeKind == ServiceNodeKind.EXISTING && !component(currentInstallDir))
                    || (nodeKind == ServiceNodeKind.ADDED && (!"".equals(currentInstallDir) || !pinnedSourceRoles.isEmpty()))
                    || targetInstallDir.equals(stableLink) || targetInstallDir.equals(currentInstallDir)) {
                throw new IllegalArgumentException("Invalid recovery scope");
            }
        }

        public static RecoveryGrantSpec from(ServiceUpgradeRequest request) {
            return new RecoveryGrantSpec(request.getOriginalCommandId(), request.getOperatorStopCommandId(), request.getServiceName(),
                    request.getTargetPackageSha256(), request.getNodeKind(), request.getCurrentInstallDir(),
                    request.getTargetInstallDir(), request.getStableLink(), request.getPinnedSourceRolesList(),
                    request.getPinnedTargetRolesList(), request.getNodePlanDigest());
        }

        private static boolean component(String name) {
            return name != null && name.matches("[A-Za-z0-9_][A-Za-z0-9._-]{0,254}") && !name.equals(".") && !name.equals("..");
        }

        private static List<String> sortedRoles(List<String> roles) {
            if (roles == null || roles.stream().anyMatch(role -> role == null || !role.matches("[A-Za-z0-9_-]{1,128}"))
                    || new TreeSet<>(roles).size() != roles.size()) {
                throw new IllegalArgumentException("Invalid pinned recovery roles");
            }
            return List.copyOf(new TreeSet<>(roles));
        }
    }

    public record RecoveryGrant(DsCommandIdentity identity, RecoveryGrantSpec spec, ServiceRecoveryStage stage) {
    }

    @FunctionalInterface
    public interface RecoveryPermissionCheck {
        void verify(RecoveryGrant grant) throws Exception;
    }

    public boolean isRecoveryIdentity(DsCommandIdentity identity) throws IOException {
        return identity != null && Files.exists(directory(identity).resolve("recovery-grant.properties"), LinkOption.NOFOLLOW_LINKS);
    }

    public RecoveryGrant recoveryGrant(DsCommandIdentity identity) throws Exception {
        Path directory = directory(identity);
        return withControlLock(directory, () -> {
            bind(directory, identity);
            rejectRevoked(directory);
            return readGrant(directory, identity);
        });
    }

    public boolean hasAnyJournalForUpgrade(String upgradeId) throws IOException {
        if (upgradeId == null || upgradeId.isBlank() || !Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Invalid command journal root");
        }
        try (var directories = Files.list(root)) {
            for (Path directory : directories.toList()) {
                Path identity = directory.resolve("identity");
                if (Files.isSymbolicLink(directory) || Files.isSymbolicLink(identity)) {
                    throw new IOException("Invalid command journal path");
                }
                if (Files.isRegularFile(identity, LinkOption.NOFOLLOW_LINKS)) {
                    String[] fields = Files.readString(identity).split("\n", -1);
                    if (fields.length != 4) {
                        throw new IOException("Incomplete command journal identity");
                    }
                    if (upgradeId.equals(fields[3])) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    public RecoveryGrant openRecovery(DsCommandIdentity identity, RecoveryGrantSpec spec) throws Exception {
        verifyOriginals(identity, spec);
        Path directory = directory(identity);
        return withControlLock(directory, () -> {
            bind(directory, identity);
            rejectRevoked(directory);
            if (Files.exists(directory.resolve("enrolled"), LinkOption.NOFOLLOW_LINKS)) {
                throw new RejectedException("Ordinary command cannot become a recovery command");
            }
            if (Files.exists(directory.resolve("recovery-grant.properties"), LinkOption.NOFOLLOW_LINKS)) {
                return requireGrant(directory, identity, spec);
            }
            RecoveryGrant grant = new RecoveryGrant(identity, spec, ServiceRecoveryStage.RECOVERY_STOP);
            writeGrant(directory, grant);
            return grant;
        });
    }

    public RecoveryGrant advanceRecovery(DsCommandIdentity identity, RecoveryGrantSpec spec, ServiceRecoveryStage stage) throws Exception {
        if (stage != ServiceRecoveryStage.RECOVERY_RESTORE_AND_START) {
            throw new RejectedException("Invalid recovery stage transition");
        }
        verifyOriginals(identity, spec);
        Path directory = directory(identity);
        return withControlLock(directory, () -> {
            bind(directory, identity);
            rejectRevoked(directory);
            RecoveryGrant grant = requireGrant(directory, identity, spec);
            try (var lock = tryExecutionLock(directory)) {
                if (lock == null || Files.exists(directory.resolve("active"), LinkOption.NOFOLLOW_LINKS)) {
                    throw new RejectedException("Recovery RPC-chain exit is unproven");
                }
                if (grant.stage() == ServiceRecoveryStage.RECOVERY_STOP) {
                    grant = new RecoveryGrant(identity, spec, stage);
                    writeGrant(directory, grant);
                }
                return grant;
            }
        });
    }

    public boolean closeRecovery(DsCommandIdentity identity, String originalCommandId) throws Exception {
        Path directory = directory(identity);
        return withControlLock(directory, () -> {
            bind(directory, identity);
            RecoveryGrant grant = readGrant(directory, identity);
            if (!grant.spec().originalCommandId().equals(originalCommandId)) {
                throw new RejectedException("Recovery original command mismatch");
            }
            Path revoked = directory.resolve("revoked");
            if (!Files.exists(revoked, LinkOption.NOFOLLOW_LINKS)) {
                writeAtomically(revoked, binding(identity));
            }
            if (!Files.isRegularFile(revoked, LinkOption.NOFOLLOW_LINKS) || !Files.readString(revoked).equals(binding(identity))) {
                throw new RejectedException("Invalid recovery revocation");
            }
            try (var lock = tryExecutionLock(directory)) {
                return lock != null && !Files.exists(directory.resolve("active"), LinkOption.NOFOLLOW_LINKS);
            }
        });
    }

    public <T> T executeRecovery(DsCommandIdentity identity, RecoveryPermissionCheck check, Callable<T> action,
                                 Predicate<T> exitConfirmed) throws Exception {
        Path directory = directory(identity);
        try (var lock = tryExecutionLock(directory)) {
            if (lock == null) {
                throw new RejectedException("Recovery RPC chain is busy");
            }
            withControlLock(directory, () -> {
                bind(directory, identity);
                rejectRevoked(directory);
                check.verify(readGrant(directory, identity));
                if (Files.exists(directory.resolve("active"), LinkOption.NOFOLLOW_LINKS)) {
                    throw new RejectedException("Recovery RPC-chain exit is unproven");
                }
                writeNew(directory.resolve("active"), binding(identity));
                return null;
            });
            T result = action.call();
            if (exitConfirmed.test(result)) {
                withControlLock(directory, () -> {
                    bind(directory, identity);
                    Files.deleteIfExists(directory.resolve("active"));
                    forceDirectory(directory);
                    return null;
                });
            }
            return result;
        }
    }

    private void verifyOriginals(DsCommandIdentity identity, RecoveryGrantSpec spec) throws Exception {
        if (identity.commandId().equals(spec.originalCommandId()) || identity.commandId().equals(spec.operatorStopCommandId())) {
            throw new RejectedException("Recovery identity must be independent");
        }
        if (!revokeAndVerify(new DsCommandIdentity(identity.clusterId(), identity.serviceInstanceId(), identity.upgradeId(), spec.originalCommandId()))
                || (!spec.operatorStopCommandId().isEmpty()
                        && !revokeAndVerify(new DsCommandIdentity(identity.clusterId(), identity.serviceInstanceId(), identity.upgradeId(), spec.operatorStopCommandId())))) {
            throw new RejectedException("Original command is not durably revoked and quiescent");
        }
    }

    private RecoveryGrant requireGrant(Path directory, DsCommandIdentity identity, RecoveryGrantSpec spec) throws IOException {
        RecoveryGrant grant = readGrant(directory, identity);
        if (!grant.spec().equals(spec)) {
            throw new RejectedException("Recovery scope mismatch");
        }
        return grant;
    }

    private RecoveryGrant readGrant(Path directory, DsCommandIdentity identity) throws IOException {
        Path path = directory.resolve("recovery-grant.properties");
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.exists(directory.resolve("enrolled"), LinkOption.NOFOLLOW_LINKS)) {
            throw new RejectedException("Missing or invalid recovery grant");
        }
        Properties properties = new Properties();
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            properties.load(input);
        }
        try {
            DsCommandIdentity stored = new DsCommandIdentity(Integer.parseInt(properties.getProperty("clusterId")),
                    Integer.parseInt(properties.getProperty("serviceInstanceId")), properties.getProperty("upgradeId"), properties.getProperty("commandId"));
            if (!identity.equals(stored)) {
                throw new IllegalArgumentException("identity mismatch");
            }
            RecoveryGrantSpec spec = new RecoveryGrantSpec(properties.getProperty("originalCommandId"), properties.getProperty("operatorStopCommandId"),
                    properties.getProperty("serviceName"), properties.getProperty("targetPackageSha256"), ServiceNodeKind.valueOf(properties.getProperty("nodeKind")),
                    properties.getProperty("currentInstallDir"), properties.getProperty("targetInstallDir"), properties.getProperty("stableLink"),
                    roles(properties.getProperty("pinnedSourceRoles")), roles(properties.getProperty("pinnedTargetRoles")), properties.getProperty("nodePlanDigest"));
            ServiceRecoveryStage stage = ServiceRecoveryStage.valueOf(properties.getProperty("stage"));
            if (stage != ServiceRecoveryStage.RECOVERY_STOP && stage != ServiceRecoveryStage.RECOVERY_RESTORE_AND_START) {
                throw new IllegalArgumentException("stage mismatch");
            }
            return new RecoveryGrant(stored, spec, stage);
        } catch (RuntimeException e) {
            throw new RejectedException("Invalid persisted recovery grant");
        }
    }

    private static List<String> roles(String value) {
        return value.isEmpty() ? List.of() : List.of(value.split(",", -1));
    }

    private static void writeGrant(Path directory, RecoveryGrant grant) throws IOException {
        Properties p = new Properties();
        p.setProperty("clusterId", Integer.toString(grant.identity().clusterId()));
        p.setProperty("serviceInstanceId", Integer.toString(grant.identity().serviceInstanceId()));
        p.setProperty("upgradeId", grant.identity().upgradeId());
        p.setProperty("commandId", grant.identity().commandId());
        RecoveryGrantSpec s = grant.spec();
        p.setProperty("originalCommandId", s.originalCommandId());
        p.setProperty("operatorStopCommandId", s.operatorStopCommandId());
        p.setProperty("serviceName", s.serviceName());
        p.setProperty("targetPackageSha256", s.targetPackageSha256());
        p.setProperty("nodeKind", s.nodeKind().name());
        p.setProperty("currentInstallDir", s.currentInstallDir());
        p.setProperty("targetInstallDir", s.targetInstallDir());
        p.setProperty("stableLink", s.stableLink());
        p.setProperty("pinnedSourceRoles", String.join(",", s.pinnedSourceRoles()));
        p.setProperty("pinnedTargetRoles", String.join(",", s.pinnedTargetRoles()));
        p.setProperty("nodePlanDigest", s.nodePlanDigest());
        p.setProperty("stage", grant.stage().name());
        StringWriter writer = new StringWriter();
        p.store(writer, "Recovery command scope");
        writeAtomically(directory.resolve("recovery-grant.properties"), writer.toString());
    }

    private static void writeAtomically(Path target, String value) throws IOException {
        Path directory = target.getParent();
        Path temporary = directory.resolve("recovery-" + java.util.UUID.randomUUID() + ".tmp");
        try {
            writeNew(temporary, value);
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            forceDirectory(directory);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static void rejectRevoked(Path directory) throws RejectedException {
        if (Files.exists(directory.resolve("revoked"), LinkOption.NOFOLLOW_LINKS)) {
            throw new RejectedException("DS command has been revoked");
        }
    }

    private static boolean enrolled(Path directory, DsCommandIdentity identity) throws IOException {
        Path enrolled = directory.resolve("enrolled");
        return Files.isRegularFile(enrolled, LinkOption.NOFOLLOW_LINKS)
                && Files.readString(enrolled).equals(binding(identity));
    }

    private static String scope(DsCommandIdentity identity) {
        return identity.clusterId() + "\n" + identity.serviceInstanceId() + "\n" + identity.commandId();
    }

    private static String binding(DsCommandIdentity identity) {
        return scope(identity) + "\n" + identity.upgradeId();
    }

    private Path directory(DsCommandIdentity identity) throws IOException {
        Files.createDirectories(root);
        forceDirectory(root.getParent());
        if (Files.isSymbolicLink(root)) {
            throw new IOException("DS command journal cannot be a symlink");
        }
        Path directory = root.resolve(SecureUtil.sha256(scope(identity)));
        Files.createDirectories(directory);
        forceDirectory(root);
        if (Files.isSymbolicLink(directory)) {
            throw new IOException("DS command journal cannot be a symlink");
        }
        return directory;
    }

    private static void bind(Path directory, DsCommandIdentity identity) throws IOException {
        Path binding = directory.resolve("identity");
        if (!Files.exists(binding, LinkOption.NOFOLLOW_LINKS)) {
            writeNew(binding, binding(identity));
        }
        if (Files.isSymbolicLink(binding) || !Files.readString(binding).equals(binding(identity))) {
            throw new IOException("DS command identity mismatch or incomplete journal");
        }
    }

    private static <T> T withControlLock(Path directory, Callable<T> action) throws Exception {
        Path key = directory.toAbsolutePath().normalize();
        ReentrantLock mutex = CONTROL_LOCKS.computeIfAbsent(key, ignored -> new ReentrantLock());
        boolean locked;
        try {
            locked = mutex.tryLock(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        }
        if (!locked) {
            throw new IOException("DS command journal is busy; retry readback");
        }
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (true) {
                try (FileChannel channel = lockChannel(directory.resolve("control.lock")); FileLock lock = tryLock(channel)) {
                    if (lock != null) {
                        return action.call();
                    }
                }
                if (System.nanoTime() >= deadline) {
                    throw new IOException("DS command journal is busy; retry readback");
                }
                try {
                    Thread.sleep(10L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        } finally {
            mutex.unlock();
        }
    }

    // A second descriptor closed after a failed tryLock can release this JVM's fcntl lock.
    // Reserve before open, even for same-thread probes. Never wait while holding control.lock.
    private static Closeable tryExecutionLock(Path directory) throws IOException {
        Path path = directory.toRealPath().resolve("execution.lock");
        if (!HELD_EXECUTIONS.add(path)) {
            return null;
        }
        boolean acquired = false;
        try {
            FileChannel channel = lockChannel(path);
            try {
                FileLock lock = tryLock(channel);
                if (lock == null) {
                    return null;
                }
                Closeable lease = () -> {
                    try (channel; lock) {
                        // Close before allowing another local open.
                    } finally {
                        HELD_EXECUTIONS.remove(path);
                    }
                };
                acquired = true;
                return lease;
            } finally {
                if (!acquired) {
                    channel.close();
                }
            }
        } finally {
            if (!acquired) {
                HELD_EXECUTIONS.remove(path);
            }
        }
    }

    private static FileChannel lockChannel(Path path) throws IOException {
        return FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
    }

    private static FileLock tryLock(FileChannel channel) throws IOException {
        try {
            return channel.tryLock();
        } catch (OverlappingFileLockException e) {
            return null;
        }
    }

    private static void writeNew(Path path, String value) throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            ByteBuffer bytes = StandardCharsets.UTF_8.encode(value);
            while (bytes.hasRemaining()) {
                channel.write(bytes);
            }
            channel.force(true);
        }
        forceDirectory(path.getParent());
    }

    static void forceDirectory(Path path) throws IOException {
        try (FileChannel directory = FileChannel.open(path, StandardOpenOption.READ)) {
            directory.force(true);
        }
    }
}
