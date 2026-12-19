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
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

import com.datasophon.common.command.ServiceRoleOperateCommand;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.model.DsCommandIdentity;
import com.datasophon.common.model.RunAs;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.grpc.api.ServiceNodeKind;
import com.datasophon.grpc.api.ServiceRecoveryStage;
import com.datasophon.grpc.api.ServiceUpgradeOperation;
import com.datasophon.grpc.api.ServiceUpgradeRequest;
import com.datasophon.grpc.api.ServiceUpgradeResult;

import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.UserPrincipal;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

class OtelCollectorRoleStopVerifierTest {

    @TempDir
    Path root;
    Path proc;
    Path target;
    DsCommandExecutionJournal.RecoveryGrant grant;
    OtelCollectorRoleStopVerifier verifier;
    AtomicInteger scriptCalls;

    @BeforeEach
    void prepareReservedTarget() throws Exception {
        root = root.toRealPath();
        Files.createDirectory(root.resolve("otel-0.156.0"));
        Files.createSymbolicLink(root.resolve("otelcollector"), Path.of("otel-0.156.0"));
        var request = ServiceUpgradeRequest.newBuilder().setOperation(ServiceUpgradeOperation.PREPARE_NODE)
                .setClusterId(5).setServiceInstanceId(17).setUpgradeId("upgrade").setServiceName("OTELCOLLECTOR")
                .setTargetPackageSha256("a".repeat(64)).setNodeKind(ServiceNodeKind.EXISTING)
                .setSourceProgramVersion("0.156.0").setCurrentInstallDir("otel-0.156.0")
                .setTargetInstallDir("otel-0.157.0").setStableLink("otelcollector")
                .setOriginalCommandId("original").setNodePlanDigest("b".repeat(64))
                .addPinnedSourceRoles("OtelCollector").addPinnedTargetRoles("OtelCollector").build();
        assertThat(new ServiceNodeDeployment(root).execute(request).getResult()).isEqualTo(ServiceUpgradeResult.NODE_PREPARED);
        var journal = new DsCommandExecutionJournal(root.resolve("journal"));
        journal.open(new DsCommandIdentity(5, 17, "upgrade", "original"));
        grant = journal.openRecovery(new DsCommandIdentity(5, 17, "upgrade", "recovery"),
                DsCommandExecutionJournal.RecoveryGrantSpec.from(request));
        target = root.resolve("otel-0.157.0");
        proc = Files.createDirectory(root.resolve("proc"));
        Files.createDirectory(proc.resolve("self"));
        verifier = new OtelCollectorRoleStopVerifier(root, proc);
        scriptCalls = new AtomicInteger();
    }

    private ServiceRoleOperateCommand command() {
        var command = new ServiceRoleOperateCommand();
        command.setClusterId(5);
        command.setServiceName("OTELCOLLECTOR");
        command.setServiceRoleName("OtelCollector");
        command.setCommandType(CommandType.STOP_SERVICE);
        command.setUpgradeId("upgrade");
        command.setExpectedPackageSha256("a".repeat(64));
        command.setDecompressPackageName("otel-0.157.0");
        command.setDsCommandIdentity(grant.identity());
        return command;
    }

    @Test
    void retainedSourceUsesPhysicalEvidenceAndNeverAReservedReceipt() throws Exception {
        var cmd = command();
        cmd.setUpgradeId(null);
        cmd.setExpectedPackageSha256(null);
        cmd.setDecompressPackageName("otel-0.156.0");
        Path source = root.resolve(cmd.getDecompressPackageName());
        Path binary = Files.writeString(source.resolve("otelcol-contrib"), "");
        Files.writeString(source.resolve("control.sh"), "exit 1");
        Path pid = Files.createDirectory(source.resolve("pid")).resolve("otelcol.pid");
        var absent = verifier.sourceStatus(cmd);
        assertThat(absent.isSuccess()).isFalse();
        assertThat(absent.getExecOut()).isEqualTo("STOP_VERIFIED");
        var stopped = verifier.stopSource(cmd, () -> {
            throw new AssertionError("already stopped");
        });
        assertThat(stopped.isSuccess()).isTrue();
        assertThat(stopped.getExecOut()).isEqualTo("STOP_VERIFIED");
        Files.writeString(pid, "bad");
        assertThat(verifier.sourceStatus(cmd).getExecOut()).isNotEqualTo("STOP_VERIFIED");
        Files.delete(pid);
        Path live = process(binary, source, binary + "\0");
        assertThat(verifier.sourceStatus(cmd).getExecOut()).isNotEqualTo("STOP_VERIFIED");
        Files.writeString(pid, live.getFileName().toString());
        assertThat(verifier.sourceStatus(cmd).isSuccess()).isTrue();
        Files.delete(live.resolve("exe"));
        Files.createSymbolicLink(live.resolve("exe"), root.resolve("another-program"));
        assertThat(verifier.stopSource(cmd, () -> {
            throw new AssertionError("wrong PID");
        }).isSuccess()).isFalse();
        cmd.setDecompressPackageName("../other");
        assertThat(verifier.sourceStatus(cmd).getExecOut()).isNotEqualTo("STOP_VERIFIED");
        assertThat(verifier.sourceStatus(command()).getExecOut()).isNotEqualTo("STOP_VERIFIED");
    }

