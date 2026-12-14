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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Executes DolphinScheduler schema scripts in an isolated session group and cleans up process trees with bounded timeouts. */
final class DsProcessTreeRunner {

    static final long ENV_READ_TIMEOUT_SECONDS = 10L;
    static final long MIGRATION_TIMEOUT_SECONDS = 180L;
    static final long PROCESS_EXIT_TIMEOUT_SECONDS = 5L;
    static final long FORCE_KILL_TIMEOUT_SECONDS = 30L;
    static final long OBSERVATION_POLL_MILLIS = 250L;

    private static final Logger logger = LoggerFactory.getLogger(DsProcessTreeRunner.class);

    private static final Path DEFAULT_PROC_ROOT = Path.of("/proc");

    private static final String READ_DATASOURCE_ENV = "source /etc/profile >/dev/null 2>&1 || true; "
            + "unset SPRING_DATASOURCE_URL SPRING_DATASOURCE_USERNAME SPRING_DATASOURCE_PASSWORD JAVA_HOME; "
            + "source \"$1\" >/dev/null 2>&1 || exit $?; "
            + "printf '%s\\0%s\\0%s\\0%s\\0' \"$SPRING_DATASOURCE_URL\" "
            + "\"$SPRING_DATASOURCE_USERNAME\" \"$SPRING_DATASOURCE_PASSWORD\" \"$JAVA_HOME\"";

    private DsProcessTreeRunner() {
    }

    @FunctionalInterface
    interface GroupScanner {
        void scan(long processGroupId, Set<ProcessHandle> processTree) throws IOException;
    }

    static DsSchemaMigration.DataSourceSettings readEnvironment(Path installDir) throws IOException, InterruptedException {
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
        return new DsSchemaMigration.DataSourceSettings(url, username, password, javaHome);
    }

    static DsSchemaMigration.ScriptOutcome runUpgradeScript(DsSchemaPackage.StagedPackage target, Path configDir,
                                                            DsSchemaMigration.DataSourceSettings settings, BooleanSupplier cancelled,
                                                            DsSchemaMigration.ProcessObserver observer) {
        Process process = null;
        long processGroupId = 0;
        try {
            if (cancelled.getAsBoolean()) {
                return new DsSchemaMigration.ScriptOutcome(false, true, -1);
            }
            Path setsid = setsidPath();
            if (setsid == null || !Files.isDirectory(DEFAULT_PROC_ROOT)) {
                return new DsSchemaMigration.ScriptOutcome(false, true, -1);
            }
            ProcessBuilder builder = new ProcessBuilder(setsid.toString(), "bash", target.upgradeScript().toString());
            builder.directory(target.packageRoot().toFile());
            builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            builder.redirectError(ProcessBuilder.Redirect.DISCARD);
            Map<String, String> environment = schemaScriptEnvironment(settings, configDir);
            builder.environment().clear();
            builder.environment().putAll(environment);
            process = builder.start();
            processGroupId = process.pid();
            long start = process.toHandle().info().startInstant().map(Instant::toEpochMilli).orElse(0L);
            observer.started(new DsSchemaMigration.ProcessIdentity(process.pid(), start));
            return watchUpgradeProcess(process, processGroupId, cancelled, observer,
                    (pgid, tree) -> collectProcessGroupMembers(DEFAULT_PROC_ROOT, pgid, tree));
        } catch (InterruptedException e) {
            boolean exited = true;
            if (process != null) {
                exited = terminateProcessTree(process, processGroupId, new HashSet<>(), observer);
            }
            Thread.currentThread().interrupt();
            return new DsSchemaMigration.ScriptOutcome(process != null, exited, -1);
        } catch (Exception e) {
            boolean exited = true;
            if (process != null) {
                exited = terminateProcessTree(process, processGroupId, new HashSet<>(), observer);
            }
            return new DsSchemaMigration.ScriptOutcome(process != null, exited, -1);
        }
    }

