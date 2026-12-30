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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.datasophon.common.utils.JacksonUtils;
import com.datasophon.common.utils.Md5Utils;

import java.io.File;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import freemarker.template.Configuration;
import freemarker.template.Template;
import freemarker.template.TemplateException;

/**
 * SEATUNNEL 服务元数据的可渲染性校验。
 *
 * <p>平台只把 {@code configWriter.generators[].includeParams} 中**存在于 parameters** 的参数塞进模板
 * 数据（{@code DdlMetaServiceImpl#buildConfigFileMap} 按 {@code map.containsKey} 严格过滤，
 * {@code FreemakerUtils#renderCustomConfigFormat} 只读 {@code configType=map} 的配置项）。
 * 因此角色策略生成的集群变量必须像 ELASTICSEARCH 的 {@code discovery.seed_hosts} 那样，
 * 经由某个 DDL 参数的 defaultValue 占位符引进来——直接把变量名写进 includeParams 会被静默丢弃，
 * 模板渲染时抛 {@code InvalidReferenceException}，整个服务的配置下发失败。
 *
 * <p>这里复刻那条链路（includeParams 过滤 → defaultValue 回填 → 占位符替换 → FreeMarker 渲染），
 * 用只含平台真实会提供的变量去渲染全部模板，而不是手工喂一份齐全的变量表。
 */
class SeaTunnelDdlLoadTest {

    private static final String META_RELATIVE = "package/raw/meta/datacluster-physical/SEATUNNEL";
    private static final List<String> ENGINE_FILES = List.of("seatunnel-master.yaml", "seatunnel-worker.yaml", "seatunnel.yaml");

    /** {@code FreemakerUtils#renderCustomConfigFormat} 无条件注入的内置变量。 */
    private static final Map<String, Object> BUILTIN_VARS =
            Map.of("ip", "192.168.10.131", "host", "ddh-01", "itemList", List.of());

    /** 角色策略 {@code generateClusterVariable} 写入 GlobalVariables 的集群变量。 */
    private static final Map<String, String> CLUSTER_VARIABLES = Map.of(
            "${SEATUNNEL.clusterName}", "seatunnel-cluster1",
            "${SEATUNNEL.masterMembers}", "ddh-02:5801,ddh-03:5801",
            "${SEATUNNEL.workerMembers}", "ddh-03:5802,ddh-04:5802,ddh-05:5802",
            "${ROOT.Rustfs.__hostIp__}", "192.168.10.131",
            "${ROOT.Rustfs.__port__}", "9040",
            "${ROOT.Rustfs.access_key}", "test-ak",
            "${ROOT.Rustfs.secret_key}", "test-sk",
            "${GRAVITINO.GravitinoServer.__hostIp__}", "192.168.10.132",
            "${GRAVITINO.gravitino.server.webserver.httpPort}", "8090");

