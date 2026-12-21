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

package com.datasophon.worker.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.datasophon.common.model.ServiceRoleRunner;

import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import freemarker.template.Configuration;

class StatusTemplateTest {

    @TempDir
    Path home;

    @ParameterizedTest
    @CsvSource({
            "ELASTICSEARCH/templates/control_es_exporter.ftl, elasticsearch-exporter/control_es_exporter.sh, elasticsearch-exporter/elasticsearch_exporter, elasticsearch-exporter/pid/es_exporter.pid, es_exporter",
            "VALKEY/templates/control_valkey.ftl, control_valkey.sh, bin/valkey-server, pid/master.pid, master",
            "VALKEY/templates/control_valkey.ftl, control_valkey.sh, redis-exporter/redis_exporter, pid/exporter.pid, exporter",
            "NGINX/templates/nginx-exporter.ftl, nginx-exporter/bin/nginx-exporter.sh, nginx-exporter/nginx-prometheus-exporter, nginx-exporter/nginx-exporter.pid, ''"
    })
    void distinguishesAbsentRunningAndUnknown(String template, String program, String executable, String pidFile, String role) throws Exception {
        Path script = render(template, program, Map.of("esExporterPort", "9114", "valkeyExporterPort", "9121",
                "nginxExporterPort", "9113", "nginxStatusPort", "8080", "nginxBasePath", home.toString()));
        Path binary = home.resolve(executable);
        Path pid = home.resolve(pidFile);
        Files.createDirectories(binary.getParent());
        Files.createDirectories(pid.getParent());
        // A multicall sleep can exit when renamed. Bash waits on the open stdin pipe.
        Files.createSymbolicLink(binary, Path.of("/bin/bash"));
        String[] args = role.isEmpty() ? new String[]{"status"} : new String[]{"status", role};
        String name = switch (role) {
            case "es_exporter" -> "EsExporter";
            case "master" -> "ValkeyMaster";
            case "exporter" -> "ValkeyExporter";
            default -> "NginxExporter";
        };
        verifyProgram(template, name, program, args);
        check(0, "bash", script, "-n");
        check(3, "bash", script, args);
        Files.writeString(pid, "90000000");
        check(3, "bash", script, args);
        Files.writeString(pid, "corrupt");
        check(4, "bash", script, args);
        Files.writeString(pid, Long.toString(ProcessHandle.current().pid()));
        check(4, "bash", script, args);
        Process process = new ProcessBuilder(binary.toString(), "-c", "read -r -t 60").start();
        try {
            assertTrue(process.isAlive());
            Files.writeString(pid, Long.toString(process.pid()));
            check(0, "bash", script, args);
            Files.delete(pid);
            check(4, "bash", script, args);
            assertTrue(process.isAlive());
        } finally {
            process.destroyForcibly().waitFor();
        }
        // Unrelated process arguments may contain bytes outside the current locale.
        stub("ps", "/bin/ps \"$@\" || exit 1\nprintf '99999999 other /tmp/other\\377\\n'");
        check(3, "bash", script, args);
        stub("ps", "exit 3");
        check(4, "bash", script, args);
    }

    @Test
    void juicefsRequiresConsistentEvidenceForAllMounts() throws Exception {
        String template = "JUICEFS/templates/juicefs-env.ftl";
        String program = "bin/control_juicefs.sh";
        Path first = Files.createDirectory(home.resolve("first")).toRealPath();
        Path second = Files.createDirectory(home.resolve("second")).toRealPath();
        Path script = render(template, program, Map.of("juicefsMeta", "test", "juicefsJmxPort", "9567",
                "juicefsMounts", List.of(Map.of("path", first.toString(), "log", "one"), Map.of("path", second.toString(), "log", "two"))));
        verifyProgram(template, "JuicefsMount", program, "status");
        check(0, "dash", script, "-n");
        stub("juicefs", "exit 0");
        stub("findmnt", "echo '/ ext4'");
        check(3, "dash", script, "status");
        stub("findmnt", "echo '/ ext4'\necho '" + first + " fuse.juicefs'");
        check(4, "dash", script, "status");
        stub("findmnt", "echo '/ ext4'\necho '" + first + " fuse.juicefs'\necho '" + second + " fuse.juicefs'");
        check(0, "dash", script, "status");
        stub("juicefs", "exit 3");
        check(4, "dash", script, "status");
        stub("findmnt", "exit 3");
        check(4, "dash", script, "status");
        render(template, program, Map.of("juicefsMounts", List.of()));
        stub("findmnt", "echo '/ ext4'");
        check(4, "dash", script, "status");
    }

    private Path render(String template, String program, Map<String, Object> parameters) throws Exception {
        Configuration configuration = new Configuration(Configuration.VERSION_2_3_30);
        configuration.setDirectoryForTemplateLoading(Path.of("../package/raw/meta/datacluster-physical").toFile());
        StringWriter writer = new StringWriter();
        configuration.getTemplate(template).process(parameters, writer);
        Path script = home.resolve(program);
        Files.createDirectories(script.getParent());
        return Files.writeString(script, writer.toString());
    }

    private void verifyProgram(String template, String role, String program, String... args) {
        var runner = new ServiceRoleRunner();
        runner.setProgram(program);
        runner.setArgs(List.of(args));
        assertTrue(StatusProgram.trusted(template.split("/")[0], role, home, runner));
    }

    private void stub(String name, String body) throws Exception {
        assertTrue(Files.writeString(home.resolve(name), "#!/bin/sh\n" + body + "\n").toFile().setExecutable(true));
    }

    private void check(int expected, String interpreter, Path script, String... args) throws Exception {
        ProcessBuilder builder = new ProcessBuilder(interpreter);
        if (args[0].equals("-n")) {
            builder.command().addAll(List.of("-n", script.toString()));
        } else {
            builder.command().add(script.toString());
            builder.command().addAll(List.of(args));
        }
        builder.environment().put("PATH", home + ":" + System.getenv("PATH"));
        Process process = builder.directory(home.toFile()).redirectErrorStream(true).start();
        try {
            assertTrue(process.waitFor(10, TimeUnit.SECONDS));
            assertEquals(expected, process.exitValue(), () -> script + " " + List.of(args));
        } finally {
            process.destroyForcibly();
        }
    }
}
