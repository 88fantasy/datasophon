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

package com.datasophon.api.master.transport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datasophon.api.grpc.WorkerCommandClient;
import com.datasophon.api.load.Application;
import com.datasophon.api.load.GlobalVariables;
import com.datasophon.api.master.handler.service.ServiceStartHandler;
import com.datasophon.api.master.handler.service.ServiceStopHandler;
import com.datasophon.api.master.handler.service.ServiceUpgradeHandler;
import com.datasophon.api.service.host.ClusterHostService;
import com.datasophon.common.command.GenerateServiceConfigCommand;
import com.datasophon.common.command.InstallServiceRoleCommand;
import com.datasophon.common.command.ServiceRoleOperateCommand;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.enums.ServiceRoleType;
import com.datasophon.common.model.ArchInfo;
import com.datasophon.common.model.DsCommandIdentity;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.dao.entity.ClusterHostDO;
import com.datasophon.grpc.api.ServiceUpgradeOperation;
import com.datasophon.grpc.api.ServiceUpgradeRequest;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

class DsCommandDispatchContextTest {
    private final DsCommandIdentity identity = new DsCommandIdentity(5, 17, "upgrade", "command");

    @Test
    void adapterTagsAllRoleMutationsEvenWhenSourceStopHasNoDirectoryOwnership() {
        WorkerCommandClient client = mock(WorkerCommandClient.class);
        GrpcWorkerCallAdapter adapter = new GrpcWorkerCallAdapter(client);
        InstallServiceRoleCommand install = new InstallServiceRoleCommand();
        install.setClusterId(5);
        install.setServiceName("DS");
        GenerateServiceConfigCommand config = new GenerateServiceConfigCommand();
        config.setClusterId(5);
        config.setServiceName("DS");
        ServiceRoleOperateCommand role = role();
        DsCommandDispatchContext.run(identity, () -> {
            adapter.installServiceRole("host", install);
            adapter.configureServiceRole("host", config);
            adapter.startServiceRole("host", role);
            adapter.stopServiceRole("host", role);
            adapter.restartServiceRole("host", role);
        });
        assertThat(install.getDsCommandIdentity()).isEqualTo(identity);
        assertThat(config.getDsCommandIdentity()).isEqualTo(identity);
        assertThat(role.getDsCommandIdentity()).isEqualTo(identity);
        assertThat(role.getUpgradeId()).isNull();
        verify(client).stopServiceRole("host", role);
        adapter.startServiceRole("host", role);
        assertThat(role.getDsCommandIdentity()).isEqualTo(identity);
    }

    @Test
    void recoveryQuiescenceRequestContainsPinnedNodeScope() {
        var client = mock(WorkerCommandClient.class);
        var adapter = new com.datasophon.api.service.upgrade.impl.DsMigrationAdapter(new GrpcWorkerCallAdapter(client));
        var attempt = new com.datasophon.dao.entity.ServiceUpgradeAttemptEntity();
        attempt.setClusterId(5);
        attempt.setServiceInstanceId(17);
        attempt.setServiceName("DS");
        attempt.setUpgradeId("upgrade");
        attempt.setCommandId("command");
        attempt.setRecoveryCommandId("recovery");
        attempt.setCurrentInstallDir("ds-3.4.1");
        attempt.setTargetInstallDir("ds-3.4.3");
        attempt.setSourceProgramVersion("3.4.1");
        attempt.setTargetPackageSha256("a".repeat(64));
        attempt.setSchemaFingerprint("fingerprint");
        attempt.setNodePlanJson("{\"host\":{\"nodeKind\":\"EXISTING\",\"currentInstallDir\":\"ds-3.4.1\","
                + "\"targetInstallDir\":\"ds-3.4.3\",\"stableLink\":\"ds\"}}");
        var anchor = new ServiceRoleInfo();
        anchor.setHostname("host");
        DsCommandDispatchContext.runRecovery(new DsCommandIdentity(5, 17, "upgrade", "recovery"),
                () -> adapter.verifyQuiescence(attempt, anchor, null));
        var captured = ArgumentCaptor.forClass(ServiceUpgradeRequest.class);
        verify(client).executeServiceUpgrade(eq("host"), captured.capture(), anyLong());
        var request = captured.getValue();
        assertThat(request.getCommandId()).isEqualTo("recovery");
        assertThat(request.getNodeKind()).isEqualTo(com.datasophon.grpc.api.ServiceNodeKind.EXISTING);
        assertThat(request.getCurrentInstallDir()).isEqualTo("ds-3.4.1");
        assertThat(request.getTargetInstallDir()).isEqualTo("ds-3.4.3");
        assertThat(request.getStableLink()).isEqualTo("ds");
        assertThat(request.getServiceName()).isEqualTo("DS");
    }

