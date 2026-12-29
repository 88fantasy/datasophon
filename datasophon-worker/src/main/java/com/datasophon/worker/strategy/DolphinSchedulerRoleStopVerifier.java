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
import com.datasophon.common.command.ServiceRoleOperateCommand;
import com.datasophon.common.model.RunAs;
import com.datasophon.common.model.ServiceRoleRunner;
import com.datasophon.common.utils.ExecResult;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;

/** Verifies DolphinScheduler role state against its Java process, not just daemon PID files. */
public final class DolphinSchedulerRoleStopVerifier extends AbstractRoleStopVerifier {

    public static final String VERIFIED_STOP = "DS_STOP_VERIFIED";

    public static final String VERIFIED_ABSENT_STOP = "DS_ABSENT_STOP_VERIFIED";

    private static final Pattern ANSI_ESCAPE = Pattern.compile("\\u001B\\[[;\\d]*m");

    private static final int MAX_OUTPUT_BYTES = 64 * 1024;

    private static final String DAEMON = "bin/dolphinscheduler-daemon.sh";

    private static final String CONTROL = "bin/control_ds.sh";

    private static final String UNCONFIRMED_STOP = "daemon reports STOP while a role JVM is alive or its PID file remains";

    private final CommandRunner commandRunner;

    private final ProcessInspector processInspector;

    private final int startAttempts;

    private final Duration retryInterval;

    public DolphinSchedulerRoleStopVerifier() {
        this(Path.of(Constants.INSTALL_PATH), LinuxProcUtils.DEFAULT_PROC_ROOT);
    }

    DolphinSchedulerRoleStopVerifier(Path installRoot, Path procRoot) {
        this(DolphinSchedulerRoleStopVerifier::runCommand, (mainClass, pid) -> inspectLinuxProcesses(procRoot, mainClass, pid),
                installRoot, procRoot, 3, Duration.ofSeconds(5), Duration.ofSeconds(60));
    }

    DolphinSchedulerRoleStopVerifier(CommandRunner commandRunner, ProcessInspector processInspector,
                                     Path installRoot, Path procRoot, int startAttempts, Duration retryInterval, Duration exitTimeout) {
        super(installRoot, procRoot, exitTimeout);
        this.commandRunner = commandRunner;
        this.processInspector = processInspector;
        this.startAttempts = Math.max(1, startAttempts);
        this.retryInterval = retryInterval;
    }

    public static boolean supports(ServiceRoleOperateCommand command) {
        return command != null && "DS".equalsIgnoreCase(command.getServiceName())
                && role(command.getServiceRoleName()) != null;
    }

    public static ExecResult status(ServiceRoleOperateCommand command, Logger logger) {
        return new DolphinSchedulerRoleStopVerifier().statusRole(command, logger);
    }

    /** The retained source no longer owns the stable link. Never invoke its launcher during inspection. */
    public static ExecResult sourceStatus(ServiceRoleOperateCommand command, Logger logger) {
        return new DolphinSchedulerRoleStopVerifier().sourceStatusRole(command, logger);
    }

    ExecResult sourceStatusRole(ServiceRoleOperateCommand command, Logger logger) {
        try {
            Role role = role(command.getServiceRoleName());
            Path root = installRoot.toRealPath();
            Path source = root.resolve(command.getDecompressPackageName()).normalize();
            if (role == null || !source.getParent().equals(root) || Files.isSymbolicLink(source) || !Files.isDirectory(source)) {
                return ExecResult.error("Source process inspection is unavailable");
            }
            ProcessSnapshot snapshot = processInspector.inspect(role.mainClass(), null);
            if (!snapshot.known()) {
                return ExecResult.error("Source process snapshot is uncertain");
            }
            for (RoleProcess process : snapshot.processes()) {
                if (process.workingDirectory().startsWith(source.toRealPath())) {
                    return ExecResult.success("DS_SOURCE_RUNNING_VERIFIED");
                }
            }
            return ExecResult.error(VERIFIED_STOP);
        } catch (Exception e) {
            logger.warn("Source process state could not be verified ({})", e.getClass().getSimpleName());
            return ExecResult.error("Source process state could not be verified");
        }
    }