    @Test
    void officialReleaseUsesJava17AndVerifiedPluginsForEachRole() throws Exception {
        JsonNode ddl = loadDdl();
        assertEquals("3.1.0", ddl.path("version").asText());
        for (String arch : List.of("x86_64", "aarch64")) {
            JsonNode pkg = ddl.get("arch").get(arch);
            assertEquals("apache-seatunnel-3.1.0-bin.tar.gz", pkg.path("packageName").asText());
            assertEquals("apache-seatunnel-3.1.0", pkg.path("decompressPackageName").asText());
        }

        var plugins = Map.of(
                "connectors/connector-jdbc-3.1.0.jar", "9d4bf77cf9fce8d4e772c032de557419",
                "connectors/connector-cdc-mysql-3.1.0.jar", "fc42d14f7529e9a9bfefe97fc569b5b2",
                "connectors/connector-doris-3.1.0.jar", "05962306dc7814cc5a52f4225d251230",
                "lib/mysql-connector-java-8.0.27.jar", "32d166ff407fb9ada81b76e0b1cac3a9");
        assertEquals(List.of("SeaTunnelClient", "SeaTunnelMaster", "SeaTunnelWorker"),
                stream(ddl.get("roles")).map(role -> role.get("name").asText()).sorted().toList());
        for (JsonNode role : ddl.get("roles")) {
            String name = role.get("name").asText();
            var scripts = hookParams(role, "append_line", "source");
            assertEquals("SeaTunnelClient".equals(name) ? Set.of("bin/seatunnel.sh")
                    : Set.of("bin/seatunnel-cluster.sh", "bin/seatunnel.sh"), scripts.keySet(), name);
            for (JsonNode script : scripts.values()) {
                assertEquals(19, script.path("line").asInt(), name);
                assertEquals("export JAVA_HOME=$JAVA_HOME17; export PATH=$JAVA_HOME/bin:$PATH", script.path("text").asText(), name);
            }

            var jars = hookParams(role, "nexus", "to");
            assertEquals(plugins.keySet(), jars.keySet(), name);
            plugins.forEach((target, md5) -> {
                JsonNode jar = jars.get(target);
                assertEquals("plugins/seatunnel/" + new File(target).getName(), jar.path("from").asText(), name);
                assertEquals(md5, jar.path("md5").asText(), name + " " + target);
            });
        }
    }

    private static Map<String, JsonNode> hookParams(JsonNode role, String action, String key) {
        return stream(role.get("hooks"))
                .filter(hook -> "POST_INSTALL".equals(hook.path("type").asText()) && action.equals(hook.path("action").asText()))
                .map(hook -> hook.get("params"))
                .collect(Collectors.toMap(params -> params.get(key).asText(), params -> params));
    }

    @Test
    void everyIncludeParamIsDeclaredAsParameter() throws Exception {
        JsonNode ddl = loadDdl();
        Set<String> declared = parameterNames(ddl);

        Map<String, List<String>> undeclared = new LinkedHashMap<>();
        for (JsonNode generator : generators(ddl)) {
            List<String> missing = stream(generator.get("includeParams")).map(JsonNode::asText)
                    .filter(name -> !declared.contains(name))
                    .toList();
            if (!missing.isEmpty()) {
                undeclared.put(generator.path("filename").asText(null), missing);
            }
        }

        assertTrue(undeclared.isEmpty(),
                () -> "includeParams 引用了 parameters 中不存在的名字，这些变量不会进入模板数据，"
                        + "渲染时会抛 InvalidReferenceException：" + undeclared);
    }

    @Test
    void allTemplatesRenderIntoValidYamlWithOnlyPlatformSuppliedVariables() throws Exception {
        JsonNode ddl = loadDdl();
        Map<String, String> rendered = renderAll(ddl);

        assertEquals(8, rendered.size(), "generator 数量变化时请同步核对本用例的断言");

        // http.port 按角色分流：master 版拿不到 workerHttpPort，走 <#else> 用 masterHttpPort
        assertEquals("18088", httpPort(rendered.get("seatunnel-master.yaml")));
        assertEquals("18089", httpPort(rendered.get("seatunnel-worker.yaml")));
        assertEquals("18088", httpPort(rendered.get("seatunnel.yaml")), "客户端配置与 master 版一致");

        for (Map.Entry<String, String> entry : rendered.entrySet()) {
            if (entry.getKey().endsWith(".yaml")) {
                assertNotNull(new Yaml().load(entry.getValue()), entry.getKey() + " 不是合法 YAML");
            }
        }
    }

