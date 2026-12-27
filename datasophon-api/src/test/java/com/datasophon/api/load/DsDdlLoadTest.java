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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.datasophon.common.utils.JacksonUtils;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;

/** 验证 DS 分发插件与平台托管对象存储凭据。 */
class DsDdlLoadTest {

    private static final String DS_META_RELATIVE = "package/raw/meta/datacluster-physical/DS/3.4.3";
    private static final List<String> TASK_PLUGINS = List.of("shell", "spark", "flink", "flink-stream", "sql", "seatunnel");
    private static final List<String> TASK_PLUGIN_ROLES = List.of("ApiServer", "MasterServer", "WorkerServer");
    private static final Map<String, String> TASK_PLUGIN_MD5 = Map.of(
            "shell", "470cc3e5e82b7de0470aab874ca9b3ea",
            "spark", "1fcfcccb68e7f8754ef29b7f820abb92",
            "flink", "cef34bdec8cc5f31a5a21c3cdf34bfbd",
            "flink-stream", "45a973572a9bc32f17f1fcf180dba348",
            "sql", "f5a6867636a75c8d09b4667391ec0b40",
            "seatunnel", "66eeb67da8f978735afdd15022229c28");
    private static final String S3_PLUGIN_MD5 = "3bd7d97351d6af2d4219cf98c677c91c";
    private static final String DS_PACKAGE_SHA256 = "ce60f2be4985de3aa9e643a2dda6b4b14013f6b853e8b1759e6782425e0dc7da";

    @Test
    void taskPluginsAreDistributedToAllRequiredRoles() throws Exception {
        File metaDir = locateMetaDir();
        JsonNode ddl = loadDdl(metaDir);
        Map<String, JsonNode> roles = stream(ddl.get("roles"))
                .collect(Collectors.toMap(role -> role.path("name").asText(null), Function.identity()));

        for (String roleName : TASK_PLUGIN_ROLES) {
            JsonNode role = roles.get(roleName);
            assertNotNull(role, "缺少 DS 角色: " + roleName);
            String serverDir = switch (roleName) {
                case "ApiServer" -> "api-server";
                case "MasterServer" -> "master-server";
                case "WorkerServer" -> "worker-server";
                default -> throw new IllegalArgumentException(roleName);
            };
            JsonNode hooks = role.get("hooks");
            for (String plugin : TASK_PLUGINS) {
                String jarName = "dolphinscheduler-task-" + plugin + "-3.4.3.jar";
                JsonNode hook = findNexusHook(hooks, serverDir + "/libs/" + jarName);
                assertEquals("plugins/ds/" + jarName, hook.get("params").path("from").asText(null));
                assertEquals(TASK_PLUGIN_MD5.get(plugin), hook.get("params").path("md5").asText(null));
            }
        }
    }

    @Test
    void manifestAndDdlUseVerified343Package() throws Exception {
        File metaDir = locateMetaDir();
        JsonNode ddl = loadDdl(metaDir);
        File repoRoot = metaDir.toPath().resolve("../../../../../..").normalize().toFile();
        File manifestFile = new File(repoRoot, "package/manifest.json");
        JsonNode manifest = JacksonUtils.getInstance().readTree(Files.readString(manifestFile.toPath(), StandardCharsets.UTF_8));
        Map<String, JsonNode> packages = stream(manifest)
                .filter(pkg -> "DS".equals(pkg.path("service").asText(null)))
                .collect(Collectors.toMap(pkg -> pkg.path("packageName").asText(null), Function.identity()));

        assertEquals("3.4.3", ddl.path("version").asText(null));
        JsonNode common = ddl.get("arch").get("common");
        assertEquals("apache-dolphinscheduler-3.4.3-bin.tar.gz", common.path("packageName").asText(null));
        assertEquals("apache-dolphinscheduler-3.4.3-bin", common.path("decompressPackageName").asText(null));

        JsonNode mainPackage = packages.get("apache-dolphinscheduler-3.4.3-bin.tar.gz");
        assertNotNull(mainPackage);
        assertEquals("https://archive.apache.org/dist/dolphinscheduler/3.4.3/apache-dolphinscheduler-3.4.3-bin.tar.gz",
                mainPackage.path("downloadUrl").asText(null));

        JsonNode schemaUpgrade = ddl.get("schemaUpgrade");
        assertNotNull(schemaUpgrade);
        assertEquals("3.0.0", schemaUpgrade.path("minimumSourceVersion").asText(null));
        assertEquals(DS_PACKAGE_SHA256, schemaUpgrade.path("packageSha256").asText(null));
        JsonNode blockedSourceRanges = schemaUpgrade.get("blockedSourceRanges");
        assertEquals(1, blockedSourceRanges.size());
        JsonNode blockedRange = blockedSourceRanges.get(0);
        assertEquals("3.0.0", blockedRange.path("minimumInclusive").asText(null));
        assertEquals("3.2.0", blockedRange.path("maximumExclusive").asText(null));
        assertEquals("3.2.0 resource center migration requires independent handling", blockedRange.path("reason").asText(null));

        JsonNode s3Package = packages.get("dolphinscheduler-storage-s3-3.4.3-shade.jar");
        assertNotNull(s3Package);
        assertEquals("https://repo1.maven.org/maven2/org/apache/dolphinscheduler/dolphinscheduler-storage-s3/3.4.3/dolphinscheduler-storage-s3-3.4.3-shade.jar",
                s3Package.path("downloadUrl").asText(null));
        assertEquals("plugins/ds", s3Package.path("subDir").asText(null));

        for (String plugin : TASK_PLUGINS) {
            String jarName = "dolphinscheduler-task-" + plugin + "-3.4.3.jar";
            JsonNode taskPackage = packages.get(jarName);
            assertNotNull(taskPackage, "manifest package missing: " + jarName);
            assertEquals("https://repo1.maven.org/maven2/org/apache/dolphinscheduler/dolphinscheduler-task-" + plugin
                    + "/3.4.3/" + jarName, taskPackage.path("downloadUrl").asText(null));
            assertEquals("plugins/ds", taskPackage.path("subDir").asText(null));
        }
        assertEquals(8, packages.size());
    }

