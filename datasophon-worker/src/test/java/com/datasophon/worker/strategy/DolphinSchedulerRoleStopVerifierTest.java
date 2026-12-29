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

import static com.datasophon.worker.strategy.WorkerUpgradeTestFixtures.SHA256;
import static com.datasophon.worker.strategy.WorkerUpgradeTestFixtures.deleteTree;
import static com.datasophon.worker.strategy.WorkerUpgradeTestFixtures.procProcess;
import static com.datasophon.worker.strategy.WorkerUpgradeTestFixtures.upgradeRequest;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

import com.datasophon.common.command.ServiceRoleOperateCommand;
import com.datasophon.common.model.ServiceRoleRunner;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.grpc.api.ServiceNodeKind;
import com.datasophon.grpc.api.ServiceUpgradeOperation;
import com.datasophon.grpc.api.ServiceUpgradeRequest;
import com.datasophon.grpc.api.ServiceUpgradeResult;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.UserPrincipal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import javax.tools.ToolProvider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

class DolphinSchedulerRoleStopVerifierTest {

    private Fixture fixture;

    @Test
    void reservedTargetBeforeLinkAndDaemonRequiresKnownEmptyGlobalProcessSnapshot(@TempDir Path root) throws Exception {
        fixture = new Fixture(root, "AlertServer");
        deleteTree(fixture.installDir);
        Files.delete(fixture.stableLink);
        var request = reservedDsTarget("reserved-stop", fixture.installDir.getFileName().toString());
        assertThat(new ServiceNodeDeployment(root).execute(request).getResult()).isEqualTo(ServiceUpgradeResult.NODE_PREPARED);
        fixture.command.setUpgradeId("reserved-stop");
        fixture.command.setExpectedPackageSha256(SHA256);
        fixture.command.setClusterId(5);
        fixture.processes.set(List.of());
        ExecResult stopped = fixture.verifier.stopRole(fixture.command, LoggerFactory.getLogger(getClass()));
        assertThat(stopped.getExecResult()).isTrue();
        assertThat(stopped.getExecOut()).isEqualTo(DolphinSchedulerRoleStopVerifier.VERIFIED_STOP).isNotEqualTo(DolphinSchedulerRoleStopVerifier.VERIFIED_ABSENT_STOP);
        fixture.processesKnown.set(false);
        assertThat(fixture.verifier.stopRole(fixture.command, LoggerFactory.getLogger(getClass())).isSuccess()).isFalse();
        fixture.processesKnown.set(true);
        fixture.processes.set(List.of(fixture.process(77, 88)));
        assertThat(fixture.verifier.stopRole(fixture.command, LoggerFactory.getLogger(getClass())).isSuccess()).isFalse();
        fixture.processes.set(List.of());
        Files.createSymbolicLink(fixture.stableLink, fixture.installDir);
        assertThat(fixture.verifier.stopRole(fixture.command, LoggerFactory.getLogger(getClass())).isSuccess()).isFalse();
        assertThat(fixture.actions).isEmpty();
    }

    @Test
    void retainedSourceInspectionDistinguishesTargetJvmAndNeverRunsALauncher(@TempDir Path root) throws Exception {
        fixture = new Fixture(root, "ApiServer");
        fixture.processes.set(List.of(new DolphinSchedulerRoleStopVerifier.RoleProcess(
                new DolphinSchedulerRoleStopVerifier.ProcessIdentity(123, 456), root.resolve("another-target/api-server"))));
        Files.delete(root.resolve("ds"));
        ExecResult stopped = fixture.verifier.sourceStatusRole(fixture.command, LoggerFactory.getLogger(getClass()));
        assertThat(stopped.getExecOut()).isEqualTo(DolphinSchedulerRoleStopVerifier.VERIFIED_STOP);
        assertThat(fixture.actions).isEmpty();
        fixture.running(123L, 456L);
        assertThat(fixture.verifier.sourceStatusRole(fixture.command, LoggerFactory.getLogger(getClass())).isSuccess()).isTrue();
        fixture.processesKnown.set(false);
        assertThat(fixture.verifier.sourceStatusRole(fixture.command, LoggerFactory.getLogger(getClass())).getExecOut())
                .doesNotContain(DolphinSchedulerRoleStopVerifier.VERIFIED_STOP);
    }

    @Test
    void parseStatusRequiresOneExplicitOfficialStateLine() {
        assertThat(DolphinSchedulerRoleStopVerifier.parseStatus("api-server [ STOP ]\n", "api-server"))
                .isEqualTo(DolphinSchedulerRoleStopVerifier.RoleStatus.STOP);
        assertThat(DolphinSchedulerRoleStopVerifier.parseStatus("api-server [ RUNNING ]\n", "api-server"))
                .isEqualTo(DolphinSchedulerRoleStopVerifier.RoleStatus.RUNNING);
        assertThat(DolphinSchedulerRoleStopVerifier.parseStatus(
                "api-server [ STOP ]\napi-server [ RUNNING ]\n", "api-server"))
                .isEqualTo(DolphinSchedulerRoleStopVerifier.RoleStatus.UNKNOWN);
        assertThat(DolphinSchedulerRoleStopVerifier.parseStatus("script execute success", "api-server"))
                .isEqualTo(DolphinSchedulerRoleStopVerifier.RoleStatus.UNKNOWN);
    }

    @Test
    void statusSucceedsOnlyWhenOfficialRunningPidAndRoleJvmAgree(@TempDir Path tempDir) throws Exception {
        fixture = new Fixture(tempDir, "ApiServer");
        fixture.running(4123L, 9000L);

        ExecResult result = fixture.verifier.statusRole(fixture.command, LoggerFactory.getLogger(getClass()));

        assertThat(result.getExecResult()).isTrue();
        assertThat(result.getExecOut()).contains("api-server [ RUNNING ]");
    }

    @Test
    void statusReturnsVerifiedStopSentinelThroughErrorResult(@TempDir Path tempDir) throws Exception {
        fixture = new Fixture(tempDir, "ApiServer");
        fixture.stopped();

        ExecResult result = fixture.verifier.statusRole(fixture.command, LoggerFactory.getLogger(getClass()));

        assertThat(result.getExecResult()).isFalse();
        assertThat(result.getExecOut()).isEqualTo(DolphinSchedulerRoleStopVerifier.VERIFIED_STOP);
        assertThat(fixture.actions).containsExactly("status");
    }

    @ParameterizedTest(name = "running status with mismatched {0}")
    @CsvSource({"pid, 4124", "cwd, 4129"})
    void runningStatusWithMismatchedProcessIsUnknown(String mismatch, long pid, @TempDir Path tempDir) throws Exception {
        fixture = new Fixture(tempDir, "WorkerServer");
        fixture.running(pid, 9001L);
        if ("pid".equals(mismatch)) {
            fixture.writePid(4125L);
        } else {
            fixture.processes.set(List.of(new DolphinSchedulerRoleStopVerifier.RoleProcess(
                    new DolphinSchedulerRoleStopVerifier.ProcessIdentity(pid, 9001L), tempDir)));
        }

        ExecResult result = fixture.verifier.statusRole(fixture.command, LoggerFactory.getLogger(getClass()));

        assertThat(result.getExecResult()).isFalse();
    }

