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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.service.ClusterAlertHistoryService;
import com.datasophon.api.service.ClusterInfoService;
import com.datasophon.api.service.ClusterServiceInstanceRoleGroupService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.ClusterServiceRoleGroupConfigService;
import com.datasophon.api.service.ClusterServiceRoleInstanceWebuisService;
import com.datasophon.api.service.FrameInfoService;
import com.datasophon.api.service.FrameServiceRoleService;
import com.datasophon.api.service.FrameServiceService;
import com.datasophon.api.service.upgrade.ServiceUpgradeMutationGuard;
import com.datasophon.api.service.upgrade.impl.ServiceUpgradeMutationGuardImpl;
import com.datasophon.common.Constants;
import com.datasophon.common.cache.CacheUtils;
import com.datasophon.common.model.ServiceRoleHostMapping;
import com.datasophon.dao.entity.ClusterInfoEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceRoleGroup;
import com.datasophon.dao.entity.ClusterServiceRoleGroupConfig;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.entity.FrameInfoEntity;
import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.dao.enums.NeedRestart;
import com.datasophon.dao.enums.ServiceRoleState;
import com.datasophon.dao.enums.ServiceState;
import com.datasophon.dao.mapper.ClusterServiceInstanceMapper;
import com.datasophon.dao.mapper.ClusterServiceRoleInstanceMapper;
import com.datasophon.dao.mapper.ServiceUpgradeAttemptMapper;

import org.apache.ibatis.builder.MapperBuilderAssistant;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;

class DsUpgradeMutationGuardTest {

    private static final int INSTANCE_ID = 29;
    private static final int CLUSTER_ID = 1;
    private static final String CLUSTER_CODE = "ds-mutation-guard-test-cluster";

    private final ClusterServiceInstanceMapper instances = mock(ClusterServiceInstanceMapper.class);
    private final ServiceUpgradeAttemptMapper attempts = mock(ServiceUpgradeAttemptMapper.class);
    private final ServiceUpgradeMutationGuard guard = new ServiceUpgradeMutationGuardImpl(instances, attempts);
    private final ClusterServiceInstanceEntity ds = new ClusterServiceInstanceEntity();

