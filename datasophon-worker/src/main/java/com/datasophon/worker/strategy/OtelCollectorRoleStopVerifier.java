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

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.regex.Pattern;

import org.slf4j.Logger;

/** Physical stop proof restricted to an authorized reserved Collector recovery target. */
public final class OtelCollectorRoleStopVerifier {

    public static final String VERIFIED_RESERVED_STOP = "OTEL_RESERVED_STOP_VERIFIED";
    private static final String UNAVAILABLE = "Linux process information is unavailable";
    private final Path installRoot;
    private final Path procRoot;

    public OtelCollectorRoleStopVerifier() {
        this(Path.of(Constants.INSTALL_PATH), Path.of("/proc"));
    }

    public OtelCollectorRoleStopVerifier(Path installRoot, Path procRoot) {
        this.installRoot = installRoot.toAbsolutePath().normalize();
        this.procRoot = procRoot;
    }

    public static boolean supports(ServiceRoleOperateCommand command) {
        return command != null && "OTELCOLLECTOR".equalsIgnoreCase(command.getServiceName())
                && "OtelCollector".equals(command.getServiceRoleName());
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
            } else if (!Files.notExists(realTarget.resolve("pid/otelcol.pid"), LinkOption.NOFOLLOW_LINKS)) {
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
                            || !Files.notExists(realTarget.resolve("pid/otelcol.pid"), LinkOption.NOFOLLOW_LINKS)))) {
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
        try (var directories = Files.list(procRoot)) {
            for (Path directory : directories.toList()) {
                String name = directory.getFileName().toString();
                if (!LinuxProcUtils.PID.matcher(name).matches()) {
                    continue;
                }
                long pid;
                try {
                    pid = Long.parseLong(name);
                } catch (NumberFormatException e) {
                    continue;
                }
                if (pid == ProcessHandle.current().pid()) {
                    continue;
                }
                List<String> arguments;
                try {
                    arguments = LinuxProcUtils.commandArguments(directory.resolve("cmdline"));
                } catch (NoSuchFileException e) {
                    if (alive(pid)) {
                        throw e;
                    }
                    continue;
                }
                boolean pathCandidate = arguments.stream().anyMatch(arg -> refersToTarget(arg, target, stableLink, directoryName));
                boolean candidate = pathCandidate || (!arguments.isEmpty() && collectorName(arguments.getFirst()));
                Path executable;
                boolean exeDeleted;
                try {
                    var evidence = LinuxProcUtils.executable(directory.resolve("exe"));
                    exeDeleted = evidence.deleted();
                    executable = directory.resolve(evidence.path()).normalize();
                } catch (AccessDeniedException e) {
                    if (candidate || (command.getRunAs() != null && command.getRunAs().getUser() != null
                            && !command.getRunAs().getUser().isBlank())) {
                        throw e;
                    }
                    if (arguments.isEmpty()) {
                        if (!kernelOrZombie(directory)) {
                            throw e;
                        }
                    } else if (!LinuxProcUtils.foreignProcess(procRoot, directory)) {
                        throw e;
                    }
                    continue;
                } catch (NoSuchFileException e) {
                    if (alive(pid) && (candidate || !arguments.isEmpty() || !kernelOrZombie(directory))) {
                        throw e;
                    }
                    continue;
                }
                if (executable.startsWith(target)) {
                    return true;
                }
                Path realExe = null;
                if (!exeDeleted) {
                    try {
                        realExe = executable.toRealPath();
                    } catch (NoSuchFileException e) {
                        if (!alive(pid)) {
                            continue;
                        }
                        if (candidate || collectorName(executable)) {
                            throw e;
                        }
                    } catch (IOException e) {
                        if (candidate || collectorName(executable)) {
                            throw e;
                        }
                    }
                    if (realExe != null && realExe.startsWith(target)) {
                        return true;
                    }
                }
                if (!candidate && !collectorName(executable)) {
                    continue;
                }
                Path cwd;
                try {
                    cwd = directory.resolve(Files.readSymbolicLink(directory.resolve("cwd"))).toRealPath();
                } catch (NoSuchFileException e) {
                    if (alive(pid)) {
                        throw e;
                    }
                    continue;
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
            }
        }
        return false;
    }

    private static boolean alive(long pid) {
        return ProcessHandle.of(pid).filter(ProcessHandle::isAlive).isPresent();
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
        Object key = Files.readAttributes(other, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).fileKey();
        return key != null && !targetFileKey.equals(key.toString()) ? other : null;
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

    private static boolean kernelOrZombie(Path directory) throws IOException {
        String status = Files.readString(directory.resolve("status"));
        return Pattern.compile("(?m)^State:\\s*Z(?:\\s|$)").matcher(status).find()
                || (!Pattern.compile("(?m)^VmSize:").matcher(status).find()
                        && Pattern.compile("(?m)^PPid:\\s*(?:0|2)\\s*$").matcher(status).find());
    }
}
