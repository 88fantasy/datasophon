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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.datasophon.common.utils.JacksonUtils;
import com.datasophon.common.utils.Md5Utils;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;

/** 验证 OTELCOLLECTOR service_ddl.json 结构与关键字段(Task 4 — Phase A1)。 */
class OtelCollectorDdlLoadTest {

    private static final String META_RELATIVE =
            "package/raw/meta/datacluster-physical/OTELCOLLECTOR";

    private static final String README_RELATIVE =
            "deploy/observability/otelcol/README.md";

    /**
     * 稳健地定位 service_ddl.json：测试通过 {@code -pl datasophon-api} 运行时 user.dir 是模块目录，
     * 向上一级即仓库根；也兼容从仓库根直接运行的场景。
     */
    private File locateRepoFile(String relative) {
        // 优先：从 user.dir 向上一级（模块 → 仓库根）
        File candidate = new File(System.getProperty("user.dir")).toPath()
                .resolve("../")
                .resolve(relative)
                .normalize()
                .toFile();
        if (candidate.exists()) {
            return candidate;
        }
        // 备选：user.dir 本身就是仓库根
        candidate = new File(System.getProperty("user.dir"), relative);
        if (candidate.exists()) {
            return candidate;
        }
        // 最后兜底
        return new File("../" + relative).getAbsoluteFile();
    }

    private File locateDdl() {
        return locateRepoFile(META_RELATIVE + "/service_ddl.json");
    }

    @Test
    void flatSourceAndVersionedTargetHaveIndependentTemplatesAndMatchingControlScriptDigests() throws Exception {
        File root = locateRepoFile(META_RELATIVE);
        assertFalse(new File(root, "0.156.0").exists());
        for (String version : List.of("0.156.0", "0.157.0")) {
            File directory = "0.156.0".equals(version) ? root : new File(root, version);
            JsonNode ddl = JacksonUtils.getInstance().readTree(Files.readString(new File(directory, "service_ddl.json").toPath()));
            assertEquals(version, ddl.path("version").asText(null));
            JsonNode arch = ddl.get("arch");
            assertEquals("0.157.0".equals(version) ? java.util.Set.of("x86_64") : java.util.Set.of("x86_64", "aarch64"),
                    arch.properties().stream().map(java.util.Map.Entry::getKey).collect(java.util.stream.Collectors.toSet()));
            JsonNode hook = ddl.get("roles").get(0).get("hooks").get(0);
            assertEquals("POST_INSTALL", hook.path("type").asText(null));
            JsonNode params = hook.get("params");
            var script = new File(directory, params.path("from").asText(null)).toPath();
            assertEquals(Md5Utils.md5Hex(script), params.path("md5").asText(null));
            assertTrue(Files.readString(script).contains("9>&- &"));
            for (String template : List.of("otelcol.ftl", "otelcol-env.ftl")) {
                assertTrue(Files.isRegularFile(new File(directory, "templates/" + template).toPath()));
            }
        }
    }

    @Test
    void secretParametersUsePasswordFieldType() throws Exception {
        for (String version : List.of("0.156.0", "0.157.0")) {
            JsonNode ddl = JacksonUtils.getInstance().readTree(Files.readString(
                    ("0.156.0".equals(version) ? locateDdl() : locateRepoFile(META_RELATIVE + "/" + version + "/service_ddl.json")).toPath()));
            for (String name : List.of("dorisPassword", "s3SecretKey")) {
                JsonNode parameter = stream(ddl.get("parameters"))
                        .filter(item -> name.equals(item.path("name").asText(null)))
                        .findFirst()
                        .orElseThrow(() -> new AssertionError(version + " missing " + name));
                assertEquals("password", parameter.path("type").asText(null), version + " " + name);
            }
        }
    }

    @Test
    void ddl_is_valid_and_declares_per_node_worker_role() throws Exception {
        File ddl = locateDdl();
        assertTrue(ddl.exists(), "service_ddl.json 必须存在: " + ddl.getAbsolutePath());

        String content = new String(Files.readAllBytes(ddl.toPath()), StandardCharsets.UTF_8);
        JsonNode json = JacksonUtils.getInstance().readTree(content);

        // 服务名
        assertEquals("OTELCOLLECTOR", json.path("name").asText(null));

        // 角色断言
        JsonNode roles = json.get("roles");
        JsonNode role = roles.get(0);
        assertEquals("OtelCollector", role.path("name").asText(null));
        assertEquals("worker", role.path("roleType").asText(null));
        assertEquals("1+", role.path("cardinality").asText(null));
        assertEquals("otelSelfMetricsPort", role.path("jmxPortParam").asText(null));

        // configWriter 指向 otelcol.ftl
        JsonNode yamlGenerator = json.get("configWriter")
                .get("generators")
                .get(0);
        String templateName = yamlGenerator.path("templateName").asText(null);
        assertEquals("otelcol.ftl", templateName);
        assertTrue(stream(yamlGenerator.get("includeParams")).anyMatch(item -> "nodeHostname".equals(item.textValue())),
                "otelcol.ftl 使用 nodeHostname，首次安装 DDL includeParams 必须传入该变量");

        // POST_INSTALL hook 下载 control.sh
        JsonNode hook = role.get("hooks").get(0);
        assertEquals("download", hook.path("action").asText(null));
    }

    /**
     * H1 — 预检：DDL 声明的每个 arch packageName 必须在 vendoring README 中出现，
     * 且 README 为每个包记录了一个 32 位 md5（防止 DDL 与 vendoring 文档漂移）。
     */
    @Test
    void ddl_package_names_are_documented_in_vendoring_readme_with_md5() throws Exception {
        File ddl = locateDdl();
        assertTrue(ddl.exists(), "service_ddl.json 必须存在: " + ddl.getAbsolutePath());

        File readme = locateRepoFile(README_RELATIVE);
        assertTrue(readme.exists(), "vendoring README 必须存在: " + readme.getAbsolutePath());

        String ddlContent = new String(Files.readAllBytes(ddl.toPath()), StandardCharsets.UTF_8);
        String readmeContent = new String(Files.readAllBytes(readme.toPath()), StandardCharsets.UTF_8);

        JsonNode json = JacksonUtils.getInstance().readTree(ddlContent);
        JsonNode arch = json.get("arch");
        assertTrue(arch != null && !arch.isEmpty(), "arch 字段必须存在且非空");

        // 正则匹配 README 中每行 `| packageName | ... | <32位md5> |` 的格式
        Pattern md5Pattern = Pattern.compile("[a-f0-9]{32}");

        List<String> missing = new ArrayList<>();
        for (var entry : arch.properties()) {
            String archKey = entry.getKey();
            JsonNode archEntry = entry.getValue();
            String packageName = archEntry.path("packageName").asText(null);
            assertTrue(packageName != null && !packageName.isEmpty(),
                    "arch." + archKey + ".packageName 不能为空");

            // 检查 README 包含该 packageName
            assertTrue(readmeContent.contains(packageName),
                    "README 未记录包: " + packageName + " (arch=" + archKey + ")");

            // 检查同一行或相邻表格行包含 32 位 md5
            boolean hasMd5 = false;
            for (String line : readmeContent.split("\n")) {
                if (line.contains(packageName)) {
                    Matcher m = md5Pattern.matcher(line);
                    if (m.find()) {
                        hasMd5 = true;
                        break;
                    }
                }
            }
            if (!hasMd5) {
                missing.add(packageName);
            }
        }
        assertTrue(missing.isEmpty(),
                "以下包在 README 中缺少 32 位 md5 记录: " + missing);
    }
}
