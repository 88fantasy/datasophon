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
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datasophon.api.dto.extrepo.RunDagDto;
import com.datasophon.api.dto.v2.PhysicalClusterInitializationResponse;
import com.datasophon.api.dto.v2.PhysicalClusterInitializationResponse.InitializationPhase;
import com.datasophon.api.exceptions.ServiceException;
import com.datasophon.api.grpc.WorkerEndpoint;
import com.datasophon.api.grpc.WorkerRegistry;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.observability.OtelSelfMetrics;
import com.datasophon.api.observability.OtelSelfMetricsClient;
import com.datasophon.api.observability.RustfsEndpointProvider;
import com.datasophon.api.service.ClusterInfoService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.service.FrameServiceService;
import com.datasophon.api.service.ServiceInstallService;
import com.datasophon.api.service.cmd.ClusterServiceCommandService;
import com.datasophon.api.service.extrepo.ExtRepoInstallDelegateService;
import com.datasophon.api.service.host.ClusterHostService;
import com.datasophon.common.model.ServiceConfig;
import com.datasophon.common.model.ServiceRoleHostMapping;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.dao.entity.ClusterHostDO;
import com.datasophon.dao.entity.ClusterInfoEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.dao.entity.cmd.ClusterServiceCommandEntity;
import com.datasophon.dao.enums.ClusterArchType;
import com.datasophon.dao.enums.ClusterState;
import com.datasophon.dao.enums.CommandState;
import com.datasophon.dao.enums.ServiceRoleState;
import com.datasophon.domain.host.enums.MANAGED;

