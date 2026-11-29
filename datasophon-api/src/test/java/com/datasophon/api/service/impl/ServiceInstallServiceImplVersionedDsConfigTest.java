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

package com.datasophon.api.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datasophon.api.load.ServiceConfigFileMap;
import com.datasophon.api.service.ClusterInfoService;
import com.datasophon.api.service.ClusterServiceInstanceRoleGroupService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.ClusterServiceRoleGroupConfigService;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.service.ClusterVariableService;
import com.datasophon.api.service.FrameInfoService;
import com.datasophon.api.service.FrameServiceRoleService;
import com.datasophon.api.service.FrameServiceService;
import com.datasophon.api.service.cmd.ClusterServiceCommandService;
import com.datasophon.api.service.dsupgrade.DsUpgradeAttemptStore;
import com.datasophon.common.Constants;
import com.datasophon.common.model.Generators;
import com.datasophon.common.model.ServiceConfig;
import com.datasophon.dao.entity.ClusterInfoEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceRoleGroup;
import com.datasophon.dao.entity.ClusterServiceRoleGroupConfig;
import com.datasophon.dao.entity.FrameServiceEntity;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.alibaba.fastjson2.JSON;

class ServiceInstallServiceImplVersionedDsConfigTest {

    @Test
    void readsInstalledDsDdlConfigFromItsSourceDefinition() {
        Fixture fixture = new Fixture("DS");

        assertThat(fixture.service.getServiceConfigFromDdl(1, "DS"))
                .singleElement().extracting(ServiceConfig::getValue).isEqualTo("source-default");
    }

    @Test
    void readsLatestDsDdlConfigWhenNoInstanceExists() {
        Fixture fixture = new Fixture("DS");
        when(fixture.instances.getServiceInstanceByClusterIdAndServiceName(1, "DS")).thenReturn(null);

        assertThat(fixture.service.getServiceConfigFromDdl(1, "DS"))
                .singleElement().extracting(ServiceConfig::getValue).isEqualTo("target-default");
    }

    @Test
    void preservesLatestDdlConfigSelectionForOtherServices() {
        Fixture fixture = new Fixture("KAFKA");

        assertThat(fixture.service.getServiceConfigFromDdl(1, "KAFKA"))
                .singleElement().extracting(ServiceConfig::getValue).isEqualTo("target-default");
    }

    @Test
    void refusesToGuessTheSourceDefinitionForAnExistingDsInstance() {
        Fixture fixture = new Fixture("DS");
        fixture.instance.setFrameServiceId(null);

        assertThatThrownBy(() -> fixture.service.getServiceConfigFromDdl(1, "DS"))
                .hasMessageContaining("DS").hasMessageContaining("定义");
    }

    @Test
    void savesDsConfigWithSourceGeneratorDespiteLatestVersionInGlobalCache() {
        Fixture fixture = new Fixture("DS");
        fixture.cacheLatestGenerator();

        fixture.service.saveServiceConfig(1, "DS", List.of(config("live-db")), -1);

        ClusterServiceRoleGroupConfig saved = fixture.savedConfig();
        assertAll(
                () -> assertThat(saved.getConfigFileJson()).contains("source.conf").doesNotContain("target.conf"),
                () -> assertThat(saved.getConfigFileJson()).contains("live-db").doesNotContain("source-default"),
                () -> assertThat(fixture.instance.getLabel()).isEqualTo("DS 3.4.1"),
                () -> assertThat(fixture.instance.getFrameServiceId()).isEqualTo(4));
    }

    @Test
    void preservesLatestGeneratorCacheForOtherServices() {
        Fixture fixture = new Fixture("KAFKA");
        fixture.cacheLatestGenerator();

        fixture.service.saveServiceConfig(1, "KAFKA", List.of(config("live-db")), -1);

        ClusterServiceRoleGroupConfig saved = fixture.savedConfig();
        assertAll(
                () -> assertThat(saved.getConfigFileJson()).contains("target.conf").doesNotContain("source.conf"),
                () -> assertThat(saved.getConfigFileJson()).contains("live-db"),
                () -> assertThat(fixture.instance.getLabel()).isEqualTo("KAFKA 3.4.3"));
    }

