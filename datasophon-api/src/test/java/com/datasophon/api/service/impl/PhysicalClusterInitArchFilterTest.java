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
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datasophon.api.exceptions.ServiceException;
import com.datasophon.api.grpc.WorkerCommandClient;
import com.datasophon.api.grpc.WorkerEndpoint;
import com.datasophon.api.grpc.WorkerRegistry;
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
import com.datasophon.common.utils.ExecResult;
import com.datasophon.dao.entity.ClusterHostDO;
import com.datasophon.dao.entity.ClusterInfoEntity;
import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.dao.enums.ClusterArchType;
import com.datasophon.dao.enums.ClusterState;
import com.datasophon.domain.host.enums.MANAGED;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

class PhysicalClusterInitArchFilterTest {

    private static final String FRAME = "DDH";

    private final ClusterInfoService clusterInfoService = mock(ClusterInfoService.class);
    private final ClusterHostService clusterHostService = mock(ClusterHostService.class);
    private final WorkerRegistry workerRegistry = mock(WorkerRegistry.class);
    private final WorkerCommandClient workerCommandClient = mock(WorkerCommandClient.class);
    private final ServiceInstallService serviceInstallService = mock(ServiceInstallService.class);
    private final ExtRepoInstallDelegateService installDelegateService = mock(ExtRepoInstallDelegateService.class);
    private final ClusterServiceCommandService commandService = mock(ClusterServiceCommandService.class);
    private final FrameServiceService frameServiceService = mock(FrameServiceService.class);
    private final RustfsEndpointProvider rustfsEndpointProvider = mock(RustfsEndpointProvider.class);

    private final PhysicalClusterInitializationServiceImpl service =
            new PhysicalClusterInitializationServiceImpl(clusterInfoService, clusterHostService, workerRegistry,
                    workerCommandClient, serviceInstallService, installDelegateService, commandService,
                    mock(ClusterServiceInstanceService.class), mock(ClusterServiceRoleInstanceService.class),
                    mock(OtelSelfMetricsClient.class), rustfsEndpointProvider, frameServiceService, Runnable::run);

    private ClusterHostDO host;

    @BeforeEach
    void setUp() {
        ClusterInfoEntity cluster = new ClusterInfoEntity();
        cluster.setId(7);
        cluster.setArchType(ClusterArchType.physical);
        cluster.setClusterState(ClusterState.NEED_CONFIG);
        cluster.setClusterFrame(FRAME);
        when(clusterInfoService.getById(7)).thenReturn(cluster);
        host = host("ddh-01", "192.168.10.131", "aarch64");
        when(clusterHostService.getHostListByClusterId(7)).thenReturn(List.of(host));
        when(workerRegistry.getEndpoint("ddh-01"))
                .thenReturn(Optional.of(new WorkerEndpoint("ddh-01", "192.168.10.131", 18082, "aarch64", 7)));
        when(workerCommandClient.ping("ddh-01")).thenReturn(ExecResult.success());
        when(commandService.getLatestCommand(7, "OTELCOLLECTOR")).thenReturn(null);
        when(rustfsEndpointProvider.getEndpoint()).thenReturn("http://192.168.10.131:9040");
    }

    @Test
    void arm64ClusterSelectsHighestVersionThatCoversEveryHost() {
        FrameServiceEntity armAndAmd = definition(156, "0.156.0",
                "{\"x86_64\":{\"packageName\":\"otelcol-contrib_0.156.0_linux_amd64.tar.gz\",\"decompressPackageName\":\"otelcol-contrib_0.156.0\"},"
                        + "\"aarch64\":{\"packageName\":\"otelcol-contrib_0.156.0_linux_arm64.tar.gz\",\"decompressPackageName\":\"otelcol-contrib_0.156.0\"}}");
        FrameServiceEntity amdOnly = definition(157, "0.157.0",
                "{\"x86_64\":{\"packageName\":\"otelcol-contrib_0.157.0_linux_amd64.tar.gz\",\"decompressPackageName\":\"otelcol-contrib_0.157.0\"}}");
        when(frameServiceService.getAllFrameServiceByFrameCode(FRAME)).thenReturn(List.of(amdOnly, armAndAmd));
        ServiceConfig endpoint = config("s3Endpoint", "http://192.168.10.131:9040");
        when(serviceInstallService.getServiceConfigFromDdl(7, "OTELCOLLECTOR")).thenReturn(List.of(endpoint));
        when(serviceInstallService.getServiceConfigFromDdl(7, "OTELCOLLECTOR", 156)).thenReturn(List.of(endpoint));
        when(installDelegateService.generateGenericInstallCommand(7, List.of("OTELCOLLECTOR"))).thenReturn("dag-arm");

        service.start(7);

        InOrder order = inOrder(serviceInstallService, installDelegateService);
        order.verify(serviceInstallService).saveServiceConfig(7, "OTELCOLLECTOR", List.of(endpoint), -1, 156);
        order.verify(installDelegateService).generateGenericInstallCommand(7, List.of("OTELCOLLECTOR"));
        verify(serviceInstallService, never()).saveServiceConfig(7, "OTELCOLLECTOR", List.of(endpoint), -1);
    }

