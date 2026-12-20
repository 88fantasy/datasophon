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

package com.datasophon.api.service.upgrade;

import static org.assertj.core.api.Assertions.assertThat;

import com.datasophon.api.dto.upgrade.ServiceUpgradeConfigPreviewResponse;
import com.datasophon.common.model.Generators;
import com.datasophon.common.model.ServiceConfig;
import com.datasophon.dao.entity.ClusterServiceRoleGroupConfig;
import com.datasophon.dao.entity.FrameServiceEntity;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.core.type.TypeReference;

/**
 * Verifies {@link ServiceUpgradeConfigMerger} diff preview, saved custom config preservation,
 * parameter overrides, and target acceptance {@code configJson} + {@code configFileJson} generation.
 */
class ServiceUpgradeConfigMergerTest {

    @Test
    void previewsDiffAndMergesCustomValuesOverridesAndTargetFiles() {
        FrameServiceEntity source = new FrameServiceEntity()
                .setId(10)
                .setServiceName("ZOOKEEPER")
                .setServiceVersion("3.6.3")
                .setServiceConfig(UpgradeJson.toJson(List.of(
                        param("tickTime", "Tick Time", "2000", "2000"),
                        param("maxClientCnxns", "Max Conns", "60", "60"),
                        param("legacyFlag", "Legacy", "true", "true"))));

        Generators targetGen = new Generators();
        targetGen.setFilename("zoo.cfg");
        targetGen.setOutputDirectory("${ZOOKEEPER.CONF_DIR}");

        FrameServiceEntity target = new FrameServiceEntity()
                .setId(20)
                .setServiceName("ZOOKEEPER")
                .setServiceVersion("3.8.4")
                .setServiceConfig(UpgradeJson.toJson(List.of(
                        param("tickTime", "Tick Time", "2000", "2000"),
                        param("maxClientCnxns", "Max Conns", "120", "120"),
                        param("admin.enableServer", "Admin Server", "true", "true"))))
                .setConfigFileJson(UpgradeJson.serializeConfigFileMap(Map.of(
                        targetGen, List.of(
                                param("tickTime", "Tick Time", "2000", "2000"),
                                param("maxClientCnxns", "Max Conns", "120", "120"),
                                param("admin.enableServer", "Admin Server", "true", "true")))));

        ClusterServiceRoleGroupConfig saved = new ClusterServiceRoleGroupConfig();
        saved.setRoleGroupId(77);
        saved.setClusterId(1);
        saved.setServiceName("ZOOKEEPER");
        saved.setConfigVersion(3);
        saved.setConfigJson(UpgradeJson.toJson(List.of(
                param("tickTime", "Tick Time", "4000", "2000"),
                param("maxClientCnxns", "Max Conns", "60", "60"),
                param("legacyFlag", "Legacy", "custom", "true"))));

        ServiceUpgradeConfigPreviewResponse preview = ServiceUpgradeConfigMerger.preview(55, source, target, saved);
        assertThat(preview.serviceInstanceId()).isEqualTo(55);
        assertThat(preview.sourceVersion()).isEqualTo("3.6.3");
        assertThat(preview.targetVersion()).isEqualTo("3.8.4");
        assertThat(preview.preserved()).hasSize(2);
        assertThat(preview.preserved().get(0).name()).isEqualTo("tickTime");
        assertThat(preview.preserved().get(0).customized()).isTrue();
        assertThat(preview.preserved().get(0).mergedValue()).isEqualTo("4000");
        assertThat(preview.added()).singleElement().extracting(ServiceUpgradeConfigPreviewResponse.ConfigDiffItem::name)
                .isEqualTo("admin.enableServer");
        assertThat(preview.removed()).singleElement().extracting(ServiceUpgradeConfigPreviewResponse.ConfigDiffItem::name)
                .isEqualTo("legacyFlag");
        assertThat(preview.changedDefaults()).singleElement()
                .extracting(ServiceUpgradeConfigPreviewResponse.ConfigDiffItem::name)
                .isEqualTo("maxClientCnxns");

        ClusterServiceRoleGroupConfig accepted = ServiceUpgradeConfigMerger.merge(
                target, saved, UpgradeJson.toJson(Map.of("admin.enableServer", "false")));
        assertThat(accepted.getConfigVersion()).isEqualTo(4);
        assertThat(accepted.getConfigJsonMd5()).isNotBlank();
        assertThat(accepted.getConfigFileJsonMd5()).isNotBlank();

        List<ServiceConfig> mergedParams = UpgradeJson.fromJson(accepted.getConfigJson(), new TypeReference<>() {
        });
        assertThat(mergedParams)
                .filteredOn(p -> "tickTime".equals(p.getName())).singleElement()
                .extracting(ServiceConfig::getValue).isEqualTo("4000");
        assertThat(mergedParams)
                .filteredOn(p -> "admin.enableServer".equals(p.getName())).singleElement()
                .extracting(ServiceConfig::getValue).isEqualTo("false");

        Map<Generators, List<ServiceConfig>> files = UpgradeJson.parseConfigFileMap(accepted.getConfigFileJson());
        assertThat(files).hasSize(1);
        assertThat(files.values().iterator().next())
                .filteredOn(p -> "admin.enableServer".equals(p.getName())).singleElement()
                .extracting(ServiceConfig::getValue).isEqualTo("false");
    }

    @Test
    void previewLeavesSavedAndNewCredentialsIntactForDeploymentAndAcceptance() {
        ServiceConfig existing = param("connection", "Connection", "target-default", "target-default");
        existing.setType("password");
        ServiceConfig added = param("newCredential", "Credential", null, "new-default");
        added.setType("password");
        var parameters = List.of(existing, added, param("port", "Port", "2181", "2181"));
        Generators generator = new Generators();
        generator.setFilename("zoo.cfg");
        generator.setOutputDirectory("conf");
        var target = new FrameServiceEntity()
                .setServiceConfig(UpgradeJson.toJson(parameters))
                .setConfigFileJson(UpgradeJson.serializeConfigFileMap(Map.of(generator, parameters)));
        var saved = new ClusterServiceRoleGroupConfig();
        saved.setConfigVersion(1);
        saved.setConfigJson(UpgradeJson.toJson(List.of(param("connection", "Connection", "saved-value", "old-default"))));
        Map<String, Object> overrides = Map.of("port", "2183");

        ServiceUpgradeConfigMerger.preview(55, null, target, saved);

        var files = ServiceUpgradeConfigMerger.mergeFiles(target, saved, overrides);
        assertThat(files.get(generator)).extracting(ServiceConfig::getValue)
                .containsExactly("saved-value", "new-default", "2183");
        var accepted = ServiceUpgradeConfigMerger.merge(target, saved, UpgradeJson.toJson(overrides));
        List<ServiceConfig> values = UpgradeJson.fromJson(accepted.getConfigJson(), new TypeReference<>() {
        });
        assertThat(values).extracting(ServiceConfig::getValue)
                .containsExactly("saved-value", "new-default", "2183");
    }

    private static ServiceConfig param(String name, String label, Object value, Object defaultValue) {
        ServiceConfig cfg = new ServiceConfig();
        cfg.setName(name);
        cfg.setLabel(label);
        cfg.setValue(value);
        cfg.setDefaultValue(defaultValue);
        cfg.setType("input");
        return cfg;
    }
}
