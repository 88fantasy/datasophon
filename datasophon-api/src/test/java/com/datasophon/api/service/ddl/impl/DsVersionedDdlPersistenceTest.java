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

package com.datasophon.api.service.ddl.impl;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.datasophon.api.service.*;
import com.datasophon.api.service.impl.FrameServiceServiceImpl;
import com.datasophon.dao.entity.*;
import com.datasophon.dao.mapper.FrameServiceMapper;

import org.apache.ibatis.builder.MapperBuilderAssistant;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.PropertyResolver;
import org.springframework.test.util.ReflectionTestUtils;

import com.alibaba.fastjson2.JSON;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;

import jakarta.validation.Validator;

class DsVersionedDdlPersistenceTest {
    static {
        System.setProperty("commonPropertiesLocation", Path.of("..", "conf", "api.properties").toAbsolutePath().toString());
    }
    private final Map<Integer, FrameServiceEntity> services = new LinkedHashMap<>();
    private final Map<String, FrameServiceRoleEntity> roles = new LinkedHashMap<>();
    private final FrameServiceMapper mapper = mock(FrameServiceMapper.class, CALLS_REAL_METHODS);
    private final FrameServiceRoleService roleService = mock(FrameServiceRoleService.class);
    private final ClusterServiceInstanceService instances = mock(ClusterServiceInstanceService.class);
    private final ClusterInfoService clusters = mock(ClusterInfoService.class);
    private final DdlMetaServiceImpl loader = new DdlMetaServiceImpl();
    private FrameInfoEntity frame;
    private String targetDdl;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setup() throws Exception {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "test"), FrameServiceEntity.class);
        FrameServiceServiceImpl service = new FrameServiceServiceImpl() {
            @Override
            public Class<FrameServiceEntity> getEntityClass() {
                return FrameServiceEntity.class;
            }
        };
        ReflectionTestUtils.setField(service, "baseMapper", mapper);
        when(mapper.selectList(any(Wrapper.class))).thenAnswer(inv -> {
            Wrapper<FrameServiceEntity> query = inv.getArgument(0);
            String sql = query.getSqlSegment();
            Map<String, Object> params = ((com.baomidou.mybatisplus.core.conditions.AbstractWrapper<?, ?, ?>) query).getParamNameValuePairs();
            return services.values().stream().filter(e -> !sql.contains("service_version") || params.containsValue(e.getServiceVersion())).toList();
        });
        when(mapper.selectById(any(java.io.Serializable.class))).thenAnswer(inv -> services.get(inv.getArgument(0)));
        when(mapper.insert(any(FrameServiceEntity.class))).thenAnswer(inv -> {
            FrameServiceEntity e = inv.getArgument(0);
            e.setId(100 + services.size());
            services.put(e.getId(), e);
            return 1;
        });
        when(mapper.updateById(any(FrameServiceEntity.class))).thenAnswer(inv -> {
            FrameServiceEntity e = inv.getArgument(0);
            services.put(e.getId(), e);
            return 1;
        });
        when(roleService.getServiceRoleByServiceIdAndServiceRoleName(anyInt(), anyString()))
                .thenAnswer(inv -> roles.get(inv.getArgument(0) + ":" + inv.getArgument(1)));
        when(roleService.saveOrUpdate(any(FrameServiceRoleEntity.class))).thenAnswer(inv -> {
            FrameServiceRoleEntity e = inv.getArgument(0);
            roles.put(e.getServiceId() + ":" + e.getServiceRoleName(), e);
            return true;
        });
        Validator validator = mock(Validator.class);
        when(validator.validate(any())).thenReturn(Set.of());
        PropertyResolver properties = mock(PropertyResolver.class);
        when(properties.getProperty(anyString(), eq(boolean.class), eq(false))).thenReturn(false);
        ReflectionTestUtils.setField(loader, "frameServiceService", service);
        ReflectionTestUtils.setField(loader, "roleService", roleService);
        ReflectionTestUtils.setField(loader, "validator", validator);
        ReflectionTestUtils.setField(loader, "propertyResolver", properties);
        ReflectionTestUtils.setField(loader, "clusterInfoService", clusters);
        ReflectionTestUtils.setField(loader, "serviceInstanceService", instances);
        when(clusters.getClusterByFrameCode(anyString())).thenReturn(List.of());
        frame = new FrameInfoEntity();
        frame.setId(1);
        frame.setFrameCode("datacluster-physical");
        Path root = Path.of("..").toAbsolutePath().normalize();
        targetDdl = Files.readString(root.resolve("package/raw/meta/datacluster-physical/DS/service_ddl.json"));
    }

    @Test
    void newVersionPreservesEverySourceFieldAndRoleAndReloadsIdempotently() {
        String sourceDdl = targetDdl.replace("3.4.3", "3.4.1");
        FrameServiceEntity source = loader.loadServicePhysicalDdl(List.of(), frame, "DS", sourceDdl);
        String sourceSnapshot = JSON.toJSONString(source);
        Map<String, String> roleSnapshots = new LinkedHashMap<>();
        roles.forEach((k, v) -> roleSnapshots.put(k, JSON.toJSONString(v)));
        FrameServiceEntity target = loader.loadServicePhysicalDdl(List.of(), frame, "DS", targetDdl);
        assertNotEquals(source.getId(), target.getId());
        assertEquals(sourceSnapshot, JSON.toJSONString(services.get(source.getId())));
        roleSnapshots.forEach((k, snapshot) -> assertEquals(snapshot, JSON.toJSONString(roles.get(k))));
        assertEquals("3.4.3", target.getServiceVersion());
        int count = roles.size();
        assertEquals(target.getId(), loader.loadServicePhysicalDdl(List.of(), frame, "DS", targetDdl).getId());
        assertEquals(2, services.size());
        assertEquals(count, roles.size());
        verifyNoInteractions(instances);
    }

    @Test
    void sameTargetVersionConfigChangeDoesNotRewriteOlderInstanceConfig() {
        FrameServiceEntity source = loader.loadServicePhysicalDdl(List.of(), frame, "DS", targetDdl.replace("3.4.3", "3.4.1"));
        FrameServiceEntity target = loader.loadServicePhysicalDdl(List.of(), frame, "DS", targetDdl);
        ClusterInfoEntity cluster = new ClusterInfoEntity();
        cluster.setId(1);
        cluster.setClusterFrame(frame.getFrameCode());
        ClusterServiceInstanceEntity instance = new ClusterServiceInstanceEntity();
        instance.setId(29);
        instance.setServiceName("DS");
        instance.setFrameServiceId(source.getId());
        when(clusters.getClusterByFrameCode(frame.getFrameCode())).thenReturn(List.of(cluster));
        when(instances.getServiceInstanceByClusterIdAndServiceName(1, "DS")).thenReturn(instance);
        String changed = targetDdl.replace("${ROOT.Rustfs.access_key}", "changed-default");
        assertEquals(target.getId(), loader.loadServicePhysicalDdl(List.of(), frame, "DS", changed).getId());
        assertEquals(source.getId(), instance.getFrameServiceId());
        assertEquals("3.4.1", source.getServiceVersion());
    }

    @Test
    void loadingTargetKeepsExistingInstanceHomeBoundToItsSourceDefinition() {
        FrameServiceEntity source = loader.loadServicePhysicalDdl(List.of(), frame, "DS", targetDdl.replace("3.4.3", "3.4.1"));
        ClusterInfoEntity cluster = new ClusterInfoEntity();
        cluster.setId(1);
        cluster.setClusterFrame(frame.getFrameCode());
        ClusterServiceInstanceEntity instance = new ClusterServiceInstanceEntity();
        instance.setId(29);
        instance.setServiceName("DS");
        instance.setFrameServiceId(source.getId());
        when(instances.getServiceInstanceByClusterIdAndServiceName(1, "DS")).thenReturn(instance);
        loader.loadServicePhysicalDdl(List.of(cluster), frame, "DS", targetDdl);
        assertTrue(com.datasophon.api.load.GlobalVariables.getValue(1, "ROOT.DS.INSTALL_PATH").endsWith("apache-dolphinscheduler-3.4.1-bin"));
        assertEquals(source.getId(), instance.getFrameServiceId());
    }

    @Test
    void otherServicesRetainExistingInPlaceUpdateBehavior() {
        String first = targetDdl.replace("\"DS\"", "\"OTHER\"");
        FrameServiceEntity old = loader.loadServicePhysicalDdl(List.of(), frame, "OTHER", first.replace("3.4.3", "3.4.1"));
        FrameServiceEntity updated = loader.loadServicePhysicalDdl(List.of(), frame, "OTHER", first);
        assertEquals(old.getId(), updated.getId());
        assertEquals(1, services.size());
        assertEquals("3.4.3", updated.getServiceVersion());
    }
}
