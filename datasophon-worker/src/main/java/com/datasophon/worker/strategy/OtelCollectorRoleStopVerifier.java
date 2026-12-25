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
import com.datasophon.common.utils.ExecResult;
import com.datasophon.grpc.api.ServiceRecoveryStage;
import com.datasophon.worker.handler.ServiceHandler;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.regex.Pattern;

import org.slf4j.Logger;

/** Source inspection and grant-scoped reserved target verification use separate receipts. */
public final class OtelCollectorRoleStopVerifier extends AbstractRoleStopVerifier {

    public static final String VERIFIED_RESERVED_STOP = "OTEL_RESERVED_STOP_VERIFIED";

    public OtelCollectorRoleStopVerifier() {
        this(Path.of(Constants.INSTALL_PATH), LinuxProcUtils.DEFAULT_PROC_ROOT);
    }

    public OtelCollectorRoleStopVerifier(Path installRoot, Path procRoot) {
        super(installRoot.toAbsolutePath().normalize(), procRoot, Duration.ZERO);
    }

    public static boolean supports(ServiceRoleOperateCommand command) {
        return command != null && "OTELCOLLECTOR".equalsIgnoreCase(command.getServiceName())
                && "OtelCollector".equals(command.getServiceRoleName());
    }

    static boolean isSource(ServiceRoleOperateCommand command) {
        return supports(command) && command.getDsCommandIdentity() != null && command.getUpgradeId() == null
                && Objects.equals(command.getClusterId(), command.getDsCommandIdentity().clusterId());
    }

    // Invoked inside the node ownership lock. The retained source may no longer own the stable link.
    ExecResult sourceStatus(ServiceRoleOperateCommand command) {
        if (!isSource(command)) {
            return ExecResult.error("Invalid Collector source identity");
        }
        try {
            Path root = installRoot.toRealPath();
            String name = command.getDecompressPackageName();
            if (name == null || !name.matches("[A-Za-z0-9_][A-Za-z0-9_.-]*")) {
                return ExecResult.error("Invalid Collector source directory");
            }
            Path source = root.resolve(name);
            String key = sourceKey(source);
            Path link = root.resolve("otelcollector");
            Path alias = Files.isSymbolicLink(link) && link.toRealPath().equals(source) ? link : source;
            Path pid = source.resolve("pid/otelcol.pid");
            if (Files.isSymbolicLink(pid.getParent())) {
                return ExecResult.error("Invalid Collector PID directory");
            }
            boolean missing = pidFileIsAbsent(pid);
            String expected = null;
            if (!missing) {
                if (!Files.isRegularFile(pid, LinkOption.NOFOLLOW_LINKS) || Files.size(pid) > 32) {
                    return ExecResult.error("Invalid Collector PID entry");
                }
                expected = readPidFile(pid);
                if (expected == null || !LinuxProcUtils.PID.matcher(expected).matches() || Long.parseLong(expected) > Integer.MAX_VALUE) {
                    return ExecResult.error("Invalid Collector PID");
                }
                Path process = procRoot.resolve(expected);
                if (!Files.notExists(process, LinkOption.NOFOLLOW_LINKS)) {
                    var exe = LinuxProcUtils.executable(process);
                    Path binary = source.resolve("otelcol-contrib");
                    if (exe.deleted() || !exe.path().equals(binary) || !Files.isRegularFile(binary, LinkOption.NOFOLLOW_LINKS)
                            || !key.equals(sourceKey(source))) {
                        return ExecResult.error("Collector PID does not identify the source executable");
                    }
                    return ExecResult.success("Collector running");
                }
                if (LinuxProcUtils.liveHandle(Long.parseLong(expected)).isPresent()) {
                    return ExecResult.error(UNAVAILABLE);
                }
            }
            if (hasTargetProcess(command, root, source, alias, name, key) || !key.equals(sourceKey(source))
                    || (missing ? !pidFileIsAbsent(pid) : !expected.equals(readPidFile(pid)))) {
                return ExecResult.error("Collector source is not quiescent");
            }
            return ExecResult.error(ServiceHandler.STOP_VERIFIED);
        } catch (IOException | SecurityException | IllegalArgumentException e) {
            return ExecResult.error(UNAVAILABLE);
        }
    }

    private static String sourceKey(Path source) throws IOException {
        String key = LinuxProcUtils.directoryKey(source);
        if (key == null) {
            throw new IOException("Invalid source directory");
        }
        return key;
    }

