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
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.ObjectMapper;

class DolphinschedulerControlScriptTest {

    @Test
    void configuredStartAndRestartUsePackageLauncherForAllRoles(@TempDir Path tempDir) throws Exception {
        Path binDir = Files.createDirectories(tempDir.resolve("bin"));
        Path controlScript = binDir.resolve("control_ds.sh");
        Files.copy(controlScriptSource(), controlScript);
        Path stateFile = tempDir.resolve("daemon-state");
        Path daemonScript = binDir.resolve("dolphinscheduler-daemon.sh");
        Files.writeString(daemonScript, fakeDaemonScript());
        assertThat(daemonScript.toFile().setExecutable(true)).isTrue();

        var roles = new ObjectMapper().readTree(controlScriptSource().resolveSibling("../service_ddl.json")
                .normalize().toFile()).path("roles");
        assertThat(roles).hasSize(4);
        for (var role : roles) {
            String roleName = role.path("statusRunner").path("args").path(1).asText();
            for (String action : List.of("start", "restart")) {
                var runner = role.path(action + "Runner");
                assertThat(runner.path("program").asText()).as("%s %s program", roleName, action).isEqualTo("bin/control_ds.sh");
                assertThat(runner.path("args").path(0).asText()).isEqualTo(action);
                assertThat(runner.path("args").path(1).asText()).isEqualTo(roleName);
                Files.writeString(stateFile, "restart".equals(action) ? "RUNNING" : "STOP");
                ProcessBuilder builder = new ProcessBuilder("bash", tempDir.resolve(runner.path("program").asText()).toString(),
                        action, roleName);
                builder.directory(tempDir.toFile());
                builder.environment().put("DS_FAKE_STATE_FILE", stateFile.toString());
                builder.environment().put("HADOOP_HOME", "");
                builder.redirectErrorStream(true);
                Process process = builder.start();
                boolean completed = process.waitFor(10, TimeUnit.SECONDS);
                if (!completed) {
                    process.destroyForcibly();
                }
                String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

                assertThat(completed).as("%s %s command", roleName, action).isTrue();
                assertThat(process.exitValue()).as("%s %s exit code", roleName, action).isZero();
                assertThat(Files.readString(stateFile).trim()).as(roleName).isEqualTo("RUNNING");
                assertThat(output).contains("Begin start " + roleName);
                if ("restart".equals(action)) {
                    assertThat(output).contains("Begin stop " + roleName);
                }
            }
        }
    }

    @Test
    void restartStartsRoleAfterItWasStoppedBeforeUpgrade(@TempDir Path tempDir) throws Exception {
        Path binDir = Files.createDirectories(tempDir.resolve("bin"));
        Path controlScript = binDir.resolve("control_ds.sh");
        Files.copy(controlScriptSource(), controlScript);
        Path stateFile = tempDir.resolve("daemon-state");
        Files.writeString(stateFile, "STOP");
        Path daemonScript = binDir.resolve("dolphinscheduler-daemon.sh");
        Files.writeString(daemonScript, fakeDaemonScript());
        assertThat(daemonScript.toFile().setExecutable(true)).isTrue();

        ProcessBuilder builder = new ProcessBuilder("bash", controlScript.toString(), "restart", "api-server");
        builder.directory(tempDir.toFile());
        builder.environment().put("DS_FAKE_STATE_FILE", stateFile.toString());
        builder.environment().put("HADOOP_HOME", "");
        builder.redirectErrorStream(true);
        Process process = builder.start();
        boolean completed = process.waitFor(10, TimeUnit.SECONDS);
        if (!completed) {
            process.destroyForcibly();
        }
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

        assertThat(completed).isTrue();
        assertThat(process.exitValue()).isZero();
        assertThat(Files.readString(stateFile).trim()).isEqualTo("RUNNING");
        assertThat(output).contains("skip stop", "Begin start api-server");
    }