    public static ExecResult start(ServiceRoleOperateCommand command, Logger logger) {
        return new DolphinSchedulerRoleStopVerifier().startRole(command, logger);
    }

    public static ExecResult restart(ServiceRoleOperateCommand command, Logger logger) {
        return new DolphinSchedulerRoleStopVerifier().restartRole(command, logger);
    }

    public static ExecResult stop(ServiceRoleOperateCommand command, Logger logger) {
        return new DolphinSchedulerRoleStopVerifier().stopRole(command, logger);
    }

    ExecResult statusRole(ServiceRoleOperateCommand command, Logger logger) {
        try {
            ExecResult absentStop = verifiedAbsentStop(command);
            if (absentStop != null) {
                return absentStop;
            }
            RoleContext context = context(command);
            RoleState state = readState(context);
            if (state.status() == RoleStatus.RUNNING) {
                return ExecResult.success(state.output());
            }
            return state.status() == RoleStatus.STOP
                    ? ExecResult.error(VERIFIED_STOP)
                    : ExecResult.error(state.detail());
        } catch (Exception e) {
            logger.warn("DolphinScheduler role status is unconfirmed ({})", e.getClass().getSimpleName());
            return ExecResult.error("DolphinScheduler role status could not be verified");
        }
    }

    ExecResult startRole(ServiceRoleOperateCommand command, Logger logger) {
        try {
            RoleContext context = context(command);
            validateRunner(command.getStartRunner(), "start", context.role().processName(), 600L);
            RoleState before = readState(context);
            if (before.status() == RoleStatus.RUNNING) {
                return ExecResult.success(before.output());
            }
            if (!before.canStart()) {
                return ExecResult.error(before.detail());
            }
            if (!commandRunner.run(command.getStartRunner(), context.installDir(), command.getRunAs()).success()) {
                return ExecResult.error("DolphinScheduler role start command failed or timed out");
            }
            return awaitRunning(context, before, "DolphinScheduler start command completed without a verified running role");
        } catch (Exception e) {
            logger.warn("DolphinScheduler role start could not be verified ({})", e.getClass().getSimpleName());
            return ExecResult.error("DolphinScheduler role start could not be verified");
        }
    }

    ExecResult restartRole(ServiceRoleOperateCommand command, Logger logger) {
        try {
            RoleContext context = context(command);
            validateRunner(command.getRestartRunner(), "restart", context.role().processName(), 600L);
            RoleState before = readState(context);
            if (before.status() != RoleStatus.RUNNING && !before.canStart()) {
                return ExecResult.error(before.detail());
            }
            if (!commandRunner.run(command.getRestartRunner(), context.installDir(), command.getRunAs()).success()) {
                return ExecResult.error("DolphinScheduler role restart command failed or timed out");
            }
            return awaitRunning(context, before, "DolphinScheduler restart completed without a newly verified role process");
        } catch (Exception e) {
            logger.warn("DolphinScheduler role restart could not be verified ({})", e.getClass().getSimpleName());
            return ExecResult.error("DolphinScheduler role restart could not be verified");
        }
    }

    private ExecResult awaitRunning(RoleContext context, RoleState before, String failure) throws Exception {
        Set<ProcessIdentity> previous = before.processes();
        for (int attempt = 0; attempt < startAttempts; attempt++) {
            RoleState after = readState(context);
            if (after.status() == RoleStatus.RUNNING && !after.containsPid(before.stalePid())
                    && Collections.disjoint(previous, after.processes()) && processesExited(previous)) {
                return ExecResult.success(after.output());
            }
            if (attempt + 1 < startAttempts && retryInterval.isPositive()) {
                TimeUnit.NANOSECONDS.sleep(retryInterval.toNanos());
            }
        }
        return ExecResult.error(failure);
    }

