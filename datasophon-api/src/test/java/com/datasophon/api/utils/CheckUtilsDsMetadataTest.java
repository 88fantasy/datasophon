package com.datasophon.api.utils;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datasophon.api.grpc.WorkerCommandClient;
import com.datasophon.api.load.ServiceRoleMap;
import com.datasophon.api.master.service.ServiceRoleStatusCheckService;
import com.datasophon.api.service.ClusterAlertHistoryService;
import com.datasophon.api.service.ClusterInfoService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.service.FrameServiceRoleService;
import com.datasophon.api.service.FrameServiceService;
import com.datasophon.api.service.frame.ServiceDefinitionResolver;
import com.datasophon.api.service.frame.impl.ServiceDefinitionResolverImpl;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.dao.entity.ClusterInfoEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.dao.entity.FrameServiceRoleEntity;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.dao.enums.ServiceRoleState;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import com.alibaba.fastjson2.JSON;

class CheckUtilsDsMetadataTest {

    @Test
    void statusCheckUsesInstalledBoundDefinitionInsteadOfLatestCachedRunner() {
        Fixture fixture = new Fixture();
        when(fixture.worker.executeCmd(anyString(), any(), anyLong())).thenReturn(ExecResult.success("running"));
        try (MockedStatic<ServiceRoleMap> latestCache = Mockito.mockStatic(ServiceRoleMap.class)) {
            latestCache.when(() -> ServiceRoleMap.get("datacluster-physical_DS_MasterServer"))
                    .thenReturn(JSON.parseObject(
                            "{\"parentName\":\"DS\",\"statusRunner\":{\"program\":\"new-status.sh\",\"args\":[]}}",
                            ServiceRoleInfo.class));

            fixture.checker.checkStatusRunner(fixture.role);

            verify(fixture.worker).executeCmd("old-master", List.of("ds/old-status.sh", "master"), 30L);
            verify(fixture.roleInstances).updateById(fixture.role);
        }
    }

    @Test
    void statusCheckLeavesActiveUpgradeToUpgradeLifecycle() {
        Fixture fixture = new Fixture();
        when(fixture.attempts.findActive(29)).thenReturn(new ServiceUpgradeAttemptEntity());

        fixture.checker.checkStatusRunner(fixture.role);

        verify(fixture.worker, never()).executeCmd(anyString(), any(), anyLong());
    }

    private static class Fixture {
        private final WorkerCommandClient worker = mock(WorkerCommandClient.class);
        private final ServiceUpgradeAttemptStore attempts = mock(ServiceUpgradeAttemptStore.class);
        private final ClusterInfoService clusters = mock(ClusterInfoService.class);
        private final ClusterServiceInstanceService instances = mock(ClusterServiceInstanceService.class);
        private final FrameServiceService frameServices = mock(FrameServiceService.class);
        private final FrameServiceRoleService definitions = mock(FrameServiceRoleService.class);
        private final ClusterServiceRoleInstanceService roleInstances = mock(ClusterServiceRoleInstanceService.class);
        private final ClusterAlertHistoryService alertHistories = mock(ClusterAlertHistoryService.class);
        private final ServiceRoleStatusCheckService checker;
        private final ClusterServiceRoleInstanceEntity role = new ClusterServiceRoleInstanceEntity();

        private Fixture() {
            role.setClusterId(5);
            role.setServiceId(29);
            role.setServiceName("DS");
            role.setServiceRoleName("MasterServer");
            role.setHostname("old-master");
            role.setServiceRoleState(ServiceRoleState.STOP);

            ClusterInfoEntity cluster = new ClusterInfoEntity();
            cluster.setId(5);
            cluster.setClusterFrame("datacluster-physical");
            when(clusters.getById(5)).thenReturn(cluster);

            ClusterServiceInstanceEntity instance = new ClusterServiceInstanceEntity();
            instance.setId(29);
            instance.setClusterId(5);
            instance.setServiceName("DS");
            instance.setFrameServiceId(4);
            when(instances.getById(29)).thenReturn(instance);

            FrameServiceEntity bound = new FrameServiceEntity();
            bound.setId(4);
            bound.setFrameCode("datacluster-physical");
            bound.setServiceName("DS");
            bound.setServiceVersion("3.4.1");
            when(frameServices.getById(4)).thenReturn(bound);

            when(definitions.getServiceRoleByServiceIdAndServiceRoleName(4, "MasterServer"))
                    .thenReturn(new FrameServiceRoleEntity().setServiceRoleJson(
                            "{\"parentName\":\"DS\",\"statusRunner\":{\"program\":\"old-status.sh\",\"args\":[\"master\"]}}"));

            ServiceDefinitionResolver resolver = new ServiceDefinitionResolverImpl(
                    clusters, instances, frameServices, definitions);
            checker = new ServiceRoleStatusCheckService(
                    resolver, instances, attempts, worker, roleInstances, alertHistories);
        }
    }
}
