package com.datasophon.api.utils;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datasophon.api.grpc.WorkerCommandClient;
import com.datasophon.api.load.Application;
import com.datasophon.api.load.ServiceRoleMap;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.FrameServiceRoleService;
import com.datasophon.api.service.dsupgrade.DsUpgradeAttemptStore;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.dao.entity.ClusterInfoEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.entity.DsUpgradeAttemptEntity;
import com.datasophon.dao.entity.FrameServiceRoleEntity;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import com.alibaba.fastjson2.JSON;

class CheckUtilsDsMetadataTest {

    @Test
    void dsInspectionUsesTheInstalledDefinitionInsteadOfTheLatestCachedRunner() {
        Fixture fixture = new Fixture();
        when(fixture.worker.executeCmd(anyString(), any(), anyLong())).thenReturn(ExecResult.success("running"));
        try (
                MockedStatic<Application> application = fixture.application();
                MockedStatic<ServiceConfigUtils> config = fixture.config();
                MockedStatic<ServiceAlertUtils> alerts = mockStatic(ServiceAlertUtils.class);
                MockedStatic<ServiceRoleMap> latestCache = mockStatic(ServiceRoleMap.class)) {
            latestCache.when(() -> ServiceRoleMap.get("datacluster-physical_DS_MasterServer"))
                    .thenReturn(JSON.parseObject("{\"parentName\":\"DS\",\"statusRunner\":{\"program\":\"new-status.sh\",\"args\":[]}}", ServiceRoleInfo.class));

            CheckUtils.handlerServiceRoleStatusRunnerCheck(fixture.role, Map.of());

            verify(fixture.worker).executeCmd("old-master", List.of("ds/old-status.sh", "master"), 30L);
            alerts.verify(() -> ServiceAlertUtils.recoverAlert(fixture.role));
        }
    }

    @Test
    void dsInspectionLeavesActiveUpgradeStatusChecksToTheUpgradeLifecycle() {
        Fixture fixture = new Fixture();
        when(fixture.attempts.findActive(29)).thenReturn(new DsUpgradeAttemptEntity());
        try (
                MockedStatic<Application> application = fixture.application();
                MockedStatic<ServiceConfigUtils> config = fixture.config();
                MockedStatic<ServiceAlertUtils> alerts = mockStatic(ServiceAlertUtils.class);
                MockedStatic<ServiceRoleMap> latestCache = mockStatic(ServiceRoleMap.class)) {
            latestCache.when(() -> ServiceRoleMap.get("datacluster-physical_DS_MasterServer"))
                    .thenReturn(JSON.parseObject("{\"parentName\":\"DS\",\"statusRunner\":{\"program\":\"new-status.sh\",\"args\":[]}}", ServiceRoleInfo.class));

            CheckUtils.handlerServiceRoleStatusRunnerCheck(fixture.role, Map.of());

            verify(fixture.worker, never()).executeCmd(anyString(), any(), anyLong());
        }
    }

    private static class Fixture {
        private final WorkerCommandClient worker = mock(WorkerCommandClient.class);
        private final DsUpgradeAttemptStore attempts = mock(DsUpgradeAttemptStore.class);
        private final ClusterServiceInstanceService instances = mock(ClusterServiceInstanceService.class);
        private final FrameServiceRoleService definitions = mock(FrameServiceRoleService.class);
        private final ClusterServiceRoleInstanceEntity role = new ClusterServiceRoleInstanceEntity();
        private final ClusterInfoEntity cluster = new ClusterInfoEntity();

        private Fixture() {
            role.setClusterId(5);
            role.setServiceId(29);
            role.setServiceName("DS");
            role.setServiceRoleName("MasterServer");
            role.setHostname("old-master");
            cluster.setClusterFrame("datacluster-physical");
            ClusterServiceInstanceEntity instance = new ClusterServiceInstanceEntity();
            instance.setId(29);
            instance.setFrameServiceId(4);
            when(instances.getById(29)).thenReturn(instance);
            when(definitions.getServiceRoleByServiceIdAndServiceRoleName(4, "MasterServer"))
                    .thenReturn(new FrameServiceRoleEntity().setServiceRoleJson(
                            "{\"parentName\":\"DS\",\"statusRunner\":{\"program\":\"old-status.sh\",\"args\":[\"master\"]}}"));
        }

        private MockedStatic<Application> application() {
            MockedStatic<Application> application = mockStatic(Application.class);
            application.when(() -> Application.getBean(WorkerCommandClient.class)).thenReturn(worker);
            application.when(() -> Application.getBean(DsUpgradeAttemptStore.class)).thenReturn(attempts);
            application.when(() -> Application.getBean(ClusterServiceInstanceService.class)).thenReturn(instances);
            application.when(() -> Application.getBean(FrameServiceRoleService.class)).thenReturn(definitions);
            return application;
        }

        private MockedStatic<ServiceConfigUtils> config() {
            MockedStatic<ServiceConfigUtils> config = mockStatic(ServiceConfigUtils.class);
            config.when(() -> ServiceConfigUtils.getClusterInfo(5)).thenReturn(cluster);
            return config;
        }
    }
}
