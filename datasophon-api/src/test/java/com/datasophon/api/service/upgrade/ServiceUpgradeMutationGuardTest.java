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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.master.service.ClusterDeleteService;
import com.datasophon.api.service.ClusterInfoService;
import com.datasophon.api.service.ClusterServiceInstanceRoleGroupService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.ClusterServiceRoleGroupConfigService;
import com.datasophon.api.service.ClusterServiceRoleInstanceWebuisService;
import com.datasophon.api.service.FrameInfoService;
import com.datasophon.api.service.FrameServiceRoleService;
import com.datasophon.api.service.FrameServiceService;
import com.datasophon.api.service.cmd.ClusterServiceCommandService;
import com.datasophon.api.service.impl.ClusterInfoServiceImpl;
import com.datasophon.api.service.impl.ClusterServiceInstanceRoleGroupServiceImpl;
import com.datasophon.api.service.impl.ClusterServiceInstanceServiceImpl;
import com.datasophon.api.service.impl.ClusterServiceRoleInstanceServiceImpl;
import com.datasophon.api.service.impl.FrameServiceServiceImpl;
import com.datasophon.api.service.impl.ServiceInstallServiceImpl;
import com.datasophon.api.service.upgrade.impl.ServiceUpgradeMutationGuardImpl;
import com.datasophon.common.model.ServiceRoleHostMapping;
import com.datasophon.dao.entity.ClusterInfoEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceRoleGroup;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.dao.enums.ClusterArchType;
import com.datasophon.dao.enums.ClusterState;
import com.datasophon.dao.enums.ServiceState;
import com.datasophon.dao.mapper.ClusterInfoMapper;
import com.datasophon.dao.mapper.ClusterServiceInstanceMapper;
import com.datasophon.dao.mapper.ClusterServiceRoleInstanceMapper;
import com.datasophon.dao.mapper.DsUpgradeAttemptMapper;
import com.datasophon.dao.mapper.ServiceUpgradeAttemptMapper;

import org.apache.ibatis.builder.MapperBuilderAssistant;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;

/**
 * Verifies SP-13 full-path mutation guards apply uniformly to non-DS physical services
 * (e.g. {@code ZOOKEEPER}, {@code KAFKA}) during an active upgrade attempt.
 */
class ServiceUpgradeMutationGuardTest {

    private static final int CLUSTER_ID = 10;
    private static final int INSTANCE_ID = 77;
    private static final int FRAME_SERVICE_ID = 99;

    private final ClusterServiceInstanceMapper instances = mock(ClusterServiceInstanceMapper.class);
    private final ServiceUpgradeAttemptMapper serviceAttempts = mock(ServiceUpgradeAttemptMapper.class);
    private final ServiceUpgradeMutationGuard guard = new ServiceUpgradeMutationGuardImpl(instances, serviceAttempts);
    private final ClusterServiceInstanceEntity zookeeper = new ClusterServiceInstanceEntity();