    @Test
    void controlScriptChecksumAndMysqlDriverHooksMatch() throws Exception {
        File metaDir = locateMetaDir();
        JsonNode ddl = loadDdl(metaDir);
        byte[] controlScript = Files.readAllBytes(new File(metaDir, "script/control_ds.sh").toPath());
        String controlScriptSha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(controlScript));
        String controlScriptMd5 = HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(controlScript));
        assertEquals("d6289fec8ab4612c086fd7553fc06c8f5ac7f2919308f6b662c21951f7590e4a", controlScriptSha256);
        assertEquals("6262dc6e7e68ecc20598e0a6281e8b58", controlScriptMd5);
        Map<String, String> roleDirs = Map.of(
                "ApiServer", "api-server",
                "MasterServer", "master-server",
                "WorkerServer", "worker-server",
                "AlertServer", "alert-server");

        for (Map.Entry<String, String> entry : roleDirs.entrySet()) {
            JsonNode role = stream(ddl.get("roles"))
                    .filter(candidate -> entry.getKey().equals(candidate.path("name").asText(null)))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Role not found: " + entry.getKey()));
            JsonNode controlHook = findHook(role.get("hooks"), "download", "from", "script/control_ds.sh");
            assertEquals(controlScriptMd5, controlHook.get("params").path("md5").asText(null));

            JsonNode driverHook = findHook(role.get("hooks"), "link", "target",
                    entry.getValue() + "/libs/mysql-connector-j-8.2.0.jar");
            assertEquals("${ROOT.VosManager.INSTALL_PATH}/datasophon-worker/lib/mysql-connector-j-8.2.0.jar",
                    driverHook.get("params").path("source").asText(null));
        }
        JsonNode master = stream(ddl.get("roles"))
                .filter(role -> "MasterServer".equals(role.path("name").asText(null)))
                .findFirst()
                .orElseThrow(() -> new AssertionError("MasterServer role not found"));
        assertEquals("tools/libs/mysql-connector-j-8.2.0.jar",
                findHook(master.get("hooks"), "link", "target", "tools/libs/mysql-connector-j-8.2.0.jar")
                        .get("params").path("target").asText(null));
    }

    @Test
    void environmentTemplateKeepsWorkerSparkHomeFromSystemProfile() throws Exception {
        File metaDir = locateMetaDir();
        String environmentTemplate = Files.readString(new File(metaDir, "templates/dolphinscheduler_env.ftl").toPath());
        String controlScript = Files.readString(new File(metaDir, "script/control_ds.sh").toPath());

        assertTrue(controlScript.contains("source /etc/profile"));
        assertFalse(environmentTemplate.lines().anyMatch(line -> line.trim().startsWith("export SPARK_HOME=")));
        assertTrue(environmentTemplate.contains("SPARK_HOME1"));
        assertTrue(environmentTemplate.contains("SPARK_HOME2"));
    }

    @Test
    void s3PluginIsDistributedOnlyToRolesThatLoadStoragePlugins() throws Exception {
        JsonNode ddl = loadDdl(locateMetaDir());
        Map<String, JsonNode> roles = stream(ddl.get("roles"))
                .collect(Collectors.toMap(role -> role.path("name").asText(null), Function.identity()));
        String jarName = "dolphinscheduler-storage-s3-3.4.3-shade.jar";

        for (String roleName : TASK_PLUGIN_ROLES) {
            JsonNode role = roles.get(roleName);
            assertNotNull(role, "缺少 DS 角色: " + roleName);
            JsonNode hook = findNexusHook(role.get("hooks"), "plugins/storage-plugins/" + jarName);
            assertEquals("plugins/ds/" + jarName, hook.get("params").path("from").asText(null));
            assertEquals(S3_PLUGIN_MD5, hook.get("params").path("md5").asText(null));
        }

        JsonNode alert = roles.get("AlertServer");
        assertNotNull(alert, "缺少 DS 角色: AlertServer");
        assertFalse(stream(alert.get("hooks"))
                .anyMatch(hook -> "nexus".equals(hook.path("action").asText(null))
                        && ("plugins/ds/" + jarName).equals(hook.get("params").path("from").asText(null))));
    }

    @Test
    void obsoleteDataQualityJarParameterIsRemoved() throws Exception {
        JsonNode ddl = loadDdl(locateMetaDir());

        assertFalse(stream(ddl.get("parameters"))
                .anyMatch(parameter -> "data-quality.jar.name".equals(parameter.path("name").asText(null))));
        assertFalse(stream(ddl.get("configWriter").get("generators"))
                .flatMap(generator -> stream(generator.get("includeParams")))
                .anyMatch(name -> "data-quality.jar.name".equals(name.textValue())));
    }

    @Test
    void databaseAndObjectStorageSecretsUsePasswordFieldType() throws Exception {
        JsonNode parameters = loadDdl(locateMetaDir()).get("parameters");
        for (String name : List.of("password", "aws.s3.access.key.secret")) {
            JsonNode parameter = stream(parameters)
                    .filter(item -> name.equals(item.path("name").asText(null)))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("parameter not found: " + name));
            assertEquals("password", parameter.path("type").asText(null), name);
        }
    }

    @Test
    void objectStorageCredentialsArePlatformManaged() throws Exception {
        JsonNode ddl = loadDdl(locateMetaDir());
        JsonNode parameters = ddl.get("parameters");

        assertManagedCredential(parameters, "aws.s3.access.key.id", "${ROOT.Rustfs.access_key}");
        assertManagedCredential(parameters, "aws.s3.access.key.secret", "${ROOT.Rustfs.secret_key}");

        stream(ddl.get("roles"))
                .flatMap(role -> stream(role.get("hooks")))
                .filter(hook -> "s3Sync".equals(hook.path("action").asText(null)))
                .map(hook -> hook.get("params"))
                .forEach(params -> {
                    assertEquals("${ROOT.Rustfs.access_key}", params.path("accessKey").asText(null));
                    assertEquals("${ROOT.Rustfs.secret_key}", params.path("secretKey").asText(null));
                });
    }

    @Test
    void apiTokenIsOptionalPlatformOnlyConfig() throws Exception {
        JsonNode ddl = loadDdl(locateMetaDir());
        JsonNode apiToken = stream(ddl.get("parameters"))
                .filter(parameter -> "apiToken".equals(parameter.path("name").asText(null)))
                .findFirst()
                .orElseThrow(() -> new AssertionError("parameter not found: apiToken"));

        assertFalse(apiToken.path("required").asBoolean());
        assertEquals("password", apiToken.path("type").asText(null));
        assertEquals("", apiToken.path("defaultValue").asText(null));
        assertFalse(apiToken.path("register").asBoolean());
        assertTrue(apiToken.path("description").asText(null).contains("不会下发"));
        assertFalse(ddl.get("configWriter").toString().contains("apiToken"));
    }

    private static void assertManagedCredential(JsonNode parameters, String name, String expectedDefault) {
        JsonNode parameter = stream(parameters)
                .filter(candidate -> name.equals(candidate.path("name").asText(null)))
                .findFirst()
                .orElseThrow(() -> new AssertionError("parameter not found: " + name));
        assertEquals(expectedDefault, parameter.path("defaultValue").asText(null));
        assertTrue(parameter.path("hidden").asBoolean(), name + " 不应作为 DS 独立凭据开放编辑");
        assertFalse(parameter.path("configurableInWizard").asBoolean(), name + " 应由平台对象存储配置投影");
    }

    private static JsonNode findNexusHook(JsonNode hooks, String target) {
        return stream(hooks)
                .filter(hook -> "POST_INSTALL".equals(hook.path("type").asText(null)))
                .filter(hook -> "nexus".equals(hook.path("action").asText(null)))
                .filter(hook -> target.equals(hook.get("params").path("to").asText(null)))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Nexus hook not found: " + target));
    }

    private static JsonNode findHook(JsonNode hooks, String action, String field, String value) {
        return stream(hooks)
                .filter(hook -> action.equals(hook.path("action").asText(null)))
                .filter(hook -> value.equals(hook.get("params").path(field).asText(null)))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Hook not found: " + action + " " + field + "=" + value));
    }

    private static JsonNode loadDdl(File metaDir) throws Exception {
        File ddl = new File(metaDir, "service_ddl.json");
        assertTrue(ddl.isFile(), "service_ddl.json 必须存在: " + ddl.getAbsolutePath());
        return JacksonUtils.getInstance().readTree(Files.readString(ddl.toPath(), StandardCharsets.UTF_8));
    }

    private static File locateMetaDir() {
        File current = new File(System.getProperty("user.dir"));
        File candidate = current.toPath().resolve(DS_META_RELATIVE).normalize().toFile();
        if (candidate.isDirectory()) {
            return candidate;
        }
        return current.toPath().resolve("../").resolve(DS_META_RELATIVE).normalize().toFile();
    }
}