    /** Production observation loop. A /proc or receipt failure must not be handled by killing the script. */
    static DsSchemaMigration.ScriptOutcome watchUpgradeProcess(Process process, long processGroupId,
                                                               BooleanSupplier cancelled, DsSchemaMigration.ProcessObserver observer,
                                                               GroupScanner groupScanner) {
        Set<ProcessHandle> processTree = new HashSet<>();
        ProcessHandle handle = process.toHandle();
        processTree.add(handle);
        long start = handle.info().startInstant().map(Instant::toEpochMilli).orElse(0L);
        Set<DsSchemaMigration.ProcessIdentity> recorded = new HashSet<>();
        recorded.add(new DsSchemaMigration.ProcessIdentity(process.pid(), start));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(MIGRATION_TIMEOUT_SECONDS);
        try {
            while (System.nanoTime() < deadline) {
                DsMySqlLockSession.pulseKeepalive();
                observeRunningProcessTree(groupScanner, handle, processGroupId, processTree, recorded, observer);
                if (!anyAlive(handle, processTree)) {
                    return new DsSchemaMigration.ScriptOutcome(true, true, process.exitValue());
                }
                if (cancelled.getAsBoolean()) {
                    boolean exited = terminateProcessTree(process, processGroupId, processTree, observer);
                    return new DsSchemaMigration.ScriptOutcome(true, exited, -1);
                }
                if (handle.isAlive()) {
                    process.waitFor(OBSERVATION_POLL_MILLIS, TimeUnit.MILLISECONDS);
                } else {
                    Thread.sleep(OBSERVATION_POLL_MILLIS);
                }
            }
            boolean exited = terminateProcessTree(process, processGroupId, processTree, observer);
            return new DsSchemaMigration.ScriptOutcome(true, exited, -1);
        } catch (InterruptedException e) {
            boolean exited = terminateProcessTree(process, processGroupId, processTree, observer);
            Thread.currentThread().interrupt();
            return new DsSchemaMigration.ScriptOutcome(true, exited, -1);
        } catch (Exception e) {
            boolean exited = terminateProcessTree(process, processGroupId, processTree, observer);
            return new DsSchemaMigration.ScriptOutcome(true, exited, -1);
        }
    }

    static boolean isRecordedProcessAlive(DsSchemaReceiptStore.Receipt receipt) {
        Set<DsSchemaMigration.ProcessIdentity> processes = receipt.processes();
        if (processes.isEmpty() && receipt.scriptStarted()) {
            return true;
        }
        for (DsSchemaMigration.ProcessIdentity process : processes) {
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
            if (!Files.isDirectory(DEFAULT_PROC_ROOT)) {
                return "Linux".equalsIgnoreCase(System.getProperty("os.name"));
            }
            try {
                return recordedProcessGroupStillAlive(processGroupMembers(DEFAULT_PROC_ROOT, receipt.pid()), receipt);
            } catch (IOException e) {
                return true;
            }
        }
        return false;
    }

