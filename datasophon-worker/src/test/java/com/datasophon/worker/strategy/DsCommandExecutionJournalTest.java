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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DsCommandExecutionJournalTest {
    @TempDir
    Path root;
    private final com.datasophon.common.model.DsCommandIdentity id = new com.datasophon.common.model.DsCommandIdentity(5, 17, "upgrade", "command");

    private DsCommandExecutionJournal.RecoveryGrantSpec recoveryScope() {
        return DsCommandExecutionJournal.RecoveryGrantSpec.from(com.datasophon.grpc.api.ServiceUpgradeRequest.newBuilder()
                .setOriginalCommandId(id.commandId()).setServiceName("DS").setNodeKind(com.datasophon.grpc.api.ServiceNodeKind.EXISTING)
                .setCurrentInstallDir("ds-3.4.1").setTargetInstallDir("ds-3.4.3").setStableLink("ds")
                .setTargetPackageSha256("a".repeat(64)).setNodePlanDigest("b".repeat(64))
                .addPinnedSourceRoles("AlertServer").addPinnedTargetRoles("AlertServer").build());
    }

    private int probeExecution(String command) throws Exception {
        Path directory = root.resolve(cn.hutool.crypto.SecureUtil.sha256("5\n17\n" + command));
        return childExit(ServiceNodeDeploymentTest.GlobalLockProbe.class, directory.resolve("execution.lock").toString(), "-");
    }

    private static int childExit(Class<?> probe, String path, String argument) throws Exception {
        Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), probe.getName(), path, argument)
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try {
            assertThat(child.waitFor(10, TimeUnit.SECONDS)).isTrue();
            return child.exitValue();
        } finally {
            child.destroyForcibly();
        }
    }

    @Test
    void competingExecutionAndRevocationCannotReleaseAnotherChainsLock() throws Exception {
        var journal = new DsCommandExecutionJournal(root);
        var other = new DsCommandExecutionJournal(root.toRealPath());
        journal.open(id);
        journal.execute(id, () -> {
            assertThat(probeExecution(id.commandId())).isEqualTo(2);
            assertThatThrownBy(() -> other.execute(id, () -> true, Boolean.TRUE::equals)).hasMessageContaining("busy");
            assertThat(probeExecution(id.commandId())).as("duplicate execution").isEqualTo(2);
            assertThat(other.revokeAndVerify(id)).isFalse();
            assertThat(probeExecution(id.commandId())).as("revocation").isEqualTo(2);
            return true;
        }, Boolean.TRUE::equals);
        assertThat(probeExecution(id.commandId())).isZero();
        assertThat(other.revokeAndVerify(id)).isTrue();
    }

    @Test
    void historicalGrantCanAdvanceWithoutChangingTheStoredScope() throws Exception {
        var recovery = new com.datasophon.common.model.DsCommandIdentity(5, 17, "upgrade", "recovery");
        var journal = new DsCommandExecutionJournal(root);
        journal.open(id);
        Path directory = Files.createDirectory(root.resolve(cn.hutool.crypto.SecureUtil.sha256("5\n17\nrecovery")));
        Files.writeString(directory.resolve("identity"), "5\n17\nrecovery\nupgrade");
        Path path = directory.resolve("recovery-grant.properties");
        String legacy = """
                clusterId=5
                serviceInstanceId=17
                upgradeId=upgrade
                commandId=recovery
                originalCommandId=command
                operatorStopCommandId=
                serviceName=DS
                targetPackageSha256=%s
                nodeKind=EXISTING
                currentInstallDir=ds-3.4.1
                targetInstallDir=ds-3.4.3
                stableLink=ds
                pinnedSourceRoles=AlertServer
                pinnedTargetRoles=AlertServer
                nodePlanDigest=%s
                stage=RECOVERY_STOP
                """.formatted("a".repeat(64), "b".repeat(64));
        Files.writeString(path, legacy);
        var grant = journal.recoveryGrant(recovery);
        assertThat(grant.spec()).isEqualTo(recoveryScope());
        assertThat(grant.stage()).isEqualTo(com.datasophon.grpc.api.ServiceRecoveryStage.RECOVERY_STOP);
        var next = com.datasophon.grpc.api.ServiceRecoveryStage.RECOVERY_RESTORE_AND_START;
        journal.advanceRecovery(recovery, grant.spec(), next);
        var expected = new java.util.Properties();
        expected.load(new java.io.StringReader(legacy));
        expected.setProperty("stage", next.name());
        var actual = new java.util.Properties();
        try (var input = Files.newInputStream(path)) {
            actual.load(input);
        }
        assertThat(actual).isEqualTo(expected);
        assertThat(directory.resolve("enrolled")).doesNotExist();
    }

    @Test
    void recoveryLockSurvivesContentionBeforeActiveThroughClose() throws Exception {
        var journal = new DsCommandExecutionJournal(root);
        journal.open(id);
        var recovery = new com.datasophon.common.model.DsCommandIdentity(5, 17, "upgrade", "recovery");
        var next = com.datasophon.grpc.api.ServiceRecoveryStage.RECOVERY_RESTORE_AND_START;
        journal.openRecovery(recovery, recoveryScope());
        Path control = root.resolve(cn.hutool.crypto.SecureUtil.sha256("5\n17\nrecovery")).resolve("control.lock");
        journal.executeRecovery(recovery, grant -> {
            assertThat(childExit(ServiceNodeDeploymentTest.GlobalLockProbe.class, control.toString(), "-")).as("grant check").isEqualTo(2);
            assertThatThrownBy(() -> journal.executeRecovery(recovery, ignored -> {
            }, () -> true, Boolean.TRUE::equals))
                    .hasMessageContaining("busy");
            assertThat(probeExecution(recovery.commandId())).as("before active").isEqualTo(2);
        }, () -> {
            assertThat(childExit(ServiceNodeDeploymentTest.GlobalLockProbe.class, control.toString(), "-")).as("action").isZero();
            assertThatThrownBy(() -> journal.advanceRecovery(recovery, recoveryScope(), next)).hasMessageContaining("unproven");
            assertThat(probeExecution(recovery.commandId())).as("advance").isEqualTo(2);
            assertThat(journal.closeRecovery(recovery, id.commandId())).isFalse();
            assertThat(probeExecution(recovery.commandId())).as("close").isEqualTo(2);
            return true;
        }, Boolean.TRUE::equals);
        assertThat(probeExecution(recovery.commandId())).isZero();
        assertThat(journal.closeRecovery(recovery, id.commandId())).isTrue();
    }

    @Test
    void failedOpenDoesNotStrandTheLocalReservation() throws Exception {
        var journal = new DsCommandExecutionJournal(root);
        journal.open(id);
        Path path = root.resolve(cn.hutool.crypto.SecureUtil.sha256("5\n17\ncommand")).resolve("execution.lock");
        Files.createDirectory(path);
        assertThatThrownBy(() -> journal.execute(id, () -> true, Boolean.TRUE::equals)).isInstanceOf(java.io.IOException.class);
        Files.delete(path);
        assertThat(journal.execute(id, () -> true, Boolean.TRUE::equals)).isTrue();
    }

    public static class CrashProbe {
        public static void main(String[] args) throws Exception {
            var journal = new DsCommandExecutionJournal(Path.of(args[0]));
            journal.execute(new com.datasophon.common.model.DsCommandIdentity(5, 17, "upgrade", args[1]), () -> {
                Runtime.getRuntime().halt(17);
                return true;
            }, Boolean.TRUE::equals);
        }
    }

    @Test
    void crashedChainLeavesUncertainEvidenceEvenAfterOsUnlocks() throws Exception {
        var journal = new DsCommandExecutionJournal(root);
        journal.open(id);
        assertThat(childExit(CrashProbe.class, root.toString(), id.commandId())).isEqualTo(17);
        assertThat(probeExecution(id.commandId())).isZero();
        assertThatThrownBy(() -> journal.execute(id, () -> true, Boolean.TRUE::equals)).hasMessageContaining("uncertain");
        assertThat(journal.revokeAndVerify(id)).isFalse();
    }

    @Test
    void closeRecoveryMustNotPublishANonatomicRevocation() throws Exception {
        var journal = new DsCommandExecutionJournal(root);
        journal.open(id);
        var recovery = new com.datasophon.common.model.DsCommandIdentity(5, 17, "upgrade", "recovery");
        journal.openRecovery(recovery, recoveryScope());
        Path revoked = root.resolve(cn.hutool.crypto.SecureUtil.sha256("5\n17\nrecovery")).resolve("revoked");
        try (var files = org.mockito.Mockito.mockStatic(Files.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
            files.when(() -> Files.move(org.mockito.ArgumentMatchers.any(Path.class), org.mockito.ArgumentMatchers.eq(revoked),
                    org.mockito.ArgumentMatchers.eq(java.nio.file.StandardCopyOption.ATOMIC_MOVE), org.mockito.ArgumentMatchers.eq(java.nio.file.StandardCopyOption.REPLACE_EXISTING)))
                    .thenThrow(new java.nio.file.AtomicMoveNotSupportedException("fixture", "fixture", "unsupported"));
            assertThatThrownBy(() -> journal.closeRecovery(recovery, id.commandId())).isInstanceOf(java.io.IOException.class);
            assertThat(revoked).doesNotExist();
        }
        assertThat(journal.closeRecovery(recovery, id.commandId())).isTrue();
    }

    @Test
    void recoveryCloseWaitsForItsInFlightChainAndLegacyExecuteHasNoEnrollment() throws Exception {
        var journal = new DsCommandExecutionJournal(root);
        journal.open(id);
        var recovery = new com.datasophon.common.model.DsCommandIdentity(5, 17, "upgrade", "recovery");
        journal.openRecovery(recovery, recoveryScope());
        Path directory = root.resolve(cn.hutool.crypto.SecureUtil.sha256("5\n17\nrecovery"));
        AtomicBoolean ran = new AtomicBoolean();
        // Frozen v1 admission rule: only enrolled is recognized; it has no recovery-grant support.
        assertThatThrownBy(() -> {
            if (!Files.isRegularFile(directory.resolve("enrolled"), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                throw new DsCommandExecutionJournal.RejectedException("v1 durable enrollment missing");
            }
            ran.set(true);
        }).isInstanceOf(DsCommandExecutionJournal.RejectedException.class);
        assertThat(ran).isFalse();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Boolean> pending = CompletableFuture.supplyAsync(() -> {
            try {
                return journal.executeRecovery(recovery, grant -> assertThat(grant.stage()).isEqualTo(com.datasophon.grpc.api.ServiceRecoveryStage.RECOVERY_STOP), () -> {
                    entered.countDown();
                    assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
                    return true;
                }, Boolean.TRUE::equals);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        try {
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(journal.closeRecovery(recovery, id.commandId())).isFalse();
            assertThatThrownBy(() -> journal.executeRecovery(recovery, grant -> {
            }, () -> true, Boolean.TRUE::equals)).isInstanceOf(Exception.class);
        } finally {
            release.countDown();
        }
        assertThat(pending.get(5, TimeUnit.SECONDS)).isTrue();
        assertThat(new DsCommandExecutionJournal(root).closeRecovery(recovery, id.commandId())).isTrue();
        assertThatThrownBy(() -> journal.openRecovery(recovery, recoveryScope())).hasMessageContaining("revoked");
        assertThat(directory.resolve("active")).doesNotExist();
        assertThat(directory.resolve("enrolled")).doesNotExist();
    }

    @Test
    void unknownLegacyCommandCannotBeCertifiedAsRevokedAndQuiescent() throws Exception {
        DsCommandExecutionJournal journal = new DsCommandExecutionJournal(root.resolve("unknown"));
        assertThat(journal.revokeAndVerify(id)).isFalse();
        assertThat(new DsCommandExecutionJournal(root.resolve("unknown")).revokeAndVerify(id)).isFalse();
        assertThatThrownBy(() -> journal.open(id)).hasMessageContaining("revoked");
    }

    @Test
    void taggedMutationRequiresPriorDurableEnrollment() {
        DsCommandExecutionJournal journal = new DsCommandExecutionJournal(root.resolve("unenrolled"));
        AtomicBoolean ran = new AtomicBoolean();
        assertThatThrownBy(() -> journal.execute(id, () -> {
            ran.set(true);
            return true;
        }, Boolean.TRUE::equals))
                .hasMessageContaining("enrollment");
        assertThat(ran).isFalse();
    }

    @Test
    void revocationSurvivesNewJournalInstancesAndRejectsLateRequests() throws Exception {
        DsCommandExecutionJournal first = new DsCommandExecutionJournal(root);
        first.open(id);
        assertThat(first.revokeAndVerify(id)).isTrue();
        AtomicBoolean ran = new AtomicBoolean();
        DsCommandExecutionJournal restarted = new DsCommandExecutionJournal(root);
        assertThatThrownBy(() -> restarted.execute(id, () -> {
            ran.set(true);
            return true;
        }, Boolean.TRUE::equals))
                .hasMessageContaining("revoked");
        assertThat(ran).isFalse();
        assertThat(restarted.revokeAndVerify(id)).isTrue();
    }

    @Test
    void revocationDoesNotClaimAnInFlightChainHasExited() throws Exception {
        DsCommandExecutionJournal journal = new DsCommandExecutionJournal(root);
        journal.open(id);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        CompletableFuture<Boolean> action = CompletableFuture.supplyAsync(() -> {
            try {
                return journal.execute(id, () -> {
                    started.countDown();
                    assertThat(finish.await(5, TimeUnit.SECONDS)).isTrue();
                    return true;
                }, Boolean.TRUE::equals);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        try {
            assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(new DsCommandExecutionJournal(root).revokeAndVerify(id)).isFalse();
            assertThat(probeExecution(id.commandId())).isEqualTo(2);
        } finally {
            finish.countDown();
        }
        assertThat(action.get(5, TimeUnit.SECONDS)).isTrue();
        assertThat(journal.revokeAndVerify(id)).isTrue();
        assertThatThrownBy(() -> journal.execute(id, () -> true, Boolean.TRUE::equals)).hasMessageContaining("revoked");
    }

    @Test
    void unsuccessfulOrThrowingActionsLeaveUncertainEvidenceAndCannotBeReplayed() throws Exception {
        DsCommandExecutionJournal journal = new DsCommandExecutionJournal(root);
        journal.open(id);
        assertThat(journal.execute(id, () -> false, Boolean.TRUE::equals)).isFalse();
        assertThat(new DsCommandExecutionJournal(root).revokeAndVerify(id)).isFalse();
        assertThatThrownBy(() -> journal.execute(id, () -> true, Boolean.TRUE::equals)).isInstanceOf(Exception.class);
        var other = new com.datasophon.common.model.DsCommandIdentity(5, 17, "upgrade", "another-command");
        journal.open(other);
        assertThatThrownBy(() -> journal.execute(other, () -> {
            throw new IllegalStateException("lost response");
        }, Boolean.TRUE::equals))
                .hasMessageContaining("lost response");
        assertThat(journal.revokeAndVerify(other)).isFalse();
    }

    @Test
    void bindsCommandToOneAttemptWithoutBlockingUnrelatedCommands() throws Exception {
        DsCommandExecutionJournal journal = new DsCommandExecutionJournal(root);
        journal.open(id);
        assertThat(journal.execute(id, () -> true, Boolean.TRUE::equals)).isTrue();
        var wrong = new com.datasophon.common.model.DsCommandIdentity(5, 17, "another-attempt", "command");
        assertThatThrownBy(() -> journal.revokeAndVerify(wrong)).hasMessageContaining("identity");
        assertThat(journal.revokeAndVerify(id)).isTrue();
        var other = new com.datasophon.common.model.DsCommandIdentity(5, 17, "upgrade", "another-command");
        journal.open(other);
        assertThat(journal.execute(other, () -> true, Boolean.TRUE::equals)).isTrue();
    }

    @Test
    void interruptedJournalAndSymlinkedStorageFailClosed() throws Exception {
        DsCommandExecutionJournal journal = new DsCommandExecutionJournal(root.resolve("journal"));
        journal.open(id);
        assertThat(journal.execute(id, () -> true, Boolean.TRUE::equals)).isTrue();
        Path commandDirectory;
        try (var dirs = Files.list(root.resolve("journal"))) {
            commandDirectory = dirs.findFirst().orElseThrow();
        }
        Files.writeString(commandDirectory.resolve("active"), "interrupted write");
        assertThat(journal.revokeAndVerify(id)).isFalse();
        Path link = root.resolve("symlink");
        Files.createSymbolicLink(link, root.resolve("journal"));
        assertThatThrownBy(() -> new DsCommandExecutionJournal(link).revokeAndVerify(id)).isInstanceOf(Exception.class);
    }

    @Test
    void confirmedExitClearsActiveAfterTransientControlLockContention() throws Exception {
        Path journalRoot = root.resolve("contention");
        DsCommandExecutionJournal journal = new DsCommandExecutionJournal(journalRoot);
        journal.open(id);
        Path commandDirectory;
        try (var dirs = Files.list(journalRoot)) {
            commandDirectory = dirs.filter(Files::isDirectory).findFirst().orElseThrow();
        }
        CountDownLatch actionEntered = new CountDownLatch(1);
        CountDownLatch lockHeld = new CountDownLatch(1);
        AtomicBoolean release = new AtomicBoolean();
        Thread holder = new Thread(() -> {
            try {
                if (!actionEntered.await(3, TimeUnit.SECONDS)) {
                    return;
                }
                try (
                        FileChannel channel = FileChannel.open(commandDirectory.resolve("control.lock"),
                                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                        FileLock lock = channel.lock()) {
                    lockHeld.countDown();
                    while (!release.get() && lock.isValid()) {
                        Thread.sleep(10L);
                    }
                }
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        holder.start();
        try {
            assertThat(journal.execute(id, () -> {
                actionEntered.countDown();
                assertThat(lockHeld.await(3, TimeUnit.SECONDS)).isTrue();
                Thread.startVirtualThread(() -> {
                    try {
                        Thread.sleep(200L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    release.set(true);
                });
                return true;
            }, Boolean.TRUE::equals)).isTrue();
        } finally {
            release.set(true);
            holder.join(3000L);
        }
        assertThat(Files.exists(commandDirectory.resolve("active"))).isFalse();
    }

    @Test
    void confirmedExitToleratesActiveMarkerAlreadyRemoved() throws Exception {
        Path journalRoot = root.resolve("missing-active");
        DsCommandExecutionJournal journal = new DsCommandExecutionJournal(journalRoot);
        journal.open(id);
        Path commandDirectory;
        try (var dirs = Files.list(journalRoot)) {
            commandDirectory = dirs.filter(Files::isDirectory).findFirst().orElseThrow();
        }
        assertThat(journal.execute(id, () -> true, value -> {
            try {
                Files.deleteIfExists(commandDirectory.resolve("active"));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            return true;
        })).isTrue();
        assertThat(Files.exists(commandDirectory.resolve("active"))).isFalse();
    }
}