    @Test
    void recoveryScopePreservesExplicitControlIdsAndRestoresDagContext() {
        var recovery = new DsCommandIdentity(5, 17, "upgrade", "recovery");
        DsCommandDispatchContext.run(identity, () -> {
            DsCommandDispatchContext.runRecovery(recovery, () -> {
                assertThat(DsCommandDispatchContext.current()).isNull();
                assertThat(DsCommandDispatchContext.currentForWorker()).isEqualTo(recovery);
                for (var op : List.of(ServiceUpgradeOperation.OPEN_RECOVERY, ServiceUpgradeOperation.ADVANCE_RECOVERY,
                        ServiceUpgradeOperation.CLOSE_RECOVERY, ServiceUpgradeOperation.REVOKE_COMMAND)) {
                    assertThat(DsCommandDispatchContext.attach(request(op).toBuilder().setCommandId("explicit").build())
                            .getCommandId()).isEqualTo("explicit");
                }
                assertThat(DsCommandDispatchContext.attach(request(ServiceUpgradeOperation.RESTORE_NODE)).getCommandId())
                        .isEqualTo("recovery");
            });
            assertThat(DsCommandDispatchContext.current()).isEqualTo(identity);
        });
        var explicit = role();
        explicit.setDsCommandIdentity(recovery);
        DsCommandDispatchContext.attach(explicit);
        assertThat(explicit.getDsCommandIdentity()).isEqualTo(recovery);
        explicit.setClusterId(99);
        assertThatThrownBy(() -> DsCommandDispatchContext.attach(explicit)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void adapterTagsOnlyMatchingSchemaAndNodeMutations() {
        WorkerCommandClient client = mock(WorkerCommandClient.class);
        GrpcWorkerCallAdapter adapter = new GrpcWorkerCallAdapter(client);
        for (ServiceUpgradeOperation operation : List.of(ServiceUpgradeOperation.INITIALIZE_SCHEMA, ServiceUpgradeOperation.MIGRATE_SCHEMA,
                ServiceUpgradeOperation.PREPARE_NODE, ServiceUpgradeOperation.RESTORE_NODE)) {
            ServiceUpgradeRequest request = request(operation);
            DsCommandDispatchContext.run(identity, () -> adapter.executeServiceUpgrade("host", request, 60));
        }
        ArgumentCaptor<ServiceUpgradeRequest> request = ArgumentCaptor.forClass(ServiceUpgradeRequest.class);
        verify(client, org.mockito.Mockito.times(4)).executeServiceUpgrade(eq("host"), request.capture(), anyLong());
        assertThat(request.getAllValues()).allSatisfy(value -> assertThat(value.getCommandId()).isEqualTo("command"));
        ServiceUpgradeRequest inspect = request(ServiceUpgradeOperation.VERIFY_MIGRATION_QUIESCENCE);
        DsCommandDispatchContext.run(identity, () -> assertThat(DsCommandDispatchContext.attach(inspect).getCommandId()).isEmpty());
        DsCommandDispatchContext.run(identity, () -> assertThatThrownBy(() -> DsCommandDispatchContext.attach(
                request(ServiceUpgradeOperation.MIGRATE_SCHEMA).toBuilder().setServiceInstanceId(18).build()))
                .hasMessageContaining("does not match"));
    }

    @Test
    void contextIsRestoredAfterFailureAndNestedExecution() {
        DsCommandIdentity inner = new DsCommandIdentity(5, 17, "upgrade", "another-command");
        DsCommandDispatchContext.run(identity, () -> {
            assertThatThrownBy(() -> DsCommandDispatchContext.run(inner, () -> {
                throw new IllegalStateException("interrupted");
            }))
                    .hasMessage("interrupted");
            ServiceRoleOperateCommand role = role();
            DsCommandDispatchContext.attach(role);
            assertThat(role.getDsCommandIdentity()).isEqualTo(identity);
        });
        ServiceRoleOperateCommand next = role();
        DsCommandDispatchContext.attach(next);
        assertThat(next.getDsCommandIdentity()).isNull();
    }

    @Test
    void adapterTagsNonDsServiceRoleMutationsAndRejectsMissingOrMismatchedCluster() {
        WorkerCommandClient client = mock(WorkerCommandClient.class);
        GrpcWorkerCallAdapter adapter = new GrpcWorkerCallAdapter(client);
        InstallServiceRoleCommand install = new InstallServiceRoleCommand();
        install.setClusterId(5);
        install.setServiceName("OTELCOLLECTOR");
        GenerateServiceConfigCommand config = new GenerateServiceConfigCommand();
        config.setClusterId(5);
        config.setServiceName("OTELCOLLECTOR");
        ServiceRoleOperateCommand role = new ServiceRoleOperateCommand();
        role.setClusterId(5);
        role.setServiceName("OTELCOLLECTOR");

        DsCommandDispatchContext.run(identity, () -> {
            adapter.installServiceRole("host", install);
            adapter.configureServiceRole("host", config);
            adapter.startServiceRole("host", role);
            adapter.stopServiceRole("host", role);
            adapter.restartServiceRole("host", role);
        });
        assertThat(install.getDsCommandIdentity()).isEqualTo(identity);
        assertThat(config.getDsCommandIdentity()).isEqualTo(identity);
        assertThat(role.getDsCommandIdentity()).isEqualTo(identity);

        ServiceRoleOperateCommand wrongCluster = new ServiceRoleOperateCommand();
        wrongCluster.setClusterId(99);
        wrongCluster.setServiceName("OTELCOLLECTOR");
        ServiceRoleOperateCommand blankService = new ServiceRoleOperateCommand();
        blankService.setClusterId(5);
        blankService.setServiceName(" ");
        DsCommandDispatchContext.run(identity, () -> {
            assertThatThrownBy(() -> adapter.stopServiceRole("host", wrongCluster))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("does not match");
            assertThatThrownBy(() -> adapter.stopServiceRole("host", blankService))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("does not match");
        });
    }

    @Test
    void stopStartAndUpgradeHandlersPropagateClusterIdThroughCommandFence() throws Exception {
        WorkerCommandClient client = mock(WorkerCommandClient.class);
        when(client.stopServiceRole(eq("ddh-01"), any())).thenReturn(ExecResult.success("stopped"));
        when(client.startServiceRole(eq("ddh-01"), any())).thenReturn(ExecResult.success("started"));
        when(client.installServiceRole(eq("ddh-01"), any())).thenReturn(ExecResult.success("installed"));
        GrpcWorkerCallAdapter adapter = new GrpcWorkerCallAdapter(client);

        ClusterHostService hostService = mock(ClusterHostService.class);
        ClusterHostDO host = new ClusterHostDO();
        host.setHostname("ddh-01");
        host.setCpuArchitecture("x86_64");
        when(hostService.getClusterHostByHostname("ddh-01")).thenReturn(host);

        ServiceRoleInfo role = new ServiceRoleInfo();
        role.setClusterId(5);
        role.setFrameCode("DATACLUSTER-1.0");
        role.setParentName("OTELCOLLECTOR");
        role.setName("OtelCollector");
        role.setRoleType(ServiceRoleType.MASTER);
        role.setHostname("ddh-01");
        ArchInfo archInfo = new ArchInfo();
        archInfo.setPackageName("otelcol-contrib_0.157.0_linux_amd64.tar.gz");
        archInfo.setDecompressPackageName("otelcol-contrib_0.157.0");
        role.setArchInfoMap(Map.of("x86_64", archInfo));
        role.setCommandType(CommandType.UPGRADE_SERVICE);

        try (
                MockedStatic<Application> app = mockStatic(Application.class);
                MockedStatic<GlobalVariables> globals = mockStatic(GlobalVariables.class)) {
            app.when(() -> Application.getBean(WorkerCallAdapter.class)).thenReturn(adapter);
            app.when(() -> Application.getBean(ClusterHostService.class)).thenReturn(hostService);
            globals.when(() -> GlobalVariables.getVariables(5)).thenReturn(Map.of());

            DsCommandDispatchContext.run(identity, () -> {
                try {
                    assertThat(new ServiceStopHandler().handlerRequest(role).isSuccess()).isTrue();
                    assertThat(new ServiceUpgradeHandler().handlerRequest(role).isSuccess()).isTrue();
                    assertThat(new ServiceStartHandler().handlerRequest(role).isSuccess()).isTrue();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
        }

        ArgumentCaptor<ServiceRoleOperateCommand> stopCap = ArgumentCaptor.forClass(ServiceRoleOperateCommand.class);
        ArgumentCaptor<ServiceRoleOperateCommand> startCap = ArgumentCaptor.forClass(ServiceRoleOperateCommand.class);
        ArgumentCaptor<InstallServiceRoleCommand> installCap = ArgumentCaptor.forClass(InstallServiceRoleCommand.class);
        verify(client).stopServiceRole(eq("ddh-01"), stopCap.capture());
        verify(client).startServiceRole(eq("ddh-01"), startCap.capture());
        verify(client).installServiceRole(eq("ddh-01"), installCap.capture());
        assertThat(stopCap.getValue().getClusterId()).isEqualTo(5);
        assertThat(stopCap.getValue().getDsCommandIdentity()).isEqualTo(identity);
        assertThat(startCap.getValue().getClusterId()).isEqualTo(5);
        assertThat(startCap.getValue().getDsCommandIdentity()).isEqualTo(identity);
        assertThat(installCap.getValue().getClusterId()).isEqualTo(5);
        assertThat(installCap.getValue().getDsCommandIdentity()).isEqualTo(identity);
    }

    private static ServiceRoleOperateCommand role() {
        ServiceRoleOperateCommand role = new ServiceRoleOperateCommand();
        role.setServiceName("DS");
        role.setClusterId(5);
        return role;
    }

    private static ServiceUpgradeRequest request(ServiceUpgradeOperation operation) {
        return ServiceUpgradeRequest.newBuilder().setOperation(operation).setClusterId(5).setServiceInstanceId(17).setUpgradeId("upgrade").build();
    }
}