    private ExecResult verify() {
        return verify(command());
    }

    private ExecResult verify(ServiceRoleOperateCommand command) {
        return verifier.verifyReservedStop(command, grant, () -> {
            scriptCalls.incrementAndGet();
            return ExecResult.success("script reported stopped");
        }, LoggerFactory.getLogger(getClass()));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void missingScriptRequiresPhysicalProofBeforeAndAfterCreateLink(boolean linked) throws Exception {
        if (linked) {
            Files.createSymbolicLink(root.resolve("otelcollector"), target.getFileName());
        }
        var result = verify();
        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getExecOut()).isEqualTo("OTEL_RESERVED_STOP_VERIFIED");
        assertThat(scriptCalls).hasValue(0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"service", "role", "stage", "upgrade", "digest", "directory", "hooks", "identity"})
    void rejectsRequestsOutsideTheExactRecoveryScope(String changed) {
        var command = command();
        switch (changed) {
            case "service" -> command.setServiceName("DS");
            case "role" -> command.setServiceRoleName("otelcollector");
            case "stage" -> grant = new DsCommandExecutionJournal.RecoveryGrant(grant.identity(), grant.spec(), ServiceRecoveryStage.RECOVERY_RESTORE_AND_START);
            case "upgrade" -> command.setUpgradeId("other");
            case "digest" -> command.setExpectedPackageSha256("c".repeat(64));
            case "directory" -> command.setDecompressPackageName("otel-0.156.0");
            case "hooks" -> command.setHooks(List.of(new com.datasophon.common.model.HookConfig()));
            case "identity" -> command.setDsCommandIdentity(null);
            default -> throw new AssertionError(changed);
        }
        assertThat(verify(command).isSuccess()).isFalse();
        assertThat(scriptCalls).hasValue(0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"file", "directory", "symlink"})
    void missingScriptWithAnyPidEntryIsUnproven(String kind) throws Exception {
        Path pid = Files.createDirectory(target.resolve("pid")).resolve("otelcol.pid");
        switch (kind) {
            case "file" -> Files.writeString(pid, "123");
            case "directory" -> Files.createDirectory(pid);
            case "symlink" -> Files.createSymbolicLink(pid, Path.of("missing"));
            default -> throw new AssertionError(kind);
        }
        assertThat(verify().isSuccess()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"source", "file", "dangling"})
    void stableLinkMustBeAbsentOrResolveToTheTarget(String kind) throws Exception {
        Path link = root.resolve("otelcollector");
        if ("file".equals(kind)) {
            Files.writeString(link, "not a symlink");
        } else {
            Files.createSymbolicLink(link, Path.of("source".equals(kind) ? "otel-0.156.0" : "missing"));
        }
        assertThat(verify().isSuccess()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"upgradeId", "targetPackageSha256", "serviceName", "clusterId", "serviceInstanceId", "targetInstallDir"})
    void allOwnerDimensionsMustMatch(String key) throws Exception {
        replaceProperty(target.resolve(ServiceNodeDeployment.OWNER_MARKER), key, "foreign");
        assertThat(verify().isSuccess()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "symlink", "phase", "inode"})
    void requiresTheOriginalNodeRecordAndTargetInode(String changed) throws Exception {
        Path state = root.resolve(ServiceNodeDeployment.STATE_DIRECTORY).resolve("upgrade.properties");
        switch (changed) {
            case "missing" -> Files.delete(state);
            case "symlink" -> {
                Path copy = root.resolve("record-copy");
                Files.move(state, copy);
                Files.createSymbolicLink(state, copy);
            }
            case "phase" -> replaceProperty(state, "phase", "RESTORED");
            case "inode" -> {
                Path old = root.resolve("old-target");
                Files.move(target, old);
                Files.createDirectory(target);
                Files.copy(old.resolve(ServiceNodeDeployment.OWNER_MARKER), target.resolve(ServiceNodeDeployment.OWNER_MARKER));
            }
            default -> throw new AssertionError(changed);
        }
        assertThat(verify().isSuccess()).isFalse();
    }