    @Test
    void statusReturnsSuccessOnlyForRunningRole(@TempDir Path tempDir) throws Exception {
        Path binDir = Files.createDirectories(tempDir.resolve("bin"));
        Path controlScript = binDir.resolve("control_ds.sh");
        Files.copy(controlScriptSource(), controlScript);
        Path stateFile = tempDir.resolve("daemon-state");
        Files.writeString(stateFile, "RUNNING");
        Path daemonScript = binDir.resolve("dolphinscheduler-daemon.sh");
        Files.writeString(daemonScript, fakeDaemonScript());
        assertThat(daemonScript.toFile().setExecutable(true)).isTrue();

        ProcessBuilder builder = new ProcessBuilder("bash", controlScript.toString(), "status", "api-server");
        builder.directory(tempDir.toFile());
        builder.environment().put("DS_FAKE_STATE_FILE", stateFile.toString());
        builder.environment().put("HADOOP_HOME", "");
        builder.redirectErrorStream(true);
        Process process = builder.start();
        assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

        assertThat(process.exitValue()).isZero();
        assertThat(output).contains("INFO: api-server is running");
    }

    @Test
    void unknownRoleStatusDoesNotStartTheRole(@TempDir Path tempDir) throws Exception {
        Path binDir = Files.createDirectories(tempDir.resolve("bin"));
        Path controlScript = binDir.resolve("control_ds.sh");
        Files.copy(controlScriptSource(), controlScript);
        Path stateFile = tempDir.resolve("daemon-state");
        Files.writeString(stateFile, "UNKNOWN");
        Path daemonScript = binDir.resolve("dolphinscheduler-daemon.sh");
        Files.writeString(daemonScript, fakeDaemonScript());
        assertThat(daemonScript.toFile().setExecutable(true)).isTrue();

        ProcessBuilder builder = new ProcessBuilder("bash", controlScript.toString(), "restart", "api-server");
        builder.directory(tempDir.toFile());
        builder.environment().put("DS_FAKE_STATE_FILE", stateFile.toString());
        builder.environment().put("HADOOP_HOME", "");
        builder.redirectErrorStream(true);
        Process process = builder.start();
        assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

        assertThat(process.exitValue()).isEqualTo(2);
        assertThat(Files.readString(stateFile)).isEqualTo("UNKNOWN");
        assertThat(output).contains("unable to determine api-server status").doesNotContain("Begin start api-server");
    }

    @Test
    void statusIgnoresNoiseThatMentionsRunningWhenTheStatusLineIsStop(@TempDir Path tempDir) throws Exception {
        Path binDir = Files.createDirectories(tempDir.resolve("bin"));
        Path controlScript = binDir.resolve("control_ds.sh");
        Files.copy(controlScriptSource(), controlScript);
        Path daemonScript = binDir.resolve("dolphinscheduler-daemon.sh");
        Files.writeString(daemonScript, "#!/usr/bin/env bash\n"
                + "echo \"Begin status $2......\"\n"
                + "echo \"previous log: scheduler was RUNNING before the crash\"\n"
                + "printf '%s  [ \\033[1;31m STOP \\033[0m ]\\n' \"$2\"\n"
                + "echo \"End status $2.\"\n");
        assertThat(daemonScript.toFile().setExecutable(true)).isTrue();

        ProcessBuilder builder = new ProcessBuilder("bash", controlScript.toString(), "status", "api-server");
        builder.directory(tempDir.toFile());
        builder.environment().put("HADOOP_HOME", "");
        builder.redirectErrorStream(true);
        Process process = builder.start();
        assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

        assertThat(process.exitValue()).isEqualTo(1);
        assertThat(output).contains("INFO: api-server is not running").doesNotContain("unable to determine");
    }