    @Test
    void daemonStopWithLiveRoleJvmCannotProduceStopReceipt(@TempDir Path tempDir) throws Exception {
        fixture = new Fixture(tempDir, "ApiServer");
        fixture.stopped();
        fixture.processes.set(List.of(fixture.process(4126L, 9002L)));

        ExecResult result = fixture.verifier.stopRole(fixture.command, LoggerFactory.getLogger(getClass()));

        assertThat(result.getExecResult()).isFalse();
        assertThat(result.getExecOut()).doesNotContain(DolphinSchedulerRoleStopVerifier.VERIFIED_STOP);
        assertThat(fixture.actions).doesNotContain("stop");
    }

    @Test
    void stalePidRequiresOfficialCleanupBeforeVerifiedStop(@TempDir Path root) throws Exception {
        fixture = Fixture.crashedWorker(root);
        fixture.onStop = () -> Files.delete(fixture.pidFile());

        ExecResult status = fixture.verifier.statusRole(fixture.command, LoggerFactory.getLogger(getClass()));

        assertThat(status.isSuccess()).isFalse();
        assertThat(status.getExecOut()).doesNotContain(DolphinSchedulerRoleStopVerifier.VERIFIED_STOP);
        assertThat(fixture.actions).containsExactly("status");
        assertThat(fixture.pidFile()).hasContent("850117");

        ExecResult stopped = fixture.verifier.stopRole(fixture.command, LoggerFactory.getLogger(getClass()));

        assertThat(fixture.actions).containsExactly("status", "status", "stop", "status");
        assertThat(fixture.pidFile()).doesNotExist();
        assertThat(stopped.isSuccess()).isTrue();
        assertThat(stopped.getExecOut()).isEqualTo(DolphinSchedulerRoleStopVerifier.VERIFIED_STOP);
    }