    @Test
    void targetDirectoryCannotBeASymlink() throws Exception {
        Path moved = root.resolve("moved-target");
        Files.move(target, moved);
        Files.createSymbolicLink(target, moved);
        assertThat(verify().isSuccess()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"exe", "deleted", "spoofed", "cwd", "config"})
    void rejectsTargetProcessesRegardlessOfPidAndArgumentSpoofing(String kind) throws Exception {
        Path outside = Files.createDirectory(root.resolve("unrelated"));
        Path executable = outside.resolve("otelcol-contrib");
        Files.writeString(executable, "");
        String argv = executable + "\0";
        if ("config".equals(kind)) {
            argv += "--config=" + root.resolve("otelcollector/config/otelcol.yaml") + "\0";
        }
        if ("spoofed".equals(kind)) {
            argv = "innocent-name\0";
        }
        if (List.of("exe", "deleted", "spoofed").contains(kind)) {
            executable = Path.of(target.resolve("otelcol-contrib") + ("deleted".equals(kind) ? " (deleted)" : ""));
        }
        process(executable, "cwd".equals(kind) ? target : outside, argv);
        assertThat(verify().isSuccess()).isFalse();
    }

    @Test
    void unrelatedCollectorRequiresReadableExeCwdAndArguments() throws Exception {
        Path outside = Files.createDirectory(root.resolve("unrelated"));
        Path executable = Files.writeString(outside.resolve("otelcol-contrib"), "");
        process(executable, outside, executable + "\0--config=" + outside.resolve("config.yaml") + "\0");
        assertThat(verify().isSuccess()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"cmdline", "exe", "cwd"})
    void unreadableCollectorEvidenceIsUnknown(String entry) throws Exception {
        Path outside = Files.createDirectory(root.resolve("unrelated"));
        Path executable = Files.writeString(outside.resolve("otelcol-contrib"), "");
        Path directory = process(executable, outside, executable + "\0");
        try (var fs = mockStatic(Files.class, CALLS_REAL_METHODS)) {
            if ("cmdline".equals(entry)) {
                fs.when(() -> Files.readAllBytes(directory.resolve(entry))).thenThrow(new AccessDeniedException(entry));
            } else {
                fs.when(() -> Files.readSymbolicLink(directory.resolve(entry))).thenThrow(new AccessDeniedException(entry));
            }
            assertThat(verify().isSuccess()).isFalse();
        }
    }

    @Test
    void absentProcIsUnknown() {
        verifier = new OtelCollectorRoleStopVerifier(root, root.resolve("missing-proc"));
        assertThat(verify().isSuccess()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"same-user", "foreign-user", "run-as", "kernel", "empty-user", "zombie", "unreadable-status"})
    void unreadableExeOnlySkipsProvenUnrelatedForeignOrKernelProcesses(String kind) throws Exception {
        boolean empty = List.of("kernel", "empty-user", "zombie", "unreadable-status").contains(kind);
        Path directory = process(Path.of("/usr/bin/sleep"), root, empty ? "" : "sleep\0");
        Files.writeString(directory.resolve("status"), "Name:\ttest\nState:\t" + ("zombie".equals(kind) ? "Z" : "S")
                + "\nPPid:\t" + ("kernel".equals(kind) ? "2" : "1") + "\n" + ("kernel".equals(kind) ? "" : "VmSize:\t10 kB\n"));
        var command = command();
        if ("run-as".equals(kind)) {
            var runAs = new RunAs();
            runAs.setUser("another-user");
            command.setRunAs(runAs);
        }
        try (var fs = mockStatic(Files.class, CALLS_REAL_METHODS)) {
            fs.when(() -> Files.readSymbolicLink(directory.resolve("exe"))).thenThrow(new AccessDeniedException("exe"));
            if (List.of("foreign-user", "run-as", "kernel").contains(kind)) {
                UserPrincipal self = () -> "self";
                UserPrincipal foreign = () -> "foreign";
                fs.when(() -> Files.getOwner(proc.resolve("self"))).thenReturn(self);
                fs.when(() -> Files.getOwner(directory)).thenReturn(foreign);
            }
            if ("unreadable-status".equals(kind)) {
                fs.when(() -> Files.readString(directory.resolve("status"))).thenThrow(new AccessDeniedException("status"));
            }
            assertThat(verify(command).isSuccess()).isEqualTo(List.of("foreign-user", "kernel", "zombie").contains(kind));
        }
    }