    @Test
    void twoStatusLinesStayUnknown(@TempDir Path tempDir) throws Exception {
        Path binDir = Files.createDirectories(tempDir.resolve("bin"));
        Path controlScript = binDir.resolve("control_ds.sh");
        Files.copy(controlScriptSource(), controlScript);
        Path daemonScript = binDir.resolve("dolphinscheduler-daemon.sh");
        Files.writeString(daemonScript, "#!/usr/bin/env bash\n"
                + "printf '%s [ RUNNING ]\\n' \"$2\"\n"
                + "printf '%s [ STOP ]\\n' \"$2\"\n");
        assertThat(daemonScript.toFile().setExecutable(true)).isTrue();

        ProcessBuilder builder = new ProcessBuilder("bash", controlScript.toString(), "status", "api-server");
        builder.directory(tempDir.toFile());
        builder.environment().put("HADOOP_HOME", "");
        builder.redirectErrorStream(true);
        Process process = builder.start();
        assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

        assertThat(process.exitValue()).isEqualTo(2);
        assertThat(output).contains("unable to determine api-server status");
    }

    @Test
    void startCopiesTheHadoopSiteFileThatExistsAndSkipsTheMissingOne(@TempDir Path tempDir) throws Exception {
        Path binDir = Files.createDirectories(tempDir.resolve("bin"));
        Path controlScript = binDir.resolve("control_ds.sh");
        Files.copy(controlScriptSource(), controlScript);
        Path stateFile = tempDir.resolve("daemon-state");
        Files.writeString(stateFile, "STOP");
        Path daemonScript = binDir.resolve("dolphinscheduler-daemon.sh");
        Files.writeString(daemonScript, fakeDaemonScript());
        assertThat(daemonScript.toFile().setExecutable(true)).isTrue();
        Path hadoopConf = Files.createDirectories(tempDir.resolve("hadoop/etc/hadoop"));
        Files.writeString(hadoopConf.resolve("core-site.xml"), "<configuration/>");
        Path roleConf = Files.createDirectories(tempDir.resolve("api-server/conf"));

        ProcessBuilder builder = new ProcessBuilder("bash", controlScript.toString(), "start", "api-server");
        builder.directory(tempDir.toFile());
        builder.environment().put("DS_FAKE_STATE_FILE", stateFile.toString());
        builder.environment().put("HADOOP_HOME", tempDir.resolve("hadoop").toString());
        builder.redirectErrorStream(true);
        Process process = builder.start();
        assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

        assertThat(process.exitValue()).as(output).isZero();
        assertThat(Files.readString(roleConf.resolve("core-site.xml"))).isEqualTo("<configuration/>");
        assertThat(roleConf.resolve("hdfs-site.xml")).doesNotExist();
        assertThat(Files.readString(stateFile).trim()).isEqualTo("RUNNING");
    }

    private static Path controlScriptSource() {
        return Path.of("..", "package", "raw", "meta", "datacluster-physical", "DS", "3.4.3", "script", "control_ds.sh");
    }

    private static String fakeDaemonScript() {
        return "#!/usr/bin/env bash\n"
                + "if [ \"$1\" = \"status\" ]; then\n"
                + "    echo \"Begin status $2......\"\n"
                + "    if [ \"$(cat \"$DS_FAKE_STATE_FILE\")\" = \"RUNNING\" ]; then\n"
                + "      printf '%s  [ \\033[1;32m RUNNING \\033[0m ]\\n' \"$2\"\n"
                + "    elif [ \"$(cat \"$DS_FAKE_STATE_FILE\")\" = \"STOP\" ]; then\n"
                + "      printf '%s  [ \\033[1;31m STOP \\033[0m ]\\n' \"$2\"\n"
                + "    else\n"
                + "      echo \"$2 UNKNOWN\"\n"
                + "    fi\n"
                + "    echo \"End status $2.\"\n"
                + "elif [ \"$1\" = \"stop\" ]; then\n"
                + "    echo STOP > \"$DS_FAKE_STATE_FILE\"\n"
                + "    echo \"Begin stop $2......\"\n"
                + "    echo \"End stop $2.\"\n"
                + "elif [ \"$1\" = \"start\" ]; then\n"
                + "    echo RUNNING > \"$DS_FAKE_STATE_FILE\"\n"
                + "    echo \"Begin start $2......\"\n"
                + "    echo \"End start $2.\"\n"
                + "fi\n";
    }
}