    @Test
    void selectsHigherVersionWhenItAlsoCoversArm64() {
        FrameServiceEntity older = definition(156, "0.156.0",
                "{\"aarch64\":{\"packageName\":\"otel-0.156.0-arm.tar.gz\",\"decompressPackageName\":\"otel-0.156.0\"}}");
        FrameServiceEntity newer = definition(158, "0.158.0",
                "{\"aarch64\":{\"packageName\":\"otel-0.158.0-arm.tar.gz\",\"decompressPackageName\":\"otel-0.158.0\"}}");
        when(frameServiceService.getAllFrameServiceByFrameCode(FRAME)).thenReturn(List.of(older, newer));
        ServiceConfig endpoint = config("s3Endpoint", "http://192.168.10.131:9040");
        when(serviceInstallService.getServiceConfigFromDdl(7, "OTELCOLLECTOR")).thenReturn(List.of(endpoint));
        when(serviceInstallService.getServiceConfigFromDdl(7, "OTELCOLLECTOR", 158)).thenReturn(List.of(endpoint));
        when(installDelegateService.generateGenericInstallCommand(7, List.of("OTELCOLLECTOR"))).thenReturn("dag-new");

        service.start(7);

        verify(serviceInstallService).saveServiceConfig(7, "OTELCOLLECTOR", List.of(endpoint), -1, 158);
    }

    @Test
    void commonPackageCoversArm64() {
        FrameServiceEntity common = definition(155, "0.155.0",
                "{\"common\":{\"packageName\":\"otel-common.tar.gz\",\"decompressPackageName\":\"otel-common\"}}");
        FrameServiceEntity amdOnly = definition(157, "0.157.0",
                "{\"x86_64\":{\"packageName\":\"otel-0.157.0-amd.tar.gz\",\"decompressPackageName\":\"otel-0.157.0\"}}");
        when(frameServiceService.getAllFrameServiceByFrameCode(FRAME)).thenReturn(List.of(amdOnly, common));
        ServiceConfig endpoint = config("s3Endpoint", "http://192.168.10.131:9040");
        when(serviceInstallService.getServiceConfigFromDdl(7, "OTELCOLLECTOR")).thenReturn(List.of(endpoint));
        when(serviceInstallService.getServiceConfigFromDdl(7, "OTELCOLLECTOR", 155)).thenReturn(List.of(endpoint));
        when(installDelegateService.generateGenericInstallCommand(7, List.of("OTELCOLLECTOR"))).thenReturn("dag-common");

        service.start(7);

        verify(serviceInstallService).saveServiceConfig(7, "OTELCOLLECTOR", List.of(endpoint), -1, 155);
    }

    @Test
    void rejectsHostMissingCpuArchitecture() {
        host.setCpuArchitecture(" ");
        when(serviceInstallService.getServiceConfigFromDdl(7, "OTELCOLLECTOR"))
                .thenReturn(List.of(config("s3Endpoint", "http://192.168.10.131:9040")));
        when(installDelegateService.generateGenericInstallCommand(7, List.of("OTELCOLLECTOR"))).thenReturn("dag-missing");

        assertThatThrownBy(() -> service.start(7))
                .isInstanceOf(ServiceException.class)
                .hasMessageContaining("ddh-01")
                .hasMessageContaining("CPU 架构");
        verify(installDelegateService, never()).generateGenericInstallCommand(any(), any());
    }

