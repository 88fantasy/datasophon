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

package com.datasophon.api.utils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.datasophon.api.load.GlobalVariables;
import com.datasophon.common.model.Generators;
import com.datasophon.common.model.ServiceConfig;
import com.datasophon.common.utils.JacksonUtils;
import com.datasophon.dao.entity.ClusterServiceRoleGroupConfig;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class ServiceConfigUtilsTest {

    @ParameterizedTest
    @MethodSource("persistedConfigMaps")
    void readsPersistedGeneratorFormatsAndResolvesValuesWithoutChangingTheSnapshot(String json) {
        ClusterServiceRoleGroupConfig config = new ClusterServiceRoleGroupConfig();
        config.setServiceName("DS");
        config.setConfigFileJson(json);
        GlobalVariables.put(98765, Map.of("${endpoint}", "live-endpoint"));
        try {
            Map<Generators, List<ServiceConfig>> result = new HashMap<>();

            ServiceConfigUtils.generateConfigFileMap(result, config, 98765);

            assertThat(result.keySet()).singleElement().extracting(Generators::getFilename).isEqualTo("service.conf");
            assertThat(result.values().iterator().next()).singleElement()
                    .extracting(ServiceConfig::getName, ServiceConfig::getValue)
                    .containsExactly("database", "live-endpoint");
            assertThat(config.getConfigFileJson()).isEqualTo(json);
        } finally {
            GlobalVariables.put(98765, Map.of());
        }
    }

    @Test
    void replacesVariablesInListsAndNestedMapKeysAndValues() {
        var config = new ClusterServiceRoleGroupConfig();
        config.setServiceName("SAMPLE");
        config.setConfigFileJson("""
                [{"generator":{"filename":"sample.conf"},"configs":[
                  {"name":"paths","type":"multiple","value":["/data/${host}","/tmp"]},
                  {"name":"settings","type":"multipleWithMap","value":[{"${host}":{"endpoint":"${host}:80","enabled":true}}]}
                ]}]""");
        Map<Generators, List<ServiceConfig>> files = new HashMap<>();
        GlobalVariables.put(98766, Map.of("${host}", "node"));
        try {
            ServiceConfigUtils.generateConfigFileMap(files, config, 98766);
            var configs = files.values().iterator().next();
            assertEquals(List.of("/data/node", "/tmp"), value(configs, "paths"));
            assertEquals(List.of(Map.of("node", Map.of("endpoint", "node:80", "enabled", true))), value(configs, "settings"));
        } finally {
            GlobalVariables.put(98766, Map.of());
        }
    }

    @Test
    void preservesNumericTypesAndEscapedDelimitersAcrossAllThreeFormats() {
        String key = """
                {"filename":"a}b.conf","outputDirectory":"a]b"}""";
        String configs = """
                [{"name":"numbers","value":[1.2300,1.234567890123456789,1e5]}]""";
        for (String stored : List.of("{ " + key + ":" + configs + "}",
                "{" + JacksonUtils.write(key) + ":" + configs + "}",
                "[{\"generator\":" + key + ",\"configs\":" + configs + "}]")) {
            var files = ServiceConfigUtils.parseConfigFileMap(stored);
            var generator = files.keySet().iterator().next();
            assertEquals("a}b.conf", generator.getFilename());
            assertEquals("a]b", generator.getOutputDirectory());
            assertEquals("[1.2300,1.234567890123456789,100000.0]", JacksonUtils.write(files.get(generator).getFirst().getValue()));
        }
        var empty = ServiceConfigUtils.parseConfigFileMap("{" + JacksonUtils.write(key) + ":null}");
        assertEquals(List.of(), empty.values().iterator().next());
        assertThrows(com.datasophon.api.exceptions.BusinessException.class,
                () -> ServiceConfigUtils.parseConfigFileMap("{" + key + ":" + configs));
    }

    private static Stream<String> persistedConfigMaps() {
        String generatorJson = "{\"filename\":\"service.conf\",\"outputDirectory\":\"conf\"}";
        ServiceConfig template = config("database", "${endpoint}");
        return Stream.of(
                "{" + generatorJson + ":[{\"name\":\"database\",\"value\":\"${endpoint}\",\"type\":\"input\"}]}",
                JacksonUtils.write(Map.of(generatorJson, List.of(template))),
                "[{\"generator\":" + generatorJson + ",\"configs\":[{\"name\":\"database\",\"value\":\"${endpoint}\",\"type\":\"input\"}]}]");
    }

    @Test
    void projectsCurrentRootCredentialsWheneverDsConfigIsGenerated() {
        List<ServiceConfig> configs = new ArrayList<>(List.of(
                config("aws.s3.access.key.id", "stale-access"),
                config("aws.s3.access.key.secret", "stale-secret"),
                config("aws.s3.bucket.name", "custom-bucket")));

        ServiceConfigUtils.applyPlatformManagedConfigValues(
                "DS",
                configs,
                Map.of(
                        "${ROOT.Rustfs.access_key}", "current-access",
                        "${ROOT.Rustfs.secret_key}", "current-secret"));

        assertEquals("current-access", value(configs, "aws.s3.access.key.id"));
        assertEquals("current-secret", value(configs, "aws.s3.access.key.secret"));
        assertEquals("custom-bucket", value(configs, "aws.s3.bucket.name"));
    }

    @Test
    void leavesOtherServicesUnchanged() {
        List<ServiceConfig> configs = new ArrayList<>(List.of(config("aws.s3.access.key.id", "service-owned")));

        ServiceConfigUtils.applyPlatformManagedConfigValues(
                "OTHER", configs, Map.of("${ROOT.Rustfs.access_key}", "platform-owned"));

        assertEquals("service-owned", value(configs, "aws.s3.access.key.id"));
    }

    @Test
    void keepsExistingCredentialWhenTheGlobalVariableIsMissingOrBlank() {
        // conf/api.properties 里 rustfs.secret_key 默认为空；无条件覆盖会静默清空运维填的凭据。
        List<ServiceConfig> configs = new ArrayList<>(List.of(
                config("aws.s3.access.key.id", "operator-access"),
                config("aws.s3.access.key.secret", "operator-secret")));

        ServiceConfigUtils.applyPlatformManagedConfigValues(
                "DS", configs, Map.of("${ROOT.Rustfs.secret_key}", "   "));

        assertEquals("operator-access", value(configs, "aws.s3.access.key.id"));
        assertEquals("operator-secret", value(configs, "aws.s3.access.key.secret"));
    }

    private static ServiceConfig config(String name, String value) {
        ServiceConfig config = new ServiceConfig();
        config.setName(name);
        config.setValue(value);
        config.setType("input");
        return config;
    }

    private static Object value(List<ServiceConfig> configs, String name) {
        return configs.stream()
                .filter(config -> name.equals(config.getName()))
                .findFirst()
                .orElseThrow()
                .getValue();
    }
}
