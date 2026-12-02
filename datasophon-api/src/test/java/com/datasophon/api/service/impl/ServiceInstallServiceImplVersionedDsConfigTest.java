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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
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
import com.datasophon.api.service.upgrade.ServiceUpgradeMutationGuard;
import com.datasophon.common.Constants;
import com.datasophon.common.model.Generators;
import com.datasophon.common.model.ServiceConfig;
import com.datasophon.dao.entity.ClusterInfoEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceRoleGroup;
import com.datasophon.dao.entity.ClusterServiceRoleGroupConfig;
import com.datasophon.dao.entity.FrameInfoEntity;
import com.datasophon.dao.entity.FrameServiceEntity;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.alibaba.fastjson2.JSON;
import com.baomidou.mybatisplus.core.conditions.Wrapper;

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
    void readsInstalledBoundDdlConfigForOtherServicesAndLatestWhenUninstalled() {
        Fixture fixture = new Fixture("KAFKA");

        assertThat(fixture.service.getServiceConfigFromDdl(1, "KAFKA"))
                .singleElement().extracting(ServiceConfig::getValue).isEqualTo("source-default");

        when(fixture.instances.getServiceInstanceByClusterIdAndServiceName(1, "KAFKA")).thenReturn(null);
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
    void deploymentSavesConfigThroughPinnedTargetGuardBeforeWritingTheSourceGroup() {
        Fixture fixture = new Fixture("DS");

        fixture.service.saveDsDeploymentServiceConfig(1, "3.4.3");

        verify(fixture.mutationGuard).lockDeploymentWrite(1, 29, fixture.target, "修改部署配置");
        assertThat(fixture.savedConfig().getConfigFileJson()).contains("source.conf", "source-default");
    }

    @Test
    void explicitlySelectedOlderVersionPinsFreshInstallAndItsConfiguration() {
        Fixture fixture = new Fixture("DS");
        when(fixture.instances.getServiceInstanceByClusterIdAndServiceName(1, "DS")).thenReturn(null);
        doAnswer(invocation -> {
            ClusterServiceInstanceEntity created = invocation.getArgument(0);
            created.setId(29);
            return true;
        }).when(fixture.instances).save(any());
        doAnswer(invocation -> {
            ClusterServiceInstanceRoleGroup group = invocation.getArgument(0);
            group.setId(40);
            return true;
        }).when(fixture.roleGroups).save(any());

        fixture.service.saveDsDeploymentServiceConfig(1, "3.4.1");

        ArgumentCaptor<ClusterServiceInstanceEntity> inserted = ArgumentCaptor.forClass(ClusterServiceInstanceEntity.class);
        verify(fixture.instances).save(inserted.capture());
        assertThat(inserted.getValue().getFrameServiceId()).isEqualTo(4);
        assertThat(inserted.getValue().getLabel()).isEqualTo("DS 3.4.1");
        assertThat(fixture.savedConfig().getConfigFileJson()).contains("source.conf", "source-default").doesNotContain("target");
    }

    @Test
    void selectsCurrentRoleGroupAndConfigVersionAfterTakingInstanceLock() {
        Fixture fixture = new Fixture("DS");
        ClusterServiceRoleGroupConfig latest = new ClusterServiceRoleGroupConfig();
        latest.setConfigVersion(6);
        when(fixture.configs.getOne(any())).thenAnswer(invocation -> {
            Wrapper<?> sql = invocation.getArgument(0);
            assertThat(sql.getSqlSegment()).contains("role_group_id =").endsWith("LIMIT 1 FOR UPDATE");
            return latest;
        });
        when(fixture.roleGroups.getOne(any())).thenAnswer(invocation -> {
            Wrapper<?> sql = invocation.getArgument(0);
            assertThat(sql.getSqlSegment()).contains("service_instance_id =", "role_group_type =").endsWith("FOR UPDATE");
            return fixture.roleGroup;
        });

        fixture.service.saveServiceConfig(1, "DS", List.of(config("edited-db")), -1);

        var order = inOrder(fixture.mutationGuard, fixture.roleGroups, fixture.configs);
        order.verify(fixture.mutationGuard).lockMutableInstance(29, "修改配置");
        order.verify(fixture.roleGroups).getOne(any());
        order.verify(fixture.configs).getOne(any());
        assertThat(fixture.savedConfig().getConfigVersion()).isEqualTo(7);
    }

    @Test
    void savesBoundGeneratorDespiteLatestVersionInGlobalCacheForOtherServices() {
        Fixture fixture = new Fixture("KAFKA");
        fixture.cacheLatestGenerator();

        fixture.service.saveServiceConfig(1, "KAFKA", List.of(config("live-db")), -1);

        ClusterServiceRoleGroupConfig saved = fixture.savedConfig();
        assertAll(
                () -> assertThat(saved.getConfigFileJson()).contains("source.conf").doesNotContain("target.conf"),
                () -> assertThat(saved.getConfigFileJson()).contains("live-db"),
                () -> assertThat(fixture.instance.getLabel()).isEqualTo("KAFKA 3.4.1"));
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
        private final FrameInfoService frames = mock(FrameInfoService.class);
        private final FrameServiceService definitions = mock(FrameServiceService.class);
        private final ClusterServiceInstanceService instances = mock(ClusterServiceInstanceService.class);
        private final ClusterServiceInstanceRoleGroupService roleGroups = mock(ClusterServiceInstanceRoleGroupService.class);
        private final ClusterServiceRoleGroupConfigService configs = mock(ClusterServiceRoleGroupConfigService.class);
        private final ServiceUpgradeMutationGuard mutationGuard = mock(ServiceUpgradeMutationGuard.class);
        private final ClusterServiceInstanceEntity instance = new ClusterServiceInstanceEntity();
        private final ClusterServiceInstanceRoleGroup roleGroup = new ClusterServiceInstanceRoleGroup();
        private final String serviceName;
        private final FrameServiceEntity target;
        private final ServiceInstallServiceImpl service = new ServiceInstallServiceImpl(
                clusters, frames, definitions, mock(FrameServiceRoleService.class),
                mock(ClusterServiceCommandService.class), instances, mock(ClusterVariableService.class),
                roleGroups, configs, mock(ClusterServiceRoleInstanceService.class), mutationGuard);

        private Fixture(String serviceName) {
            this.serviceName = serviceName;
            ClusterInfoEntity cluster = new ClusterInfoEntity();
            cluster.setId(1);
            cluster.setClusterCode("versioned-config-test-cluster");
            cluster.setClusterFrame(FRAME);
            when(clusters.getById(1)).thenReturn(cluster);
            FrameServiceEntity source = definition(4, serviceName, "3.4.1", "source");
            target = definition(8, serviceName, "3.4.3", "target");
            when(definitions.getById(4)).thenReturn(source);
            when(definitions.getById(8)).thenReturn(target);
            when(definitions.getServiceByFrameCodeAndServiceName(FRAME, serviceName)).thenReturn(target);
            instance.setId(29);
            instance.setClusterId(1);
            instance.setServiceName(serviceName);
            instance.setFrameServiceId(4);
            instance.setLabel(serviceName + " 3.4.1");
            when(instances.getServiceInstanceByClusterIdAndServiceName(1, serviceName)).thenReturn(instance);
            when(mutationGuard.lockMutableInstance(29, "修改配置")).thenReturn(instance);
            FrameInfoEntity frame = new FrameInfoEntity();
            frame.setId(3);
            when(frames.getByFrameCode(FRAME)).thenReturn(frame);
            when(definitions.getServiceByFrameIdAndServiceNameAndVersion(3, serviceName, "3.4.1")).thenReturn(source);
            when(definitions.getServiceByFrameIdAndServiceNameAndVersion(3, serviceName, "3.4.3")).thenReturn(target);
            when(mutationGuard.lockDeploymentWrite(1, 29, target, "修改部署配置")).thenReturn(instance);
            roleGroup.setId(40);
            roleGroup.setServiceInstanceId(29);
            when(roleGroups.getDefaultRoleGroupByServiceInstanceId(29)).thenReturn(roleGroup);
            when(roleGroups.getOne(any())).thenReturn(roleGroup);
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