import java.util.Date;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class PhysicalClusterInitializationServiceImplTest {

    private final ClusterInfoService clusterInfoService = mock(ClusterInfoService.class);
    private final ClusterHostService clusterHostService = mock(ClusterHostService.class);
    private final WorkerRegistry workerRegistry = mock(WorkerRegistry.class);
    private final WorkerCallAdapter workerCalls = mock(WorkerCallAdapter.class);
    private final ServiceInstallService serviceInstallService = mock(ServiceInstallService.class);
    private final ExtRepoInstallDelegateService installDelegateService = mock(ExtRepoInstallDelegateService.class);
    private final ClusterServiceCommandService commandService = mock(ClusterServiceCommandService.class);
    private final ClusterServiceInstanceService serviceInstanceService = mock(ClusterServiceInstanceService.class);
    private final ClusterServiceRoleInstanceService roleInstanceService =
            mock(ClusterServiceRoleInstanceService.class);
    private final OtelSelfMetricsClient metricsClient = mock(OtelSelfMetricsClient.class);
    private final RustfsEndpointProvider rustfsEndpointProvider = mock(RustfsEndpointProvider.class);
    private final FrameServiceService frameServiceService = mock(FrameServiceService.class);

    private final PhysicalClusterInitializationServiceImpl service =
            new PhysicalClusterInitializationServiceImpl(clusterInfoService, clusterHostService, workerRegistry,
                    workerCalls, serviceInstallService, installDelegateService, commandService,
                    serviceInstanceService, roleInstanceService, metricsClient, rustfsEndpointProvider,
                    frameServiceService, Runnable::run);

    private ClusterInfoEntity cluster;
    private ClusterHostDO host;

    @BeforeEach
    void setUp() {
        cluster = new ClusterInfoEntity();
        cluster.setId(7);
        cluster.setArchType(ClusterArchType.physical);
        cluster.setClusterState(ClusterState.NEED_CONFIG);
        when(clusterInfoService.getById(7)).thenReturn(cluster);

        host = new ClusterHostDO();
        host.setHostname("ddh-01");
        host.setIp("192.168.10.131");
        host.setClusterId(7);
        host.setManaged(MANAGED.YES);
        when(clusterHostService.getHostListByClusterId(7)).thenReturn(List.of(host));
        when(rustfsEndpointProvider.getEndpoint()).thenReturn("http://192.168.10.131:9040");
    }

    private void prepareCollector(List<ServiceConfig> configs) {
        host.setCpuArchitecture("x86_64");
        cluster.setClusterFrame("DDH");
        FrameServiceEntity selected = new FrameServiceEntity();
        selected.setId(156);
        selected.setServiceName("OTELCOLLECTOR");
        selected.setServiceVersion("0.156.0");
        selected.setArch("{\"x86_64\":{\"packageName\":\"otelcol-contrib_0.156.0_linux_amd64.tar.gz\","
                + "\"decompressPackageName\":\"otelcol-contrib_0.156.0\"}}");
        when(frameServiceService.getAllFrameServiceByFrameCode("DDH")).thenReturn(List.of(selected));
        when(workerRegistry.getEndpoint("ddh-01"))
                .thenReturn(Optional.of(new WorkerEndpoint("ddh-01", "192.168.10.131", 18082, "x86_64", 7)));
        when(workerCalls.ping("ddh-01")).thenReturn(ExecResult.success());
        when(commandService.getLatestCommand(7, "OTELCOLLECTOR")).thenReturn(null);
        when(serviceInstallService.getServiceConfigFromDdl(7, "OTELCOLLECTOR", 156))
                .thenReturn(configs);
        when(installDelegateService.generateGenericInstallCommand(7, List.of("OTELCOLLECTOR")))
                .thenReturn("dag-1");
    }

    @Test
    void startsCollectorInstallAfterWorkerIpPingAndUsesIpEndpoint() {
        ServiceConfig endpoint = config("s3Endpoint", "http://127.0.0.1:9000");
        prepareCollector(List.of(endpoint));

        PhysicalClusterInitializationResponse response = service.start(7);

        assertThat(response.getDagId()).isEqualTo("dag-1");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ServiceRoleHostMapping>> mappings = ArgumentCaptor.forClass(List.class);
        verify(serviceInstallService).saveServiceRoleHostMapping(org.mockito.ArgumentMatchers.eq(7), mappings.capture());
        assertThat(mappings.getValue()).singleElement().satisfies(mapping -> {
            assertThat(mapping.getServiceRole()).isEqualTo("OtelCollector");
            assertThat(mapping.getHosts()).containsExactly("ddh-01");
        });
        assertThat(endpoint.getValue()).isEqualTo("http://192.168.10.131:9040");
        var order = inOrder(workerCalls, rustfsEndpointProvider, serviceInstallService, installDelegateService);
        order.verify(workerCalls).ping("ddh-01");
        order.verify(rustfsEndpointProvider).ensureBucket("http://192.168.10.131:9040", "otel-bootstrap", "us-east-1");
        order.verify(serviceInstallService).saveServiceConfig(7, "OTELCOLLECTOR", List.of(endpoint), -1, 156);
        order.verify(installDelegateService).generateGenericInstallCommand(7, List.of("OTELCOLLECTOR"));
        ArgumentCaptor<RunDagDto> runDag = ArgumentCaptor.forClass(RunDagDto.class);
        order.verify(installDelegateService).redeploy(runDag.capture());
        assertThat(runDag.getValue().getDagId()).isEqualTo("dag-1");
    }

    @Test
    void ensuresDdlBucketAndRegionBeforeSavingOrDispatching() {
        var configs = List.of(config("s3Endpoint", ""), config("s3Bucket", "cluster-7"), config("s3Region", "eu-west-1"));
        prepareCollector(configs);
        service.start(7);
        var order = inOrder(rustfsEndpointProvider, serviceInstallService, installDelegateService);
        order.verify(rustfsEndpointProvider).ensureBucket("http://192.168.10.131:9040", "cluster-7", "eu-west-1");
        order.verify(serviceInstallService).saveServiceConfig(7, "OTELCOLLECTOR", configs, -1, 156);
        order.verify(installDelegateService).generateGenericInstallCommand(7, List.of("OTELCOLLECTOR"));
        order.verify(installDelegateService).redeploy(any());
    }

    @Test
    void inaccessibleBucketPreventsConfigSaveAndInstall() {
        prepareCollector(List.of(config("s3Endpoint", ""), config("s3Bucket", " "), config("s3Region", null)));
        var failure = new ServiceException(502, "RustFS S3 HEAD HTTP 403");
        doThrow(failure).when(rustfsEndpointProvider).ensureBucket("http://192.168.10.131:9040", "otel-bootstrap", "us-east-1");
        assertThatThrownBy(() -> service.start(7)).isSameAs(failure);
        verify(serviceInstallService, never()).saveServiceConfig(any(), any(), any(), any(), any());
        verify(installDelegateService, never()).generateGenericInstallCommand(any(), any());
        verify(installDelegateService, never()).redeploy(any());
    }

    @Test
    void rejectsWorkerThatRegisteredWithoutItsIp() {
        when(workerRegistry.getEndpoint("ddh-01"))
                .thenReturn(Optional.of(new WorkerEndpoint("ddh-01", "", 18082, "x86_64", 7)));

        assertThatThrownBy(() -> service.start(7))
                .isInstanceOf(ServiceException.class)
                .hasMessageContaining("未使用节点 IP 注册");

        verify(installDelegateService, never()).generateGenericInstallCommand(any(), any());
    }

    @Test
    void completesClusterOnlyWhenWorkerAndCollectorAreHealthy() {
        mockInstalledCollector();
        when(metricsClient.fetch("192.168.10.131"))
                .thenReturn(new OtelSelfMetrics(0, 10, 20, 10, 0, 0, 60, 0));

        PhysicalClusterInitializationResponse response = service.getStatus(7);

        assertThat(response.getPhase()).isEqualTo(InitializationPhase.COMPLETED);
        assertThat(response.isCompleted()).isTrue();
        verify(clusterInfoService).updateClusterState(7, ClusterState.RUNNING.getValue());
    }

    @Test
    void completesClusterAfterTransientFailuresWhenQueueHasCapacity() {
        mockInstalledCollector();
        when(metricsClient.fetch("192.168.10.131"))
                .thenReturn(new OtelSelfMetrics(1, 10, 20, 10, 0, 0, 60, 5));

        PhysicalClusterInitializationResponse response = service.getStatus(7);

        assertThat(response.getPhase()).isEqualTo(InitializationPhase.COMPLETED);
        assertThat(response.isCompleted()).isTrue();
        verify(clusterInfoService).updateClusterState(7, ClusterState.RUNNING.getValue());
    }

    @Test
    void keepsClusterPendingWhenCollectorQueueIsSaturated() {
        mockInstalledCollector();
        when(metricsClient.fetch("192.168.10.131"))
                .thenReturn(new OtelSelfMetrics(10, 10, 20, 0, 0, 0, 60, 0));

        PhysicalClusterInitializationResponse response = service.getStatus(7);

        assertThat(response.getPhase()).isEqualTo(InitializationPhase.VERIFYING);
        assertThat(response.isCompleted()).isFalse();
        assertThat(response.getNodes()).singleElement()
                .satisfies(node -> assertThat(node.getMessage()).isEqualTo("Collector 导出队列已满"));
        verify(clusterInfoService, never()).updateClusterState(any(), any());
    }

    @Test
    void keepsClusterPendingWhenCollectorMetricsAreNotHealthy() {
        when(workerRegistry.getEndpoint("ddh-01"))
                .thenReturn(Optional.of(new WorkerEndpoint("ddh-01", "192.168.10.131", 18082, "x86_64", 7)));
        when(workerCalls.ping("ddh-01", 3)).thenReturn(ExecResult.success());
        when(commandService.getLatestCommand(7, "OTELCOLLECTOR")).thenReturn(command(CommandState.SUCCESS));
        when(serviceInstanceService.getServiceInstanceByClusterIdAndServiceName(7, "OTELCOLLECTOR"))
                .thenReturn(new ClusterServiceInstanceEntity());
        ClusterServiceRoleInstanceEntity role = new ClusterServiceRoleInstanceEntity();
        role.setHostname("ddh-01");
        role.setServiceRoleState(ServiceRoleState.RUNNING);
        when(roleInstanceService.getServiceRoleInstanceListByClusterIdAndRoleName(7, "OtelCollector"))
                .thenReturn(List.of(role));
        when(metricsClient.fetch("192.168.10.131"))
                .thenReturn(new OtelSelfMetrics(0, 10, 0, 1, 0, 0, 60, 0));

        PhysicalClusterInitializationResponse response = service.getStatus(7);

        assertThat(response.getPhase()).isEqualTo(InitializationPhase.VERIFYING);
        assertThat(response.isCompleted()).isFalse();
        verify(clusterInfoService, never()).updateClusterState(any(), any());
    }

    @Test
    void validatesIpv4WithoutResolvingHostnames() {
        assertThat(PhysicalClusterInitializationServiceImpl.isIpAddress("192.168.10.131")).isTrue();
        assertThat(PhysicalClusterInitializationServiceImpl.isIpAddress("ddh-01")).isFalse();
        assertThat(PhysicalClusterInitializationServiceImpl.isIpAddress("192.168.10.999")).isFalse();
    }

    private static ServiceConfig config(String name, String value) {
        ServiceConfig config = new ServiceConfig();
        config.setName(name);
        config.setValue(value);
        return config;
    }

    private static ClusterServiceCommandEntity command(CommandState state) {
        ClusterServiceCommandEntity command = new ClusterServiceCommandEntity();
        command.setCommandState(state);
        command.setEndTime(new Date());
        return command;
    }

    private void mockInstalledCollector() {
        when(workerRegistry.getEndpoint("ddh-01"))
                .thenReturn(Optional.of(new WorkerEndpoint("ddh-01", "192.168.10.131", 18082, "x86_64", 7)));
        when(workerCalls.ping("ddh-01", 3)).thenReturn(ExecResult.success());
        when(commandService.getLatestCommand(7, "OTELCOLLECTOR")).thenReturn(command(CommandState.SUCCESS));
        when(serviceInstanceService.getServiceInstanceByClusterIdAndServiceName(7, "OTELCOLLECTOR"))
                .thenReturn(new ClusterServiceInstanceEntity());
        ClusterServiceRoleInstanceEntity role = new ClusterServiceRoleInstanceEntity();
        role.setHostname("ddh-01");
        role.setServiceRoleState(ServiceRoleState.RUNNING);
        when(roleInstanceService.getServiceRoleInstanceListByClusterIdAndRoleName(7, "OtelCollector"))
                .thenReturn(List.of(role));
    }
}
