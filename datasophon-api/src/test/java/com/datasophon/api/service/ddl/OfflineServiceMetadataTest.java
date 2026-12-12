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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.alibaba.fastjson2.JSON;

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
        assertEquals(JSON.toJSONString(result), JSON.toJSONString(scan()));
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

    @Test
    void rejectsExitCodeOverridesIgnoredByWorker() throws IOException {
        write("A", DDL.replace("\"timeout\"", "\"successExitCode\":1,\"timeout\""));
        assertEquals(List.of(new OfflineServiceMetadata.Finding("ERROR", "UNSUPPORTED_EXIT_CODE",
                "roles[0].statusRunner.successExitCode")), scan().getFirst().findings());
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
        assertFalse(JSON.toJSONString(result).contains("sensitive-literal"));
    }

    @Test
    void rejectsEmptyInput() {
        assertThrows(IOException.class, this::scan);
    }
}
