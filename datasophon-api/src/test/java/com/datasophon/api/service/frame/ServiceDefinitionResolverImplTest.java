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

package com.datasophon.api.service.frame;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.observability.OtelScrapeConfigBuilder;
import com.datasophon.api.service.ClusterInfoService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.ClusterServiceRoleGroupConfigService;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.service.FrameServiceRoleService;
import com.datasophon.api.service.FrameServiceService;
import com.datasophon.api.service.ServiceInstancePortResolver;
import com.datasophon.api.service.frame.impl.ServiceDefinitionResolverImpl;
import com.datasophon.api.service.host.ClusterHostService;
import com.datasophon.dao.entity.ClusterInfoEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.dao.entity.FrameServiceRoleEntity;
import com.datasophon.dao.enums.NeedRestart;
import com.datasophon.dao.enums.ServiceRoleState;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ServiceDefinitionResolverImplTest {

    private final ClusterInfoService clusterInfoService = mock(ClusterInfoService.class);
    private final ClusterServiceInstanceService instanceService = mock(ClusterServiceInstanceService.class);
    private final FrameServiceService frameServiceService = mock(FrameServiceService.class);
    private final FrameServiceRoleService frameServiceRoleService = mock(FrameServiceRoleService.class);
    private final ServiceDefinitionResolverImpl resolver = new ServiceDefinitionResolverImpl(
            clusterInfoService, instanceService, frameServiceService, frameServiceRoleService);

    private ClusterInfoEntity cluster;
    private ClusterServiceInstanceEntity apisixInstance;
    private FrameServiceEntity apisix38;
    private FrameServiceEntity apisix311;
    private FrameServiceEntity apisix312Blocked;

    @BeforeEach
    void setUp() {
        cluster = new ClusterInfoEntity();
        cluster.setId(1);
        cluster.setClusterFrame("DDP-1.2.1");
        when(clusterInfoService.getById(1)).thenReturn(cluster);

        apisix38 = new FrameServiceEntity()
                .setId(10)
                .setFrameId(1)
                .setFrameCode("DDP-1.2.1")
                .setServiceName("APISIX")
                .setServiceVersion("3.8.0")
                .setServiceJson("""
                        {
                          "name":"APISIX","version":"3.8.0",
                          "parameters":[{"name":"apisixPort","label":"HTTP Port","defaultValue":"9080","port":true}],
                          "roles":[{"name":"Apisix","jmxPortParam":"apisixPort","portParams":["apisixPort"]}]
                        }
                        """);
        apisix311 = new FrameServiceEntity()
                .setId(11)
                .setFrameId(1)
                .setFrameCode("DDP-1.2.1")
                .setServiceName("APISIX")
                .setServiceVersion("3.11.0")
                .setServiceJson("""
                        {
                          "name":"APISIX","version":"3.11.0",
                          "parameters":[{"name":"apisixPort","label":"HTTP Port","defaultValue":"19080","port":true}],
                          "roles":[{"name":"Apisix","jmxPortParam":"apisixPort","portParams":["apisixPort"]}],
                          "upgradePolicy":{"mode":"STATELESS_DIRECT","minSourceVersion":"3.8.0"}
                        }
                        """);
        apisix312Blocked = new FrameServiceEntity()
                .setId(12)
                .setFrameId(1)
                .setFrameCode("DDP-1.2.1")
                .setServiceName("APISIX")
                .setServiceVersion("3.12.0")
                .setServiceJson("""
                        {
                          "name":"APISIX","version":"3.12.0",
                          "parameters":[],
                          "roles":[],
                          "upgradePolicy":{
                            "mode":"STATELESS_DIRECT",
                            "minSourceVersion":"3.8.0",
                            "blockedSourceRanges":[{"minimumInclusive":"3.8.0","maximumExclusive":"3.9.0","reason":"direct jump blocked"}]
                          }
                        }
                        """);

        apisixInstance = new ClusterServiceInstanceEntity();
        apisixInstance.setId(55);
        apisixInstance.setClusterId(1);
        apisixInstance.setServiceName("APISIX");
        apisixInstance.setFrameServiceId(10);

        when(instanceService.getById(55)).thenReturn(apisixInstance);
        when(frameServiceService.getById(10)).thenReturn(apisix38);
        when(frameServiceService.getById(11)).thenReturn(apisix311);
        when(frameServiceService.getById(12)).thenReturn(apisix312Blocked);
    }

    @Test
    void resolvesBoundVersionRatherThanLatestAndRejectsMissingBoundDefinition() {
        when(frameServiceService.getServiceByFrameCodeAndServiceName("DDP-1.2.1", "APISIX"))
                .thenReturn(apisix311);
        FrameServiceRoleEntity role38 = new FrameServiceRoleEntity()
                .setServiceId(10)
                .setFrameCode("DDP-1.2.1")
                .setServiceRoleName("Apisix")
                .setServiceRoleJson("{\"name\":\"Apisix\",\"jmxPortParam\":\"apisixPort\"}");
        when(frameServiceRoleService.getServiceRoleByServiceIdAndServiceRoleName(10, "Apisix"))
                .thenReturn(role38);

        assertThat(resolver.resolveForInstance(apisixInstance).getServiceVersion()).isEqualTo("3.8.0");
        assertThat(resolver.resolveRoleForInstance(apisixInstance, "Apisix").getServiceId()).isEqualTo(10);

        apisixInstance.setFrameServiceId(999);
        assertThatThrownBy(() -> resolver.resolveForInstance(apisixInstance))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("999");
    }

    @Test
    @SuppressWarnings("unchecked")
    void resolvesCompatibleUpgradeCandidatesSortedAscending() {
        var chain = mock(com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper.class);
        when(frameServiceService.lambdaQuery()).thenReturn(chain);
        when(chain.eq(any(), any())).thenReturn(chain);
        when(chain.list()).thenReturn(List.of(apisix312Blocked, apisix311, apisix38));

        List<FrameServiceEntity> candidates = resolver.resolveUpgradeCandidates(1, 55);
        assertThat(candidates).extracting(FrameServiceEntity::getServiceVersion)
                .containsExactly("3.11.0", "3.12.0");
    }

    @Test
    void portResolverAndOtelScrapeBuilderUseBoundInstanceVersion() {
        FrameServiceRoleEntity role38 = new FrameServiceRoleEntity()
                .setServiceId(10)
                .setFrameCode("DDP-1.2.1")
                .setServiceRoleName("Apisix")
                .setServiceRoleJson("{\"name\":\"Apisix\",\"jmxPortParam\":\"apisixPort\",\"portParams\":[\"apisixPort\"]}");
        when(frameServiceRoleService.getServiceRoleByServiceIdAndServiceRoleName(10, "Apisix"))
                .thenReturn(role38);

        ClusterServiceRoleInstanceService roleService = mock(ClusterServiceRoleInstanceService.class);
        ClusterServiceRoleGroupConfigService groupConfigService = mock(ClusterServiceRoleGroupConfigService.class);
        ClusterServiceRoleInstanceEntity role = new ClusterServiceRoleInstanceEntity();
        role.setClusterId(1);
        role.setServiceId(55);
        role.setServiceName("APISIX");
        role.setServiceRoleName("Apisix");
        role.setServiceRoleState(ServiceRoleState.RUNNING);
        role.setNeedRestart(NeedRestart.NO);
        when(roleService.getServiceRoleListByHostnameAndClusterId("gw-1", 1)).thenReturn(List.of(role));

        ServiceInstancePortResolver portResolver = new ServiceInstancePortResolver(
                mock(ClusterHostService.class), clusterInfoService, roleService, groupConfigService,
                instanceService, resolver);
        assertThat(portResolver.portsOf(role)).extracting(ServiceInstancePortResolver.RolePort::port).containsExactly(9080);

        OtelScrapeConfigBuilder otelBuilder = new OtelScrapeConfigBuilder(
                roleService, clusterInfoService, groupConfigService, instanceService, resolver);
        assertThat(otelBuilder.build(1, "gw-1")).contains("gw-1:9080");
    }
}
