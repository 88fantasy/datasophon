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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;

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
        JSONObject ddl = loadDdl(metaDir);
        Map<String, JSONObject> roles = ddl.getJSONArray("roles").stream()
                .map(JSONObject.class::cast)
                .collect(Collectors.toMap(role -> role.getString("name"), Function.identity()));

        for (String roleName : TASK_PLUGIN_ROLES) {
            JSONObject role = roles.get(roleName);
            assertNotNull(role, "缺少 DS 角色: " + roleName);
            String serverDir = switch (roleName) {
                case "ApiServer" -> "api-server";
                case "MasterServer" -> "master-server";
                case "WorkerServer" -> "worker-server";
                default -> throw new IllegalArgumentException(roleName);
            };
            JSONArray hooks = role.getJSONArray("hooks");
            for (String plugin : TASK_PLUGINS) {
                String jarName = "dolphinscheduler-task-" + plugin + "-3.4.3.jar";
                JSONObject hook = findNexusHook(hooks, serverDir + "/libs/" + jarName);
                assertEquals("plugins/ds/" + jarName, hook.getJSONObject("params").getString("from"));
                assertEquals(TASK_PLUGIN_MD5.get(plugin), hook.getJSONObject("params").getString("md5"));
            }
        }
    }

    @Test
    void manifestAndDdlUseVerified343Package() throws Exception {
        File metaDir = locateMetaDir();
        JSONObject ddl = loadDdl(metaDir);
        File repoRoot = metaDir.toPath().resolve("../../../../../..").normalize().toFile();
        File manifestFile = new File(repoRoot, "package/manifest.json");
        JSONArray manifest = JSONArray.parseArray(Files.readString(manifestFile.toPath(), StandardCharsets.UTF_8));
        Map<String, JSONObject> packages = manifest.stream()
                .map(JSONObject.class::cast)
                .filter(pkg -> "DS".equals(pkg.getString("service")))
                .collect(Collectors.toMap(pkg -> pkg.getString("packageName"), Function.identity()));

        assertEquals("3.4.3", ddl.getString("version"));
        JSONObject common = ddl.getJSONObject("arch").getJSONObject("common");
        assertEquals("apache-dolphinscheduler-3.4.3-bin.tar.gz", common.getString("packageName"));
        assertEquals("apache-dolphinscheduler-3.4.3-bin", common.getString("decompressPackageName"));

        JSONObject mainPackage = packages.get("apache-dolphinscheduler-3.4.3-bin.tar.gz");
        assertNotNull(mainPackage);
        assertEquals("https://archive.apache.org/dist/dolphinscheduler/3.4.3/apache-dolphinscheduler-3.4.3-bin.tar.gz",
                mainPackage.getString("downloadUrl"));

        JSONObject schemaUpgrade = ddl.getJSONObject("schemaUpgrade");
        assertNotNull(schemaUpgrade);
        assertEquals("3.0.0", schemaUpgrade.getString("minimumSourceVersion"));
        assertEquals(DS_PACKAGE_SHA256, schemaUpgrade.getString("packageSha256"));
        JSONArray blockedSourceRanges = schemaUpgrade.getJSONArray("blockedSourceRanges");
        assertEquals(1, blockedSourceRanges.size());
        JSONObject blockedRange = blockedSourceRanges.getJSONObject(0);
        assertEquals("3.0.0", blockedRange.getString("minimumInclusive"));
        assertEquals("3.2.0", blockedRange.getString("maximumExclusive"));
        assertEquals("3.2.0 resource center migration requires independent handling", blockedRange.getString("reason"));

        JSONObject s3Package = packages.get("dolphinscheduler-storage-s3-3.4.3-shade.jar");
        assertNotNull(s3Package);
        assertEquals("https://repo1.maven.org/maven2/org/apache/dolphinscheduler/dolphinscheduler-storage-s3/3.4.3/dolphinscheduler-storage-s3-3.4.3-shade.jar",
                s3Package.getString("downloadUrl"));
        assertEquals("plugins/ds", s3Package.getString("subDir"));

        for (String plugin : TASK_PLUGINS) {
            String jarName = "dolphinscheduler-task-" + plugin + "-3.4.3.jar";
            JSONObject taskPackage = packages.get(jarName);
            assertNotNull(taskPackage, "manifest package missing: " + jarName);
            assertEquals("https://repo1.maven.org/maven2/org/apache/dolphinscheduler/dolphinscheduler-task-" + plugin
                    + "/3.4.3/" + jarName, taskPackage.getString("downloadUrl"));
            assertEquals("plugins/ds", taskPackage.getString("subDir"));
        }
        assertEquals(8, packages.size());
    }

    @Test
    void controlScriptChecksumAndMysqlDriverHooksMatch() throws Exception {
        File metaDir = locateMetaDir();
        JSONObject ddl = loadDdl(metaDir);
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
            JSONObject role = ddl.getJSONArray("roles").stream()
                    .map(JSONObject.class::cast)
                    .filter(candidate -> entry.getKey().equals(candidate.getString("name")))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Role not found: " + entry.getKey()));
            JSONObject controlHook = findHook(role.getJSONArray("hooks"), "download", "from", "script/control_ds.sh");
            assertEquals(controlScriptMd5, controlHook.getJSONObject("params").getString("md5"));

            JSONObject driverHook = findHook(role.getJSONArray("hooks"), "link", "target",
                    entry.getValue() + "/libs/mysql-connector-j-8.2.0.jar");
            assertEquals("${ROOT.VosManager.INSTALL_PATH}/datasophon-worker/lib/mysql-connector-j-8.2.0.jar",
                    driverHook.getJSONObject("params").getString("source"));
        }
        JSONObject master = ddl.getJSONArray("roles").stream()
                .map(JSONObject.class::cast)
                .filter(role -> "MasterServer".equals(role.getString("name")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("MasterServer role not found"));
        assertEquals("tools/libs/mysql-connector-j-8.2.0.jar",
                findHook(master.getJSONArray("hooks"), "link", "target", "tools/libs/mysql-connector-j-8.2.0.jar")
                        .getJSONObject("params").getString("target"));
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
        JSONObject ddl = loadDdl(locateMetaDir());
        Map<String, JSONObject> roles = ddl.getJSONArray("roles").stream()
                .map(JSONObject.class::cast)
                .collect(Collectors.toMap(role -> role.getString("name"), Function.identity()));
        String jarName = "dolphinscheduler-storage-s3-3.4.3-shade.jar";

        for (String roleName : TASK_PLUGIN_ROLES) {
            JSONObject role = roles.get(roleName);
            assertNotNull(role, "缺少 DS 角色: " + roleName);
            JSONObject hook = findNexusHook(role.getJSONArray("hooks"), "plugins/storage-plugins/" + jarName);
            assertEquals("plugins/ds/" + jarName, hook.getJSONObject("params").getString("from"));
            assertEquals(S3_PLUGIN_MD5, hook.getJSONObject("params").getString("md5"));
        }

        JSONObject alert = roles.get("AlertServer");
        assertNotNull(alert, "缺少 DS 角色: AlertServer");
        assertFalse(alert.getJSONArray("hooks").stream()
                .map(JSONObject.class::cast)
                .anyMatch(hook -> "nexus".equals(hook.getString("action"))
                        && ("plugins/ds/" + jarName).equals(hook.getJSONObject("params").getString("from"))));
    }

    @Test
    void obsoleteDataQualityJarParameterIsRemoved() throws Exception {
        JSONObject ddl = loadDdl(locateMetaDir());

        assertFalse(ddl.getJSONArray("parameters").stream()
                .map(JSONObject.class::cast)
                .anyMatch(parameter -> "data-quality.jar.name".equals(parameter.getString("name"))));
        assertFalse(ddl.getJSONObject("configWriter").getJSONArray("generators").stream()
                .map(JSONObject.class::cast)
                .flatMap(generator -> generator.getJSONArray("includeParams").stream())
                .anyMatch(name -> "data-quality.jar.name".equals(name)));
    }

    @Test
    void databaseAndObjectStorageSecretsUsePasswordFieldType() throws Exception {
        JSONArray parameters = loadDdl(locateMetaDir()).getJSONArray("parameters");
        for (String name : List.of("password", "aws.s3.access.key.secret")) {
            JSONObject parameter = parameters.stream()
                    .map(JSONObject.class::cast)
                    .filter(item -> name.equals(item.getString("name")))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("parameter not found: " + name));
            assertEquals("password", parameter.getString("type"), name);
        }
    }

    @Test
    void objectStorageCredentialsArePlatformManaged() throws Exception {
        JSONObject ddl = loadDdl(locateMetaDir());
        JSONArray parameters = ddl.getJSONArray("parameters");

        assertManagedCredential(parameters, "aws.s3.access.key.id", "${ROOT.Rustfs.access_key}");
        assertManagedCredential(parameters, "aws.s3.access.key.secret", "${ROOT.Rustfs.secret_key}");

        ddl.getJSONArray("roles").stream()
                .map(JSONObject.class::cast)
                .flatMap(role -> role.getJSONArray("hooks").stream())
                .map(JSONObject.class::cast)
                .filter(hook -> "s3Sync".equals(hook.getString("action")))
                .map(hook -> hook.getJSONObject("params"))
                .forEach(params -> {
                    assertEquals("${ROOT.Rustfs.access_key}", params.getString("accessKey"));
                    assertEquals("${ROOT.Rustfs.secret_key}", params.getString("secretKey"));
                });
    }

    @Test
    void apiTokenIsOptionalPlatformOnlyConfig() throws Exception {
        JSONObject ddl = loadDdl(locateMetaDir());
        JSONObject apiToken = ddl.getJSONArray("parameters").stream()
                .map(JSONObject.class::cast)
                .filter(parameter -> "apiToken".equals(parameter.getString("name")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("parameter not found: apiToken"));

        assertFalse(apiToken.getBooleanValue("required"));
        assertEquals("password", apiToken.getString("type"));
        assertEquals("", apiToken.getString("defaultValue"));
        assertFalse(apiToken.getBooleanValue("register"));
        assertTrue(apiToken.getString("description").contains("不会下发"));
        assertFalse(ddl.getJSONObject("configWriter").toJSONString().contains("apiToken"));
    }

    private static void assertManagedCredential(JSONArray parameters, String name, String expectedDefault) {
        JSONObject parameter = parameters.stream()
                .map(JSONObject.class::cast)
                .filter(candidate -> name.equals(candidate.getString("name")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("parameter not found: " + name));
        assertEquals(expectedDefault, parameter.getString("defaultValue"));
        assertTrue(parameter.getBooleanValue("hidden"), name + " 不应作为 DS 独立凭据开放编辑");
        assertFalse(parameter.getBooleanValue("configurableInWizard"), name + " 应由平台对象存储配置投影");
    }

    private static JSONObject findNexusHook(JSONArray hooks, String target) {
        return hooks.stream()
                .map(JSONObject.class::cast)
                .filter(hook -> "POST_INSTALL".equals(hook.getString("type")))
                .filter(hook -> "nexus".equals(hook.getString("action")))
                .filter(hook -> target.equals(hook.getJSONObject("params").getString("to")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Nexus hook not found: " + target));
    }

    private static JSONObject findHook(JSONArray hooks, String action, String field, String value) {
        return hooks.stream()
                .map(JSONObject.class::cast)
                .filter(hook -> action.equals(hook.getString("action")))
                .filter(hook -> value.equals(hook.getJSONObject("params").getString(field)))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Hook not found: " + action + " " + field + "=" + value));
    }

    private static JSONObject loadDdl(File metaDir) throws Exception {
        File ddl = new File(metaDir, "service_ddl.json");
        assertTrue(ddl.isFile(), "service_ddl.json 必须存在: " + ddl.getAbsolutePath());
        return JSONObject.parseObject(Files.readString(ddl.toPath(), StandardCharsets.UTF_8));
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
