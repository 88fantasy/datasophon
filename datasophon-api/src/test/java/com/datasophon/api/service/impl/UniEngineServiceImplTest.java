package com.datasophon.api.service.impl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.datasophon.api.service.ClusterInfoService;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;

import java.util.List;

import org.junit.jupiter.api.Test;

class UniEngineServiceImplTest {

    @Test
    void reportsMissingClustersForNullAndEmptyLists() {
        var service = new UniEngineServiceImpl();
        service.clusterInfoService = mock(ClusterInfoService.class);
        when(service.clusterInfoService.getClusterList()).thenReturn(null).thenReturn(List.of());
        assertEquals("vos集群列表为空", service.getEngineInfo().get("msg"));
        assertEquals(500, service.getEngineInfo().getCode());
    }

    @Test
    void buildsKafkaEndpointsOnlyForNonEmptyRoles() {
        var service = new UniEngineServiceImpl();
        service.clusterServiceRoleInstanceService = mock(ClusterServiceRoleInstanceService.class);
        var role = new ClusterServiceRoleInstanceEntity();
        role.setHostname("broker-1");
        when(service.clusterServiceRoleInstanceService.getServiceRoleInstanceListByClusterIdAndRoleName(7, "KafkaBroker"))
                .thenReturn(null).thenReturn(List.of()).thenReturn(List.of(role));
        assertTrue(service.getKafkaDatasource(7).isEmpty());
        assertTrue(service.getKafkaDatasource(7).isEmpty());
        assertEquals("broker-1:9092", service.getKafkaDatasource(7).orElseThrow().getBootstrapServers());
    }
}