    static DsSchemaReceiptStore.Receipt awaitRecordedProcesses(DsSchemaReceiptStore receiptStore,
                                                               DsSchemaReceiptStore.Receipt receipt) {
        DsSchemaReceiptStore.Receipt current = receipt;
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

    static Map<String, String> isolatedScriptEnvironment(Map<String, String> inherited) {
        Map<String, String> environment = new HashMap<>();
        environment.put("PATH", "/usr/bin:/bin");
        return environment;
    }

    static Map<String, String> schemaScriptEnvironment(DsSchemaMigration.DataSourceSettings settings, Path configDir) {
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
        return terminateProcessTree(process, 0L, new HashSet<>(), processIdentity -> {
        });
    }

    private static boolean terminateProcessTree(Process process, long processGroupId,
                                                Set<ProcessHandle> descendants, DsSchemaMigration.ProcessObserver observer) {
        return terminateProcessTree(process, processGroupId, descendants, observer,
                (pgid, tree) -> collectProcessGroupMembers(DEFAULT_PROC_ROOT, pgid, tree),
                TimeUnit.SECONDS.toMillis(2), TimeUnit.SECONDS.toMillis(FORCE_KILL_TIMEOUT_SECONDS));
    }

    static boolean terminateProcessTree(Process process, long processGroupId,
                                        Set<ProcessHandle> descendants, DsSchemaMigration.ProcessObserver observer,
                                        GroupScanner groupScanner, long gracefulMillis, long forceMillis) {
        ProcessHandle root = process.toHandle();
        collectDescendants(root, descendants);
        collectProcessGroupMembersIfAvailable(groupScanner, processGroupId, descendants);
        descendants.forEach(ProcessHandle::destroy);
        root.destroy();
        long gracefulDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(gracefulMillis);
        while (System.nanoTime() < gracefulDeadline) {
            collectDescendants(root, descendants);
            boolean groupScanComplete = collectProcessGroupMembersIfAvailable(groupScanner, processGroupId, descendants);
            if (groupScanComplete && !anyAlive(root, descendants)) {
                return true;
            }
            notifyProcessTree(observer, descendants);
            sleepQuietly(100L);
        }
        collectDescendants(root, descendants);
        collectProcessGroupMembersIfAvailable(groupScanner, processGroupId, descendants);
        descendants.forEach(handle -> {
            if (handle.isAlive()) {
                handle.destroyForcibly();
            }
        });
        if (root.isAlive()) {
            root.destroyForcibly();
        }
        long forceDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(forceMillis);
        while (System.nanoTime() < forceDeadline) {
            collectDescendants(root, descendants);
            boolean groupScanComplete = collectProcessGroupMembersIfAvailable(groupScanner, processGroupId, descendants);
            if (groupScanComplete && !anyAlive(root, descendants)) {
                return true;
            }
            notifyProcessTree(observer, descendants);
            descendants.forEach(handle -> {
                if (handle.isAlive()) {
                    handle.destroyForcibly();
                }
            });
            if (root.isAlive()) {
                root.destroyForcibly();
            }
            sleepQuietly(Math.min(250L, Math.max(25L, forceMillis / 4)));
        }
        return false;
    }

    static void observeRunningProcessTree(GroupScanner groupScanner, ProcessHandle handle, long processGroupId,
                                          Set<ProcessHandle> processTree, Set<DsSchemaMigration.ProcessIdentity> recorded,
                                          DsSchemaMigration.ProcessObserver observer) throws InterruptedException {
        try {
            groupScanner.scan(processGroupId, processTree);
            collectDescendants(handle, processTree);
            publishNewProcessIdentities(recorded, processIdentities(processTree), observer);
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            logger.warn("DolphinScheduler schema process observation failed ({})", e.getClass().getSimpleName());
            try {
                observer.observationFailed();
            } catch (RuntimeException failure) {
                logger.warn("DolphinScheduler schema observation failure hook failed ({})",
                        failure.getClass().getSimpleName());
            }
        }
    }

    static void publishNewProcessIdentities(Set<DsSchemaMigration.ProcessIdentity> recorded,
                                            Set<DsSchemaMigration.ProcessIdentity> current,
                                            DsSchemaMigration.ProcessObserver observer) throws InterruptedException {
        boolean unseen = false;
        for (DsSchemaMigration.ProcessIdentity identity : current) {
            if (!recorded.contains(identity)) {
                unseen = true;
                break;
            }
        }
        if (!unseen) {
            return;
        }
        try {
            observer.observed(current);
            recorded.addAll(current);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        } catch (Exception e) {
            logger.warn("DolphinScheduler schema process observation failed ({})", e.getClass().getSimpleName());
            observer.observationFailed();
        }
    }

    static boolean recordedProcessGroupStillAlive(Set<DsSchemaMigration.ProcessIdentity> members,
                                                  DsSchemaReceiptStore.Receipt receipt) {
        for (DsSchemaMigration.ProcessIdentity member : members) {
            if (member.pid() == receipt.pid()
                    && receipt.processStartEpochMillis() > 0
                    && member.startEpochMillis() > 0
                    && member.startEpochMillis() != receipt.processStartEpochMillis()) {
                return false;
            }
        }
        for (DsSchemaMigration.ProcessIdentity member : members) {
            Long expectedStart = registeredStart(member, receipt);
            if (expectedStart != null) {
                if (expectedStart <= 0 || member.startEpochMillis() <= 0
                        || member.startEpochMillis() == expectedStart) {
                    return true;
                }
                continue;
            }
            long groupStart = receipt.processStartEpochMillis();
            if (groupStart <= 0 || member.startEpochMillis() <= 0 || member.startEpochMillis() >= groupStart) {
                return true;
            }
        }
        return false;
    }

    private static Long registeredStart(DsSchemaMigration.ProcessIdentity member, DsSchemaReceiptStore.Receipt receipt) {
        for (DsSchemaMigration.ProcessIdentity recorded : receipt.processes()) {
            if (recorded.pid() == member.pid()) {
                return recorded.startEpochMillis();
            }
        }
        if (member.pid() == receipt.pid()) {
            return receipt.processStartEpochMillis();
        }
        return null;
    }

    static Set<DsSchemaMigration.ProcessIdentity> processGroupMembers(Path procRoot, long processGroupId) throws IOException {
        Set<DsSchemaMigration.ProcessIdentity> members = new HashSet<>();
        if (processGroupId <= 0) {
            return members;
        }
        Path self = procRoot.resolve("self");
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
                        members.add(new DsSchemaMigration.ProcessIdentity(pid, start));
                    });
                } catch (NoSuchFileException e) {
                    // Process exited while /proc was being enumerated.
                } catch (AccessDeniedException e) {
                    try {
                        if (Files.exists(self) && Files.getOwner(processDirectory).equals(Files.getOwner(self))) {
                            throw e;
                        }
                    } catch (NoSuchFileException ignored) {
                        // The process exited between the access check and the owner lookup.
                    }
                    // Unrelated restricted processes owned by another user do not block enumeration.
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

    private static void collectProcessGroupMembers(Path procRoot, long processGroupId, Set<ProcessHandle> processTree) throws IOException {
        for (DsSchemaMigration.ProcessIdentity member : processGroupMembers(procRoot, processGroupId)) {
            ProcessHandle.of(member.pid()).filter(ProcessHandle::isAlive).ifPresent(processTree::add);
        }
    }

    private static boolean collectProcessGroupMembersIfAvailable(GroupScanner scanner, long processGroupId,
                                                                 Set<ProcessHandle> processTree) {
        try {
            scanner.scan(processGroupId, processTree);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static void notifyProcessTree(DsSchemaMigration.ProcessObserver observer, Set<ProcessHandle> processTree) {
        try {
            observer.observed(processIdentities(processTree));
        } catch (Exception e) {
            // Process termination remains mandatory even if a receipt update fails.
        }
    }

    private static Set<DsSchemaMigration.ProcessIdentity> processIdentities(Set<ProcessHandle> processTree) {
        Set<DsSchemaMigration.ProcessIdentity> identities = new HashSet<>();
        processTree.stream().filter(ProcessHandle::isAlive).forEach(handle -> {
            long startEpochMillis = handle.info().startInstant().map(Instant::toEpochMilli).orElse(0L);
            identities.add(new DsSchemaMigration.ProcessIdentity(handle.pid(), startEpochMillis));
        });
        return Set.copyOf(identities);
    }

    private static void collectDescendants(ProcessHandle root, Set<ProcessHandle> descendants) {
        root.descendants().forEach(descendants::add);
    }

    private static boolean anyAlive(ProcessHandle root, Set<ProcessHandle> descendants) {
        return root.isAlive() || descendants.stream().anyMatch(ProcessHandle::isAlive);
    }

    private static Path setsidPath() {
        for (Path candidate : List.of(Path.of("/usr/bin/setsid"), Path.of("/bin/setsid"))) {
            if (Files.isExecutable(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            // The caller must finish cleanup before propagating interruption.
        }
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
}
