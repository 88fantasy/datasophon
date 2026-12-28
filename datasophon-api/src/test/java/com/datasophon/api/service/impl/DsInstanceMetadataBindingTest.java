package com.datasophon.api.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import com.datasophon.api.dto.log.ServiceRoleLogQueryDTO;
import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.load.GlobalVariables;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.ClusterInfoService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.FrameServiceRoleService;
import com.datasophon.api.service.frame.ServiceDefinitionResolver;
import com.datasophon.api.service.log.impl.PhysicalProductServiceImpl;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.dao.entity.ClusterInfoEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.dao.entity.FrameServiceRoleEntity;
import com.datasophon.dao.enums.RoleType;
import com.datasophon.dao.mapper.ClusterInfoMapper;
import com.datasophon.dao.mapper.ClusterServiceInstanceMapper;
import com.datasophon.dao.mapper.ClusterServiceRoleInstanceMapper;
import com.datasophon.dao.mapper.FrameServiceMapper;
import com.datasophon.dao.mapper.FrameServiceRoleMapper;

import org.apache.ibatis.builder.MapperBuilderAssistant;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class DsInstanceMetadataBindingTest {
    @Mock
    private ClusterInfoService clusters;
    @Mock
    private ClusterInfoMapper clusterMapper;
    @Mock
    private ClusterServiceInstanceService instances;
    @Mock
    private ClusterServiceInstanceMapper instanceMapper;
    @Mock
    private ClusterServiceRoleInstanceMapper roleInstances;
    @Mock
    private FrameServiceMapper services;
    @Mock
    private FrameServiceRoleMapper roles;
    @Mock
    private FrameServiceRoleService roleDefinitions;
    @Mock
    private ServiceDefinitionResolver serviceDefinitionResolver;
    @Mock
    private WorkerCallAdapter worker;
    @InjectMocks
    private PhysicalProductServiceImpl runtimeLogs;
    @InjectMocks
    private ClusterServiceRoleInstanceServiceImpl instanceLogs;
    @InjectMocks
    private FrameServiceRoleServiceImpl roleLists = new FrameServiceRoleServiceImpl() {
        @Override
        public Class<FrameServiceRoleEntity> getEntityClass() {
            return FrameServiceRoleEntity.class;
        }
    };

    @Test
    void dsRuntimeLogUsesTheInstalledRoleDefinitionWhenNewerMetadataExists() throws Exception {
        fixtures();
        ServiceRoleLogQueryDTO request = new ServiceRoleLogQueryDTO();
        request.setClusterId(5);
        request.setServiceName("DS");
        request.setServiceRoleName("MasterServer");
        request.setHost("old-master");
        try (MockedStatic<GlobalVariables> variables = mockStatic(GlobalVariables.class)) {
            variables.when(() -> GlobalVariables.getVariables(5)).thenReturn(Map.of());

            assertThat(runtimeLogs.getPhysicalServiceRoleRuntimeLog(request)).isEqualTo("old log");
        }
    }

    @Test
    void dsInstanceLogUsesItsServiceInstanceDefinition() throws Exception {
        fixtures();
        ReflectionTestUtils.setField(instanceLogs, "baseMapper", roleInstances);
        ClusterServiceRoleInstanceEntity role = new ClusterServiceRoleInstanceEntity();
        role.setId(77);
        role.setClusterId(5);
        role.setServiceId(29);
        role.setServiceName("DS");
        role.setServiceRoleName("MasterServer");
        role.setHostname("old-master");
        when(roleInstances.selectById(77)).thenReturn(role);
        try (MockedStatic<GlobalVariables> variables = mockStatic(GlobalVariables.class)) {
            variables.when(() -> GlobalVariables.getVariables(5)).thenReturn(Map.of());

            assertThat(instanceLogs.getLog(77).getData()).isEqualTo("old log");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void dsAlertRoleListUsesTheInstalledDefinition() {
        fixtures();
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "test"), FrameServiceRoleEntity.class);
        ReflectionTestUtils.setField(roleLists, "baseMapper", roles);
        FrameServiceEntity latest = new FrameServiceEntity().setId(104);
        when(services.getServiceByFrameCodeAndServiceName("datacluster-physical", "DS")).thenReturn(latest);
        when(services.selectById(4)).thenReturn(new FrameServiceEntity().setId(4));
        when(roles.selectList(any(Wrapper.class))).thenAnswer(invocation -> {
            AbstractWrapper<?, ?, ?> query = invocation.getArgument(0);
            query.getSqlSegment();
            boolean source = query.getParamNameValuePairs().containsValue(4);
            return List.of(new FrameServiceRoleEntity().setServiceRoleName(source ? "old-role" : "new-role"));
        });

        List<FrameServiceRoleEntity> result = (List<FrameServiceRoleEntity>) roleLists.getServiceRoleByServiceName(5, "DS").getData();

        assertThat(result).extracting(FrameServiceRoleEntity::getServiceRoleName).containsExactly("old-role");
    }

    @Test
    void roleLookupRejectsMissingClusterBeforeLookingUpDefinitions() {
        assertThatThrownBy(() -> roleLists.getServiceRoleByServiceName(5, "DS"))
                .isInstanceOf(BusinessException.class).hasMessageContaining("集群不存在");
    }

    @Test
    void roleLookupRejectsMissingDefinitionForUnboundService() {
        ReflectionTestUtils.setField(roleLists, "baseMapper", roles);
        var cluster = new ClusterInfoEntity();
        cluster.setClusterFrame("datacluster-physical");
        when(clusterMapper.selectById(5)).thenReturn(cluster);

        assertThatThrownBy(() -> roleLists.getServiceRoleByServiceName(5, "DS"))
                .isInstanceOf(BusinessException.class).hasMessageContaining("DS").hasMessageContaining("服务定义不存在");
    }

    private void fixtures() {
        ClusterInfoEntity cluster = new ClusterInfoEntity();
        cluster.setClusterFrame("datacluster-physical");
        when(clusters.getById(5)).thenReturn(cluster);
        when(clusterMapper.selectById(5)).thenReturn(cluster);
        ClusterServiceInstanceEntity source = new ClusterServiceInstanceEntity();
        source.setId(29);
        source.setFrameServiceId(4);
        when(instances.getServiceInstanceByClusterIdAndServiceName(5, "DS")).thenReturn(source);
        when(instanceMapper.selectById(29)).thenReturn(source);
        when(instanceMapper.selectOne(any(Wrapper.class))).thenReturn(source);
        FrameServiceRoleEntity oldRole = definition("old.log");
        FrameServiceRoleEntity newRole = definition("new.log");
        when(roleDefinitions.getServiceRoleByServiceIdAndServiceRoleName(4, "MasterServer")).thenReturn(oldRole);
        when(roleDefinitions.getServiceRoleByFrameCodeAndServiceRoleName("datacluster-physical", "MasterServer")).thenReturn(newRole);
        when(serviceDefinitionResolver.resolveRoleForInstance(any(), anyString())).thenAnswer(invocation -> {
            ClusterServiceInstanceEntity inst = invocation.getArgument(0);
            String roleName = invocation.getArgument(1);
            return inst != null && inst.getFrameServiceId() != null
                    ? roleDefinitions.getServiceRoleByServiceIdAndServiceRoleName(inst.getFrameServiceId(), roleName)
                    : null;
        });
        when(worker.getLog(eq("old-master"), anyString(), anyString()))
                .thenAnswer(invocation -> ExecResult.success("old.log".equals(invocation.getArgument(1)) ? "old log" : "new log"));
    }

    private FrameServiceRoleEntity definition(String logFile) {
        return new FrameServiceRoleEntity().setServiceRoleType(RoleType.MASTER)
                .setServiceRoleName("MasterServer").setLogFile(logFile)
                .setServiceRoleJson("{\"name\":\"MasterServer\",\"parentName\":\"DS\"}");
    }
}