    @Test
    void existingScriptStopMustSucceedAndBeFollowedByPhysicalProof() throws Exception {
        Files.writeString(target.resolve("control.sh"), "script");
        var result = verify();
        assertThat(result.isSuccess()).isTrue();
        assertThat(scriptCalls).hasValue(1);
        process(target.resolve("otelcol-contrib"), target, "spoofed\0");
        assertThat(verify().isSuccess()).isFalse();
        assertThat(scriptCalls).hasValue(2);
    }

    @Test
    void scriptErrorsOrReplacementCannotBecomeStopProof() throws Exception {
        Path control = Files.writeString(target.resolve("control.sh"), "broken");
        assertThat(verifier.verifyReservedStop(command(), grant, () -> ExecResult.error("broken script"),
                LoggerFactory.getLogger(getClass())).isSuccess()).isFalse();
        Files.delete(control);
        Files.createSymbolicLink(control, root.resolve("missing"));
        assertThat(verify().isSuccess()).isFalse();
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void realLinuxTargetProcessCanNeverBeReportedStopped() throws Exception {
        Path binary = Files.copy(Path.of("/bin/sleep"), target.resolve("otelcol-contrib"));
        assertThat(binary.toFile().setExecutable(true)).isTrue();
        verifier = new OtelCollectorRoleStopVerifier(root, Path.of("/proc"));
        Process process = new ProcessBuilder(binary.toString(), "30").directory(target.toFile()).start();
        try {
            assertThat(verify().isSuccess()).isFalse();
        } finally {
            process.destroyForcibly().waitFor();
        }
        var stopped = verify();
        if (stopped.isSuccess()) {
            assertThat(stopped.getExecOut()).isEqualTo("OTEL_RESERVED_STOP_VERIFIED");
        } else {
            assertThat(stopped.getExecOut()).contains("Linux process information is unavailable");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"cmdline", "exe", "cwd"})
    void missingEvidenceForAStillLiveProcessIsUnknown(String entry) throws Exception {
        Process child = new ProcessBuilder("sleep", "30").start();
        try {
            Path directory = Files.createDirectory(proc.resolve(Long.toString(child.pid())));
            if (!"cmdline".equals(entry)) {
                Files.writeString(directory.resolve("cmdline"), "otelcol-contrib\0");
            }
            if ("cwd".equals(entry)) {
                Files.createSymbolicLink(directory.resolve("exe"), Path.of("/usr/bin/otelcol-contrib"));
            }
            assertThat(verify().isSuccess()).isFalse();
        } finally {
            child.destroyForcibly().waitFor();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"cmdline", "exe"})
    void disappearedProcessMayBeSkippedOnlyAfterExit(String entry) throws Exception {
        Path directory = Files.createDirectory(proc.resolve("1987654321"));
        if ("exe".equals(entry)) {
            Files.writeString(directory.resolve("cmdline"), "otelcol-contrib\0");
        }
        assertThat(verify().isSuccess()).isTrue();
    }

    @Test
    void replacingTargetDuringScriptStopCannotProduceProof() throws Exception {
        Files.writeString(target.resolve("control.sh"), "script");
        var stopped = verifier.verifyReservedStop(command(), grant, () -> {
            Path old = root.resolve("replaced-target");
            Files.move(target, old);
            Files.createDirectory(target);
            Files.copy(old.resolve(ServiceNodeDeployment.OWNER_MARKER), target.resolve(ServiceNodeDeployment.OWNER_MARKER));
            return ExecResult.success("script stopped");
        }, LoggerFactory.getLogger(getClass()));
        assertThat(stopped.isSuccess()).isFalse();
    }

    @Test
    void aScriptAppearingDuringMissingScriptScanInvalidatesProof() throws Exception {
        try (var fs = mockStatic(Files.class, CALLS_REAL_METHODS)) {
            fs.when(() -> Files.list(proc)).thenAnswer(call -> {
                Files.writeString(target.resolve("control.sh"), "appeared during scan");
                return java.util.stream.Stream.<Path>empty();
            });
            assertThat(verify().isSuccess()).isFalse();
        }
    }

    @Test
    void ordinaryStopOwnershipStillRejectsReservedCollector() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> ServiceNodeDeployment.withUpgradeStopOwnership(root, command(),
                () -> ExecResult.success("must not execute"))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void onlyTheExactCollectorRoleIsSupportedAndAGrantIsRequired() {
        assertThat(OtelCollectorRoleStopVerifier.supports(null)).isFalse();
        var command = command();
        command.setServiceName("otelcollector");
        assertThat(OtelCollectorRoleStopVerifier.supports(command)).isTrue();
        command.setServiceRoleName("otelcollector");
        assertThat(OtelCollectorRoleStopVerifier.supports(command)).isFalse();
        assertThat(verifier.verifyReservedStop(command(), null, () -> ExecResult.success("not authorized"),
                LoggerFactory.getLogger(getClass())).isSuccess()).isFalse();
    }

    @Test
    void targetReservedRecordIsAnAllowedPreparedPhase() throws Exception {
        replaceProperty(root.resolve(ServiceNodeDeployment.STATE_DIRECTORY).resolve("upgrade.properties"), "phase", "TARGET_RESERVED");
        assertThat(verify().isSuccess()).isTrue();
    }

    @Test
    void ownerMarkerSymlinkCannotAuthenticateTheTarget() throws Exception {
        Path owner = target.resolve(ServiceNodeDeployment.OWNER_MARKER);
        Path saved = root.resolve("owner-copy");
        Files.move(owner, saved);
        Files.createSymbolicLink(owner, saved);
        assertThat(verify().isSuccess()).isFalse();
    }

    // SB-01..SB-03: independent physical Collector instance with the same directory name.
    @ParameterizedTest(name = "SB-0{0}: independent same-basename Collector")
    @ValueSource(ints = {1, 2, 3})
    void sameBasenameCollectorWithProvenAbsolutePathsIsIndependent(int scenario) throws Exception {
        Path other = otherCollector();
        Path config = other.resolve("config/otelcol.yaml");
        if (scenario == 3) {
            config = Files.createSymbolicLink(other.resolve("config/current.yaml"), config);
        }
        process(other.resolve("otelcol-contrib"), other, other.resolve("otelcol-contrib") + "\0"
                + (scenario == 2 ? "--config\0" : "--config=") + config + "\0");
        var result = verify();
        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getExecOut()).isEqualTo("OTEL_RESERVED_STOP_VERIFIED");
        assertThat(scriptCalls).hasValue(0);
    }