    ExecResult stopRole(ServiceRoleOperateCommand command, Logger logger) {
        try {
            Role role = role(command.getServiceRoleName());
            if (role != null && ServiceNodeDeployment.isReservedUpgradeTarget(installRoot, command)
                    && Files.notExists(installRoot.resolve("ds"), LinkOption.NOFOLLOW_LINKS)
                    && Files.notExists(installRoot.resolve(command.getDecompressPackageName()).resolve(DAEMON), LinkOption.NOFOLLOW_LINKS)) {
                ProcessSnapshot snapshot = processInspector.inspect(role.mainClass(), null);
                if (snapshot.known() && snapshot.processes().isEmpty()) {
                    return ExecResult.success(VERIFIED_STOP);
                }
                return ExecResult.error("Reserved target role process exit is unproven");
            }
            RoleContext context = context(command);
            validateRunner(command.getStopRunner(), "stop", context.role().processName(), 600L);
            RoleState before = readState(context);
            if (before.status() == RoleStatus.STOP) {
                return ExecResult.success(VERIFIED_STOP);
            }
            if (before.status() != RoleStatus.RUNNING && before.status() != RoleStatus.STALE_PID) {
                return ExecResult.error(before.detail());
            }
            if (!commandRunner.run(command.getStopRunner(), context.installDir(), command.getRunAs()).success()) {
                return ExecResult.error("DolphinScheduler role stop command failed or timed out");
            }
            return confirmStop(VERIFIED_STOP,
                    "DolphinScheduler role process exit was not confirmed; manual restore is blocked", () -> {
                        RoleState after = readState(context);
                        return after.status() == RoleStatus.STOP && pidFileIsAbsent(context.pidFile())
                                && processesExited(before.processes());
                    });
        } catch (Exception e) {
            logger.warn("DolphinScheduler stop could not be verified ({})", e.getClass().getSimpleName());
            return ExecResult.error("DolphinScheduler role stop could not be verified; manual restore is blocked");
        }
    }

    static RoleStatus parseStatus(String output, String processName) {
        if (output == null || output.isBlank() || output.contains("Command timed out after")) {
            return RoleStatus.UNKNOWN;
        }
        String plain = ANSI_ESCAPE.matcher(output).replaceAll("");
        Pattern stateLine = Pattern.compile("^\\s*" + Pattern.quote(processName)
                + "\\s+\\[\\s*(STOP|RUNNING)\\s*]\\s*$");
        RoleStatus parsed = RoleStatus.UNKNOWN;
        int matches = 0;
        for (String line : plain.split("\\R")) {
            Matcher matcher = stateLine.matcher(line);
            if (matcher.matches()) {
                matches++;
                parsed = "STOP".equals(matcher.group(1)) ? RoleStatus.STOP : RoleStatus.RUNNING;
            }
        }
        return matches == 1 ? parsed : RoleStatus.UNKNOWN;
    }