    ExecResult stopSource(ServiceRoleOperateCommand command, Callable<ExecResult> stop) {
        ExecResult status = sourceStatus(command);
        try {
            if (status.isSuccess()) {
                Path source = installRoot.toRealPath().resolve(command.getDecompressPackageName());
                var runner = command.getStopRunner();
                if (runner == null || !"control.sh".equals(runner.getProgram()) || !List.of("stop").equals(runner.getArgs())
                        || !Files.isRegularFile(source.resolve("control.sh"), LinkOption.NOFOLLOW_LINKS)
                        || !installRoot.resolve("otelcollector").toRealPath().equals(source)
                        || !stop.call().isSuccess()) {
                    return ExecResult.error("Collector source stop failed");
                }
            }
            return confirmStop(ServiceHandler.STOP_VERIFIED, "Collector source stop unconfirmed", () -> {
                ExecResult after = status.isSuccess() ? sourceStatus(command) : status;
                return !after.isSuccess() && ServiceHandler.STOP_VERIFIED.equals(after.getExecOut());
            });
        } catch (Exception e) {
            return ExecResult.error("Collector source stop failed");
        }
    }

    public ExecResult verifyReservedStop(ServiceRoleOperateCommand command, DsCommandExecutionJournal.RecoveryGrant grant,
                                         Callable<ExecResult> existingControlScriptStop, Logger logger) {
        try {
            if (!scopeMatches(command, grant)) {
                return ExecResult.error("Collector recovery stop scope does not match the grant");
            }
            Path root = installRoot.toRealPath();
            Path target = root.resolve(grant.spec().targetInstallDir()).normalize();
            if (!root.equals(target.getParent()) || Files.isSymbolicLink(target)
                    || !Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
                return ExecResult.error("Collector recovery target is not a physical child directory");
            }
            var deployment = new ServiceNodeDeployment(root);
            String key = deployment.verifyReservedRecoveryTarget(grant);
            Path realTarget = target.toRealPath();
            Path link = root.resolve(grant.spec().stableLink()).normalize();
            if (!root.equals(link.getParent()) || (!Files.notExists(link, LinkOption.NOFOLLOW_LINKS)
                    && (!Files.isSymbolicLink(link) || !link.getParent().resolve(Files.readSymbolicLink(link)).normalize().equals(realTarget)
                            || !link.toRealPath().equals(realTarget)))) {
                return ExecResult.error("Collector stable link does not identify the reserved target");
            }
            Path control = realTarget.resolve("control.sh");
            boolean missingScript = Files.notExists(control, LinkOption.NOFOLLOW_LINKS);
            if (!missingScript) {
                if (Files.isSymbolicLink(control) || !Files.isRegularFile(control, LinkOption.NOFOLLOW_LINKS)
                        || !control.toRealPath().startsWith(realTarget)) {
                    return ExecResult.error("Collector control script is not a regular target file");
                }
                ExecResult stopped = existingControlScriptStop.call();
                if (stopped == null || !stopped.isSuccess()) {
                    return ExecResult.error("Collector control script did not confirm stop");
                }
            } else if (!pidFileIsAbsent(realTarget.resolve("pid/otelcol.pid"))) {
                return ExecResult.error("Collector PID entry remains without a control script");
            }
            try {
                if (hasTargetProcess(command, root, realTarget, link, grant.spec().targetInstallDir(), key)) {
                    return ExecResult.error("Target Collector process is still running");
                }
            } catch (IOException | SecurityException e) {
                logger.warn("Collector process evidence is unavailable ({})", e.getClass().getSimpleName());
                return ExecResult.error(UNAVAILABLE);
            }
            if (!key.equals(deployment.verifyReservedRecoveryTarget(grant))
                    || (missingScript && (!Files.notExists(control, LinkOption.NOFOLLOW_LINKS)
                            || !pidFileIsAbsent(realTarget.resolve("pid/otelcol.pid"))))) {
                return ExecResult.error("Collector target changed during stop verification");
            }
            return ExecResult.success(VERIFIED_RESERVED_STOP);
        } catch (Exception e) {
            logger.warn("Reserved Collector stop could not be verified ({})", e.getClass().getSimpleName());
            return ExecResult.error("Reserved Collector stop could not be verified");
        }
    }

    private static boolean scopeMatches(ServiceRoleOperateCommand command, DsCommandExecutionJournal.RecoveryGrant grant) {
        return supports(command) && grant != null && grant.stage() == ServiceRecoveryStage.RECOVERY_STOP
                && Objects.equals(command.getDsCommandIdentity(), grant.identity())
                && Objects.equals(command.getClusterId(), grant.identity().clusterId())
                && command.getServiceName().equals(grant.spec().serviceName())
                && (command.getHooks() == null || command.getHooks().isEmpty())
                && grant.identity().upgradeId().equals(command.getUpgradeId())
                && grant.spec().targetPackageSha256().equals(command.getExpectedPackageSha256())
                && grant.spec().targetInstallDir().equals(command.getDecompressPackageName())
                && grant.spec().pinnedTargetRoles().contains(command.getServiceRoleName());
    }