    // SB-04..SB-14: every ambiguous or target-related argument must remain fail-closed.
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"SB-04-target", "SB-05-stable", "SB-06-relative", "SB-06-dot-relative",
            "SB-07-parent", "SB-07-dot", "SB-08-link-to-target", "SB-09-link-back",
            "SB-10-missing", "SB-10-dangling", "SB-11-uri", "SB-11-colon", "SB-11-comma",
            "SB-11-semicolon", "SB-11-space", "SB-11-control", "SB-11-short-option",
            "SB-11-text", "SB-12-argv0", "SB-13-deleted", "SB-14-cwd", "SB-14-shell",
            "SB-14-ancestor", "SB-14-descendant"})
    void sameBasenameCannotHideTargetOrAmbiguousEvidence(String scenario) throws Exception {
        Path other = otherCollector();
        Path executable = other.resolve("otelcol-contrib");
        Path cwd = other;
        String argv0 = executable.toString();
        String config = "--config=" + other.resolve("config/otelcol.yaml");
        Path targetConfig = Files.createDirectories(target.resolve("config")).resolve("otelcol.yaml");
        Files.writeString(targetConfig, "target");
        switch (scenario) {
            case "SB-04-target" -> config = "--config=" + targetConfig;
            case "SB-05-stable" -> {
                Files.createSymbolicLink(root.resolve("otelcollector"), target);
                config = "--config=" + root.resolve("otelcollector/config/otelcol.yaml");
            }
            case "SB-06-relative" -> config = "--config=otel-0.157.0/config/otelcol.yaml";
            case "SB-06-dot-relative" -> config = "./otel-0.157.0/config/otelcol.yaml";
            case "SB-07-parent" -> config = "--config=" + other + "/config/../config/otelcol.yaml";
            case "SB-07-dot" -> config = "--config=" + other + "/config/./otelcol.yaml";
            case "SB-08-link-to-target" -> config = "--config=" + Files.createSymbolicLink(other.resolve("config/target.yaml"), targetConfig);
            case "SB-09-link-back" -> config = "--config=" + Files.createSymbolicLink(target.resolve("back.yaml"), other.resolve("config/otelcol.yaml"));
            case "SB-10-missing" -> config = "--config=" + other.resolve("config/missing.yaml");
            case "SB-10-dangling" -> config = "--config=" + Files.createSymbolicLink(other.resolve("config/dangling.yaml"), other.resolve("missing.yaml"));
            case "SB-11-uri" -> config = "--config=file:" + other.resolve("config/otelcol.yaml");
            case "SB-11-colon" -> config += ":" + other.resolve("config/otelcol.yaml");
            case "SB-11-comma" -> config += ",other";
            case "SB-11-semicolon" -> config += ";other";
            case "SB-11-space" -> config += " other";
            case "SB-11-control" -> config += "\tother";
            case "SB-11-short-option" -> config = "-c=" + other.resolve("config/otelcol.yaml");
            case "SB-11-text" -> config = "--extra=foo " + other.resolve("config/otelcol.yaml");
            case "SB-12-argv0" -> argv0 = Files.writeString(other.resolve("other-bin"), "spoof").toString();
            case "SB-13-deleted" -> executable = Path.of(executable + " (deleted)");
            case "SB-14-cwd" -> cwd = root;
            case "SB-14-shell" -> {
                executable = Files.writeString(other.resolve("sh"), "shell");
                argv0 = executable.toString();
            }
            case "SB-14-ancestor" -> {
                executable = Files.writeString(root.resolve("otelcol-contrib"), "collector");
                cwd = root;
                argv0 = executable.toString();
            }
            case "SB-14-descendant" -> {
                cwd = Files.createDirectory(target.resolve("nested"));
                executable = Files.writeString(cwd.resolve("otelcol-contrib"), "collector");
                argv0 = executable.toString();
            }
            default -> throw new AssertionError(scenario);
        }
        process(executable, cwd, argv0 + "\0" + config + "\0");
        assertThat(verify().isSuccess()).isFalse();
    }

    @Test
    void sb15UnreadableConfigNeverProvesAnIndependentInstance() throws Exception {
        Path other = otherCollector();
        Path configDir = other.resolve("config");
        process(other.resolve("otelcol-contrib"), other, other.resolve("otelcol-contrib") + "\0--config="
                + configDir.resolve("otelcol.yaml") + "\0");
        var permissions = Files.getPosixFilePermissions(configDir);
        try {
            Files.setPosixFilePermissions(configDir, java.util.Set.of());
            assertThat(verify().isSuccess()).isFalse();
        } finally {
            Files.setPosixFilePermissions(configDir, permissions);
        }
    }

    @ParameterizedTest(name = "SB-16: inaccessible {0}")
    @ValueSource(strings = {"cmdline", "exe", "cwd"})
    void sb16SameBasenameCannotExemptUnreadableProcessEvidence(String entry) throws Exception {
        Path other = otherCollector();
        Path directory = process(other.resolve("otelcol-contrib"), other, other.resolve("otelcol-contrib")
                + "\0--config=" + other.resolve("config/otelcol.yaml") + "\0");
        try (var fs = mockStatic(Files.class, CALLS_REAL_METHODS)) {
            if ("cmdline".equals(entry)) {
                fs.when(() -> Files.readAllBytes(directory.resolve(entry))).thenThrow(new AccessDeniedException("hidepid"));
            } else {
                fs.when(() -> Files.readSymbolicLink(directory.resolve(entry))).thenThrow(new AccessDeniedException(entry));
            }
            var result = verify();
            assertThat(result.isSuccess()).isFalse();
            assertThat(result.getExecOut()).contains("Linux process information is unavailable");
        }
    }

    @ParameterizedTest(name = "SB-17: {0} external directory file identity")
    @ValueSource(strings = {"same", "null"})
    void sb17BindMountAliasOrMissingFileIdentityCannotBeExempted(String kind) throws Exception {
        Path other = otherCollector();
        process(other.resolve("otelcol-contrib"), other, other.resolve("otelcol-contrib") + "\0");
        var attributes = org.mockito.Mockito.mock(java.nio.file.attribute.BasicFileAttributes.class);
        Object key = Files.readAttributes(target, java.nio.file.attribute.BasicFileAttributes.class).fileKey();
        org.mockito.Mockito.when(attributes.fileKey()).thenReturn("same".equals(kind) ? key : null);
        try (var fs = mockStatic(Files.class, CALLS_REAL_METHODS)) {
            fs.when(() -> Files.readAttributes(other, java.nio.file.attribute.BasicFileAttributes.class, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                    .thenReturn(attributes);
            assertThat(verify().isSuccess()).isFalse();
        }
    }

    @ParameterizedTest(name = "SB-18: relative stable link {0}")
    @ValueSource(strings = {"--config=otelcollector/config/otelcol.yaml", "otelcollector/config/otelcol.yaml"})
    void sb18RelativeStableLinkFromInstallRootCannotEscapeDetection(String argument) throws Exception {
        Path other = Files.createDirectory(root.resolve("different-version"));
        Path exe = Files.writeString(other.resolve("otelcol-contrib"), "collector");
        Files.createSymbolicLink(root.resolve("otelcollector"), target);
        process(exe, root, exe + "\0" + argument + "\0");
        assertThat(verify().isSuccess()).isFalse();
    }

    @ParameterizedTest(name = "SB-18: exited process missing {0}")
    @ValueSource(strings = {"exe", "cwd"})
    void sb18ExitedExternalCollectorMayBeSkipped(String entry) throws Exception {
        Path other = otherCollector();
        Path directory = process(other.resolve("otelcol-contrib"), other, other.resolve("otelcol-contrib") + "\0");
        Files.delete(directory.resolve(entry));
        assertThat(verify().isSuccess()).isTrue();
    }

    @ParameterizedTest(name = "SB-18: live process missing {0}")
    @ValueSource(strings = {"exe", "cwd"})
    void sb18LiveExternalCollectorWithDisappearingEvidenceIsUnavailable(String entry) throws Exception {
        Path other = otherCollector();
        Process child = new ProcessBuilder("sleep", "30").start();
        try {
            Path directory = Files.createDirectory(proc.resolve(Long.toString(child.pid())));
            Files.writeString(directory.resolve("cmdline"), other.resolve("otelcol-contrib") + "\0");
            Files.createSymbolicLink(directory.resolve("exe"), other.resolve("otelcol-contrib"));
            Files.createSymbolicLink(directory.resolve("cwd"), other);
            Files.delete(directory.resolve(entry));
            var result = verify();
            assertThat(result.isSuccess()).isFalse();
            assertThat(result.getExecOut()).contains("Linux process information is unavailable");
        } finally {
            child.destroyForcibly().waitFor();
        }
    }

    @Test
    void sb04ExecutableAliasResolvingIntoTargetCannotBeExempted() throws Exception {
        Path other = otherCollector();
        Path binary = Files.writeString(target.resolve("otelcol-contrib"), "target Collector");
        Path alias = Files.createSymbolicLink(other.resolve("alias"), binary);
        process(alias, other, "innocent-name\0");
        assertThat(verify().isSuccess()).isFalse();
    }

    private Path otherCollector() throws Exception {
        Path other = Files.createDirectories(root.resolve("other-root/otel-0.157.0"));
        Files.writeString(other.resolve("otelcol-contrib"), "independent Collector");
        Files.writeString(Files.createDirectory(other.resolve("config")).resolve("otelcol.yaml"), "config");
        return other;
    }

    private Path process(Path executable, Path cwd, String arguments) throws Exception {
        Path directory = Files.createDirectory(proc.resolve("1987654321"));
        Files.write(directory.resolve("cmdline"), arguments.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Files.createSymbolicLink(directory.resolve("exe"), executable);
        Files.createSymbolicLink(directory.resolve("cwd"), cwd);
        return directory;
    }

    private void replaceProperty(Path file, String key, String value) throws Exception {
        var properties = new Properties();
        try (var in = Files.newInputStream(file)) {
            properties.load(in);
        }
        properties.setProperty(key, value);
        try (var out = Files.newOutputStream(file)) {
            properties.store(out, "test fixture");
        }
    }
}