    @Test
    void hazelcastTemplatesResolveClusterVariablesGeneratedByRoleStrategies() throws Exception {
        Map<String, String> rendered = renderAll(loadDdl());

        String master = rendered.get("hazelcast-master.yaml");
        assertTrue(master.contains("cluster-name: seatunnel-cluster1"), master);
        assertTrue(master.contains("- ddh-02:5801") && master.contains("- ddh-03:5801"), "master 成员缺失");
        assertTrue(master.contains("- ddh-03:5802") && master.contains("- ddh-05:5802"), "worker 成员缺失");
        assertTrue(master.contains("fs.s3a.endpoint: http://192.168.10.131:9040"), "S3 endpoint 未渲染");
        assertTrue(master.contains("map-store"), "master 必须配 IMap map-store");

        String worker = rendered.get("hazelcast-worker.yaml");
        assertTrue(worker.contains("- ddh-02:5801") && worker.contains("- ddh-03:5802"), "worker 成员表不完整");
        assertFalse(worker.contains("map-store"), "worker 不配 map-store");
        assertTrue(worker.contains("port: 5802"), worker);

        // 客户端只连 master，不能把 worker 当成连接入口
        String client = rendered.get("hazelcast-client.yaml");
        assertTrue(client.contains("- ddh-02:5801"), client);
        assertFalse(client.contains("5802"), "client cluster-members 不应包含 worker");
    }

    @Test
    void jvmOptionsTemplatesSetMemoryAndJava17ModuleAccess() throws Exception {
        Map<String, String> rendered = renderAll(loadDdl());

        assertTrue(rendered.get("jvm_master_options").contains("-Xms2g"), "master 堆默认 2g");
        assertTrue(rendered.get("jvm_worker_options").contains("-Xmx4g"), "worker 堆默认 4g");
        assertTrue(rendered.get("jvm_worker_options").contains("-XX:MaxDirectMemorySize=1g"), "direct 内存默认 1g");
        var moduleOptions = List.of(
                "--add-opens=java.base/java.lang=ALL-UNNAMED",
                "--add-opens=java.base/java.net=ALL-UNNAMED",
                "--add-opens=java.base/java.nio=ALL-UNNAMED",
                "--add-opens=java.base/java.util=ALL-UNNAMED",
                "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED",
                "--add-exports=java.security.jgss/sun.security.krb5=ALL-UNNAMED");
        for (String file : List.of("jvm_master_options", "jvm_worker_options")) {
            var lines = rendered.get(file).lines().toList();
            moduleOptions.forEach(option -> assertTrue(lines.contains(option), file + " 缺少 " + option));
        }
    }

    @Test
    void defaultConfigurationOmitsLineageWithOrWithoutGravitino() throws Exception {
        JsonNode ddl = loadDdl();
        assertEquals(BooleanNode.FALSE, parameter(ddl, "lineageEnabled").get("defaultValue"));
        assertEquals(BooleanNode.FALSE, parameter(ddl, "lineageUrl").get("required"));
        assertEquals(BooleanNode.FALSE, parameter(ddl, "lineageToken").get("required"));
        for (var variables : List.of(CLUSTER_VARIABLES, withoutGravitino())) {
            var rendered = renderAll(ddl, variables);
            for (String file : ENGINE_FILES) {
                assertFalse(engine(rendered.get(file)).containsKey("openlineage"), file);
            }
        }
    }

    /** 实机复现：token 默认为空时渲染出 {@code auth_token: }（YAML null），SeaTunnel master 启动即 Fatal。 */
    @Test
    void enabledLineageResolvesGravitinoAndOmitsEmptyToken() throws Exception {
        var rendered = renderAll(ddlWithLineageEnabled());
        for (String file : ENGINE_FILES) {
            Map<?, ?> openlineage = (Map<?, ?>) engine(rendered.get(file)).get("openlineage");
            assertNotNull(openlineage, file);
            assertEquals(true, openlineage.get("enabled"), file);
            assertEquals("http://192.168.10.132:8090/api/lineage", openlineage.get("url"), file);
            assertFalse(openlineage.containsKey("auth_token"), file + " 不应输出空的 auth_token");
        }
    }

