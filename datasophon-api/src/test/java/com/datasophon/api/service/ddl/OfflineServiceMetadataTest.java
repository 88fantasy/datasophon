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

package com.datasophon.api.service.ddl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.datasophon.common.utils.JacksonUtils;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.fasterxml.jackson.databind.node.ObjectNode;

class OfflineServiceMetadataTest {

    @TempDir
    Path root;

    private static final String DDL = """
            {
              "name":"A","version":"1","dependencies":[],
              "arch":{"common":{"decompressPackageName":"example"}},
              "roles":[{"name":"Server","roleType":"master","portParams":["port"],
                        "statusRunner":{"program":"control.sh","args":["status"],"timeout":"60"}}],
              "parameters":[{"name":"port","type":"slider","defaultValue":"1234"},
                            {"name":"url","type":"input","defaultValue":"${A.Server.__host__}:${ROOT.Port}"}],
              "configWriter":{"generators":[{"filename":"conf","configFormat":"custom",
                                "includeParams":["port","url"],"templateName":"conf.ftl"}]}
            }
            """;

    private void write(String path, String ddl) throws IOException {
        Path dir = root.resolve(path);
        Files.createDirectories(dir.resolve("templates"));
        Files.writeString(dir.resolve("service_ddl.json"), ddl);
        Files.writeString(dir.resolve("templates/conf.ftl"), "${url}");
    }

    private List<OfflineServiceMetadata.Entry> scan() throws IOException {
        return OfflineServiceMetadata.scan(root, "test");
    }

