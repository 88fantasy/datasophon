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

package com.datasophon.worker.test;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OtelCollectorControlScriptTest {

    @Test
    void packagedCopiesStayIdenticalAndUsePosixSleep() throws Exception {
        String packaged = Files.readString(packagedScript("0.157.0"));
        // 0.156.0 is the original flat definition.
        assertThat(Files.readString(packagedScript(""))).isEqualTo(packaged);
        assertThat(Files.readString(embeddedScript())).isEqualTo(packaged);
        assertThat(packaged).doesNotContain("sleep 2s").contains("sleep 2;");
    }

    @Test
    void dashStartOpensTheSingleDigitLockFd(@TempDir Path tempDir) throws Exception {
        Path home = installScript(tempDir);
        Path bin = home.resolve("otelcol-contrib");
        Files.writeString(bin, "#!/bin/sh\nexec sleep 30\n");
        assertThat(bin.toFile().setExecutable(true)).isTrue();
        Path flockArgs = tempDir.resolve("flock-args");
        Path stubBin = stubFlock(tempDir);

        Process start = dash(home, stubBin, flockArgs, "start");
        String output = "";
        boolean completed = false;
        try {
            completed = start.waitFor(10, TimeUnit.SECONDS);
            output = new String(start.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(completed).as(output).isTrue();
            assertThat(start.exitValue()).as(output).isZero();
            assertThat(Files.readString(flockArgs).trim()).isEqualTo("-w 60 9");
            assertThat(Files.readString(home.resolve("pid/otelcol.pid")).trim()).matches("\\d+");
        } finally {
            if (!completed) {
                start.destroyForcibly();
            }
            stopLeftover(home);
        }
    }

    @Test
    void stopReturnsOnceTheProcessExitsInsteadOfSleepingForTheWholeTimeout(@TempDir Path tempDir) throws Exception {
        Path home = installScript(tempDir);
        Process sleeper = new ProcessBuilder("sleep", "30").start();
        Files.createDirectories(home.resolve("pid"));
        Files.writeString(home.resolve("pid/otelcol.pid"), Long.toString(sleeper.pid()));
        Path flockArgs = tempDir.resolve("flock-args");
        Path stubBin = stubFlock(tempDir);

        Process stop = shell(home, stubBin, flockArgs, "stop");
        boolean completed = false;
        try {
            completed = stop.waitFor(4, TimeUnit.SECONDS);
            if (!completed) {
                stop.destroyForcibly();
            }
            String output = new String(stop.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(completed).as(output).isTrue();
            assertThat(stop.exitValue()).as(output).isZero();
            assertThat(home.resolve("pid/otelcol.pid")).doesNotExist();
        } finally {
            sleeper.destroyForcibly();
        }
    }

    @Test
    void stopRejectsANonNumericPidAndKeepsThePidFile(@TempDir Path tempDir) throws Exception {
        Path home = installScript(tempDir);
        Path pidFile = home.resolve("pid/otelcol.pid");
        Files.createDirectories(pidFile.getParent());
        Files.writeString(pidFile, "abc\n");
        Path flockArgs = tempDir.resolve("flock-args");
        Path stubBin = stubFlock(tempDir);

        Process stop = shell(home, stubBin, flockArgs, "stop");
        assertThat(stop.waitFor(10, TimeUnit.SECONDS)).isTrue();
        String output = new String(stop.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

        assertThat(stop.exitValue()).as(output).isEqualTo(1);
        assertThat(output).contains("invalid otelcol pid");
        assertThat(Files.readString(pidFile)).isEqualTo("abc\n");
    }

    private static Process dash(Path home, Path stubBin, Path flockArgs, String action) throws Exception {
        return command("/bin/dash", home, stubBin, flockArgs, action);
    }

    private static Process shell(Path home, Path stubBin, Path flockArgs, String action) throws Exception {
        return command("/bin/sh", home, stubBin, flockArgs, action);
    }

    private static Process command(String shell, Path home, Path stubBin, Path flockArgs, String action) throws Exception {
        ProcessBuilder builder = new ProcessBuilder(shell, home.resolve("control.sh").toString(), action);
        builder.directory(home.toFile());
        builder.environment().put("PATH", stubBin.getParent() + ":" + System.getenv("PATH"));
        builder.environment().put("FLOCK_ARGS_FILE", flockArgs.toString());
        builder.redirectErrorStream(true);
        return builder.start();
    }

    private static Path installScript(Path tempDir) throws Exception {
        Path home = Files.createDirectories(tempDir.resolve("otel"));
        Files.copy(packagedScript("0.157.0"), home.resolve("control.sh"));
        return home;
    }

    private static Path stubFlock(Path tempDir) throws Exception {
        Path stubBin = Files.createDirectories(tempDir.resolve("stub-bin"));
        Path flock = stubBin.resolve("flock");
        Files.writeString(flock, "#!/bin/sh\nprintf '%s\\n' \"$*\" > \"${FLOCK_ARGS_FILE:?}\"\nexit 0\n");
        assertThat(flock.toFile().setExecutable(true)).isTrue();
        return flock;
    }

    private static void stopLeftover(Path home) throws Exception {
        Path pidFile = home.resolve("pid/otelcol.pid");
        if (!Files.isRegularFile(pidFile)) {
            return;
        }
        String pid = Files.readString(pidFile).trim();
        if (pid.matches("\\d+")) {
            new ProcessBuilder("kill", "-9", pid).start().waitFor(5, TimeUnit.SECONDS);
        }
    }

    private static Path packagedScript(String versionDirectory) {
        return Path.of("..", "package", "raw", "meta", "datacluster-physical", "OTELCOLLECTOR", versionDirectory, "script",
                "control.sh");
    }

    private static Path embeddedScript() {
        return Path.of("..", "datasophon-cli-go", "internal", "plan", "assets", "otelcollector", "control.sh");
    }
}