    private RoleState readState(RoleContext context) throws Exception {
        ServiceRoleRunner runner = context.command().getStatusRunner();
        validateRunner(runner, "status", context.role().processName(), 600L);
        CommandOutcome status = commandRunner.run(runner, context.installDir(), context.command().getRunAs());
        if (!status.started() || status.timedOut() || !status.outputComplete()
                || status.exitCode() != 0 && status.exitCode() != 1) {
            return RoleState.unknown("DolphinScheduler status command did not produce a complete result");
        }
        RoleStatus statusLine = parseStatus(status.output(), context.role().processName());
        if (statusLine == RoleStatus.UNKNOWN) {
            return RoleState.unknown("DolphinScheduler daemon status is unknown");
        }
        Long pid = context.pid();
        ProcessSnapshot processSnapshot = processInspector.inspect(context.role().mainClass(), pid);
        if (!processSnapshot.known()) {
            return RoleState.unknown(UNAVAILABLE);
        }
        List<RoleProcess> matching = processSnapshot.processes();
        Path expectedWorkDir = context.installDir().resolve(context.role().processName()).toRealPath();
        if (statusLine == RoleStatus.STOP) {
            if (matching.isEmpty()) {
                if (pid == null && pidFileIsAbsent(context.pidFile())) {
                    return RoleState.stop(status.output());
                }
                if (pid != null && pid.equals(context.pid()) && pidIsAbsent(pid)) {
                    return RoleState.stalePid(pid);
                }
            }
            return RoleState.unknown(UNCONFIRMED_STOP);
        }
        if (matching.size() != 1 || !matching.get(0).workingDirectory().equals(expectedWorkDir)) {
            return RoleState.unknown("daemon reports RUNNING without one matching role JVM and absolute work directory");
        }
        if (pid == null || !pid.equals(context.pid())) {
            return RoleState.unknown("daemon PID file does not identify the matching role JVM");
        }
        ProcessIdentity jvm = matching.get(0).identity();
        if (pid.longValue() == jvm.pid()) {
            return RoleState.running(status.output(), Set.of(jvm));
        }
        ProcessIdentity launcher = verifiedLauncher(context, pid, jvm);
        return launcher == null
                ? RoleState.unknown("daemon PID file does not identify the matching role JVM or its official launcher")
                : RoleState.running(status.output(), Set.of(jvm, launcher));
    }

    private boolean pidIsAbsent(long pid) {
        // A launcher or unrelated process may own the PID. An unmounted procfs cannot prove absence.
        return pid <= Integer.MAX_VALUE && Files.isDirectory(procRoot, LinkOption.NOFOLLOW_LINKS)
                && Files.isDirectory(procRoot.resolve("self"))
                && Files.notExists(procRoot.resolve(Long.toString(pid)), LinkOption.NOFOLLOW_LINKS);
    }

    private ProcessIdentity verifiedLauncher(RoleContext context, long pid, ProcessIdentity jvm) throws IOException {
        Path process = procRoot.resolve(Long.toString(pid));
        Path roleDir = context.installDir().resolve(context.role().processName()).toRealPath();
        Path startScript = roleDir.resolve("bin/start.sh");
        if (!isVerifiedLauncherProcess(process, roleDir, startScript)) {
            return null;
        }
        ProcessHandle child = LinuxProcUtils.liveHandle(jvm.pid()).orElse(null);
        ProcessHandle parent = child == null ? null : child.parent().filter(ProcessHandle::isAlive).orElse(null);
        if (parent == null || parent.pid() != pid || !sameProcess(child, jvm)) {
            return null;
        }
        long started = LinuxProcUtils.startEpochMillis(parent).orElseThrow(
                () -> new IOException("role launcher start time is unavailable"));
        ProcessIdentity launcher = new ProcessIdentity(pid, started);
        return sameProcess(parent, launcher) && sameProcess(child, jvm)
                && child.parent().map(p -> p.pid() == pid).orElse(false) ? launcher : null;
    }

    static boolean isVerifiedLauncherProcess(Path process, Path roleDir, Path startScript) throws IOException {
        Path realRoleDir = roleDir.toRealPath();
        Path realStartScript = startScript.toRealPath();
        if (!Files.isRegularFile(realStartScript) || Files.isSymbolicLink(realStartScript)
                || !"bash".equals(LinuxProcUtils.executableName(process))
                || !LinuxProcUtils.workingDirectory(process).equals(realRoleDir)) {
            return false;
        }
        List<String> arguments = LinuxProcUtils.arguments(process);
        return arguments.size() == 2 && matchesLauncherScript(realStartScript, arguments.get(1));
    }