    private static ServiceConfig config(String value) {
        ServiceConfig config = new ServiceConfig();
        config.setName("database");
        config.setValue(value);
        return config;
    }

    private static Generators generator(String filename) {
        Generators generator = new Generators();
        generator.setFilename(filename);
        return generator;
    }

    private static class Fixture {

        private static final String FRAME = "versioned-config-test-frame";

        private final ClusterInfoService clusters = mock(ClusterInfoService.class);
        private final FrameServiceService definitions = mock(FrameServiceService.class);
        private final ClusterServiceInstanceService instances = mock(ClusterServiceInstanceService.class);
        private final ClusterServiceInstanceRoleGroupService roleGroups = mock(ClusterServiceInstanceRoleGroupService.class);
        private final ClusterServiceRoleGroupConfigService configs = mock(ClusterServiceRoleGroupConfigService.class);
        private final ClusterServiceInstanceEntity instance = new ClusterServiceInstanceEntity();
        private final String serviceName;
        private final ServiceInstallServiceImpl service = new ServiceInstallServiceImpl(
                clusters, mock(FrameInfoService.class), definitions, mock(FrameServiceRoleService.class),
                mock(ClusterServiceCommandService.class), instances, mock(ClusterVariableService.class),
                roleGroups, configs, mock(ClusterServiceRoleInstanceService.class), mock(DsUpgradeAttemptStore.class));

        private Fixture(String serviceName) {
            this.serviceName = serviceName;
            ClusterInfoEntity cluster = new ClusterInfoEntity();
            cluster.setId(1);
            cluster.setClusterCode("versioned-config-test-cluster");
            cluster.setClusterFrame(FRAME);
            when(clusters.getById(1)).thenReturn(cluster);
            FrameServiceEntity source = definition(4, serviceName, "3.4.1", "source");
            FrameServiceEntity target = definition(8, serviceName, "3.4.3", "target");
            when(definitions.getById(4)).thenReturn(source);
            when(definitions.getById(8)).thenReturn(target);
            when(definitions.getServiceByFrameCodeAndServiceName(FRAME, serviceName)).thenReturn(target);
            instance.setId(29);
            instance.setClusterId(1);
            instance.setServiceName(serviceName);
            instance.setFrameServiceId(4);
            instance.setLabel(serviceName + " 3.4.1");
            when(instances.getServiceInstanceByClusterIdAndServiceName(1, serviceName)).thenReturn(instance);
            ClusterServiceInstanceRoleGroup roleGroup = new ClusterServiceInstanceRoleGroup();
            roleGroup.setId(40);
            when(roleGroups.getDefaultRoleGroupByServiceInstanceId(29)).thenReturn(roleGroup);
        }

        private void cacheLatestGenerator() {
            ServiceConfigFileMap.put(FRAME + Constants.UNDERLINE + serviceName + Constants.CONFIG_FILE,
                    Map.of(generator("target.conf"), List.of(config("target-default"))));
        }

        private ClusterServiceRoleGroupConfig savedConfig() {
            ArgumentCaptor<ClusterServiceRoleGroupConfig> saved = ArgumentCaptor.forClass(ClusterServiceRoleGroupConfig.class);
            verify(configs).save(saved.capture());
            return saved.getValue();
        }

        private static FrameServiceEntity definition(int id, String serviceName, String version, String marker) {
            return new FrameServiceEntity().setId(id).setServiceName(serviceName).setServiceVersion(version)
                    .setLabel(serviceName + " " + version).setFrameCode(FRAME)
                    .setServiceConfig(JSON.toJSONString(List.of(config(marker + "-default"))))
                    .setConfigFileJson(JSON.toJSONString(Map.of(generator(marker + ".conf"), List.of(config(marker + "-default")))));
        }
    }
}