    @ParameterizedTest
    @ValueSource(strings = {"retained-pid", "new-role-jvm"})
    void stalePidStopRequiresBothFileRemovalAndNoRoleJvm(String residual, @TempDir Path root) throws Exception {
        fixture = Fixture.crashedWorker(root);
        if ("new-role-jvm".equals(residual)) {
            fixture.onStop = () -> {
                Files.delete(fixture.pidFile());
                fixture.processes.set(List.of(fixture.process(850118L, 9001L)));
            };
        }

        ExecResult result = fixture.verifier.stopRole(fixture.command, LoggerFactory.getLogger(getClass()));

        assertThat(fixture.actions).containsExactly("status", "stop", "status");
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getExecOut()).doesNotContain(DolphinSchedulerRoleStopVerifier.VERIFIED_STOP);
    }

    @ParameterizedTest
    @CsvSource({"1, false", "-1, true"})
    void stalePidCleanupCannotMaskFailedOrTimedOutStop(int exitCode, boolean timedOut, @TempDir Path root) throws Exception {
        fixture = Fixture.crashedWorker(root);
        fixture.onStop = () -> Files.delete(fixture.pidFile());
        fixture.stopOutcome = new DolphinSchedulerRoleStopVerifier.CommandOutcome(true, exitCode, "", timedOut, true);

        ExecResult result = fixture.verifier.stopRole(fixture.command, LoggerFactory.getLogger(getClass()));

        assertThat(fixture.actions).containsExactly("status", "stop");
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getExecOut()).doesNotContain(DolphinSchedulerRoleStopVerifier.VERIFIED_STOP);
    }

    @ParameterizedTest
    @CsvSource({"start, 850118, 850118, true", "restart, 850118, 850118, true",
            "start, 850118, 850117, false", "restart, 850118, 850117, false",
            "start, 850117, 850117, false", "restart, 850117, 850117, false"})
    void stalePidRecoveryRequiresNewMatchingJvmAndPid(String action, long jvmPid, long filePid, boolean expected,
                                                      @TempDir Path root) throws Exception {
        fixture = Fixture.crashedWorker(root);
        fixture.onStart = fixture.onRestart = () -> {
            fixture.running(jvmPid, 9001L);
            fixture.writePid(filePid);
        };

        ExecResult result = "start".equals(action)
                ? fixture.verifier.startRole(fixture.command, LoggerFactory.getLogger(getClass()))
                : fixture.verifier.restartRole(fixture.command, LoggerFactory.getLogger(getClass()));

        assertThat(fixture.actions).containsExactly("status", action, "status");
        assertThat(result.isSuccess()).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"live-pid", "orphan-jvm", "unknown-snapshot", "missing-proc", "unmounted-proc", "symlink", "directory",
            "invalid", "0", "-1", "2147483648", "9223372036854775808"})
    void unsafePidOrUncertainProcessStateBlocksAllRecovery(String scenario, @TempDir Path root) throws Exception {
        fixture = Fixture.crashedWorker(root);
        Path pid = fixture.pidFile();
        switch (scenario) {
            case "live-pid" -> procProcess(fixture.procRoot, 850117L, Map.of("cmdline", "bash\0start.sh\0"));
            case "orphan-jvm" -> fixture.processes.set(List.of(fixture.process(850118L, 9001L)));
            case "unknown-snapshot" -> fixture.processesKnown.set(false);
            case "missing-proc" -> deleteTree(fixture.procRoot);
            case "unmounted-proc" -> Files.delete(fixture.procRoot.resolve("self"));
            case "symlink" -> {
                Path target = Files.move(pid, root.resolve("actual-pid"));
                Files.createSymbolicLink(pid, target);
            }
            case "directory" -> {
                Files.delete(pid);
                Files.createDirectory(pid);
            }
            default -> Files.writeString(pid, scenario);
        }

        assertRecoveryBlocked();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void pidRemovedOrReplacedDuringInspectionCannotAuthorizeStop(boolean removed, @TempDir Path root) throws Exception {
        fixture = Fixture.crashedWorker(root);
        Path pid = fixture.pidFile();
        try (var files = mockStatic(Files.class, CALLS_REAL_METHODS)) {
            files.when(() -> Files.readString(pid)).thenAnswer(call -> {
                String original = (String) call.callRealMethod();
                if (removed) {
                    Files.delete(pid);
                } else {
                    Files.writeString(pid, "850118");
                }
                return original;
            });

            ExecResult result = fixture.verifier.stopRole(fixture.command, LoggerFactory.getLogger(getClass()));

            assertThat(result.isSuccess()).isFalse();
            assertThat(result.getExecOut()).doesNotContain(DolphinSchedulerRoleStopVerifier.VERIFIED_STOP);
            assertThat(fixture.actions).containsExactly("status");
        }
    }

    @Test
    void unreadablePidBlocksAllRecovery(@TempDir Path root) throws Exception {
        fixture = Fixture.crashedWorker(root);
        Path pid = fixture.pidFile();
        try (var files = mockStatic(Files.class, CALLS_REAL_METHODS)) {
            files.when(() -> Files.readString(pid)).thenThrow(new AccessDeniedException(pid.toString()));
            assertRecoveryBlocked();
        }
    }

    private void assertRecoveryBlocked() {
        var logger = LoggerFactory.getLogger(getClass());
        ExecResult stopped = fixture.verifier.stopRole(fixture.command, logger);
        assertThat(stopped.isSuccess()).isFalse();
        assertThat(stopped.getExecOut()).doesNotContain(DolphinSchedulerRoleStopVerifier.VERIFIED_STOP);
        assertThat(fixture.verifier.startRole(fixture.command, logger).isSuccess()).isFalse();
        assertThat(fixture.verifier.restartRole(fixture.command, logger).isSuccess()).isFalse();
        assertThat(fixture.actions).containsExactly("status", "status", "status");
    }

    @Test
    void stopReceiptRequiresExplicitStopAndConfirmedProcessExit(@TempDir Path tempDir) throws Exception {
        fixture = new Fixture(tempDir, "MasterServer");
        fixture.running(4127L, 9003L);
        fixture.onStop = () -> {
            fixture.stopped();
            Files.deleteIfExists(fixture.pidFile());
        };

        ExecResult result = fixture.verifier.stopRole(fixture.command, LoggerFactory.getLogger(getClass()));

        assertThat(fixture.actions).contains("stop");
        assertThat(result.getExecResult()).isTrue();
        assertThat(result.getExecOut()).isEqualTo(DolphinSchedulerRoleStopVerifier.VERIFIED_STOP);
    }

    @Test
    void timedOutStopNeverProducesStopReceipt(@TempDir Path tempDir) throws Exception {
        fixture = new Fixture(tempDir, "AlertServer");
        fixture.running(4128L, 9004L);
        fixture.stopOutcome = new DolphinSchedulerRoleStopVerifier.CommandOutcome(true, -1, "", true, true);

        ExecResult result = fixture.verifier.stopRole(fixture.command, LoggerFactory.getLogger(getClass()));

        assertThat(result.getExecResult()).isFalse();
        assertThat(result.getExecOut()).doesNotContain(DolphinSchedulerRoleStopVerifier.VERIFIED_STOP);
    }

    @Test
    void startRequiresObservedJvmAfterOfficialCommand(@TempDir Path tempDir) throws Exception {
        fixture = new Fixture(tempDir, "WorkerServer");
        fixture.stopped();
        fixture.onStart = () -> fixture.running(4130L, 9005L);

        ExecResult result = fixture.verifier.startRole(fixture.command, LoggerFactory.getLogger(getClass()));

        assertThat(fixture.actions).contains("start");
        assertThat(result.getExecResult()).isTrue();
        assertThat(result.getExecOut()).contains("worker-server [ RUNNING ]");
    }

    @Test
    void startAcceptsControlScriptAndStillRequiresExactRoleArguments(@TempDir Path tempDir) throws Exception {
        fixture = new Fixture(tempDir, "WorkerServer");
        fixture.stopped();
        fixture.onStart = () -> fixture.running(4130L, 9005L);
        ServiceRoleRunner start = fixture.command.getStartRunner();
        start.setProgram("bin/control_ds.sh");
        start.setArgs(List.of("start", "master-server"));

        assertThat(fixture.verifier.startRole(fixture.command, LoggerFactory.getLogger(getClass())).isSuccess()).isFalse();
        assertThat(fixture.actions).isEmpty();

        start.setArgs(List.of("start", "worker-server"));
        ExecResult result = fixture.verifier.startRole(fixture.command, LoggerFactory.getLogger(getClass()));

        assertThat(fixture.actions).containsExactly("status", "start", "status");
        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getExecOut()).contains("worker-server [ RUNNING ]");
    }

    @ParameterizedTest
    @CsvSource({"AlertServer, 4131, 9006, true", "ApiServer, 4133, 9008, false"})
    void restartRequiresNewProcessIdentity(String role, long pid, long started, boolean replaced, @TempDir Path tempDir) throws Exception {
        fixture = new Fixture(tempDir, role);
        fixture.running(pid, started);
        if (replaced) {
            fixture.onRestart = () -> fixture.running(4132L, 9007L);
        }

        ExecResult result = fixture.verifier.restartRole(fixture.command, LoggerFactory.getLogger(getClass()));

        assertThat(fixture.actions).contains("restart");
        assertThat(result.getExecResult()).isEqualTo(replaced);
    }

    @Test
    void removedInstallAndStableLinkProveAbsentStopWhenNoRoleJvmRemains(@TempDir Path tempDir) throws Exception {
        fixture = new Fixture(tempDir, "ApiServer");
        deleteTree(fixture.installDir);
        Files.deleteIfExists(fixture.stableLink);
        fixture.processes.set(List.of());
        fixture.processesKnown.set(true);

        ExecResult result = fixture.verifier.statusRole(fixture.command, LoggerFactory.getLogger(getClass()));

        assertThat(result.getExecResult()).isFalse();
        assertThat(result.getExecOut()).isEqualTo("DS_ABSENT_STOP_VERIFIED");
        assertThat(fixture.actions).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"ApiServer, true, DolphinScheduler role JVM is still alive after install directory removal",
            "WorkerServer, false, Linux process information is unavailable"})
    void removedInstallRequiresProofOfJvmExit(String role, boolean known, String detail, @TempDir Path tempDir) throws Exception {
        fixture = new Fixture(tempDir, role);
        deleteTree(fixture.installDir);
        Files.deleteIfExists(fixture.stableLink);
        fixture.processesKnown.set(known);
        if (known) {
            fixture.processes.set(List.of(new DolphinSchedulerRoleStopVerifier.RoleProcess(
                    new DolphinSchedulerRoleStopVerifier.ProcessIdentity(77L, 88L), tempDir)));
        }

        ExecResult result = fixture.verifier.statusRole(fixture.command, LoggerFactory.getLogger(getClass()));

        assertThat(result.getExecOut()).isEqualTo(detail);
        assertThat(result.getExecOut()).doesNotContain("DS_ABSENT_STOP_VERIFIED");
    }

    @Test
    void missingInstallWithRemainingStableLinkKeepsStrictVerification(@TempDir Path tempDir) throws Exception {
        fixture = new Fixture(tempDir, "MasterServer");
        deleteTree(fixture.installDir);
        fixture.processes.set(List.of());
        fixture.processesKnown.set(true);

        ExecResult result = fixture.verifier.statusRole(fixture.command, LoggerFactory.getLogger(getClass()));

        assertThat(result.getExecOut()).isNotEqualTo("DS_ABSENT_STOP_VERIFIED");
        assertThat(result.getExecOut()).doesNotContain("still alive after install directory removal");
        assertThat(fixture.actions).isEmpty();
    }

    @Test
    void unknownProcessSnapshotBlocksStatusAndStop(@TempDir Path tempDir) throws Exception {
        fixture = new Fixture(tempDir, "MasterServer");
        fixture.running(4134L, 9009L);
        fixture.processesKnown.set(false);

        ExecResult status = fixture.verifier.statusRole(fixture.command, LoggerFactory.getLogger(getClass()));
        ExecResult stop = fixture.verifier.stopRole(fixture.command, LoggerFactory.getLogger(getClass()));

        assertThat(status.getExecResult()).isFalse();
        assertThat(stop.getExecResult()).isFalse();
        assertThat(stop.getExecOut()).doesNotContain(DolphinSchedulerRoleStopVerifier.VERIFIED_STOP);
        assertThat(fixture.actions).doesNotContain("stop");
    }

    @Test
    void launcherScriptMustResolveFromAnAbsolutePathToThePhysicalRoleScript(@TempDir Path tempDir) throws Exception {
        Path oldBin = Files.createDirectories(tempDir.resolve("old/alert-server/bin"));
        Path newBin = Files.createDirectories(tempDir.resolve("new/alert-server/bin"));
        Path startScript = Files.createFile(oldBin.resolve("start.sh")).toRealPath();
        Files.createFile(newBin.resolve("start.sh"));
        Path stableLink = Files.createSymbolicLink(tempDir.resolve("ds"), tempDir.resolve("old"));
        String stableStart = stableLink.resolve("alert-server/bin/start.sh").toString();

        assertThat(DolphinSchedulerRoleStopVerifier.matchesLauncherScript(startScript, stableStart)).isTrue();
        assertThat(DolphinSchedulerRoleStopVerifier.matchesLauncherScript(startScript, "bin/start.sh")).isFalse();

        Files.delete(stableLink);
        Files.createSymbolicLink(stableLink, tempDir.resolve("new"));
        assertThat(DolphinSchedulerRoleStopVerifier.matchesLauncherScript(startScript, stableStart)).isFalse();
    }

    @Test
    void unreadableCommandLineCanBeSkippedOnlyForAProvablyUnrelatedProcess(@TempDir Path procRoot) throws Exception {
        Path process = Files.createDirectory(procRoot.resolve("1234"));
        Path executable = Files.createSymbolicLink(process.resolve("exe"), Path.of("/bin/bash"));
        Path cmdline = process.resolve("cmdline");
        String mainClass = "org.apache.dolphinscheduler.alert.AlertServer";
        try (var files = mockStatic(Files.class, CALLS_REAL_METHODS)) {
            files.when(() -> Files.readAllBytes(cmdline)).thenThrow(new AccessDeniedException(cmdline.toString()));
            assertThat(DolphinSchedulerRoleStopVerifier.inspectLinuxProcesses(procRoot, mainClass, null).known())
                    .isTrue();
            assertThat(DolphinSchedulerRoleStopVerifier.inspectLinuxProcesses(procRoot, mainClass, 1234L).known())
                    .isFalse();

            files.when(() -> Files.readSymbolicLink(executable))
                    .thenThrow(new AccessDeniedException(executable.toString()));
            assertThat(DolphinSchedulerRoleStopVerifier.inspectLinuxProcesses(procRoot, mainClass, null).known())
                    .isFalse();
        }
    }

    @Test
    void processWithMatchingRoleMainClassAndUnreadableExecutableKeepsSnapshotUnknown(@TempDir Path procRoot) throws Exception {
        String mainClass = "org.apache.dolphinscheduler.alert.AlertServer";
        Path process = procProcess(procRoot, 1234, Map.of("cmdline", "java\0" + mainClass + "\0"));
        Path executable = process.resolve("exe");
        try (var files = mockStatic(Files.class, CALLS_REAL_METHODS)) {
            files.when(() -> Files.readSymbolicLink(executable))
                    .thenThrow(new AccessDeniedException(executable.toString()));
            assertThat(DolphinSchedulerRoleStopVerifier.inspectLinuxProcesses(procRoot, mainClass, null).known())
                    .isFalse();
        }
    }

    @Test
    void foreignOwnedUnreadableProcessIsSkippedAndSameOwnerStaysUnknown(@TempDir Path procRoot) throws Exception {
        Path self = Files.createDirectory(procRoot.resolve("self"));
        Path process = Files.createDirectory(procRoot.resolve("4321"));
        Path executable = process.resolve("exe");
        Path cmdline = process.resolve("cmdline");
        String mainClass = "org.apache.dolphinscheduler.alert.AlertServer";
        UserPrincipal worker = () -> "worker";
        UserPrincipal other = () -> "other";
        try (var files = mockStatic(Files.class, CALLS_REAL_METHODS)) {
            files.when(() -> Files.readAllBytes(cmdline)).thenThrow(new AccessDeniedException(cmdline.toString()));
            files.when(() -> Files.readSymbolicLink(executable))
                    .thenThrow(new AccessDeniedException(executable.toString()));
            files.when(() -> Files.getOwner(process)).thenReturn(other);
            files.when(() -> Files.getOwner(self)).thenReturn(worker);

            assertThat(DolphinSchedulerRoleStopVerifier.inspectLinuxProcesses(procRoot, mainClass, null).known())
                    .isTrue();

            files.when(() -> Files.getOwner(process)).thenReturn(worker);
            assertThat(DolphinSchedulerRoleStopVerifier.inspectLinuxProcesses(procRoot, mainClass, null).known())
                    .isFalse();
        }
    }

    @Test
    void timedOutCommandKillsBackgroundDescendantsBeforeReturning(@TempDir Path tempDir) throws Exception {
        Path installDir = tempDir.resolve("program");
        Files.createDirectories(installDir.resolve("bin"));
        Path childPid = tempDir.resolve("child.pid");
        Path script = installDir.resolve("bin/dolphinscheduler-daemon.sh");
        Files.writeString(script, """
                #!/usr/bin/env bash
                ( sleep 30 ) &
                echo $! > '%s'
                sleep 30
                """.formatted(childPid.toString()));
        ServiceRoleRunner runner = runner("status", "api-server");
        runner.setTimeout("1");

        DolphinSchedulerRoleStopVerifier.CommandOutcome result = assertTimeoutPreemptively(Duration.ofSeconds(8),
                () -> DolphinSchedulerRoleStopVerifier.runCommand(runner, installDir, null));

        assertThat(result.timedOut()).isTrue();
        assertThat(result.started()).isTrue();
        assertThat(result.exitCode()).isEqualTo(-1);
        long pid = Long.parseLong(Files.readString(childPid).trim());
        assertThat(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)).isFalse();
    }

    @Test
    void unavailableWorkingDirectoryDoesNotProveAMatchingLiveJvmExited(@TempDir Path procRoot) throws Exception {
        String mainClass = "org.apache.dolphinscheduler.alert.AlertServer";
        Path process = procProcess(procRoot, ProcessHandle.current().pid(), Map.of("cmdline", "java\0" + mainClass + "\0"));
        Files.createSymbolicLink(process.resolve("exe"), Path.of(System.getProperty("java.home"), "bin/java"));

        assertThat(DolphinSchedulerRoleStopVerifier.inspectLinuxProcesses(procRoot, mainClass, null).known())
                .isFalse();
    }

    @Test
    void commandRunnerPreservesOfficialOutputAndNonzeroExitCode(@TempDir Path tempDir) throws Exception {
        Path installDir = tempDir.resolve("program");
        Files.createDirectories(installDir.resolve("bin"));
        Path script = installDir.resolve("bin/dolphinscheduler-daemon.sh");
        Files.writeString(script, "#!/usr/bin/env bash\nprintf '%s\\n' 'api-server [ STOP ]'\nexit 1\n");
        ServiceRoleRunner runner = runner("status", "api-server");

        DolphinSchedulerRoleStopVerifier.CommandOutcome result =
                DolphinSchedulerRoleStopVerifier.runCommand(runner, installDir, null);

        assertThat(result.started()).isTrue();
        assertThat(result.exitCode()).isEqualTo(1);
        assertThat(result.output()).isEqualTo("api-server [ STOP ]\n");
        assertThat(result.outputComplete()).isTrue();
        assertThat(result.timedOut()).isFalse();
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void officialBashLauncherPidIdentifiesItsRoleJvm(@TempDir Path tempDir) throws Exception {
        runLinuxFixture(tempDir, "status");
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void bashLauncherLifecycleWaitsForOldProcessesAndCreatesNewIdentities(@TempDir Path tempDir) throws Exception {
        runLinuxFixture(tempDir, "lifecycle");
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void stableLinkLauncherIsVerifiedBeforeStop(@TempDir Path tempDir) throws Exception {
        runLinuxFixture(tempDir, "stable-link");
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void launcherWithDeletedBashExecutableStillIdentifiesItsRoleJvm(@TempDir Path tempDir) throws Exception {
        runLinuxFixture(tempDir, "deleted-bash");
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void unrelatedLauncherCannotAuthorizeStatusStartOrStop(@TempDir Path tempDir) throws Exception {
        runLinuxFixture(tempDir, "wrong-parent");
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void launcherMustUseTheOfficialScriptAndRoleWorkingDirectory(@TempDir Path tempDir) throws Exception {
        runLinuxFixture(Files.createDirectory(tempDir.resolve("script")), "wrong-script");
        runLinuxFixture(Files.createDirectory(tempDir.resolve("cwd")), "wrong-cwd");
        runLinuxFixture(Files.createDirectory(tempDir.resolve("retargeted")), "wrong-retargeted-link");
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void directJavaPidRemainsSupported(@TempDir Path tempDir) throws Exception {
        runLinuxFixture(tempDir, "direct-java");
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    @EnabledIfEnvironmentVariable(named = "DS_OFFICIAL343_SCRIPTS", matches = ".+")
    void official343ScriptsCompleteLauncherLifecycle(@TempDir Path tempDir) throws Exception {
        runLinuxFixture(tempDir, "official-lifecycle");
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void fixtureCleansDetachedProcessesAfterFailedAssertion(@TempDir Path tempDir) throws Exception {
        runLinuxFixture(tempDir, "failed-after-start");
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void stopRejectsAStillLiveLauncherAfterItsJavaExits(@TempDir Path tempDir) throws Exception {
        runLinuxFixture(tempDir, "retained-launcher");
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void fixtureCleansDetachedProcessesWhenItsJvmTimesOut(@TempDir Path tempDir) throws Exception {
        AssertionError failure = org.junit.jupiter.api.Assertions.assertThrows(AssertionError.class,
                () -> runLinuxFixture(tempDir, "timeout-after-start", 20));
        assertThat(failure).hasMessageContaining("isolated Linux fixture completed");
        assertThat(Files.exists(tempDir.resolve("detached-started"))).isTrue();
        assertThat(LinuxProcessFixture.fixtureProcesses(tempDir.toRealPath())).isEmpty();
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void reservedTargetBeforeLinkUsesRealUnprivilegedProcInspection(@TempDir Path root) throws Exception {
        runLinuxFixture(root, "reserved-before-link");
    }

    private static void runLinuxFixture(Path root, String scenario) throws Exception {
        runLinuxFixture(root, scenario, 75);
    }

    private static void runLinuxFixture(Path root, String scenario, int timeoutSeconds) throws Exception {
        Path log = root.resolve("fixture.log");
        ProcessBuilder builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin/java").toString(),
                "-DconfigFileName=conf/worker.properties", "-cp", System.getProperty("java.class.path"),
                LinuxProcessFixture.class.getName(), root.toString(), scenario);
        builder.environment().put("DDH_HOME", root.toString());
        Process child = builder.redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertThat(child.waitFor(timeoutSeconds, TimeUnit.SECONDS)).as("isolated Linux fixture completed").isTrue();
            if ("failed-after-start".equals(scenario)) {
                assertThat(child.exitValue()).isNotZero();
                assertThat(Files.readString(log)).contains("intentional fixture failure after detached start");
            } else {
                assertThat(child.exitValue()).withFailMessage(Files.readString(log)).isZero();
            }
            assertThat(LinuxProcessFixture.fixtureProcesses(root)).as("no test process remains").isEmpty();
        } finally {
            child.descendants().forEach(ProcessHandle::destroyForcibly);
            if (child.isAlive()) {
                child.destroyForcibly();
            }
            try {
                child.waitFor(5, TimeUnit.SECONDS);
            } finally {
                LinuxProcessFixture.cleanupFixtureProcesses(root.toRealPath());
            }
        }
    }

    /** Fresh JVM so the public verifier reads only this fixture's install.path. */
    public static final class LinuxProcessFixture {

        public static void main(String[] args) throws Exception {
            Path root = Path.of(args[0]).toRealPath();
            Files.createDirectories(root.resolve("conf"));
            Files.writeString(root.resolve("conf/worker.properties"), "install.path=" + root + "\n");
            if ("reserved-before-link".equals(args[1])) {
                var request = reservedDsTarget("reserved-linux", "ds-reserved");
                assertThat(new ServiceNodeDeployment(root).execute(request).getResult()).isEqualTo(ServiceUpgradeResult.NODE_PREPARED);
                var command = command("AlertServer", "ds-reserved", "alert-server");
                command.setUpgradeId("reserved-linux");
                command.setExpectedPackageSha256(SHA256);
                command.setClusterId(5);
                ExecResult result = DolphinSchedulerRoleStopVerifier.stop(command, LoggerFactory.getLogger(LinuxProcessFixture.class));
                assertThat(result.isSuccess()).withFailMessage(result.getExecOut()).isTrue();
                assertThat(result.getExecOut()).isEqualTo(DolphinSchedulerRoleStopVerifier.VERIFIED_STOP);
                return;
            }
            boolean official = "official-lifecycle".equals(args[1]);
            Path install = root.resolve("apache-dolphinscheduler-" + (official ? "3.4.3" : "3.4.1") + "-bin");
            Path role = install.resolve("alert-server");
            Files.createDirectories(role.resolve("bin"));
            Files.createDirectories(install.resolve("bin"));
            Files.createSymbolicLink(root.resolve("ds"), install);
            Path source = root.resolve("src/org/apache/dolphinscheduler/alert/AlertServer.java");
            Files.createDirectories(source.getParent());
            Files.writeString(source, "package org.apache.dolphinscheduler.alert; "
                    + "public class AlertServer { public static void main(String[] args) throws Exception { "
                    + "Thread.sleep(300000); } }");
            Path classes = root.resolve("classes");
            Files.createDirectories(classes);
            assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, null,
                    "-d", classes.toString(), source.toString())).isZero();
            String java = Path.of(System.getProperty("java.home"), "bin/java").toString();
            Path script = role.resolve("bin/start.sh");
            Files.writeString(script, "#!/bin/bash\nif [ \"$SKIP_JAVA\" = 1 ]; then sleep 300; else\n\""
                    + java + "\" -cp \"" + classes
                    + "\" org.apache.dolphinscheduler.alert.AlertServer\nfi\nprintf 'exited\\n'\n");
            Files.writeString(install.resolve("bin/dolphinscheduler-daemon.sh"),
                    "#!/bin/bash\nroot=\"" + install + "\"\npid=\"$root/alert-server/pid\"\n"
                            + "cd \"$root/alert-server\" || exit 1\n"
                            + "case \"$1\" in\n"
                            + "status) if [ -f \"$pid\" ] && kill -0 \"$(cat \"$pid\")\" 2>/dev/null; then\n"
                            + "printf 'alert-server [ RUNNING ]\\n'; else printf 'alert-server [ STOP ]\\n'; exit 1; fi;;\n"
                            + "start) printf 'start\\n' >> \"$root/actions\"; "
                            + "nohup bash \"$root/alert-server/bin/start.sh\" >/dev/null 2>&1 & echo $! > \"$pid\";;\n"
                            + "stop) printf 'stop\\n' >> \"$root/actions\"; "
                            + "pkill -TERM -P \"$(cat \"$pid\")\"; sleep .1; rm -f \"$pid\";;\nesac\n");
            Files.writeString(install.resolve("bin/control_ds.sh"), "#!/bin/bash\nbash \""
                    + install + "/bin/dolphinscheduler-daemon.sh\" stop alert-server\nbash \""
                    + install + "/bin/dolphinscheduler-daemon.sh\" start alert-server\n");
            if (official) {
                Path scripts = Path.of(System.getenv("DS_OFFICIAL343_SCRIPTS"));
                Files.copy(scripts.resolve("bin/dolphinscheduler-daemon.sh"),
                        install.resolve("bin/dolphinscheduler-daemon.sh"), StandardCopyOption.REPLACE_EXISTING);
                Files.copy(scripts.resolve("alert-server/bin/start.sh"), script,
                        StandardCopyOption.REPLACE_EXISTING);
                Files.createDirectories(role.resolve("conf"));
                Files.createDirectories(role.resolve("libs"));
                Files.writeString(role.resolve("conf/dolphinscheduler_env.sh"),
                        "export JAVA_HOME=\"" + System.getProperty("java.home") + "\"\nexport JAVA_OPTS='-Xms32m -Xmx64m'\n");
                Process jar = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin/jar").toString(),
                        "--create", "--file", role.resolve("libs/fixture.jar").toString(), "-C", classes.toString(), ".").start();
                assertThat(jar.waitFor(10, TimeUnit.SECONDS)).isTrue();
                assertThat(jar.exitValue()).isZero();
            }
            String scenario = args[1];
            if ("retained-launcher".equals(scenario)) {
                Files.writeString(script, Files.readString(script) + "sleep 300\n");
            }
            Path launchScript = script;
            if ("wrong-script".equals(scenario)) {
                launchScript = Files.copy(script, role.resolve("bin/unrelated.sh"));
            } else if ("stable-link".equals(scenario) || "wrong-retargeted-link".equals(scenario)) {
                launchScript = root.resolve("ds/alert-server/bin/start.sh");
            }
            Path bash = Path.of("/bin/bash");
            if ("deleted-bash".equals(scenario)) {
                bash = Files.copy(bash, root.resolve("bash"), StandardCopyOption.COPY_ATTRIBUTES);
            }
            Process launcher = new ProcessBuilder(bash.toString(), launchScript.toString())
                    .directory(("wrong-cwd".equals(scenario) ? root : role).toFile())
                    .redirectErrorStream(true).redirectOutput(root.resolve("role.log").toFile()).start();
            Process unrelated = null;
            List<ProcessHandle> created = new ArrayList<>();
            try {
                Files.writeString(role.resolve("pid"), Long.toString(launcher.pid()));
                ProcessHandle jvm = null;
                for (int n = 0; n < 100 && jvm == null; n++) {
                    jvm = launcher.children().filter(p -> p.info().command().orElse("").endsWith("/java"))
                            .findFirst().orElse(null);
                    if (jvm == null) {
                        Thread.sleep(20);
                    }
                }
                assertThat(jvm).as("real role JVM is a direct child of the launcher").isNotNull();
                assertThat(jvm.pid()).isNotEqualTo(launcher.pid());
                created.add(jvm);
                if ("deleted-bash".equals(scenario)) {
                    Files.delete(bash);
                } else if ("wrong-retargeted-link".equals(scenario)) {
                    Path otherInstall = Files.createDirectory(root.resolve("apache-dolphinscheduler-3.4.3-bin"));
                    Files.delete(root.resolve("ds"));
                    Files.createSymbolicLink(root.resolve("ds"), otherInstall);
                }
                ServiceRoleOperateCommand command = command("AlertServer", install.getFileName().toString(), "alert-server");
                var logger = LoggerFactory.getLogger(LinuxProcessFixture.class);
                if ("direct-java".equals(scenario)) {
                    Files.writeString(role.resolve("pid"), Long.toString(jvm.pid()));
                } else if ("wrong-parent".equals(scenario)) {
                    ProcessBuilder other = new ProcessBuilder("bash", script.toString()).directory(role.toFile());
                    other.environment().put("SKIP_JAVA", "1");
                    unrelated = other.redirectErrorStream(true).redirectOutput(root.resolve("unrelated.log").toFile()).start();
                    Files.writeString(role.resolve("pid"), Long.toString(unrelated.pid()));
                }
                ExecResult status = DolphinSchedulerRoleStopVerifier.status(command, logger);
                if (scenario.startsWith("wrong-")) {
                    assertThat(status.getExecResult()).isFalse();
                    assertThat(DolphinSchedulerRoleStopVerifier.start(command, logger).getExecResult()).isFalse();
                    assertThat(DolphinSchedulerRoleStopVerifier.stop(command, logger).getExecResult()).isFalse();
                    assertThat(Files.exists(install.resolve("actions"))).isFalse();
                    assertThat(jvm.isAlive()).isTrue();
                } else {
                    assertThat(status.getExecResult()).withFailMessage(status.getExecOut()).isTrue();
                }
                if ("stable-link".equals(scenario)) {
                    ExecResult stopped = DolphinSchedulerRoleStopVerifier.stop(command, logger);
                    assertThat(stopped.getExecResult()).withFailMessage(stopped.getExecOut()).isTrue();
                    assertThat(stopped.getExecOut()).isEqualTo(DolphinSchedulerRoleStopVerifier.VERIFIED_STOP);
                    assertThat(launcher.isAlive()).isFalse();
                    assertThat(jvm.isAlive()).isFalse();
                }
                if ("lifecycle".equals(scenario) || official) {
                    ExecResult stopped = DolphinSchedulerRoleStopVerifier.stop(command, logger);
                    assertThat(stopped.getExecOut()).isEqualTo(DolphinSchedulerRoleStopVerifier.VERIFIED_STOP);
                    assertThat(stopped.getExecResult()).isTrue();
                    assertThat(launcher.isAlive()).isFalse();
                    assertThat(jvm.isAlive()).isFalse();
                    assertThat(Files.exists(role.resolve("pid"))).isFalse();
                    ExecResult started = DolphinSchedulerRoleStopVerifier.start(command, logger);
                    assertThat(started.getExecResult()).withFailMessage(started.getExecOut()).isTrue();
                    ProcessHandle nextLauncher = ProcessHandle.of(Long.parseLong(Files.readString(role.resolve("pid")).trim()))
                            .orElseThrow();
                    created.add(nextLauncher);
                    nextLauncher.descendants().forEach(created::add);
                    ExecResult restarted = DolphinSchedulerRoleStopVerifier.restart(command, logger);
                    assertThat(restarted.getExecResult()).withFailMessage(restarted.getExecOut()).isTrue();
                    assertThat(nextLauncher.isAlive()).isFalse();
                    ProcessHandle lastLauncher = ProcessHandle.of(Long.parseLong(Files.readString(role.resolve("pid")).trim()))
                            .orElseThrow();
                    created.add(lastLauncher);
                    lastLauncher.descendants().forEach(created::add);
                    assertThat(lastLauncher.pid()).isNotEqualTo(nextLauncher.pid());
                    assertThat(DolphinSchedulerRoleStopVerifier.stop(command, logger).getExecResult()).isTrue();
                    assertThat(created).allMatch(p -> !p.isAlive());
                }
                if ("failed-after-start".equals(scenario) || "timeout-after-start".equals(scenario)) {
                    assertThat(DolphinSchedulerRoleStopVerifier.stop(command, logger).getExecResult()).isTrue();
                    assertThat(DolphinSchedulerRoleStopVerifier.start(command, logger).getExecResult()).isTrue();
                    if ("timeout-after-start".equals(scenario)) {
                        Files.createFile(root.resolve("detached-started"));
                        Thread.sleep(300000);
                    }
                    throw new AssertionError("intentional fixture failure after detached start");
                }
                if ("retained-launcher".equals(scenario)) {
                    ExecResult stopped = DolphinSchedulerRoleStopVerifier.stop(command, logger);
                    assertThat(stopped.getExecResult()).isFalse();
                    assertThat(stopped.getExecOut()).doesNotContain(DolphinSchedulerRoleStopVerifier.VERIFIED_STOP);
                    assertThat(jvm.isAlive()).isFalse();
                    assertThat(launcher.isAlive()).isTrue();
                    assertThat(Files.exists(role.resolve("pid"))).isFalse();
                }
            } finally {
                created.forEach(ProcessHandle::destroyForcibly);
                if (unrelated != null) {
                    unrelated.descendants().forEach(ProcessHandle::destroyForcibly);
                    unrelated.destroyForcibly();
                }
                launcher.descendants().forEach(ProcessHandle::destroy);
                launcher.destroy();
                if (!launcher.waitFor(5, TimeUnit.SECONDS)) {
                    launcher.descendants().forEach(ProcessHandle::destroyForcibly);
                    launcher.destroyForcibly();
                }
                cleanupFixtureProcesses(root);
            }
        }

        private static void cleanupFixtureProcesses(Path root) throws InterruptedException {
            // daemon-launched processes can be reparented; fixture cwd is the ownership boundary.
            for (int n = 0; n < 100; n++) {
                List<ProcessHandle> remaining = fixtureProcesses(root);
                if (remaining.isEmpty()) {
                    break;
                }
                remaining.forEach(ProcessHandle::destroyForcibly);
                Thread.sleep(50);
            }
            assertThat(fixtureProcesses(root)).as("all fixture processes exited").isEmpty();
        }

        private static List<ProcessHandle> fixtureProcesses(Path root) {
            return ProcessHandle.allProcesses().filter(process -> process.pid() != ProcessHandle.current().pid())
                    .filter(process -> {
                        try {
                            return Path.of("/proc", Long.toString(process.pid()), "cwd").toRealPath().startsWith(root);
                        } catch (IOException e) {
                            return false;
                        }
                    }).toList();
        }
    }

    @Test
    void acceptsSymlinkLauncherPathAndDeletedBashExecutable(@TempDir Path root) throws Exception {
        Path realInstall = Files.createDirectories(root.resolve("apache-dolphinscheduler-3.4.3-bin/master-server/bin"));
        Path realRoleDir = realInstall.getParent().toRealPath();
        Path realStartScript = realRoleDir.resolve("bin/start.sh");
        Files.writeString(realStartScript, "#!/usr/bin/env bash\n");
        Path stableLink = root.resolve("ds");
        Files.createSymbolicLink(stableLink, root.resolve("apache-dolphinscheduler-3.4.3-bin"));

        Path symlinkScriptArg = stableLink.resolve("master-server/bin/start.sh");
        Path launcher = procProcess(Files.createDirectory(root.resolve("proc")), 4321, Path.of("/usr/bin/bash (deleted)"),
                realRoleDir, "bash\0" + symlinkScriptArg + "\0");

        assertThat(DolphinSchedulerRoleStopVerifier.isVerifiedLauncherProcess(
                launcher, realRoleDir, realStartScript)).isTrue();
    }

    @Test
    void skipsUnrelatedProcAccessDeniedButFailsClosedOnTargetRoleAccessDenied(@TempDir Path root) throws Exception {
        Path procRoot = Files.createDirectories(root.resolve("proc"));
        Path unrelated = procProcess(procRoot, 100, Map.of("cmdline", "root-daemon\0"));
        Path unrelatedCmdline = unrelated.resolve("cmdline");
        Files.createSymbolicLink(unrelated.resolve("exe"), Path.of("/sbin/init"));
        Files.setPosixFilePermissions(unrelatedCmdline, EnumSet.noneOf(PosixFilePermission.class));

        try {
            DolphinSchedulerRoleStopVerifier.ProcessSnapshot snapshot =
                    DolphinSchedulerRoleStopVerifier.inspectLinuxProcesses(
                            procRoot, "org.apache.dolphinscheduler.server.master.MasterServer", 999L);
            assertThat(snapshot.known()).isTrue();
            assertThat(snapshot.processes()).isEmpty();

            Path daemonCmdline = procProcess(procRoot, 999, Map.of("cmdline", "hidden")).resolve("cmdline");
            Files.setPosixFilePermissions(daemonCmdline, EnumSet.noneOf(PosixFilePermission.class));

            DolphinSchedulerRoleStopVerifier.ProcessSnapshot blockedSnapshot =
                    DolphinSchedulerRoleStopVerifier.inspectLinuxProcesses(
                            procRoot, "org.apache.dolphinscheduler.server.master.MasterServer", 999L);
            assertThat(blockedSnapshot.known()).isFalse();
        } finally {
            Files.setPosixFilePermissions(unrelatedCmdline, EnumSet.of(PosixFilePermission.OWNER_READ));
            Path daemonDir = procRoot.resolve("999");
            if (Files.exists(daemonDir.resolve("cmdline"))) {
                Files.setPosixFilePermissions(daemonDir.resolve("cmdline"),
                        EnumSet.of(PosixFilePermission.OWNER_READ));
            }
        }
    }

    private static final class Fixture {

        private final Path installDir;

        private final Path stableLink;

        private final Path roleDir;

        private final Path procRoot;

        private final ServiceRoleOperateCommand command;

        private final List<String> actions = new ArrayList<>();

        private final AtomicReference<List<DolphinSchedulerRoleStopVerifier.RoleProcess>> processes =
                new AtomicReference<>(List.of());

        private final AtomicReference<Boolean> processesKnown = new AtomicReference<>(true);

        private final DolphinSchedulerRoleStopVerifier verifier;

        private String status = "STOP";

        private int stoppedExitCode;

        private DolphinSchedulerRoleStopVerifier.CommandOutcome stopOutcome = success();

        private TestAction onStart = () -> {
        };

        private TestAction onStop = () -> {
        };

        private TestAction onRestart = () -> {
        };

        static Fixture crashedWorker(Path root) throws IOException {
            Fixture worker = new Fixture(root, "WorkerServer");
            worker.stoppedExitCode = 1;
            worker.writePid(850117L);
            return worker;
        }

        Fixture(Path root, String roleName) throws IOException {
            this.installDir = root.resolve("apache-ds-343-test");
            this.stableLink = root.resolve("ds");
            this.procRoot = Files.createDirectory(root.resolve("proc"));
            Files.createDirectory(procRoot.resolve("self"));
            String processName = switch (roleName) {
                case "MasterServer" -> "master-server";
                case "ApiServer" -> "api-server";
                case "WorkerServer" -> "worker-server";
                case "AlertServer" -> "alert-server";
                default -> throw new IllegalArgumentException("unknown test role " + roleName);
            };
            Path requestedRoleDir = installDir.resolve(processName);
            Files.createDirectories(requestedRoleDir.resolve("bin"));
            Files.createDirectories(installDir.resolve("bin"));
            Files.writeString(installDir.resolve("bin/dolphinscheduler-daemon.sh"), "#!/usr/bin/env bash\n");
            Files.writeString(installDir.resolve("bin/control_ds.sh"), "#!/usr/bin/env bash\n");
            Files.createSymbolicLink(stableLink, installDir);
            this.roleDir = requestedRoleDir.toRealPath();
            this.command = command(roleName, installDir.getFileName().toString(), processName);
            this.verifier = new DolphinSchedulerRoleStopVerifier((runner, path, runAs) -> {
                String action = runner.getArgs().get(0);
                actions.add(action);
                if ("status".equals(action)) {
                    return new DolphinSchedulerRoleStopVerifier.CommandOutcome(true, "STOP".equals(status) ? stoppedExitCode : 0,
                            processName + " [ " + status + " ]\n", false, true);
                }
                if ("start".equals(action)) {
                    onStart.run();
                    return success();
                }
                if ("stop".equals(action)) {
                    onStop.run();
                    return stopOutcome;
                }
                if ("restart".equals(action)) {
                    onRestart.run();
                    return success();
                }
                return new DolphinSchedulerRoleStopVerifier.CommandOutcome(false, -1, "", false, true);
            }, (className, daemonPid) -> new DolphinSchedulerRoleStopVerifier.ProcessSnapshot(processesKnown.get(), processes.get()),
                    root, procRoot, 1, Duration.ZERO, Duration.ZERO);
        }

        void running(long pid, long startTime) throws IOException {
            status = "RUNNING";
            processes.set(List.of(process(pid, startTime)));
            writePid(pid);
        }

        void stopped() {
            status = "STOP";
            processes.set(List.of());
        }

        DolphinSchedulerRoleStopVerifier.RoleProcess process(long pid, long startTime) {
            return new DolphinSchedulerRoleStopVerifier.RoleProcess(
                    new DolphinSchedulerRoleStopVerifier.ProcessIdentity(pid, startTime), roleDir);
        }

        void writePid(long pid) throws IOException {
            Files.writeString(pidFile(), Long.toString(pid));
        }

        Path pidFile() {
            return roleDir.resolve("pid");
        }

        private static DolphinSchedulerRoleStopVerifier.CommandOutcome success() {
            return new DolphinSchedulerRoleStopVerifier.CommandOutcome(true, 0, "", false, true);
        }
    }

    private static ServiceUpgradeRequest reservedDsTarget(String upgradeId, String directory) {
        return upgradeRequest(ServiceUpgradeOperation.PREPARE_NODE, upgradeId, 5, 17)
                .setNodeKind(ServiceNodeKind.ADDED).setServiceName("DS")
                .setTargetInstallDir(directory).setStableLink("ds").setSourceProgramVersion("3.4.1")
                .setTargetPackageSha256(SHA256).build();
    }

    private static ServiceRoleOperateCommand command(String roleName, String installDir, String processName) {
        ServiceRoleOperateCommand command = new ServiceRoleOperateCommand();
        command.setServiceName("DS");
        command.setServiceRoleName(roleName);
        command.setDecompressPackageName(installDir);
        command.setStatusRunner(runner("status", processName));
        command.setStartRunner(runner("start", processName));
        command.setStopRunner(runner("stop", processName));
        ServiceRoleRunner restart = new ServiceRoleRunner();
        restart.setProgram("bin/control_ds.sh");
        restart.setArgs(List.of("restart", processName));
        restart.setTimeout("60");
        command.setRestartRunner(restart);
        return command;
    }

    private static ServiceRoleRunner runner(String action, String processName) {
        ServiceRoleRunner runner = new ServiceRoleRunner();
        runner.setProgram("bin/dolphinscheduler-daemon.sh");
        runner.setArgs(List.of(action, processName));
        runner.setTimeout("60");
        return runner;
    }

    @FunctionalInterface
    private interface TestAction {
        void run() throws Exception;
    }
}
