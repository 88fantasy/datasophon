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

package com.datasophon.api.master.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datasophon.api.observability.OtelDorisReaderFactory;
import com.datasophon.api.service.ClusterInfoService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.ClusterServiceRoleGroupConfigService;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.service.ClusterVariableService;
import com.datasophon.api.service.cluster.K8sClusterConfigService;
import com.datasophon.api.service.cluster.K8sClusterNamespaceService;
import com.datasophon.api.service.host.ClusterHostService;
import com.datasophon.api.service.instance.K8sServiceInstanceService;
import com.datasophon.api.service.instance.K8sServiceInstanceValuesService;
import com.datasophon.api.service.k8s.K8sService;
import com.datasophon.common.utils.Result;
import com.datasophon.dao.entity.ClusterInfoEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.DsUpgradeAttemptEntity;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.dao.enums.ClusterArchType;
import com.datasophon.dao.enums.ManageMode;
import com.datasophon.dao.mapper.DsUpgradeAttemptMapper;
import com.datasophon.dao.mapper.ServiceUpgradeAttemptMapper;

import org.apache.ibatis.builder.MapperBuilderAssistant;

import java.util.List;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;

class ClusterDeleteServiceTest {

    @BeforeAll
    static void initAttemptTables() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "s7-cluster-delete");
        TableInfoHelper.initTableInfo(assistant, ServiceUpgradeAttemptEntity.class);
        TableInfoHelper.initTableInfo(assistant, DsUpgradeAttemptEntity.class);
    }

    @Test
    void deletingImportedClusterRemovesCredentialsAndClosesReaderPool() {
        ClusterInfoService clusterInfoService = mock(ClusterInfoService.class);
        K8sClusterConfigService configService = mock(K8sClusterConfigService.class);
        K8sServiceInstanceService instanceService = mock(K8sServiceInstanceService.class);
        K8sServiceInstanceValuesService valuesService = mock(K8sServiceInstanceValuesService.class);
        K8sClusterNamespaceService namespaceService = mock(K8sClusterNamespaceService.class);
        ClusterVariableService variableService = mock(ClusterVariableService.class);
        OtelDorisReaderFactory readerFactory = mock(OtelDorisReaderFactory.class);
        ClusterInfoEntity cluster = new ClusterInfoEntity();
        cluster.setId(7);
        cluster.setArchType(ClusterArchType.k8s);
        cluster.setManageMode(ManageMode.IMPORTED);
        when(clusterInfoService.getById(7)).thenReturn(cluster);
        ClusterDeleteService service = new ClusterDeleteService(
                clusterInfoService,
                mock(ClusterServiceRoleInstanceService.class),
                mock(ClusterServiceRoleGroupConfigService.class),
                mock(ClusterServiceInstanceService.class),
                mock(ClusterHostService.class),
                configService,
                instanceService,
                valuesService,
                namespaceService,
                mock(K8sService.class),
                variableService,
                readerFactory);

        service.deleteCluster(7);

        verify(instanceService).removeByClusterId(7);
        verify(valuesService).removeByClusterId(7);
        verify(namespaceService).removeByClusterId(7);
        verify(configService).removeByClusterId(7);
        verify(variableService).removeByClusterId(7);
        verify(readerFactory).invalidate(7);
        verify(clusterInfoService).removeById(7);
    }

    @Test
    void physicalDeleteKeepsTheClusterWhenAnInstanceDeleteFailsAndOrdersById() {
        ClusterInfoService clusterInfoService = mock(ClusterInfoService.class);
        ClusterServiceInstanceService instances = mock(ClusterServiceInstanceService.class);
        ClusterServiceRoleInstanceService roles = mock(ClusterServiceRoleInstanceService.class);
        ClusterHostService hosts = mock(ClusterHostService.class);
        ClusterVariableService variables = mock(ClusterVariableService.class);
        OtelDorisReaderFactory readerFactory = mock(OtelDorisReaderFactory.class);
        ServiceUpgradeAttemptMapper attempts = mock(ServiceUpgradeAttemptMapper.class);
        DsUpgradeAttemptMapper legacy = mock(DsUpgradeAttemptMapper.class);
        ClusterInfoEntity cluster = physical(4);
        when(clusterInfoService.getById(4)).thenReturn(cluster);
        when(roles.getServiceRoleInstanceListByClusterId(4)).thenReturn(List.of());
        ClusterServiceInstanceEntity later = instance(20, "ZOOKEEPER");
        ClusterServiceInstanceEntity earlier = instance(7, "HDFS");
        when(instances.listAll(4)).thenReturn(List.of(later, earlier));
        when(instances.delServiceInstance(7)).thenReturn(Result.success());
        when(instances.delServiceInstance(20)).thenReturn(Result.error("role still running"));
        ClusterDeleteService service = new ClusterDeleteService(
                clusterInfoService, roles, mock(ClusterServiceRoleGroupConfigService.class), instances, hosts,
                mock(K8sClusterConfigService.class), mock(K8sServiceInstanceService.class),
                mock(K8sServiceInstanceValuesService.class), mock(K8sClusterNamespaceService.class),
                mock(K8sService.class), variables, readerFactory, null, attempts, legacy);

        service.deleteCluster(4);

        InOrder order = inOrder(instances);
        order.verify(instances).delServiceInstance(7);
        order.verify(instances).delServiceInstance(20);
        verify(hosts, never()).removeHostByClusterId(4);
        verify(clusterInfoService, never()).removeById(4);
        verify(variables, never()).removeByClusterId(4);
        verify(readerFactory, never()).invalidate(4);
        verify(attempts, never()).delete(any());
        verify(legacy, never()).delete(any());
    }

    @Test
    void physicalDeletePurgesOnlyTerminalAttemptsAfterEveryInstanceIsGone() {
        ClusterInfoService clusterInfoService = mock(ClusterInfoService.class);
        ClusterServiceInstanceService instances = mock(ClusterServiceInstanceService.class);
        ClusterServiceRoleInstanceService roles = mock(ClusterServiceRoleInstanceService.class);
        ClusterHostService hosts = mock(ClusterHostService.class);
        ServiceUpgradeAttemptMapper attempts = mock(ServiceUpgradeAttemptMapper.class);
        DsUpgradeAttemptMapper legacy = mock(DsUpgradeAttemptMapper.class);
        when(clusterInfoService.getById(4)).thenReturn(physical(4));
        when(roles.getServiceRoleInstanceListByClusterId(4)).thenReturn(List.of());
        when(instances.listAll(4)).thenReturn(List.of(instance(7, "HDFS")));
        when(instances.delServiceInstance(7)).thenReturn(Result.success());
        ClusterDeleteService service = new ClusterDeleteService(
                clusterInfoService, roles, mock(ClusterServiceRoleGroupConfigService.class), instances, hosts,
                mock(K8sClusterConfigService.class), mock(K8sServiceInstanceService.class),
                mock(K8sServiceInstanceValuesService.class), mock(K8sClusterNamespaceService.class),
                mock(K8sService.class), mock(ClusterVariableService.class), mock(OtelDorisReaderFactory.class),
                null, attempts, legacy);

        service.deleteCluster(4);

        assertTerminalClusterDelete(attempts, 4);
        assertTerminalClusterDelete(legacy, 4);
        verify(hosts).removeHostByClusterId(4);
        verify(clusterInfoService).removeById(4);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void assertTerminalClusterDelete(Object mapper, int clusterId) {
        ArgumentCaptor captor = ArgumentCaptor.forClass(Wrapper.class);
        if (mapper instanceof ServiceUpgradeAttemptMapper attempts) {
            verify(attempts).delete((Wrapper) captor.capture());
        } else {
            verify((DsUpgradeAttemptMapper) mapper).delete((Wrapper) captor.capture());
        }
        Wrapper wrapper = (Wrapper) captor.getValue();
        String sql = wrapper.getSqlSegment().toLowerCase();
        assertThat(sql).contains("cluster_id").contains("is null");
        assertThat(sql).doesNotContain("is not null");
        assertThat(((AbstractWrapper<?, ?, ?>) wrapper).getParamNameValuePairs()).containsValue(clusterId);
    }

    private static ClusterInfoEntity physical(int id) {
        ClusterInfoEntity cluster = new ClusterInfoEntity();
        cluster.setId(id);
        cluster.setArchType(ClusterArchType.physical);
        return cluster;
    }

    private static ClusterServiceInstanceEntity instance(int id, String name) {
        ClusterServiceInstanceEntity instance = new ClusterServiceInstanceEntity();
        instance.setId(id);
        instance.setServiceName(name);
        instance.setClusterId(4);
        return instance;
    }
}