    @Test
    void yamlPreservesSpecialCharactersInS3CredentialsAndLineageToken() throws Exception {
        String accessKey = "#access: \"quoted\"\\path";
        String secretKey = "#secret: \"quoted\"\\path";
        String token = "#token: \"quoted\"\\path";
        var variables = new HashMap<>(CLUSTER_VARIABLES);
        variables.put("${ROOT.Rustfs.access_key}", accessKey);
        variables.put("${ROOT.Rustfs.secret_key}", secretKey);
        JsonNode ddl = ddlWithLineageEnabled();
        parameter(ddl, "lineageToken").put("value", token);
        var rendered = renderAll(ddl, variables);

        Yaml yaml = new Yaml();
        for (String file : ENGINE_FILES) {
            JsonNode document = JacksonUtils.getInstance().valueToTree(yaml.load(rendered.get(file)));
            JsonNode config = document.at("/seatunnel/engine/checkpoint/storage/plugin-config");
            assertEquals(secretKey, config.path("fs.s3a.secret.key").textValue(), file);
            assertEquals(accessKey, config.path("fs.s3a.access.key").textValue(), file);
            assertEquals(token, document.at("/seatunnel/engine/openlineage/auth_token").textValue(), file);
        }

        JsonNode master = JacksonUtils.getInstance().valueToTree(yaml.load(rendered.get("hazelcast-master.yaml")));
        JsonNode properties = master.at("/hazelcast/map/engine*/map-store/properties");
        assertEquals(secretKey, properties.path("fs.s3a.secret.key").textValue(), "hazelcast-master.yaml");
        assertEquals(accessKey, properties.path("fs.s3a.access.key").textValue(), "hazelcast-master.yaml");
    }

    @Test
    void enabledLineageRequiresResolvedGravitinoUrl() throws Exception {
        TemplateException lineage = assertThrows(TemplateException.class, () -> renderAll(ddlWithLineageEnabled(), withoutGravitino()));
        assertTrue(lineage.getMessage().contains("lineageUrl is required"));
    }

    @Test
    void unresolvedRustfsPlaceholderFailsRendering() throws Exception {
        Map<String, String> noRustfs = new HashMap<>(CLUSTER_VARIABLES);
        noRustfs.remove("${ROOT.Rustfs.__port__}");
        TemplateException s3 = assertThrows(TemplateException.class, () -> renderAll(loadDdl(), noRustfs));
        assertTrue(s3.getMessage().contains("s3Endpoint is unresolved"));
    }

    @Test
    void controlScriptHookMd5MatchesTheScriptOnDisk() throws Exception {
        File script = new File(metaDir(), "script/control.sh");
        assertTrue(script.isFile(), "control.sh 缺失: " + script.getAbsolutePath());
        String actual = Md5Utils.md5Hex(script.toPath());

        List<String> declared = stream(loadDdl().get("roles"))
                .flatMap(role -> stream(role.get("hooks")))
                .filter(hook -> "download".equals(hook.path("action").asText(null)))
                .map(hook -> hook.get("params"))
                .filter(params -> "control.sh".equals(params.path("to").asText(null)))
                .map(params -> params.path("md5").asText(null))
                .toList();

        assertEquals(2, declared.size(), "Master 与 Worker 各应有一个 control.sh 下发钩子");
        declared.forEach(md5 -> assertEquals(actual, md5, "改了 control.sh 就要回填 DDL 里的 md5"));
    }

    /** 复刻 includeParams 过滤 → defaultValue 回填 → 占位符替换 → FreeMarker 渲染。 */
    private Map<String, String> renderAll(JsonNode ddl) throws Exception {
        return renderAll(ddl, CLUSTER_VARIABLES);
    }

