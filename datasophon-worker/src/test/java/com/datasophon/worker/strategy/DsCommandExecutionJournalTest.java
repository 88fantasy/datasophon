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