    private boolean hasTargetProcess(ServiceRoleOperateCommand command, Path root, Path target, Path stableLink,
                                     String directoryName, String targetFileKey) throws IOException {
        if (!Files.isDirectory(procRoot)) {
            throw new IOException(UNAVAILABLE);
        }
        return scanProcesses(procRoot, process -> {
            if (process.pid() == ProcessHandle.current().pid()) {
                return false;
            }
            List<String> arguments;
            try {
                arguments = LinuxProcUtils.arguments(process.directory());
            } catch (NoSuchFileException e) {
                if (process.alive()) {
                    throw e;
                }
                return false;
            }
            boolean pathCandidate = arguments.stream().anyMatch(arg -> refersToTarget(arg, target, stableLink, directoryName));
            boolean candidate = pathCandidate || (!arguments.isEmpty() && collectorName(arguments.getFirst()));
            Path executable;
            boolean exeDeleted;
            try {
                var evidence = LinuxProcUtils.executable(process.directory());
                exeDeleted = evidence.deleted();
                executable = process.directory().resolve(evidence.path()).normalize();
            } catch (AccessDeniedException e) {
                if (candidate || (command.getRunAs() != null && command.getRunAs().getUser() != null
                        && !command.getRunAs().getUser().isBlank())) {
                    throw e;
                }
                if (arguments.isEmpty() ? !process.kernelOrZombie() : !process.foreignProcess()) {
                    throw e;
                }
                return false;
            } catch (NoSuchFileException e) {
                if (process.alive() && (candidate || !arguments.isEmpty() || !process.kernelOrZombie())) {
                    throw e;
                }
                return false;
            }
            if (executable.startsWith(target)) {
                return true;
            }
            Path realExe = null;
            if (!exeDeleted) {
                try {
                    realExe = executable.toRealPath();
                } catch (IOException e) {
                    if (e instanceof NoSuchFileException && !process.alive()) {
                        return false;
                    }
                    if (candidate || collectorName(executable)) {
                        throw e;
                    }
                }
                if (realExe != null && realExe.startsWith(target)) {
                    return true;
                }
            }
            if (!candidate && !collectorName(executable)) {
                return false;
            }
            Path cwd;
            try {
                cwd = process.linkedWorkingDirectory();
            } catch (NoSuchFileException e) {
                if (process.alive()) {
                    throw e;
                }
                return false;
            }
            if (cwd.startsWith(target) || (cwd.equals(root) && arguments.stream()
                    .anyMatch(arg -> matchesSegment(arg, stableLink.getFileName().toString())))) {
                return true;
            }
            Path otherDir = independentCollectorDirectory(realExe, exeDeleted, cwd, target, targetFileKey);
            for (int index = 0; index < arguments.size(); index++) {
                String argument = arguments.get(index);
                if (argument.contains(target.toString()) || argument.contains(stableLink.toString())) {
                    return true;
                }
                if (matchesSegment(argument, directoryName)
                        && !independentArgument(argument, index, realExe, otherDir, target)) {
                    return true;
                }
            }
            return false;
        });
    }

    private static boolean collectorName(Path executable) {
        return executable.getFileName() != null && collectorName(executable.getFileName().toString());
    }

    private static boolean collectorName(String argument) {
        return argument.substring(argument.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT).contains("otelcol");
    }

    private static boolean refersToTarget(String argument, Path target, Path stableLink, String directoryName) {
        return argument.contains(target.toString()) || argument.contains(stableLink.toString()) || matchesSegment(argument, directoryName);
    }

    private static boolean matchesSegment(String argument, String name) {
        return Pattern.compile("(?:^|[/=])" + Pattern.quote(name) + "(?:/|$)").matcher(argument).find();
    }

    private static Path independentCollectorDirectory(Path realExe, boolean deleted, Path cwd, Path target, String targetFileKey) throws IOException {
        if (deleted || realExe == null || !Files.isRegularFile(realExe, LinkOption.NOFOLLOW_LINKS) || !collectorName(realExe)) {
            return null;
        }
        Path other = realExe.getParent();
        if (other == null || other.getParent() == null || !Files.isDirectory(other, LinkOption.NOFOLLOW_LINKS)
                || other.startsWith(target) || target.startsWith(other) || !cwd.startsWith(other)) {
            return null;
        }
        String key = LinuxProcUtils.directoryKey(other);
        return key != null && !targetFileKey.equals(key) ? other : null;
    }

    private static boolean independentArgument(String argument, int index, Path realExe, Path other, Path target) {
        if (other == null) {
            return false;
        }
        String raw;
        if (argument.startsWith("/")) {
            raw = argument;
        } else {
            var option = Pattern.compile("^--[A-Za-z0-9][A-Za-z0-9._-]*=(/.+)$").matcher(argument);
            if (!option.matches()) {
                return false;
            }
            raw = option.group(1);
        }
        if (raw.chars().anyMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c) || Character.isISOControl(c)
                || c == ':' || c == ',' || c == ';')) {
            return false;
        }
        try {
            Path parsed = Path.of(raw);
            for (Path part : parsed) {
                if (part.toString().equals(".") || part.toString().equals("..")) {
                    return false;
                }
            }
            Path real = parsed.toRealPath();
            return !real.startsWith(target) && (index == 0 ? real.equals(realExe) : real.startsWith(other));
        } catch (IOException | InvalidPathException e) {
            return false;
        }
    }
}