    private Map<String, String> renderAll(JsonNode ddl, Map<String, String> variables) throws Exception {
        Map<String, JsonNode> parameters = stream(ddl.get("parameters"))
                .collect(Collectors.toMap(p -> p.path("name").asText(null), p -> p, (a, b) -> a, LinkedHashMap::new));

        Configuration config = new Configuration(Configuration.getVersion());
        config.setDirectoryForTemplateLoading(new File(metaDir(), "templates"));

        Map<String, String> rendered = new LinkedHashMap<>();
        for (JsonNode generator : generators(ddl)) {
            Map<String, Object> data = new HashMap<>(BUILTIN_VARS);
            for (JsonNode included : generator.get("includeParams")) {
                String name = included.asText();
                JsonNode parameter = parameters.get(name);
                // DdlMetaServiceImpl#buildConfigFileMap: 不在 parameters 里的名字直接丢弃
                if (parameter == null || !"map".equals(parameter.path("configType").asText(null))) {
                    continue;
                }
                // ServiceInstallServiceImpl#applyDefaultValues: value 为空时回落 defaultValue
                JsonNode value = parameter.hasNonNull("value") ? parameter.get("value") : parameter.get("defaultValue");
                data.put(name, resolvePlaceholders(value != null && value.isTextual() ? value.textValue() : String.valueOf(value), variables));
            }
            Template template = config.getTemplate(generator.path("templateName").asText(null));
            StringWriter out = new StringWriter();
            template.process(data, out);
            rendered.put(generator.path("filename").asText(null), out.toString());
        }
        return rendered;
    }

    private static String resolvePlaceholders(String value, Map<String, String> variables) {
        String resolved = value;
        for (Map.Entry<String, String> variable : variables.entrySet()) {
            resolved = resolved.replace(variable.getKey(), variable.getValue());
        }
        return resolved;
    }

    private static Map<String, String> withoutGravitino() {
        var variables = new HashMap<>(CLUSTER_VARIABLES);
        variables.keySet().removeIf(key -> key.startsWith("${GRAVITINO."));
        return variables;
    }

    private JsonNode ddlWithLineageEnabled() throws Exception {
        JsonNode ddl = loadDdl();
        parameter(ddl, "lineageEnabled").put("value", true);
        return ddl;
    }

    private static ObjectNode parameter(JsonNode ddl, String name) {
        return (ObjectNode) stream(ddl.get("parameters"))
                .filter(param -> name.equals(param.path("name").asText())).findFirst().orElseThrow();
    }

    private static Map<?, ?> engine(String seatunnelYaml) {
        Map<?, ?> yaml = new Yaml().load(seatunnelYaml);
        return (Map<?, ?>) ((Map<?, ?>) yaml.get("seatunnel")).get("engine");
    }

    private static String httpPort(String seatunnelYaml) {
        Object http = engine(seatunnelYaml).get("http");
        return String.valueOf(((Map<?, ?>) http).get("port"));
    }

    private static Set<String> parameterNames(JsonNode ddl) {
        return stream(ddl.get("parameters"))
                .map(parameter -> parameter.path("name").asText(null))
                .collect(Collectors.toSet());
    }

    private static List<JsonNode> generators(JsonNode ddl) {
        JsonNode generators = ddl.get("configWriter").get("generators");
        return stream(generators).toList();
    }

    private JsonNode loadDdl() throws Exception {
        File ddl = new File(metaDir(), "service_ddl.json");
        assertTrue(ddl.isFile(), "DDL 缺失: " + ddl.getAbsolutePath());
        return JacksonUtils.getInstance().readTree(Files.readString(ddl.toPath(), StandardCharsets.UTF_8));
    }

    /** 与 {@link DsDdlLoadTest} 一致：兼容从模块目录和仓库根两种 user.dir 运行。 */
    private File metaDir() {
        File candidate = new File(System.getProperty("user.dir")).toPath()
                .resolve("../")
                .resolve(META_RELATIVE)
                .normalize()
                .toFile();
        if (candidate.isDirectory()) {
            return candidate;
        }
        candidate = new File(System.getProperty("user.dir"), META_RELATIVE);
        assertTrue(candidate.isDirectory(), "找不到 SEATUNNEL 元数据目录: " + candidate.getAbsolutePath());
        return candidate;
    }
}