    static boolean matchesLauncherScript(Path startScript, String launcherArgument) throws IOException {
        Path argumentPath = Path.of(launcherArgument);
        return argumentPath.isAbsolute() && argumentPath.toRealPath().equals(startScript);
    }

    private ExecResult verifiedAbsentStop(ServiceRoleOperateCommand command) throws IOException {
        if (!supports(command) || !DsSchemaPackage.isInstallDirName(command.getDecompressPackageName())) {
            return null;
        }
        Role role = role(command.getServiceRoleName());
        if (role == null) {
            return null;
        }
        Path root = installRoot.toAbsolutePath().normalize();
        if (Files.isDirectory(root)) {
            root = root.toRealPath();
        }
        Path installDir = root.resolve(command.getDecompressPackageName()).normalize();
        if (!installDir.getParent().equals(root)) {
            return null;
        }
        Path stableLink = root.resolve("ds");
        if (Files.exists(installDir, LinkOption.NOFOLLOW_LINKS)
                || Files.exists(stableLink, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        ProcessSnapshot snapshot = processInspector.inspect(role.mainClass(), null);
        if (!snapshot.known()) {
            return ExecResult.error(UNAVAILABLE);
        }
        if (!snapshot.processes().isEmpty()) {
            return ExecResult.error("DolphinScheduler role JVM is still alive after install directory removal");
        }
        return ExecResult.error(VERIFIED_ABSENT_STOP);
    }

    private RoleContext context(ServiceRoleOperateCommand command) throws IOException {
        if (!supports(command)) {
            throw new IOException("DolphinScheduler role is unsupported");
        }
        Role role = role(command.getServiceRoleName());
        if (!DsSchemaPackage.isInstallDirName(command.getDecompressPackageName())) {
            throw new IOException("DolphinScheduler install directory name is invalid");
        }
        Path root = installRoot.toAbsolutePath().normalize().toRealPath();
        Path installDir = root.resolve(command.getDecompressPackageName()).normalize();
        if (!installDir.getParent().equals(root) || Files.isSymbolicLink(installDir)) {
            throw new IOException("DolphinScheduler program directory is not a direct physical child");
        }
        installDir = installDir.toRealPath();
        if (!installDir.startsWith(root) || !Files.isDirectory(installDir)) {
            throw new IOException("DolphinScheduler program directory is unavailable");
        }
        Path stableLink = root.resolve("ds");
        if (!Files.isSymbolicLink(stableLink) || !stableLink.toRealPath().equals(installDir)) {
            throw new IOException("DolphinScheduler stable link does not target the requested program");
        }
        Path roleDir = installDir.resolve(role.processName());
        if (Files.isSymbolicLink(roleDir) || !Files.isDirectory(roleDir)
                || !roleDir.toRealPath().startsWith(installDir)) {
            throw new IOException("DolphinScheduler role directory is unavailable");
        }
        Path daemon = installDir.resolve(DAEMON);
        if (!Files.isRegularFile(daemon) || Files.isSymbolicLink(daemon)
                || !daemon.toRealPath().startsWith(installDir)) {
            throw new IOException("DolphinScheduler daemon script is missing or invalid");
        }
        if (command.getRunAs() != null && command.getRunAs().getUser() != null
                && !command.getRunAs().getUser().isBlank()
                && !command.getRunAs().getUser().matches("[A-Za-z_][A-Za-z0-9._-]{0,31}")) {
            throw new IOException("DolphinScheduler runAs user is invalid");
        }
        return new RoleContext(command, role, installDir);
    }

    private static void validateRunner(ServiceRoleRunner runner, String action, String processName, long maxTimeout) throws IOException {
        if (runner == null || !List.of(action, processName).equals(runner.getArgs())) {
            throw new IOException("DolphinScheduler role runner does not match the official command");
        }
        String program = runner.getProgram();
        boolean accepted = switch (action) {
            case "start" -> CONTROL.equals(program) || DAEMON.equals(program);
            case "restart" -> CONTROL.equals(program);
            case "status", "stop" -> DAEMON.equals(program);
            default -> false;
        };
        if (!accepted) {
            throw new IOException("DolphinScheduler role runner does not match the official command");
        }
        try {
            long timeout = Long.parseLong(runner.getTimeout());
            if (timeout <= 0 || timeout > maxTimeout) {
                throw new IOException("DolphinScheduler role runner timeout is invalid");
            }
        } catch (NumberFormatException e) {
            throw new IOException("DolphinScheduler role runner timeout is invalid", e);
        }
    }

    static CommandOutcome runCommand(ServiceRoleRunner runner, Path installDir, RunAs runAs) throws IOException, InterruptedException {
        Path realInstallDir = installDir.toRealPath();
        Path script = realInstallDir.resolve(runner.getProgram()).normalize();
        if (!script.startsWith(realInstallDir) || Files.isSymbolicLink(script) || !Files.isRegularFile(script)
                || !script.toRealPath().startsWith(realInstallDir)) {
            return CommandOutcome.notStarted();
        }
        List<String> command = new ArrayList<>();
        if (runAs != null && runAs.getUser() != null && !runAs.getUser().isBlank()) {
            command.add("sudo");
            command.add("-u");
            command.add(runAs.getUser());
        }
        command.add("bash");
        command.add(script.toRealPath().toString());
        command.addAll(runner.getArgs());
        Process process = new ProcessBuilder(command).directory(realInstallDir.toFile()).redirectErrorStream(true).start();
        FutureTask<CapturedOutput> outputTask = new FutureTask<>(() -> readBounded(process.getInputStream()));
        Thread outputThread = new Thread(outputTask, "ds-role-command-output");
        outputThread.setDaemon(true);
        outputThread.start();
        long timeout = Long.parseLong(runner.getTimeout());
        boolean exited = process.waitFor(timeout, TimeUnit.SECONDS);
        if (!exited) {
            process.toHandle().descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            process.waitFor(5, TimeUnit.SECONDS);
        }
        CapturedOutput output = null;
        boolean outputComplete = false;
        try {
            output = outputTask.get(2, TimeUnit.SECONDS);
            outputComplete = !output.truncated();
        } catch (Exception e) {
            process.getInputStream().close();
            outputTask.cancel(true);
        }
        return new CommandOutcome(true, exited ? process.exitValue() : -1,
                output == null ? "" : new String(output.bytes(), StandardCharsets.UTF_8), !exited, outputComplete);
    }

    private static CapturedOutput readBounded(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int read;
        boolean truncated = false;
        while ((read = input.read(buffer)) >= 0) {
            int retained = Math.min(read, MAX_OUTPUT_BYTES - output.size());
            if (retained > 0) {
                output.write(buffer, 0, retained);
            }
            truncated |= read > retained;
        }
        return new CapturedOutput(output.toByteArray(), truncated);
    }

    static ProcessSnapshot inspectLinuxProcesses(Path procRoot, String mainClass, Long daemonPid) throws IOException {
        if (!Files.isDirectory(procRoot)) {
            return ProcessSnapshot.unknown();
        }
        List<RoleProcess> matches = new ArrayList<>();
        boolean uncertain = scanProcesses(procRoot, process -> {
            boolean possibleRoleProcess = daemonPid != null && daemonPid == process.pid();
            Path directory = process.directory();
            try {
                List<String> arguments;
                try {
                    arguments = LinuxProcUtils.arguments(directory);
                } catch (AccessDeniedException e) {
                    // A known daemon PID or a possible Java process still needs positive identity evidence.
                    return possibleRoleProcess || "java".equals(LinuxProcUtils.executableName(directory));
                }
                if (!arguments.contains(mainClass)) {
                    return false;
                }
                possibleRoleProcess = true;
                if (!"java".equals(LinuxProcUtils.executableName(directory))) {
                    return false;
                }
                Path workingDirectory = LinuxProcUtils.workingDirectory(directory);
                ProcessHandle handle = LinuxProcUtils.liveHandle(process.pid()).orElse(null);
                if (handle != null) {
                    long start = LinuxProcUtils.startEpochMillis(handle).orElseThrow(
                            () -> new IOException("role JVM start time is unavailable"));
                    matches.add(new RoleProcess(new ProcessIdentity(process.pid(), start), workingDirectory));
                }
                return false;
            } catch (NoSuchFileException e) {
                return possibleRoleProcess && process.alive();
            } catch (AccessDeniedException e) {
                return possibleRoleProcess || !process.foreignProcess();
            }
        });
        return uncertain ? ProcessSnapshot.unknown() : new ProcessSnapshot(true, List.copyOf(matches));
    }

    private static Role role(String roleName) {
        return switch (roleName == null ? "" : roleName) {
            case "MasterServer" -> new Role("master-server", "org.apache.dolphinscheduler.server.master.MasterServer");
            case "ApiServer" -> new Role("api-server", "org.apache.dolphinscheduler.api.ApiApplicationServer");
            case "WorkerServer" -> new Role("worker-server", "org.apache.dolphinscheduler.server.worker.WorkerServer");
            case "AlertServer" -> new Role("alert-server", "org.apache.dolphinscheduler.alert.AlertServer");
            default -> null;
        };
    }

    enum RoleStatus {
        STOP,
        STALE_PID,
        RUNNING,
        UNKNOWN
    }

    @FunctionalInterface
    interface CommandRunner {
        CommandOutcome run(ServiceRoleRunner runner, Path installDir, RunAs runAs) throws Exception;
    }

    @FunctionalInterface
    interface ProcessInspector {
        ProcessSnapshot inspect(String mainClass, Long daemonPid) throws IOException;
    }

    record RoleProcess(ProcessIdentity identity, Path workingDirectory) {
    }

    record ProcessSnapshot(boolean known, List<RoleProcess> processes) {

        static ProcessSnapshot unknown() {
            return new ProcessSnapshot(false, List.of());
        }
    }

    record CommandOutcome(boolean started, int exitCode, String output, boolean timedOut, boolean outputComplete) {

        static CommandOutcome notStarted() {
            return new CommandOutcome(false, -1, "", false, true);
        }

        boolean success() {
            return started && !timedOut && exitCode == 0;
        }
    }

    private record CapturedOutput(byte[] bytes, boolean truncated) {
    }

    private record Role(String processName, String mainClass) {
    }

    private record RoleContext(ServiceRoleOperateCommand command, Role role, Path installDir) {
        Long pid() throws IOException {
            return LinuxProcUtils.parsePid(readPidFile(pidFile()));
        }

        Path pidFile() {
            return installDir.resolve(role.processName()).resolve("pid");
        }
    }

    private record RoleState(RoleStatus status, String output, String detail, Set<ProcessIdentity> processes, Long stalePid) {

        static RoleState unknown(String detail) {
            return new RoleState(RoleStatus.UNKNOWN, "", detail, Set.of(), null);
        }

        static RoleState stop(String output) {
            return new RoleState(RoleStatus.STOP, output, "DolphinScheduler role is stopped", Set.of(), null);
        }

        static RoleState stalePid(long pid) {
            return new RoleState(RoleStatus.STALE_PID, "", UNCONFIRMED_STOP, Set.of(), pid);
        }

        static RoleState running(String output, Set<ProcessIdentity> processes) {
            return new RoleState(RoleStatus.RUNNING, output, "DolphinScheduler role is running", processes, null);
        }

        boolean canStart() {
            return status == RoleStatus.STOP || status == RoleStatus.STALE_PID;
        }

        boolean containsPid(Long pid) {
            return pid != null && processes.stream().anyMatch(process -> process.pid() == pid);
        }
    }
}
