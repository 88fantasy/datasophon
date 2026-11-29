package com.datasophon.api.utils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import com.datasophon.api.load.Application;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.FrameServiceService;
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
import org.mockito.MockedStatic;

class ServiceLifecycleUtilsDsMetadataTest {
    @Test
    void dsConfigurationTargetsTheInstalledPackageInsteadOfTheNewestDefinition() throws Exception {
        FrameServiceService definitions = mock(FrameServiceService.class);
        ClusterServiceInstanceService instances = mock(ClusterServiceInstanceService.class);
        ClusterHostService hosts = mock(ClusterHostService.class);
        WorkerCallAdapter worker = mock(WorkerCallAdapter.class);
        ClusterInfoEntity cluster = new ClusterInfoEntity();
        cluster.setClusterFrame("datacluster-physical");
        ClusterServiceRoleInstanceEntity role = new ClusterServiceRoleInstanceEntity();
        role.setServiceId(29);
        role.setServiceName("DS");
        role.setServiceRoleName("MasterServer");
        role.setHostname("old-master");
        ClusterServiceInstanceEntity instance = new ClusterServiceInstanceEntity();
        instance.setFrameServiceId(4);
        when(instances.getById(29)).thenReturn(instance);
        when(definitions.getById(4)).thenReturn(definition("3.4.1"));
        when(definitions.getServiceByFrameCodeAndServiceName("datacluster-physical", "DS"))
                .thenReturn(definition("3.4.3"));
        ClusterHostDO host = new ClusterHostDO();
        host.setCpuArchitecture("amd64");
        when(hosts.getClusterHostByHostname("old-master")).thenReturn(host);
        ArgumentCaptor<GenerateServiceConfigCommand> command = ArgumentCaptor.forClass(GenerateServiceConfigCommand.class);
        when(worker.configureServiceRole(eq("old-master"), command.capture())).thenReturn(ExecResult.success("configured"));
        try (MockedStatic<Application> application = mockStatic(Application.class)) {
            application.when(() -> Application.getBean(FrameServiceService.class)).thenReturn(definitions);
            application.when(() -> Application.getBean(ClusterServiceInstanceService.class)).thenReturn(instances);
            application.when(() -> Application.getBean(ClusterHostService.class)).thenReturn(hosts);
            application.when(() -> Application.getBean(WorkerCallAdapter.class)).thenReturn(worker);

            ServiceLifecycleUtils.configServiceRoleInstance(cluster, Map.of(), role);

            assertThat(command.getValue().getPackageName()).isEqualTo("ds-3.4.1.tar.gz");
            assertThat(command.getValue().getDecompressPackageName()).isEqualTo("ds-3.4.1");
        }
    }

    private FrameServiceEntity definition(String version) {
        return new FrameServiceEntity().setArch("{\"amd64\":{\"packageName\":\"ds-" + version
                + ".tar.gz\",\"decompressPackageName\":\"ds-" + version + "\"}}");
    }
}
