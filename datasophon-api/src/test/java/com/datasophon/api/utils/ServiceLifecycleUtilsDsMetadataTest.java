package com.datasophon.api.utils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.datasophon.api.master.service.ServiceRoleConfigDispatcher;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.ClusterInfoService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.FrameServiceRoleService;
import com.datasophon.api.service.FrameServiceService;
import com.datasophon.api.service.frame.ServiceDefinitionResolver;
import com.datasophon.api.service.frame.impl.ServiceDefinitionResolverImpl;
import com.datasophon.api.service.host.ClusterHostService;
import com.datasophon.common.command.GenerateServiceConfigCommand;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.dao.entity.ClusterHostDO;
import com.datasophon.dao.entity.ClusterInfoEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.entity.FrameServiceEntity;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class ServiceLifecycleUtilsDsMetadataTest {
    @Test
    void configurationTargetsTheInstalledBoundPackageInsteadOfTheNewestDefinitionForAnyService() {
        ClusterInfoService clusters = mock(ClusterInfoService.class);
        FrameServiceService definitions = mock(FrameServiceService.class);
        ClusterServiceInstanceService instances = mock(ClusterServiceInstanceService.class);
        ClusterHostService hosts = mock(ClusterHostService.class);
        WorkerCallAdapter worker = mock(WorkerCallAdapter.class);
        ClusterInfoEntity cluster = new ClusterInfoEntity();
        cluster.setId(1);
        cluster.setClusterFrame("datacluster-physical");
        when(clusters.getById(1)).thenReturn(cluster);

        ClusterServiceRoleInstanceEntity role = new ClusterServiceRoleInstanceEntity();
        role.setServiceId(29);
        role.setServiceName("APISIX");
        role.setServiceRoleName("Apisix");
        role.setHostname("old-gateway");
        ClusterServiceInstanceEntity instance = new ClusterServiceInstanceEntity();
        instance.setId(29);
        instance.setClusterId(1);
        instance.setServiceName("APISIX");
        instance.setFrameServiceId(4);
        when(instances.getById(29)).thenReturn(instance);
        when(definitions.getById(4)).thenReturn(definition("3.8.0"));
        when(definitions.getServiceByFrameCodeAndServiceName("datacluster-physical", "APISIX"))
                .thenReturn(definition("3.11.0"));
        ClusterHostDO host = new ClusterHostDO();
        host.setCpuArchitecture("amd64");
        when(hosts.getClusterHostByHostname("old-gateway")).thenReturn(host);
        ArgumentCaptor<GenerateServiceConfigCommand> command = ArgumentCaptor.forClass(GenerateServiceConfigCommand.class);
        when(worker.configureServiceRole(eq("old-gateway"), command.capture())).thenReturn(ExecResult.success("configured"));

        ServiceDefinitionResolver resolver = new ServiceDefinitionResolverImpl(
                clusters, instances, definitions, mock(FrameServiceRoleService.class));
        ServiceRoleConfigDispatcher dispatcher = new ServiceRoleConfigDispatcher(resolver, instances, hosts, worker);

        dispatcher.configServiceRoleInstance(cluster, Map.of(), role);

        assertThat(command.getValue().getPackageName()).isEqualTo("apisix-3.8.0.tar.gz");
        assertThat(command.getValue().getDecompressPackageName()).isEqualTo("apisix-3.8.0");
        assertThat(command.getValue().getCreateDecompressDir()).isTrue();
        assertThat(command.getValue().getRunAs().getOwner()).isEqualTo("apisix:apisix");
    }

    private FrameServiceEntity definition(String version) {
        return new FrameServiceEntity()
                .setServiceName("APISIX")
                .setFrameCode("datacluster-physical")
                .setServiceVersion(version)
                .setServiceJson("""
                        {"createDecompressDir":true,"roles":[{"name":"Apisix","runAs":{"user":"apisix","group":"apisix"}}]}
                        """)
                .setArch("{\"amd64\":{\"packageName\":\"apisix-" + version
                        + ".tar.gz\",\"decompressPackageName\":\"apisix-" + version + "\"}}");
    }
}
