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
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datasophon.api.dag.model.NodeDefinition;
import com.datasophon.api.dto.extrepo.RunDagDto;
import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.load.ServiceConfigFileMap;
import com.datasophon.api.master.DAGExecutor;
import com.datasophon.api.service.ClusterInfoService;
import com.datasophon.api.service.ClusterServiceInstanceRoleGroupService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.ClusterServiceRoleGroupConfigService;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.service.ClusterVariableService;
import com.datasophon.api.service.FrameInfoService;
import com.datasophon.api.service.FrameServiceRoleService;
import com.datasophon.api.service.FrameServiceService;
import com.datasophon.api.service.cmd.ClusterServiceCommandHostCommandService;
import com.datasophon.api.service.cmd.ClusterServiceCommandHostService;
import com.datasophon.api.service.cmd.ClusterServiceCommandService;
import com.datasophon.api.service.dag.DAGService;
import com.datasophon.api.service.extrepo.impl.PhysicalProductInstallServiceImpl;
import com.datasophon.api.service.host.ClusterHostService;
import com.datasophon.api.service.upgrade.ServiceUpgradeMutationGuard;
import com.datasophon.api.service.upgrade.ServiceUpgradeService;
import com.datasophon.common.Constants;
import com.datasophon.common.cache.CacheUtils;
import com.datasophon.common.cache.Namespace;
import com.datasophon.common.command.dag.DAGExecCommand;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.enums.ServiceRoleType;
import com.datasophon.common.model.Generators;
import com.datasophon.common.model.ServiceConfig;
import com.datasophon.common.model.ServiceNode;
import com.datasophon.common.model.ServiceRoleHostMapping;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.dao.entity.ClusterInfoEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceRoleGroup;
import com.datasophon.dao.entity.ClusterServiceRoleGroupConfig;
import com.datasophon.dao.entity.FrameInfoEntity;
import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.dao.entity.FrameServiceRoleEntity;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.dao.entity.cmd.ClusterServiceCommandEntity;
import com.datasophon.dao.entity.cmd.ClusterServiceCommandHostCommandEntity;
import com.datasophon.dao.entity.dag.NodeDefinitionEntity;
import com.datasophon.dao.enums.CommandState;
import com.datasophon.dao.enums.NeedRestart;
import com.datasophon.dao.enums.ServiceState;
import com.datasophon.dao.enums.dag.NodeStatus;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.alibaba.fastjson2.JSON;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper;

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

        fixture.service.saveDeploymentServiceConfig(1, "DS", 8);

        verify(fixture.mutationGuard).lockDeploymentWrite(1, 29, fixture.target, "修改部署配置");
        assertThat(fixture.savedConfig().getConfigFileJson()).contains("source.conf", "source-default");
    }

    @Test
    void deploymentPreservesSavedProductionConfigAndRestartState() {
        for (String service : List.of("DS", "KAFKA")) {
            for (ServiceState state : List.of(ServiceState.RUNNING, ServiceState.WAIT_INSTALL)) {
                Fixture fixture = new Fixture(service);
                fixture.instance.setServiceState(state);
                fixture.instance.setNeedRestart(NeedRestart.NO);
                ClusterServiceRoleGroupConfig saved = new ClusterServiceRoleGroupConfig();
                saved.setConfigVersion(3);
                saved.setConfigJson(JSON.toJSONString(List.of(config("production-custom"))));
                saved.setConfigFileJson("production-file-custom");
                when(fixture.configs.getOne(any())).thenReturn(saved);
                when(fixture.configs.getConfigByRoleGroupId(40)).thenReturn(saved);
                try {
                    fixture.service.saveDeploymentServiceConfig(1, service, 8);
                    verify(fixture.mutationGuard).lockDeploymentWrite(1, 29, fixture.target, "修改部署配置");
                    verify(fixture.configs, never()).save(any());
                    verify(fixture.instances, never()).updateById(any());
                    assertThat(fixture.instance.getNeedRestart()).isEqualTo(NeedRestart.NO);
                    assertThat(CacheUtils.get("UseRoleGroup_29")).isEqualTo(40);
                    assertThat(saved.getConfigVersion()).isEqualTo(3);
                    assertThat(saved.getConfigJson()).contains("production-custom");
                } finally {
                    CacheUtils.removeKey("UseRoleGroup_29");
                }
            }
        }
    }

    @Test
    void deploymentRefusesToInventDefaultsForInstalledServiceWithoutSavedConfig() {
        Fixture fixture = new Fixture("KAFKA");
        fixture.instance.setServiceState(ServiceState.RUNNING);

        assertThatThrownBy(() -> fixture.service.saveDeploymentServiceConfig(1, "KAFKA", 8))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("已保存配置");
        verify(fixture.configs, never()).save(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"DS", "KAFKA"})
    @SuppressWarnings("unchecked")
    void addingANodeUsesTheSavedConfigurationWithoutChangingTheExistingInstance(String serviceName) {
        Fixture fixture = new Fixture(serviceName);
        fixture.instance.setServiceState(ServiceState.RUNNING);
        fixture.instance.setNeedRestart(NeedRestart.NO);
        FrameServiceEntity selected = fixture.definitions.getById(4).setMetaPath("3.4.1")
                .setServiceJson("{}").setArch("{\"common\":{\"packageName\":\"source.tar.gz\"}}");
        when(fixture.definitions.getFrameServiceList(1)).thenReturn(List.of(selected, fixture.target));
        when(fixture.mutationGuard.lockDeploymentWrite(1, 29, selected, "修改部署配置")).thenReturn(fixture.instance);
        ClusterServiceRoleGroupConfig saved = new ClusterServiceRoleGroupConfig();
        saved.setConfigVersion(7);
        saved.setConfigJson(JSON.toJSONString(List.of(config("production-custom"))));
        saved.setConfigFileJson(JSON.toJSONString(Map.of(generator("source.conf"), List.of(config("production-custom")))));
        AtomicReference<ClusterServiceRoleGroupConfig> current = new AtomicReference<>(saved);
        when(fixture.configs.getOne(any())).thenAnswer(call -> current.get());
        when(fixture.configs.getConfigByRoleGroupId(40)).thenAnswer(call -> current.get());
        doAnswer(call -> {
            current.set(call.getArgument(0));
            return true;
        }).when(fixture.configs).save(any());

        FrameServiceRoleService roles = mock(FrameServiceRoleService.class);
        FrameServiceRoleEntity role = new FrameServiceRoleEntity().setServiceRoleName("FixtureMaster")
                .setServiceRoleJson("{\"name\":\"FixtureMaster\",\"roleType\":\"MASTER\"}");
        when(roles.getServiceRoleList(1, List.of(4), null)).thenReturn(new java.util.ArrayList<>(List.of(role)));
        when(roles.getAllServiceRoleList(4)).thenReturn(List.of(role));
        ClusterServiceRoleInstanceService roleInstances = mock(ClusterServiceRoleInstanceService.class);
        var installed = new com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity();
        installed.setHostname("existing-node");
        installed.setServiceRoleName("FixtureMaster");
        when(roleInstances.getServiceRoleInstanceListByServiceId(29)).thenReturn(List.of(installed));
        ClusterServiceCommandHostCommandService hostCommands = mock(ClusterServiceCommandHostCommandService.class);
        ClusterServiceCommandService commands = mock(ClusterServiceCommandService.class);
        LambdaQueryChainWrapper<ClusterServiceCommandEntity> commandQuery = mock(LambdaQueryChainWrapper.class);
        LambdaQueryChainWrapper<ClusterServiceCommandHostCommandEntity> hostQuery = mock(LambdaQueryChainWrapper.class);
        when(commandQuery.in(any(com.baomidou.mybatisplus.core.toolkit.support.SFunction.class), anyCollection())).thenReturn(commandQuery);
        when(hostQuery.in(any(com.baomidou.mybatisplus.core.toolkit.support.SFunction.class), anyCollection())).thenReturn(hostQuery);
        when(commands.lambdaQuery()).thenReturn(commandQuery);
        when(hostCommands.lambdaQuery()).thenReturn(hostQuery);
        doAnswer(call -> {
            ClusterServiceCommandEntity command = call.getArgument(0);
            when(commandQuery.list()).thenReturn(List.of(command));
            return true;
        }).when(commands).save(any());
        doAnswer(call -> {
            when(hostQuery.list()).thenReturn(new java.util.ArrayList<>(call.<List<ClusterServiceCommandHostCommandEntity>>getArgument(0)));
            return true;
        }).when(hostCommands).saveBatch(anyList());
        ServiceUpgradeService upgrade = mock(ServiceUpgradeService.class);
        when(upgrade.lockInstanceForCommand(fixture.instance)).thenReturn(fixture.instance);
        PhysicalProductInstallServiceImpl install = new PhysicalProductInstallServiceImpl(fixture.service, fixture.instances,
                roles, mock(ClusterServiceCommandHostService.class), hostCommands, commands, fixture.instances,
                roleInstances, mock(ClusterHostService.class), fixture.definitions, upgrade, mock(DAGExecutor.class));
        ReflectionTestUtils.setField(install, "clusterInfoService", fixture.clusters);
        DAGService dag = mock(DAGService.class);
        when(dag.saveDAG(eq(1), any())).thenReturn("dag-add-node");
        ReflectionTestUtils.setField(install, "dagService", dag);
        String mappingKey = Namespace.of("versioned-config-test-cluster", Constants.SERVICE_ROLE_HOST_MAPPING).toString();
        CacheUtils.put(mappingKey, Map.of("FixtureMaster", List.of("new-node")));
        String location = System.getProperty("commonPropertiesLocation");
        System.setProperty("commonPropertiesLocation", java.nio.file.Path.of("..", "conf", "api.properties").toAbsolutePath().toString());
        try {
            fixture.service.saveDeploymentServiceConfig(1, serviceName, 4);
            assertThat(install.generateGenericInstallCommand(1, List.of(serviceName))).isEqualTo("dag-add-node");

            ArgumentCaptor<List<NodeDefinitionEntity>> nodes = ArgumentCaptor.forClass(List.class);
            verify(dag).saveNodes(eq("dag-add-node"), nodes.capture());
            ServiceNode node = JSON.parseObject(nodes.getValue().getFirst().getNodeConfig(), ServiceNode.class);
            assertThat(node.getMasterRoles()).singleElement().satisfies(info -> {
                assertThat(info.getHostname()).isEqualTo("new-node");
                assertThat(info.getFrameServiceId()).isEqualTo(4);
                assertThat(info.getCommandType()).isEqualTo(CommandType.INSTALL_SERVICE);
            });
            assertThat(fixture.service.getServiceConfigOption(1, serviceName)).singleElement()
                    .extracting(ServiceConfig::getValue).isEqualTo("production-custom");
            assertThat(current.get().getConfigVersion()).isEqualTo(7);
            assertThat(current.get().getConfigFileJson()).isEqualTo(saved.getConfigFileJson());
            assertThat(fixture.instance.getFrameServiceId()).isEqualTo(4);
            assertThat(fixture.instance.getNeedRestart()).isEqualTo(NeedRestart.NO);
            assertThat(installed.getHostname()).isEqualTo("existing-node");
        } finally {
            CacheUtils.removeKey(mappingKey);
            CacheUtils.removeKey("UseRoleGroup_29");
            if (location == null) {
                System.clearProperty("commonPropertiesLocation");
            } else {
                System.setProperty("commonPropertiesLocation", location);
            }
        }
    }

    @Test
    void hostMappingLocksExistingInstancesByAscendingId() {
        ClusterInfoService clusters = mock(ClusterInfoService.class);
        ClusterInfoEntity cluster = new ClusterInfoEntity();
        cluster.setId(1);
        cluster.setClusterCode("lock-order-cluster");
        cluster.setClusterFrame("DDH");
        when(clusters.getById(1)).thenReturn(cluster);
        FrameServiceRoleService roles = mock(FrameServiceRoleService.class);
        when(roles.getServiceName("DDH", "RoleA")).thenReturn("AAA");
        when(roles.getServiceName("DDH", "RoleZ")).thenReturn("ZZZ");
        ClusterServiceInstanceService instances = mock(ClusterServiceInstanceService.class);
        ClusterServiceInstanceEntity higherNameLowerId = new ClusterServiceInstanceEntity();
        higherNameLowerId.setId(10);
        higherNameLowerId.setServiceName("ZZZ");
        ClusterServiceInstanceEntity lowerNameHigherId = new ClusterServiceInstanceEntity();
        lowerNameHigherId.setId(30);
        lowerNameHigherId.setServiceName("AAA");
        when(instances.getServiceInstanceByClusterIdAndServiceName(1, "ZZZ")).thenReturn(higherNameLowerId);
        when(instances.getServiceInstanceByClusterIdAndServiceName(1, "AAA")).thenReturn(lowerNameHigherId);
        ServiceUpgradeMutationGuard guard = mock(ServiceUpgradeMutationGuard.class);
        when(guard.lockMutableInstance(10, "更改主机映射")).thenReturn(higherNameLowerId);
        when(guard.lockMutableInstance(30, "更改主机映射")).thenReturn(lowerNameHigherId);
        ServiceInstallServiceImpl service = new ServiceInstallServiceImpl(
                clusters, mock(FrameInfoService.class), mock(FrameServiceService.class), roles,
                mock(ClusterServiceCommandService.class), instances, mock(ClusterVariableService.class),
                mock(ClusterServiceInstanceRoleGroupService.class), mock(ClusterServiceRoleGroupConfigService.class),
                mock(ClusterServiceRoleInstanceService.class), guard);
        ServiceRoleHostMapping first = new ServiceRoleHostMapping();
        first.setServiceRole("RoleA");
        first.setHosts(List.of());
        ServiceRoleHostMapping second = new ServiceRoleHostMapping();
        second.setServiceRole("RoleZ");
        second.setHosts(List.of());

        service.saveServiceRoleHostMapping(1, List.of(first, second));

        InOrder order = inOrder(guard);
        order.verify(guard).lockMutableInstance(10, "更改主机映射");
        order.verify(guard).lockMutableInstance(30, "更改主机映射");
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

        fixture.service.saveDeploymentServiceConfig(1, "DS", 4);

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

    @Test
    void versionOptionsKeepLatestFirstAndRespectAnExplicitManifestSelection() {
        FrameServiceEntity old = new FrameServiceEntity().setId(4).setServiceName("KAFKA").setServiceVersion("1.0");
        FrameServiceEntity latest = new FrameServiceEntity().setId(8).setServiceName("KAFKA").setServiceVersion("1.1");
        List<FrameServiceEntity> versions = List.of(old, latest);
        FrameServiceEntity row = FrameServiceServiceImpl.selectableVersions(versions, Map.of()).getFirst();
        assertThat(row.getId()).isEqualTo(8);
        assertThat(row.getAvailableVersions()).extracting(FrameServiceEntity.VersionOption::serviceVersion)
                .containsExactly("1.1", "1.0");
        assertThat(row.getAvailableVersions()).extracting(FrameServiceEntity.VersionOption::isLatest)
                .containsExactly(true, false);
        assertThat(FrameServiceServiceImpl.selectableVersions(versions, Map.of("KAFKA", "1.0")).getFirst().getId())
                .isEqualTo(4);
    }

    @Test
    void rejectsASelectedVersionFromAnotherFrameOrService() {
        Fixture fixture = new Fixture("KAFKA");
        when(fixture.instances.getServiceInstanceByClusterIdAndServiceName(1, "KAFKA")).thenReturn(null);
        when(fixture.definitions.getById(51)).thenReturn(new FrameServiceEntity().setFrameCode("other").setServiceName("KAFKA"));
        when(fixture.definitions.getById(52)).thenReturn(new FrameServiceEntity().setFrameCode(Fixture.FRAME).setServiceName("DS"));
        for (int id : List.of(51, 52)) {
            assertThatThrownBy(() -> fixture.service.getServiceConfigFromDdl(1, "KAFKA", id)).hasMessageContaining("不属于");
            assertThatThrownBy(() -> fixture.service.saveServiceConfig(1, "KAFKA", List.of(config("edited")), -1, id))
                    .hasMessageContaining("不属于");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void freshInstallPersistsTheSelectedDefinitionAndUsesItToGenerateTheDag() {
        Fixture fixture = new Fixture("KAFKA");
        FrameServiceEntity selected = fixture.definitions.getById(4).setServiceVersion("1.0").setMetaPath("1.0")
                .setServiceJson("{}").setArch("{\"common\":{\"packageName\":\"kafka-1.0.tar.gz\"}}");
        fixture.target.setServiceVersion("1.1");
        when(fixture.definitions.getFrameServiceList(1)).thenReturn(List.of(selected, fixture.target));
        var created = new AtomicReference<ClusterServiceInstanceEntity>();
        when(fixture.instances.getServiceInstanceByClusterIdAndServiceName(1, "KAFKA")).thenAnswer(call -> created.get());
        doAnswer(call -> {
            ClusterServiceInstanceEntity instance = call.getArgument(0);
            instance.setId(29);
            created.set(instance);
            return true;
        }).when(fixture.instances).save(any());
        doAnswer(call -> {
            ((ClusterServiceInstanceRoleGroup) call.getArgument(0)).setId(40);
            return true;
        }).when(fixture.roleGroups).save(any());

        List<ServiceConfig> defaults = fixture.service.getServiceConfigFromDdl(1, "KAFKA", 4);
        assertThat(defaults).singleElement().extracting(ServiceConfig::getValue).isEqualTo("source-default");
        fixture.service.saveServiceConfig(1, "KAFKA", defaults, -1, 4);
        assertThat(created.get().getFrameServiceId()).isEqualTo(4);
        assertThat(fixture.savedConfig().getConfigFileJson()).contains("source.conf").doesNotContain("target.conf");

        FrameServiceRoleService roles = mock(FrameServiceRoleService.class);
        FrameServiceRoleEntity role = new FrameServiceRoleEntity().setServiceRoleName("FixtureMaster")
                .setServiceRoleJson("{\"name\":\"FixtureMaster\",\"roleType\":\"MASTER\"}");
        when(roles.getServiceRoleList(1, List.of(4), null)).thenReturn(new java.util.ArrayList<>(List.of(role)));
        when(roles.getAllServiceRoleList(4)).thenReturn(List.of(role));
        ClusterServiceCommandHostCommandService hostCommands = mock(ClusterServiceCommandHostCommandService.class);
        ClusterServiceCommandService commands = mock(ClusterServiceCommandService.class);
        LambdaQueryChainWrapper<ClusterServiceCommandEntity> commandQuery = mock(LambdaQueryChainWrapper.class);
        LambdaQueryChainWrapper<ClusterServiceCommandHostCommandEntity> hostQuery = mock(LambdaQueryChainWrapper.class);
        when(commandQuery.in(any(com.baomidou.mybatisplus.core.toolkit.support.SFunction.class), anyCollection())).thenReturn(commandQuery);
        when(hostQuery.in(any(com.baomidou.mybatisplus.core.toolkit.support.SFunction.class), anyCollection())).thenReturn(hostQuery);
        when(commands.lambdaQuery()).thenReturn(commandQuery);
        when(hostCommands.lambdaQuery()).thenReturn(hostQuery);
        doAnswer(call -> {
            ClusterServiceCommandEntity saved = call.getArgument(0);
            when(commandQuery.list()).thenReturn(List.of(saved));
            return true;
        }).when(commands).save(any());
        doAnswer(call -> {
            when(hostQuery.list()).thenReturn(new java.util.ArrayList<>(call.<List<ClusterServiceCommandHostCommandEntity>>getArgument(0)));
            return true;
        }).when(hostCommands).saveBatch(anyList());

        ServiceUpgradeService upgrade = mock(ServiceUpgradeService.class);
        when(upgrade.lockInstanceForCommand(created.get())).thenReturn(created.get());
        PhysicalProductInstallServiceImpl install = new PhysicalProductInstallServiceImpl(fixture.service, fixture.instances,
                roles, mock(ClusterServiceCommandHostService.class), hostCommands, commands, fixture.instances,
                mock(ClusterServiceRoleInstanceService.class), mock(ClusterHostService.class), fixture.definitions,
                upgrade, mock(DAGExecutor.class));
        ReflectionTestUtils.setField(install, "clusterInfoService", fixture.clusters);
        DAGService dag = mock(DAGService.class);
        when(dag.saveDAG(eq(1), any())).thenReturn("dag-fixture");
        ReflectionTestUtils.setField(install, "dagService", dag);

        var mappingKey = Namespace.of("versioned-config-test-cluster", Constants.SERVICE_ROLE_HOST_MAPPING).toString();
        CacheUtils.put(mappingKey, Map.of("FixtureMaster", List.of("fixture-host")));
        String propertiesLocation = System.getProperty("commonPropertiesLocation");
        System.setProperty("commonPropertiesLocation", java.nio.file.Path.of("..", "conf", "api.properties").toAbsolutePath().toString());
        try {
            assertThat(install.generateGenericInstallCommand(1, List.of("KAFKA"))).isEqualTo("dag-fixture");
            verify(upgrade).assertDeploymentAdmission(created.get(), selected, com.datasophon.common.enums.CommandType.INSTALL_SERVICE);
            ArgumentCaptor<List<NodeDefinitionEntity>> data = ArgumentCaptor.forClass(List.class);
            verify(dag).saveNodes(eq("dag-fixture"), data.capture());
            ServiceNode node = JSON.parseObject(data.getValue().getFirst().getNodeConfig(), ServiceNode.class);
            assertThat(node.getMasterRoles()).singleElement()
                    .satisfies(info -> assertAll(
                            () -> assertThat(info.getFrameServiceId()).isEqualTo(4),
                            () -> assertThat(info.getMetaPath()).isEqualTo("1.0"),
                            () -> assertThat(info.getArchInfoMap().get("common").getPackageName()).isEqualTo("kafka-1.0.tar.gz")));
        } finally {
            CacheUtils.removeKey(mappingKey);
            if (propertiesLocation == null) {
                System.clearProperty("commonPropertiesLocation");
            } else {
                System.setProperty("commonPropertiesLocation", propertiesLocation);
            }
        }
    }

    @Test
    void retryKeepsTheRolePinnedProductVersionInsteadOfTheNewestDefinition() {
        RedeployFixture fixture = new RedeployFixture();
        when(fixture.upgrade.findByCommandId("cmd-otel")).thenReturn(null);
        fixture.failedNode(156);
        clearInvocations(fixture.definitions, fixture.dag);
        CacheUtils.put("UseRoleGroup_29", 40);
        TransactionSynchronizationManager.initSynchronization();
        try {
            fixture.install.redeploy(fixture.request());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            CacheUtils.removeKey("UseRoleGroup_29");
        }

        ArgumentCaptor<NodeDefinition> saved = ArgumentCaptor.forClass(NodeDefinition.class);
        verify(fixture.dag).updateNode(saved.capture());
        ServiceRoleInfo role = JSON.parseObject((String) saved.getValue().getNodeConfig(), ServiceNode.class)
                .getMasterRoles().get(0);
        assertThat(role.getFrameServiceId()).isEqualTo(156);
        assertThat(role.getMetaPath()).isEqualTo("0.156.0");
        assertThat(role.getArchInfoMap().get("common").getPackageName()).isEqualTo("otel-0.156.0.tar.gz");
        verify(fixture.definitions, never()).getNewestDefByName(any(), any());
        verify(fixture.definitions, never()).getById(157);
    }

    @Test
    void retrySkipsNodeRewriteWhenTheCommandIsBoundToAnUpgradeAttempt() {
        RedeployFixture fixture = new RedeployFixture();
        when(fixture.upgrade.findByCommandId("cmd-otel")).thenReturn(new ServiceUpgradeAttemptEntity());
        NodeDefinition node = fixture.failedNode(156);
        clearInvocations(fixture.definitions, fixture.dag);
        CacheUtils.put("UseRoleGroup_29", 40);
        TransactionSynchronizationManager.initSynchronization();
        try {
            fixture.install.redeploy(fixture.request());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            CacheUtils.removeKey("UseRoleGroup_29");
        }

        verify(fixture.dag, never()).updateNode(any());
        verify(fixture.definitions, never()).getById(any());
        verify(fixture.definitions, never()).getNewestDefByName(any(), any());
        ServiceRoleInfo role = JSON.parseObject((String) node.getNodeConfig(), ServiceNode.class).getMasterRoles().get(0);
        assertThat(role.getFrameServiceId()).isEqualTo(156);
        assertThat(node.getStatus()).isEqualTo(NodeStatus.FAILED);
    }

    @Test
    void redeployRegistersRestartExecutionAfterCommit() {
        RedeployFixture fixture = new RedeployFixture();
        when(fixture.upgrade.findByCommandId("cmd-otel")).thenReturn(null);
        fixture.failedNode(156);
        CacheUtils.put("UseRoleGroup_29", 40);
        TransactionSynchronizationManager.initSynchronization();
        try {
            fixture.install.redeploy(fixture.request());
            assertThat(TransactionSynchronizationManager.getSynchronizations()).isNotEmpty();
            for (TransactionSynchronization synchronization : TransactionSynchronizationManager.getSynchronizations()) {
                synchronization.afterCommit();
            }
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            CacheUtils.removeKey("UseRoleGroup_29");
        }

        ArgumentCaptor<DAGExecCommand> command = ArgumentCaptor.forClass(DAGExecCommand.class);
        verify(fixture.executor, timeout(2000)).execDAG(command.capture());
        assertThat(command.getValue().getDagId()).isEqualTo("dag-otel");
        assertThat(command.getValue().isRestart()).isTrue();
    }

    @Test
    void redeployAllowsRetryWhenMasterRolesAreAbsent() {
        RedeployFixture fixture = new RedeployFixture();
        when(fixture.upgrade.findByCommandId("cmd-otel")).thenReturn(null);
        NodeDefinition node = fixture.failedNode(156);
        ServiceNode serviceNode = JSON.parseObject((String) node.getNodeConfig(), ServiceNode.class);
        serviceNode.setMasterRoles(null);
        node.setNodeConfig(JSON.toJSONString(serviceNode));
        TransactionSynchronizationManager.initSynchronization();
        try {
            fixture.install.redeploy(fixture.request());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }

        assertThat(node.getStatus()).isEqualTo(NodeStatus.PENDING);
    }

    @Test
    void redeployRejectsMixedFrameServiceIdsOnOneNode() {
        RedeployFixture fixture = new RedeployFixture();
        when(fixture.upgrade.findByCommandId("cmd-otel")).thenReturn(null);
        NodeDefinition node = fixture.failedNode(156);
        ServiceNode serviceNode = JSON.parseObject((String) node.getNodeConfig(), ServiceNode.class);
        ServiceRoleInfo other = JSON.parseObject(JSON.toJSONString(serviceNode.getMasterRoles().get(0)), ServiceRoleInfo.class);
        other.setFrameServiceId(157);
        other.setName("OtelCollectorExtra");
        serviceNode.setMasterRoles(List.of(serviceNode.getMasterRoles().get(0), other));
        node.setNodeConfig(JSON.toJSONString(serviceNode));
        CacheUtils.put("UseRoleGroup_29", 40);
        TransactionSynchronizationManager.initSynchronization();
        try {
            assertThatThrownBy(() -> fixture.install.redeploy(fixture.request()))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("多个服务定义");
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            CacheUtils.removeKey("UseRoleGroup_29");
        }
        verify(fixture.dag, never()).updateNode(any());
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
            instance.setServiceState(ServiceState.WAIT_INSTALL);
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

    private static final class RedeployFixture {

        private final FrameServiceService definitions = mock(FrameServiceService.class);
        private final FrameServiceRoleService roles = mock(FrameServiceRoleService.class);
        private final ClusterServiceInstanceService instances = mock(ClusterServiceInstanceService.class);
        private final ClusterServiceRoleInstanceService roleInstances = mock(ClusterServiceRoleInstanceService.class);
        private final ClusterServiceCommandService commands = mock(ClusterServiceCommandService.class);
        private final ServiceUpgradeService upgrade = mock(ServiceUpgradeService.class);
        private final DAGService dag = mock(DAGService.class);
        private final DAGExecutor executor = mock(DAGExecutor.class);
        private final PhysicalProductInstallServiceImpl install;

        private RedeployFixture() {
            install = new PhysicalProductInstallServiceImpl(mock(com.datasophon.api.service.ServiceInstallService.class),
                    instances, roles, mock(ClusterServiceCommandHostService.class),
                    mock(ClusterServiceCommandHostCommandService.class), commands, instances, roleInstances,
                    mock(ClusterHostService.class), definitions, upgrade, executor);
            ReflectionTestUtils.setField(install, "dagService", dag);
            FrameServiceEntity selected = product(156, "0.156.0");
            FrameServiceEntity newer = product(157, "0.157.0");
            lenient().when(definitions.getById(156)).thenReturn(selected);
            lenient().when(definitions.getById(157)).thenReturn(newer);
            lenient().when(definitions.getNewestDefByName("DDH", "OTELCOLLECTOR")).thenReturn(newer);
            FrameServiceRoleEntity role = new FrameServiceRoleEntity().setServiceRoleName("OtelCollector")
                    .setServiceRoleJson("{\"name\":\"OtelCollector\",\"roleType\":\"MASTER\"}");
            lenient().when(roles.getAllServiceRoleList(156)).thenReturn(List.of(role));
            lenient().when(roles.getAllServiceRoleList(157)).thenReturn(List.of(role));
            ClusterServiceInstanceEntity instance = new ClusterServiceInstanceEntity();
            instance.setId(29);
            instance.setFrameServiceId(157);
            lenient().when(instances.getServiceInstanceByClusterIdAndServiceName(1, "OTELCOLLECTOR")).thenReturn(instance);
            lenient().when(roleInstances.getServiceRoleInstanceListByServiceId(29)).thenReturn(List.of());
            ClusterServiceCommandEntity command = new ClusterServiceCommandEntity();
            command.setCommandId("cmd-otel");
            command.setCommandState(CommandState.SUCCESS);
            lenient().when(commands.getCommandById("cmd-otel")).thenReturn(command);
        }

        private RunDagDto request() {
            RunDagDto dto = new RunDagDto();
            dto.setDagId("dag-otel");
            dto.setRestart(true);
            return dto;
        }

        private NodeDefinition failedNode(int frameServiceId) {
            ServiceRoleInfo role = new ServiceRoleInfo();
            role.setName("OtelCollector");
            role.setRoleType(ServiceRoleType.MASTER);
            role.setCommandType(CommandType.INSTALL_SERVICE);
            role.setHostname("host-1");
            role.setClusterId(1);
            role.setServiceInstanceId(29);
            role.setFrameCode("DDH");
            role.setFrameServiceId(frameServiceId);
            ServiceNode serviceNode = new ServiceNode();
            serviceNode.setServiceName("OTELCOLLECTOR");
            serviceNode.setCommandId("cmd-otel");
            serviceNode.setCommandType(CommandType.INSTALL_SERVICE);
            serviceNode.setMasterRoles(List.of(role));
            NodeDefinition node = new NodeDefinition();
            node.setId("node-otel");
            node.setStatus(NodeStatus.FAILED);
            node.setNodeConfig(JSON.toJSONString(serviceNode));
            when(dag.getNodesByDagId("dag-otel", true)).thenReturn(List.of(node));
            return node;
        }

        private static FrameServiceEntity product(int id, String version) {
            return new FrameServiceEntity().setId(id).setFrameCode("DDH").setServiceName("OTELCOLLECTOR")
                    .setServiceVersion(version).setMetaPath(version)
                    .setServiceJson("{\"name\":\"OTELCOLLECTOR\",\"version\":\"" + version + "\",\"createDecompressDir\":true}")
                    .setArch("{\"common\":{\"packageName\":\"otel-" + version + ".tar.gz\",\"decompressPackageName\":\"otel-"
                            + version + "\"}}");
        }
    }
}