    @BeforeAll
    static void initTableInfo() {
        var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "srv-guard");
        TableInfoHelper.initTableInfo(assistant, ServiceUpgradeAttemptEntity.class);
        TableInfoHelper.initTableInfo(assistant, ClusterServiceInstanceRoleGroup.class);
        TableInfoHelper.initTableInfo(assistant, ClusterServiceRoleInstanceEntity.class);
    }

    @BeforeEach
    void setup() {
        zookeeper.setId(INSTANCE_ID);
        zookeeper.setClusterId(CLUSTER_ID);
        zookeeper.setServiceName("ZOOKEEPER");
        zookeeper.setServiceState(ServiceState.RUNNING);
        when(instances.selectByIdForUpdate(INSTANCE_ID)).thenReturn(zookeeper);

        ServiceUpgradeAttemptEntity active = new ServiceUpgradeAttemptEntity();
        active.setServiceInstanceId(INSTANCE_ID);
        active.setClusterId(CLUSTER_ID);
        active.setServiceName("ZOOKEEPER");
        active.setUpgradeMode("STATELESS_DIRECT");
        active.setPhase("PREPARING_NODES");
        when(serviceAttempts.selectOne(any())).thenReturn(active);
    }

    @Test
    void blocksNonDsInstanceRoleAndRoleGroupMutationsDuringActiveUpgrade() {
        ClusterServiceInstanceServiceImpl instanceService = new ClusterServiceInstanceServiceImpl();
        ClusterServiceRoleInstanceMapper roles = mock(ClusterServiceRoleInstanceMapper.class);
        ClusterServiceInstanceRoleGroupService roleGroups = mock(ClusterServiceInstanceRoleGroupService.class);
        ReflectionTestUtils.setField(instanceService, "serviceUpgradeMutationGuard", guard);
        ReflectionTestUtils.setField(instanceService, "roleInstanceMapper", roles);
        ReflectionTestUtils.setField(instanceService, "roleGroupService", roleGroups);

        assertThatThrownBy(() -> instanceService.delServiceInstance(INSTANCE_ID))
                .isInstanceOf(BusinessException.class).hasMessageContaining("拒绝删除服务实例");
        verifyNoInteractions(roles, roleGroups);

        ClusterServiceRoleInstanceServiceImpl roleService = new ClusterServiceRoleInstanceServiceImpl(
                null, null, null, null, null, null, roles, instances, null, null,
                mock(ClusterServiceRoleInstanceWebuisService.class), guard);
        ClusterServiceRoleInstanceEntity role = new ClusterServiceRoleInstanceEntity();
        role.setId(501);
        role.setServiceId(INSTANCE_ID);
        when(roles.selectBatchIds(any())).thenReturn(List.of(role));
        var spyRoleService = spy(roleService);
        doReturn(List.of(role)).when(spyRoleService).listByIds(List.of("501"));

        assertThatThrownBy(() -> spyRoleService.deleteServiceRole(List.of("501")))
                .isInstanceOf(BusinessException.class).hasMessageContaining("拒绝删除服务角色");

        ClusterServiceInstanceRoleGroupServiceImpl groupService = spy(new ClusterServiceInstanceRoleGroupServiceImpl());
        ReflectionTestUtils.setField(groupService, "upgradeMutationGuard", guard);
        ReflectionTestUtils.setField(groupService, "roleInstanceMapper", roles);
        ReflectionTestUtils.setField(groupService, "roleGroupConfigService", mock(ClusterServiceRoleGroupConfigService.class));
        assertThatThrownBy(() -> groupService.saveRoleGroup(INSTANCE_ID, 1, "new-group"))
                .isInstanceOf(BusinessException.class).hasMessageContaining("拒绝新建角色组");
    }

    @Test
    void blocksNonDsConfigAndHostMappingMutationsAndFrameServiceDeletionDuringActiveUpgrade() {
        ClusterInfoEntity cluster = new ClusterInfoEntity();
        cluster.setId(CLUSTER_ID);
        cluster.setClusterCode("zk-cluster");
        cluster.setClusterFrame("DDH");
        ClusterInfoService clusters = mock(ClusterInfoService.class);
        when(clusters.getById(CLUSTER_ID)).thenReturn(cluster);
        ClusterServiceInstanceService clusterInstances = mock(ClusterServiceInstanceService.class);
        when(clusterInstances.getServiceInstanceByClusterIdAndServiceName(CLUSTER_ID, "ZOOKEEPER"))
                .thenReturn(zookeeper);
        FrameServiceRoleService frameRoles = mock(FrameServiceRoleService.class);
        when(frameRoles.getServiceName("DDH", "ZkServer")).thenReturn("ZOOKEEPER");

        ServiceInstallServiceImpl installService = new ServiceInstallServiceImpl(
                clusters, mock(FrameInfoService.class), mock(FrameServiceService.class), frameRoles,
                mock(ClusterServiceCommandService.class), clusterInstances, null, null, null, null, guard);

        ServiceRoleHostMapping mapping = new ServiceRoleHostMapping();
        mapping.setServiceRole("ZkServer");
        mapping.setHosts(List.of("host-1"));

        assertThatThrownBy(() -> installService.saveServiceRoleHostMapping(CLUSTER_ID, List.of(mapping)))
                .isInstanceOf(BusinessException.class).hasMessageContaining("ZOOKEEPER");
        assertThatThrownBy(() -> installService.saveServiceConfig(CLUSTER_ID, "ZOOKEEPER", List.of(), -1))
                .isInstanceOf(BusinessException.class).hasMessageContaining("ZOOKEEPER");

        FrameServiceServiceImpl frameServiceImpl = new FrameServiceServiceImpl();
        DsUpgradeAttemptMapper legacyDsMapper = mock(DsUpgradeAttemptMapper.class);
        ReflectionTestUtils.setField(frameServiceImpl, "upgradeAttemptMapper", legacyDsMapper);
        ReflectionTestUtils.setField(frameServiceImpl, "serviceUpgradeAttemptMapper", serviceAttempts);
        ServiceUpgradeAttemptEntity ref = new ServiceUpgradeAttemptEntity();
        ref.setId(1L);
        when(serviceAttempts.selectList(any())).thenReturn(List.of(ref));

        assertThat(frameServiceImpl.isReferencedByActiveUpgrade(FRAME_SERVICE_ID)).isTrue();
        verify(legacyDsMapper, never()).selectList(any());
    }

    @Test
    void deleteClusterRejectsOpenUpgradeAttemptsBeforeMarkingDeleting() {
        for (String phase : List.of("ROLLBACK_WAIT_BACKUP_RESTORE", "STOPPED_OPERATOR", "INDETERMINATE")) {
            assertOpenAttemptBlocksClusterDelete(phase);
        }
    }

    private static void assertOpenAttemptBlocksClusterDelete(String phase) {
        ClusterInfoMapper clusters = mock(ClusterInfoMapper.class);
        ClusterServiceInstanceService serviceInstances = mock(ClusterServiceInstanceService.class);
        ClusterServiceInstanceMapper instanceRows = mock(ClusterServiceInstanceMapper.class);
        ServiceUpgradeAttemptMapper attempts = mock(ServiceUpgradeAttemptMapper.class);
        ClusterDeleteService deleteService = mock(ClusterDeleteService.class);
        ClusterInfoServiceImpl service = new ClusterInfoServiceImpl();
        ReflectionTestUtils.setField(service, "baseMapper", clusters);
        ReflectionTestUtils.setField(service, "clusterServiceInstanceService", serviceInstances);
        ReflectionTestUtils.setField(service, "serviceUpgradeMutationGuard",
                new ServiceUpgradeMutationGuardImpl(instanceRows, attempts));
        ReflectionTestUtils.setField(service, "clusterDeleteService", deleteService);

        ClusterInfoEntity cluster = new ClusterInfoEntity();
        cluster.setId(1);
        cluster.setClusterName("stopped-cluster");
        cluster.setArchType(ClusterArchType.physical);
        cluster.setClusterState(ClusterState.STOP);
        when(clusters.selectByIdForUpdate(1)).thenReturn(cluster);

        ClusterServiceInstanceEntity earlier = instance(7);
        ClusterServiceInstanceEntity later = instance(20);
        when(serviceInstances.listAll(1)).thenReturn(List.of(later, earlier));
        when(serviceInstances.hasRunningRoleInstance(any())).thenReturn(false);
        when(instanceRows.selectByIdForUpdate(7)).thenReturn(earlier);
        when(instanceRows.selectByIdForUpdate(20)).thenReturn(later);
        AtomicInteger reads = new AtomicInteger();
        when(attempts.selectOne(any())).thenAnswer(invocation -> {
            if (reads.incrementAndGet() == 1) {
                return null;
            }
            ServiceUpgradeAttemptEntity active = new ServiceUpgradeAttemptEntity();
            active.setServiceName("KAFKA");
            active.setPhase(phase);
            return active;
        });

        TransactionSynchronizationManager.initSynchronization();
        try {
            assertThatThrownBy(() -> service.deleteCluster(1))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining(phase)
                    .hasMessageContaining("删除集群");
            assertThat(cluster.getClusterState()).isEqualTo(ClusterState.STOP);
            assertThat(TransactionSynchronizationManager.getSynchronizations()).isEmpty();
            verify(deleteService, never()).deleteCluster(any());
            verify(clusters, never()).updateById(any(ClusterInfoEntity.class));
            InOrder order = inOrder(clusters, instanceRows);
            order.verify(clusters).selectByIdForUpdate(1);
            order.verify(instanceRows).selectByIdForUpdate(7);
            order.verify(instanceRows).selectByIdForUpdate(20);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    private static ClusterServiceInstanceEntity instance(int id) {
        ClusterServiceInstanceEntity instance = new ClusterServiceInstanceEntity();
        instance.setId(id);
        instance.setClusterId(1);
        instance.setServiceName("KAFKA");
        return instance;
    }
}