    @Test
    void versionedTemplatesAndLocalRoleReferencesAreCheckedPerDefinition() throws IOException {
        write("A/2", DDL.replace("\"1\"", "\"2\"").replace("Server", "NewServer"));
        write("A/1", DDL);
        var result = scan();
        assertEquals(List.of("1", "2"), result.stream().map(OfflineServiceMetadata.Entry::version).toList());
        assertTrue(result.stream().allMatch(entry -> entry.findings().isEmpty()));
        assertEquals(List.of("A.Server.__host__", "ROOT.Port"), result.getFirst().runtimeVariables());
        assertEquals(JacksonUtils.write(result), JacksonUtils.write(scan()));
        Files.delete(root.resolve("A/2/templates/conf.ftl"));
        assertEquals("MISSING_TEMPLATE", scan().getLast().findings().getFirst().rule());
        assertTrue(scan().getFirst().findings().isEmpty());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "conf.ftl|missing.ftl|MISSING_TEMPLATE|configWriter.generators[0].templateName",
            "conf.ftl|../service_ddl.json|INVALID_TEMPLATE|configWriter.generators[0].templateName",
            "slider|badType|PARAMETER_TYPE|parameters[0].type",
            "1234|not-a-number|PARAMETER_VALUE|parameters[0].defaultValue",
            "A.Server|A.Absent|UNKNOWN_ROLE|parameters[1].defaultValue",
            "control.sh|''|STATUS_PROGRAM|roles[0].statusRunner.program",
            "60|-1|STATUS_TIMEOUT|roles[0].statusRunner.timeout"
    })
    void reportsTheOffendingField(String from, String to, String rule, String field) throws IOException {
        write("A", DDL.replace(from, to));
        assertEquals(List.of(new OfflineServiceMetadata.Finding("ERROR", rule, field)), scan().getFirst().findings());
        var entry = scan().getFirst();
        assertEquals("A/service_ddl.json", entry.file());
        assertEquals("test", entry.framework());
        assertEquals("A", entry.service());
        assertEquals("1", entry.version());
    }

    @ParameterizedTest
    @ValueSource(strings = {"successExitCode", "exit_code", "success_exit_code", "exit-code", "SUCCESS_EXIT_CODES"})
    void rejectsExitCodeOverridesIgnoredByWorker(String key) throws IOException {
        write("A", DDL.replace("\"timeout\"", "\"" + key + "\":1,\"timeout\""));
        assertEquals(List.of(new OfflineServiceMetadata.Finding("ERROR", "UNSUPPORTED_EXIT_CODE",
                "roles[0].statusRunner." + key)), scan().getFirst().findings());
    }

    @Test
    void allowsOmittedProbesAndExitCodeDescriptions() throws IOException {
        var json = JacksonUtils.getInstance().readTree(DDL);
        var role = (ObjectNode) json.at("/roles/0");
        role.remove("statusRunner");
        write("A", json.toString());
        write("B", dependent("B", "A").replace("\"timeout\"", "\"exitCodeDescription\":\"ok\",\"timeout\""));
        assertTrue(scan().stream().allMatch(entry -> entry.findings().isEmpty()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "[{}]", "true", "null", "\"{}\"", "\"not-json\""})
    void rejectsNonObjectProbesWithoutLosingOtherDefinitions(String value) throws IOException {
        var json = JacksonUtils.getInstance().readTree(DDL);
        ((ObjectNode) json.at("/roles/0")).set("statusRunner", JacksonUtils.getInstance().readTree(value));
        write("A", json.toString());
        write("B", dependent("B", "A"));
        var entries = scan();
        assertEquals(2, entries.size());
        assertEquals(List.of(new OfflineServiceMetadata.Finding("ERROR", "STATUS_RUNNER", "roles[0].statusRunner")),
                entries.getFirst().findings());
        assertEquals("1", entries.getFirst().version());
        assertTrue(entries.getLast().findings().isEmpty());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "program|{}|STATUS_PROGRAM",
            "program|false|STATUS_PROGRAM",
            "args|{}|STATUS_ARGS",
            "args|\"status\"|STATUS_ARGS",
            "args|[42]|STATUS_ARGS",
            "args|[null]|STATUS_ARGS"
    })
    void checksProbeTypesBeforeCoercion(String key, String value, String rule) throws IOException {
        var json = JacksonUtils.getInstance().readTree(DDL);
        ((ObjectNode) json.at("/roles/0/statusRunner")).set(key, JacksonUtils.getInstance().readTree(value));
        write("A", json.toString());
        assertEquals(List.of(new OfflineServiceMetadata.Finding("ERROR", rule, "roles[0].statusRunner." + key)),
                scan().getFirst().findings());
    }

    @Test
    void marksBothCopiesOfTheSameVersionButAllowsOtherVersions() throws IOException {
        write("A", DDL);
        write("A/2", DDL.replace("\"1\"", "\"2\""));
        write("A/1", DDL);
        var entries = scan();
        assertEquals(List.of("A/1/service_ddl.json", "A/2/service_ddl.json", "A/service_ddl.json"),
                entries.stream().map(OfflineServiceMetadata.Entry::file).toList());
        var conflict = new OfflineServiceMetadata.Finding("ERROR", "DUPLICATE_SERVICE_VERSION", "version");
        assertEquals(List.of(conflict), entries.getFirst().findings());
        assertTrue(entries.get(1).findings().isEmpty());
        assertEquals(List.of(conflict), entries.getLast().findings());
        assertEquals(1, OfflineServiceMetadata.exitCode(entries, true));
    }

    @Test
    void collapsesIdenticalFindingsButRetainsBothVariableNames() throws IOException {
        write("A", DDL.replace("${A.Server.__host__}:${ROOT.Port}", "${A.X.__host__}:${A.Y.__host__}"));
        var entry = scan().getFirst();
        assertEquals(List.of(new OfflineServiceMetadata.Finding("ERROR", "UNKNOWN_ROLE", "parameters[1].defaultValue")),
                entry.findings());
        assertEquals(List.of("A.X.__host__", "A.Y.__host__"), entry.runtimeVariables());
    }

    @Test
    void reportsOnlyActualCycleParticipants() throws IOException {
        write("A", dependent("A", "B"));
        write("B", dependent("B", "A"));
        write("C", dependent("C", "B"));
        var entries = scan();
        assertEquals(3, entries.size());
        for (var entry : entries.subList(0, 2)) {
            assertEquals(List.of(new OfflineServiceMetadata.Finding("ERROR", "DEPENDENCY_CYCLE", "dependencies[0]")),
                    entry.findings());
        }
        assertTrue(entries.getLast().findings().isEmpty());
    }

    private static String dependent(String service, String dependency) {
        return DDL.replace("\"A\"", "\"" + service + "\"").replace("A.Server", service + ".Server")
                .replace("\"dependencies\":[]", "\"dependencies\":[\"" + dependency + "\"]");
    }

    @Test
    void distinguishesUnverifiedDependenciesAndWarningsFromErrors() throws IOException {
        write("A", dependent("A", "Elsewhere").replace("\"port\",\"url\"", "\"deprecated\""));
        var result = scan();
        assertEquals(List.of("WARNING", "UNVERIFIED"),
                result.getFirst().findings().stream().map(OfflineServiceMetadata.Finding::severity).toList());
        assertEquals(0, OfflineServiceMetadata.exitCode(result, true));
        write("B", "{");
        var withError = scan();
        assertEquals(2, withError.size());
        assertEquals("INVALID_DDL", withError.getLast().findings().getFirst().rule());
        assertEquals(0, OfflineServiceMetadata.exitCode(withError, false));
        assertEquals(1, OfflineServiceMetadata.exitCode(withError, true));
    }

    @Test
    void doesNotMixEdgesFromDifferentVersions() throws IOException {
        write("A/1", dependent("A", "B"));
        write("A/2", DDL.replace("\"1\"", "\"2\""));
        write("B", dependent("B", "A"));
        var result = scan();
        assertEquals(List.of(new OfflineServiceMetadata.Finding("UNVERIFIED", "DEPENDENCY_TARGET", "dependencies[0]")),
                result.getLast().findings());
        assertTrue(result.getFirst().findings().isEmpty());
        assertEquals(0, OfflineServiceMetadata.exitCode(result, true));
    }

    @Test
    void listsRuntimeValuesWithoutResolvingThemOrLeakingOtherValues() throws IOException {
        write("A", DDL.replace("1234", "${ROOT.Service.port}")
                .replace("${A.Server.__host__}", "sensitive-literal-${Other.Server.__host__}"));
        var result = scan();
        assertEquals(List.of("Other.Server.__host__", "ROOT.Port", "ROOT.Service.port"), result.getFirst().runtimeVariables());
        assertEquals("ROLE_TARGET", result.getFirst().findings().getFirst().rule());
        assertEquals(0, OfflineServiceMetadata.exitCode(result, true));
        assertFalse(JacksonUtils.write(result).contains("sensitive-literal"));
    }

    @Test
    void cliPrintsTheCompleteReportEvenForMalformedProbes() throws IOException {
        var json = JacksonUtils.getInstance().readTree(DDL);
        ((ObjectNode) json.at("/roles/0")).putArray("statusRunner");
        write("A", json.toString());
        write("B", dependent("B", "A"));

        var report = run("report", "test", root.toString());
        var strict = run("strict", "test", root.toString());
        assertEquals(0, report.code());
        assertEquals(1, strict.code());
        assertEquals("", report.err());
        assertEquals("", strict.err());
        assertEquals(report.out(), strict.out());
        var entries = JacksonUtils.getInstance().readTree(report.out());
        assertEquals(2, entries.size());
        assertEquals("A/service_ddl.json", entries.get(0).get("file").asText());
        var finding = entries.get(0).get("findings").get(0);
        assertEquals("STATUS_RUNNER", finding.get("rule").asText());
        assertEquals("roles[0].statusRunner", finding.get("field").asText());
        assertEquals("B/service_ddl.json", entries.get(1).get("file").asText());
        assertTrue(entries.get(1).get("findings").isEmpty());
    }

    @Test
    void cliReturnsTwoWithOnlyStderrForUsageAndDirectoryErrors() throws IOException {
        String dir = root.toString();
        for (var result : List.of(run(), run("bad", "test", dir), run("report", " ", dir),
                run("strict", "test", ""), run("report", "test", "  "), run("strict", "test", dir),
                run("report", "test", root.resolve("missing").toString()))) {
            assertEquals(2, result.code());
            assertEquals("", result.out());
            assertFalse(result.err().isBlank());
        }
        write("A", DDL);
        var valid = run("strict", "test", dir);
        assertEquals(0, valid.code());
        assertEquals("", valid.err());
        assertEquals(JacksonUtils.write(scan()), valid.out().strip());
    }

    private record Result(int code, String out, String err) {
    }

    private Result run(String... args) {
        var stdout = new ByteArrayOutputStream();
        var stderr = new ByteArrayOutputStream();
        try (
                var out = new PrintStream(stdout, true, StandardCharsets.UTF_8);
                var err = new PrintStream(stderr, true, StandardCharsets.UTF_8)) {
            int code = OfflineServiceMetadata.run(args, out, err);
            return new Result(code, stdout.toString(StandardCharsets.UTF_8), stderr.toString(StandardCharsets.UTF_8));
        }
    }

    @Test
    void rejectsEmptyInput() {
        assertThrows(IOException.class, this::scan);
    }
}
