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

package com.datasophon.api.load;

import static com.datasophon.api.load.DdlTestNodes.stream;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.datasophon.common.utils.JacksonUtils;
import com.datasophon.common.utils.Md5Utils;

import java.io.File;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;

import freemarker.template.Configuration;

/** 校验 Apache Gravitino 标准发行包的安装脚本、环境变量和血缘配置。 */
class GravitinoDdlLoadTest {

    private static final String DDL_RELATIVE = "package/raw/meta/datacluster-physical/GRAVITINO/service_ddl.json";

    private File locateDdl() {
        File candidate = new File(System.getProperty("user.dir")).toPath()
                .resolve("../")
                .resolve(DDL_RELATIVE)
                .normalize()
                .toFile();
        if (candidate.exists()) {
            return candidate;
        }
        candidate = new File(System.getProperty("user.dir"), DDL_RELATIVE);
        if (candidate.exists()) {
            return candidate;
        }
        return new File("../" + DDL_RELATIVE).getAbsoluteFile();
    }

    private JsonNode loadDdl() throws Exception {
        File ddl = locateDdl();
        assertTrue(ddl.exists(), "service_ddl.json 必须存在: " + ddl.getAbsolutePath());
        String content = new String(Files.readAllBytes(ddl.toPath()), StandardCharsets.UTF_8);
        return JacksonUtils.getInstance().readTree(content);
    }

    @Test
    void officialReleaseUsesMatchingMysqlSchema() throws Exception {
        JsonNode ddl = loadDdl();
        assertEquals("2.0.0", ddl.path("version").asText());
        assertEquals("gravitino-2.0.0-bin.tar.gz", ddl.at("/arch/common/packageName").asText());
        assertEquals("gravitino-2.0.0-bin", ddl.at("/arch/common/decompressPackageName").asText());

        var downloads = stream(ddl.at("/roles/0/hooks"))
                .filter(hook -> "download".equals(hook.path("action").asText()))
                .map(hook -> hook.get("params"))
                .toList();
        assertEquals(1, downloads.size());
        JsonNode download = downloads.getFirst();
        assertEquals("script/V2.0.0__DDL.sql", download.path("from").asText());
        assertEquals("db/migration/V2.0.0__DDL.sql", download.path("to").asText());
        var schema = locateDdl().toPath().resolveSibling(download.get("from").asText());
        assertTrue(Files.isRegularFile(schema), schema.toString());
        String md5 = Md5Utils.md5Hex(schema);
        assertEquals("872996f4967c5924632c4dee067bbe7e", md5);
        assertEquals(md5, download.path("md5").asText());
    }

    @Test
    void rendersReleaseAndWebUiDefaultsForTheShell() throws Exception {
        JsonNode ddl = loadDdl();
        JsonNode generator = ddl.at("/configWriter/generators/1");
        assertEquals("gravitino-env.sh", generator.path("filename").asText());
        var data = new HashMap<String, String>();
        for (JsonNode name : generator.get("includeParams")) {
            data.put(name.asText(), findParameterDefaultValue(ddl.get("parameters"), name.asText()));
        }

        Configuration config = new Configuration(Configuration.getVersion());
        config.setDirectoryForTemplateLoading(new File(locateDdl().getParentFile(), "templates"));
        StringWriter out = new StringWriter();
        config.getTemplate(generator.get("templateName").asText()).process(data, out);

        var lines = out.toString().lines().toList();
        assertTrue(lines.contains("export JAVA_HOME=$JAVA_HOME17"));
        assertTrue(lines.contains("export GRAVITINO_VERSION=2.0.0"));
        assertTrue(lines.contains("export GRAVITINO_USE_WEB_V2=\"${GRAVITINO_USE_WEB_V2:-true}\""));
    }

    @Test
    void declaresAndWritesOnlyOfficialLineageSettings() throws Exception {
        JsonNode ddl = loadDdl();
        JsonNode generator = ddl.at("/configWriter/generators/0");
        assertEquals("gravitino.conf", generator.path("filename").asText());
        JsonNode parameters = ddl.get("parameters");
        var expected = Set.of("gravitino.lineage.source", "gravitino.lineage.processorClass",
                "gravitino.lineage.sinks", "gravitino.lineage.sinkQueueCapacity");
        assertEquals(expected, stream(generator.get("includeParams")).map(JsonNode::asText)
                .filter(name -> name.startsWith("gravitino.lineage.")).collect(Collectors.toSet()));
        assertEquals(expected, stream(parameters).map(parameter -> parameter.get("name").asText())
                .filter(name -> name.startsWith("gravitino.lineage.")).collect(Collectors.toSet()));
        assertEquals("http", findParameterDefaultValue(parameters, "gravitino.lineage.source"));
        assertEquals("org.apache.gravitino.lineage.processor.NoopProcessor",
                findParameterDefaultValue(parameters, "gravitino.lineage.processorClass"));
        assertEquals("log", findParameterDefaultValue(parameters, "gravitino.lineage.sinks"));
        assertEquals("10000", findParameterDefaultValue(parameters, "gravitino.lineage.sinkQueueCapacity"));
    }

    private static String findParameterDefaultValue(JsonNode parameters, String name) {
        return findParameter(parameters, name).path("defaultValue").asText(null);
    }

    private static JsonNode findParameter(JsonNode parameters, String name) {
        for (int i = 0; i < parameters.size(); i++) {
            JsonNode parameter = parameters.get(i);
            if (name.equals(parameter.path("name").asText(null))) {
                return parameter;
            }
        }
        throw new AssertionError("parameter not found: " + name);
    }
}