    @Test
    void mixedArchitecturesSelectTheHighestCoveringVersionBeforeSavingRoleHosts() {
        ClusterHostDO amd = host("ddh-02", "192.168.10.132", "x86_64");
        when(clusterHostService.getHostListByClusterId(7)).thenReturn(List.of(amd, host));
        when(workerRegistry.getEndpoint("ddh-02"))
                .thenReturn(Optional.of(new WorkerEndpoint("ddh-02", "192.168.10.132", 18082, "x86_64", 7)));
        when(workerCommandClient.ping("ddh-02")).thenReturn(ExecResult.success());
        FrameServiceEntity amdOnly = definition(157, "0.157.0",
                "{\"x86_64\":{\"packageName\":\"otel-0.157.0-amd.tar.gz\",\"decompressPackageName\":\"otel-0.157.0\"}}");
        FrameServiceEntity bothOlder = definition(156, "0.156.0",
                "{\"x86_64\":{\"packageName\":\"otel-0.156.0-amd.tar.gz\",\"decompressPackageName\":\"otel-0.156.0\"},"
                        + "\"aarch64\":{\"packageName\":\"otel-0.156.0-arm.tar.gz\",\"decompressPackageName\":\"otel-0.156.0\"}}");
        FrameServiceEntity bothNewer = definition(158, "0.158.0",
                "{\"x86_64\":{\"packageName\":\"otel-0.158.0-amd.tar.gz\",\"decompressPackageName\":\"otel-0.158.0\"},"
                        + "\"aarch64\":{\"packageName\":\"otel-0.158.0-arm.tar.gz\",\"decompressPackageName\":\"otel-0.158.0\"}}");
        when(frameServiceService.getAllFrameServiceByFrameCode(FRAME)).thenReturn(List.of(amdOnly, bothOlder, bothNewer));
        ServiceConfig endpoint = config("s3Endpoint", "http://192.168.10.131:9040");
        when(serviceInstallService.getServiceConfigFromDdl(7, "OTELCOLLECTOR", 158)).thenReturn(List.of(endpoint));
        when(installDelegateService.generateGenericInstallCommand(7, List.of("OTELCOLLECTOR"))).thenReturn("dag-mixed");

        service.start(7);

        InOrder order = inOrder(frameServiceService, serviceInstallService);
        order.verify(frameServiceService).getAllFrameServiceByFrameCode(FRAME);
        order.verify(serviceInstallService).saveServiceRoleHostMapping(eq(7), any());
        verify(serviceInstallService).saveServiceConfig(7, "OTELCOLLECTOR", List.of(endpoint), -1, 158);
    }

    @Test
    void incompatibleArchitecturesDoNotSaveRoleHosts() {
        ClusterHostDO amd = host("ddh-02", "192.168.10.132", "x86_64");
        when(clusterHostService.getHostListByClusterId(7)).thenReturn(List.of(host, amd));
        when(workerRegistry.getEndpoint("ddh-02"))
                .thenReturn(Optional.of(new WorkerEndpoint("ddh-02", "192.168.10.132", 18082, "x86_64", 7)));
        when(workerCommandClient.ping("ddh-02")).thenReturn(ExecResult.success());
        when(frameServiceService.getAllFrameServiceByFrameCode(FRAME)).thenReturn(List.of(
                definition(157, "0.157.0",
                        "{\"x86_64\":{\"packageName\":\"otel-0.157.0-amd.tar.gz\",\"decompressPackageName\":\"otel-0.157.0\"}}"),
                definition(156, "0.156.0",
                        "{\"aarch64\":{\"packageName\":\"otel-0.156.0-arm.tar.gz\",\"decompressPackageName\":\"otel-0.156.0\"}}")));

        Throwable thrown = org.assertj.core.api.Assertions.catchThrowable(() -> service.start(7));

        assertThat(thrown).isInstanceOf(ServiceException.class);
        assertThat(((ServiceException) thrown).getCode()).isEqualTo(400);
        verify(serviceInstallService, never()).saveServiceRoleHostMapping(any(), any());
    }

    private static ClusterHostDO host(String hostname, String ip, String architecture) {
        ClusterHostDO host = new ClusterHostDO();
        host.setHostname(hostname);
        host.setIp(ip);
        host.setClusterId(7);
        host.setManaged(MANAGED.YES);
        host.setCpuArchitecture(architecture);
        return host;
    }

    private static FrameServiceEntity definition(int id, String version, String arch) {
        return new FrameServiceEntity().setId(id).setFrameCode(FRAME).setServiceName("OTELCOLLECTOR")
                .setServiceVersion(version).setArch(arch);
    }

    private static ServiceConfig config(String name, String value) {
        ServiceConfig config = new ServiceConfig();
        config.setName(name);
        config.setValue(value);
        return config;
    }
}
