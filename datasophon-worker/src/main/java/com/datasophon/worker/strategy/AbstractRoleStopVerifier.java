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

import com.datasophon.common.utils.ExecResult;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.Callable;

/** Shared physical stop checks. Each role decides which evidence proves ownership or absence. */
abstract class AbstractRoleStopVerifier {

    static final String UNAVAILABLE = "Linux process information is unavailable";

    final Path installRoot;
    final Path procRoot;
    private final Duration exitTimeout;

    AbstractRoleStopVerifier(Path installRoot, Path procRoot, Duration exitTimeout) {
        this.installRoot = installRoot;
        this.procRoot = procRoot;
        this.exitTimeout = exitTimeout;
    }

    static boolean pidFileIsAbsent(Path file) {
        return Files.notExists(file, LinkOption.NOFOLLOW_LINKS);
    }

    static String readPidFile(Path file) throws IOException {
        return !Files.isSymbolicLink(file) && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                ? Files.readString(file).trim()
                : null;
    }

    record ProcessIdentity(long pid, long startEpochMillis) {
    }

    static boolean sameProcess(ProcessHandle handle, ProcessIdentity identity) throws IOException {
        return handle.isAlive() && LinuxProcUtils.startEpochMillis(handle).orElseThrow(
                () -> new IOException("role process start time is unavailable")) == identity.startEpochMillis();
    }

    static boolean processesExited(Set<ProcessIdentity> identities) throws IOException {
        for (ProcessIdentity identity : identities) {
            ProcessHandle process = ProcessHandle.of(identity.pid()).orElse(null);
            if (process != null && sameProcess(process, identity)) {
                return false;
            }
        }
        return true;
    }

    @FunctionalInterface
    interface ProcessProbe {
        boolean stopScanning(LinuxProcUtils.Entry process) throws IOException;
    }

    /** Stop at the first conclusive result (a residual process or insufficient identity evidence). */
    static boolean scanProcesses(Path procRoot, ProcessProbe probe) throws IOException {
        for (var process : LinuxProcUtils.processes(procRoot)) {
            if (probe.stopScanning(process)) {
                return true;
            }
        }
        return false;
    }

    /** A zero timeout requests one immediate check, as required after Collector control scripts. */
    final ExecResult confirmStop(String receipt, String unconfirmed, Callable<Boolean> exited) throws Exception {
        long deadline = System.nanoTime() + exitTimeout.toNanos();
        while (exitTimeout.isZero() || System.nanoTime() < deadline) {
            if (exited.call()) {
                return ExecResult.success(receipt);
            }
            if (exitTimeout.isZero()) {
                break;
            }
            Thread.sleep(500);
        }
        return ExecResult.error(unconfirmed);
    }
}