    @BeforeAll
    static void initializeMyBatisMappings() {
        var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "guard");
        TableInfoHelper.initTableInfo(assistant, ServiceUpgradeAttemptEntity.class);
        TableInfoHelper.initTableInfo(assistant, ClusterServiceInstanceRoleGroup.class);
        TableInfoHelper.initTableInfo(assistant, ClusterServiceRoleInstanceEntity.class);
    }

    @BeforeEach
    void setUp() {
        ds.setId(INSTANCE_ID);
        ds.setClusterId(CLUSTER_ID);
        ds.setServiceName("DS");
        ds.setServiceState(ServiceState.RUNNING);
        when(instances.selectByIdForUpdate(INSTANCE_ID)).thenReturn(ds);
    }

    @Test
    void blocksInstanceDeletionBeforeRemovingRolesOrGroups() {
        activeUpgrade();
        ClusterServiceInstanceServiceImpl subject = new ClusterServiceInstanceServiceImpl();
        ClusterServiceRoleInstanceMapper roles = mock(ClusterServiceRoleInstanceMapper.class);
        ClusterServiceInstanceRoleGroupService groups = mock(ClusterServiceInstanceRoleGroupService.class);
        ReflectionTestUtils.setField(subject, "serviceUpgradeMutationGuard", guard);
        ReflectionTestUtils.setField(subject, "roleInstanceMapper", roles);
        ReflectionTestUtils.setField(subject, "roleGroupService", groups);

        assertThatThrownBy(() -> subject.delServiceInstance(INSTANCE_ID))
                .isInstanceOf(BusinessException.class).hasMessageContaining("拒绝删除服务实例");

        verifyNoInteractions(roles, groups);
    }

    @Test
    void roleDeletionIsBlockedDuringAttemptAndWorksAfterItCloses() {
        ServiceUpgradeAttemptEntity active = activeUpgrade();
        ClusterAlertHistoryService alerts = mock(ClusterAlertHistoryService.class);
        ClusterServiceRoleInstanceWebuisService webuis = mock(ClusterServiceRoleInstanceWebuisService.class);
        ClusterServiceRoleInstanceMapper roles = mock(ClusterServiceRoleInstanceMapper.class);
        ClusterServiceRoleInstanceServiceImpl subject = spy(new ClusterServiceRoleInstanceServiceImpl(
                null, null, null, null, null, null, roles, instances, null, alerts, webuis, guard));
        List<String> selectedIds = List.of("51");
        doReturn(List.of(role())).when(subject).listByIds(selectedIds);
        when(roles.selectList(any())).thenReturn(List.of(role()));
        doReturn(true).when(subject).removeByIds(List.of(51));

        assertThatThrownBy(() -> subject.deleteServiceRole(selectedIds))
                .isInstanceOf(BusinessException.class).hasMessageContaining("拒绝删除服务角色");
        verifyNoInteractions(alerts, webuis);
        verifyNoInteractions(roles);
        verify(subject, never()).removeByIds(anyList());

        assertThat(active.getPhase()).isEqualTo("PREPARED");
        when(attempts.selectOne(any())).thenReturn(null);
        assertThat(subject.deleteServiceRole(selectedIds).isSuccess()).isTrue();
        verify(subject).removeByIds(List.of(51));
    }

    @Test
    void roleGroupCreationRenameDeleteAndBindDoNotWriteDuringAttempt() {
        activeUpgrade();
        var subject = spy(new ClusterServiceInstanceRoleGroupServiceImpl());
        ClusterServiceRoleInstanceMapper roles = mock(ClusterServiceRoleInstanceMapper.class);
        ClusterServiceRoleGroupConfigService configs = mock(ClusterServiceRoleGroupConfigService.class);
        ReflectionTestUtils.setField(subject, "upgradeMutationGuard", guard);
        ReflectionTestUtils.setField(subject, "roleInstanceMapper", roles);
        ReflectionTestUtils.setField(subject, "roleGroupConfigService", configs);
        ClusterServiceInstanceRoleGroup group = new ClusterServiceInstanceRoleGroup();
        group.setServiceInstanceId(INSTANCE_ID);
        group.setRoleGroupName("original");
        doReturn(group).when(subject).getById(41);
        ClusterServiceRoleInstanceEntity role = role();
        when(roles.selectById("51")).thenReturn(role);

        assertThatThrownBy(() -> subject.saveRoleGroup(INSTANCE_ID, 41, "new"))
                .isInstanceOf(BusinessException.class).hasMessageContaining("拒绝新建角色组");
        assertThatThrownBy(() -> subject.rename(41, "changed"))
                .isInstanceOf(BusinessException.class).hasMessageContaining("拒绝重命名角色组");
        assertThatThrownBy(() -> subject.deleteRoleGroup(41))
                .isInstanceOf(BusinessException.class).hasMessageContaining("拒绝删除角色组");
        assertThatThrownBy(() -> subject.bind("51", 41))
                .isInstanceOf(BusinessException.class).hasMessageContaining("拒绝绑定角色组");

        assertThat(group.getRoleGroupName()).isEqualTo("original");
        assertThat(role.getRoleGroupId()).isEqualTo(40);
        verify(roles, never()).updateById(anyList());
        verifyNoInteractions(configs);
    }

    @Test
    void roleGroupDeletionRefusesReferenceCommittedBeforeItObtainsInstanceLock() {
        var subject = spy(new ClusterServiceInstanceRoleGroupServiceImpl());
        ClusterServiceRoleInstanceMapper roles = mock(ClusterServiceRoleInstanceMapper.class);
        ClusterServiceRoleGroupConfigService configs = mock(ClusterServiceRoleGroupConfigService.class);
        ReflectionTestUtils.setField(subject, "upgradeMutationGuard", guard);
        ReflectionTestUtils.setField(subject, "roleInstanceMapper", roles);
        ReflectionTestUtils.setField(subject, "roleGroupConfigService", configs);
        ClusterServiceInstanceRoleGroup group = new ClusterServiceInstanceRoleGroup();
        group.setServiceInstanceId(INSTANCE_ID);
        group.setId(41);
        group.setRoleGroupType("custom");
        doReturn(group).when(subject).getById(41);
        doReturn(group).when(subject).getOne(any());
        when(roles.selectList(any())).thenAnswer(invocation -> {
            com.baomidou.mybatisplus.core.conditions.Wrapper<?> query = invocation.getArgument(0);
            assertThat(query.getSqlSegment()).contains("role_group_id =").endsWith("FOR UPDATE");
            ClusterServiceRoleInstanceEntity role = role();
            role.setRoleGroupId(group.getId());
            return List.of(role);
        });

        assertThat(subject.deleteRoleGroup(group.getId()).isSuccess()).isFalse();

        var order = inOrder(subject, instances, roles);
        order.verify(subject).getById(41);
        order.verify(instances).selectByIdForUpdate(INSTANCE_ID);
        order.verify(roles).selectList(any());
        verify(subject, never()).removeById(41);
        verifyNoInteractions(configs);
    }

    @Test
    void roleGroupBindingUsesCurrentRoleAndConfigAfterTakingInstanceLock() {
        var subject = spy(new ClusterServiceInstanceRoleGroupServiceImpl());
        ClusterServiceRoleInstanceMapper roles = mock(ClusterServiceRoleInstanceMapper.class);
        ClusterServiceRoleGroupConfigService configs = mock(ClusterServiceRoleGroupConfigService.class);
        ReflectionTestUtils.setField(subject, "upgradeMutationGuard", guard);
        ReflectionTestUtils.setField(subject, "roleInstanceMapper", roles);
        ReflectionTestUtils.setField(subject, "roleGroupConfigService", configs);
        ClusterServiceInstanceRoleGroup group = new ClusterServiceInstanceRoleGroup();
        group.setServiceInstanceId(INSTANCE_ID);
        group.setId(41);
        doReturn(group).when(subject).getById(41);
        doReturn(group).when(subject).getOne(any());
        ClusterServiceRoleInstanceEntity original = role();
        ClusterServiceRoleInstanceEntity current = role();
        current.setHostname("worker42");
        current.setRoleGroupId(42);
        when(roles.selectById("51")).thenReturn(original);
        when(roles.selectOne(any())).thenReturn(current);
        when(roles.selectList(any())).thenReturn(List.of(current));
        when(configs.getOne(any())).thenAnswer(invocation -> {
            com.baomidou.mybatisplus.core.conditions.AbstractWrapper<?, ?, ?> query = invocation.getArgument(0);
            assertThat(query.getSqlSegment()).endsWith("LIMIT 1 FOR UPDATE");
            ClusterServiceRoleGroupConfig config = new ClusterServiceRoleGroupConfig();
            config.setConfigJsonMd5(String.valueOf(query.getParamNameValuePairs().values().iterator().next()));
            return config;
        });

        assertThat(subject.bind("51", 41).isSuccess()).isTrue();

        var order = inOrder(roles, instances, configs);
        order.verify(roles).selectById("51");
        order.verify(instances).selectByIdForUpdate(INSTANCE_ID);
        order.verify(roles).selectOne(any());
        order.verify(configs, org.mockito.Mockito.times(2)).getOne(any());
        order.verify(roles).updateById(List.of(current));
        assertThat(original.getRoleGroupId()).isEqualTo(40);
        assertThat(current.getRoleGroupId()).isEqualTo(41);
        assertThat(current.getNeedRestart()).isEqualTo(NeedRestart.YES);
    }

    @Test
    void publicConfigurationAndWholeHostMappingBatchAreBlockedBeforeAnyMutation() {
        activeUpgrade();
        ServiceInstallServiceImpl service = installService();
        String mappingKey = CLUSTER_CODE + Constants.UNDERLINE + Constants.SERVICE_ROLE_HOST_MAPPING;
        CacheUtils.removeKey(mappingKey);
        List<ServiceRoleHostMapping> batch = List.of(mapping("OtherRole"), mapping("DsGuardRole"));

        assertThatThrownBy(() -> service.saveServiceRoleHostMapping(CLUSTER_ID, batch))
                .isInstanceOf(BusinessException.class).hasMessageContaining("拒绝更改主机映射");
        assertThatThrownBy(() -> service.saveServiceConfig(CLUSTER_ID, "DS", List.of(), -1))
                .isInstanceOf(BusinessException.class).hasMessageContaining("拒绝修改配置");

        assertThat(CacheUtils.get(mappingKey)).isNull();
    }

    @Test
    void onlyMatchingUnboundDeploymentMayWriteDuringPreparedPhase() {
        ServiceUpgradeAttemptEntity active = activeUpgrade();
        ServiceInstallServiceImpl service = installService();
        String key = CLUSTER_CODE + Constants.UNDERLINE + Constants.SERVICE_ROLE_HOST_MAPPING;
        CacheUtils.removeKey(key);
        List<ServiceRoleHostMapping> batch = List.of(mapping("DsGuardRole"));
        FrameServiceEntity mismatched = new FrameServiceEntity();
        mismatched.setId(99);
        mismatched.setServiceName("DS");
        mismatched.setServiceVersion("3.4.4");
        mismatched.setFrameCode("physical");
        mismatched.setServiceJsonMd5("other");
        FrameServiceEntity pinned = new FrameServiceEntity();
        pinned.setId(21);
        pinned.setServiceName("DS");
        pinned.setServiceVersion("3.4.3");
        pinned.setFrameCode("physical");
        pinned.setServiceJsonMd5("pinned");
        try {
            assertThatThrownBy(() -> service.saveDeploymentRoleHostMapping(CLUSTER_ID, batch, Map.of("DS", mismatched)))
                    .isInstanceOf(BusinessException.class);
            active.setTargetDdlMd5("different");
            assertThatThrownBy(() -> service.saveDeploymentRoleHostMapping(CLUSTER_ID, batch, Map.of("DS", pinned)))
                    .isInstanceOf(BusinessException.class).hasMessageContaining("拒绝更改部署主机映射");
            assertThat(CacheUtils.get(key)).isNull();

            active.setTargetDdlMd5("pinned");
            service.saveDeploymentRoleHostMapping(CLUSTER_ID, batch, Map.of("DS", pinned));
            assertThat(CacheUtils.get(key)).isEqualTo(Map.of("DsGuardRole", List.of()));

            active.setCommandId("bound-command");
            assertThatThrownBy(() -> service.saveDeploymentRoleHostMapping(CLUSTER_ID, batch, Map.of("DS", pinned)))
                    .isInstanceOf(BusinessException.class).hasMessageContaining("拒绝更改部署主机映射");
        } finally {
            CacheUtils.removeKey(key);
        }
    }

    @Test
    void queriesActiveAttemptWithCurrentReadAfterLockingInstance() {
        when(attempts.selectOne(any())).thenAnswer(invocation -> {
            com.baomidou.mybatisplus.core.conditions.Wrapper<?> query = invocation.getArgument(0);
            assertThat(query.getSqlSegment()).contains("active_service_instance_id =").endsWith("FOR UPDATE");
            return null;
        });

        assertThat(guard.lockMutableInstance(INSTANCE_ID, "修改配置")).isSameAs(ds);

        var order = inOrder(instances, attempts);
        order.verify(instances).selectByIdForUpdate(INSTANCE_ID);
        order.verify(attempts).selectOne(any());
    }

    private ServiceUpgradeAttemptEntity activeUpgrade() {
        ServiceUpgradeAttemptEntity active = new ServiceUpgradeAttemptEntity();
        active.setServiceInstanceId(INSTANCE_ID);
        active.setClusterId(CLUSTER_ID);
        active.setServiceName("DS");
        active.setUpgradeMode("STATEFUL_FULL_STOP");
        active.setOperationKind("UPGRADE");
        active.setPhase("PREPARED");
        active.setTargetFrameServiceId(21);
        active.setTargetProgramVersion("3.4.3");
        active.setTargetDdlMd5("pinned");
        when(attempts.selectOne(any())).thenReturn(active);
        return active;
    }

    private ClusterServiceRoleInstanceEntity role() {
        ClusterServiceRoleInstanceEntity role = new ClusterServiceRoleInstanceEntity();
        role.setId(51);
        role.setRoleGroupId(40);
        role.setServiceId(INSTANCE_ID);
        role.setServiceRoleState(ServiceRoleState.STOP);
        return role;
    }

    private ServiceRoleHostMapping mapping(String role) {
        ServiceRoleHostMapping mapping = new ServiceRoleHostMapping();
        mapping.setServiceRole(role);
        mapping.setHosts(List.of());
        return mapping;
    }

    private ServiceInstallServiceImpl installService() {
        ClusterInfoEntity cluster = new ClusterInfoEntity();
        cluster.setId(CLUSTER_ID);
        cluster.setClusterCode(CLUSTER_CODE);
        cluster.setClusterFrame("physical");
        ClusterInfoService clusters = mock(ClusterInfoService.class);
        when(clusters.getById(CLUSTER_ID)).thenReturn(cluster);
        ClusterServiceInstanceService clusterInstances = mock(ClusterServiceInstanceService.class);
        when(clusterInstances.getServiceInstanceByClusterIdAndServiceName(CLUSTER_ID, "DS")).thenReturn(ds);
        FrameServiceRoleService roleDefinitions = mock(FrameServiceRoleService.class);
        when(roleDefinitions.getServiceName("physical", "DsGuardRole")).thenReturn("DS");
        when(roleDefinitions.getServiceName("physical", "OtherRole")).thenReturn("OTHER");
        FrameInfoService frames = mock(FrameInfoService.class);
        FrameInfoEntity frame = new FrameInfoEntity();
        frame.setId(2);
        when(frames.getByFrameCode("physical")).thenReturn(frame);
        FrameServiceService definitions = mock(FrameServiceService.class);
        FrameServiceEntity target = new FrameServiceEntity();
        target.setId(21);
        target.setServiceName("DS");
        target.setServiceVersion("3.4.3");
        target.setFrameCode("physical");
        target.setServiceJsonMd5("pinned");
        when(definitions.getServiceByFrameIdAndServiceNameAndVersion(2, "DS", "3.4.3")).thenReturn(target);
        return new ServiceInstallServiceImpl(clusters, frames, definitions, roleDefinitions, null, clusterInstances,
                null, null, null, null, guard);
    }
}
