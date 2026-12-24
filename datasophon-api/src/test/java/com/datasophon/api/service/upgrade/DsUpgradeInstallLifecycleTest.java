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
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datasophon.api.master.handler.service.ServiceConfigureHandler;
import com.datasophon.api.master.handler.service.ServiceStartHandler;
import com.datasophon.api.master.handler.service.ServiceStatusHandler;
import com.datasophon.api.master.handler.service.ServiceUpgradeHandler;
import com.datasophon.api.master.strategy.ServiceRoleExecutor;
import com.datasophon.api.master.strategy.StatefulFullStopUpgradeStrategy;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.ClusterInfoService;
import com.datasophon.api.service.ClusterServiceInstanceRoleGroupService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.ClusterServiceRoleGroupConfigService;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.service.ClusterServiceRoleInstanceWebuisService;
import com.datasophon.api.service.FrameServiceRoleService;
import com.datasophon.api.service.FrameServiceService;
import com.datasophon.api.service.cmd.ClusterServiceCommandHostCommandService;
import com.datasophon.api.service.cmd.ClusterServiceCommandHostService;
import com.datasophon.api.service.cmd.ClusterServiceCommandService;
import com.datasophon.api.service.dag.DAGService;
import com.datasophon.api.service.host.ClusterHostService;
import com.datasophon.api.service.upgrade.impl.ServiceUpgradeAdmissionServiceImpl;
import com.datasophon.api.service.upgrade.impl.ServiceUpgradeServiceImpl;
import com.datasophon.api.utils.ServiceCommandUtils;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.enums.ServiceRoleType;
import com.datasophon.common.model.ServiceNode;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.dao.entity.ClusterHostDO;
import com.datasophon.dao.entity.ClusterServiceRoleGroupConfig;
import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.grpc.api.ServiceUpgradeOperation;
import com.datasophon.grpc.api.ServiceUpgradeReply;
import com.datasophon.grpc.api.ServiceUpgradeRequest;
import com.datasophon.grpc.api.ServiceUpgradeResult;

import java.util.List;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedConstruction;

class DsUpgradeInstallLifecycleTest {

    static {
        System.setProperty("commonPropertiesLocation", java.nio.file.Path.of("..", "conf", "api.properties").toAbsolutePath().toString());
    }

    private static final Integer CLUSTER_ID = 5;
    private static final Integer SERVICE_INSTANCE_ID = 17;
    private static final Integer TARGET_FRAME_ID = 22;
    private static final String HOST = "new-master";
    private static final String COMMAND_ID = "install-command";
    private static final String UPGRADE_ID = "install-attempt";
    private static final String PACKAGE_SHA = "a".repeat(64);
    private static final String FINGERPRINT = "b".repeat(64);

    @Test
    void installNodeRequestsAllowMissingSourceAndCarryInitializeFingerprintIntoVerify() {
        Fixture fixture = new Fixture();
        ServiceUpgradeAttemptEntity attempt = installAttempt();
        ServiceRoleInfo role = targetMaster();

        ServiceUpgradeRequest initialize = fixture.service.nodeRequest(attempt,
                ServiceUpgradeOperation.INITIALIZE_SCHEMA, role);
        assertThat(initialize.getOperation()).isEqualTo(ServiceUpgradeOperation.INITIALIZE_SCHEMA);
        assertThat(initialize.getMigrationTimeoutSeconds()).isZero();
        assertThat(initialize.getCurrentInstallDir()).isEmpty();
        assertThat(initialize.getSourceProgramVersion()).isEmpty();
        assertThat(initialize.getTargetInstallDir()).isEqualTo("dolphinscheduler-3.4.3");
        assertThat(initialize.getTargetPackage()).isEqualTo("ds-3.4.3.tar.gz");
        assertThat(initialize.getTargetPackageSha256()).isEqualTo(PACKAGE_SHA);

        attempt.setSchemaFingerprint(FINGERPRINT);
        ServiceUpgradeRequest verify = fixture.service.nodeRequest(attempt, ServiceUpgradeOperation.VERIFY_SCHEMA, role);
        assertThat(verify.getExpectedSchemaFingerprint()).isEqualTo(FINGERPRINT);
        assertThat(verify.getTargetPackage()).isEqualTo("ds-3.4.3.tar.gz");
        assertThat(verify.getTargetPackageSha256()).isEqualTo(PACKAGE_SHA);
    }

    @Test
    void onlySchemaMutationsCarryThePinnedPolicyTimeout() throws Exception {
        Fixture fixture = new Fixture();
        var target = fixture.frameServices.getById(TARGET_FRAME_ID);
        var attempt = installAttempt();
        var role = targetMaster();
        for (String policy : List.of("schemaUpgrade", "upgradePolicy")) {
            for (int seconds : List.of(60, 1200, 86400)) {
                target.setServiceJson("""
                        {"name":"DS","version":"3.4.3","%s":{"migrationTimeoutSeconds":%d}}
                        """.formatted(policy, seconds));
                for (var op : List.of(ServiceUpgradeOperation.INITIALIZE_SCHEMA, ServiceUpgradeOperation.MIGRATE_SCHEMA,
                        ServiceUpgradeOperation.VERIFY_SCHEMA, ServiceUpgradeOperation.PREPARE_NODE)) {
                    var request = fixture.service.nodeRequest(attempt, op, role);
                    boolean mutation = op == ServiceUpgradeOperation.INITIALIZE_SCHEMA || op == ServiceUpgradeOperation.MIGRATE_SCHEMA;
                    assertThat(ServiceUpgradeRequest.parseFrom(request.toByteArray()).getMigrationTimeoutSeconds())
                            .as("%s %s", policy, op).isEqualTo(mutation ? seconds : 0);
                }
            }
        }
    }

    @Test
    void admissionRejectsOutOfRangeTimeoutFromPersistedDefinitions() {
        Fixture fixture = new Fixture();
        var target = fixture.frameServices.getById(TARGET_FRAME_ID);
        for (String policy : List.of("schemaUpgrade", "upgradePolicy")) {
            for (String timeout : List.of("0", "59", "86401", "60.5")) {
                target.setServiceJson("""
                        {"name":"DS","version":"3.4.3","%s":{"migrationTimeoutSeconds":%s}}
                        """.formatted(policy, timeout));
                assertThatThrownBy(() -> fixture.admission.resolvePolicy(target))
                        .hasMessageContaining("migrationTimeoutSeconds");
            }
        }
    }

    @Test
    void wrongVerifyFingerprintBlocksPublicInstallStrategyBeforeStart() throws Exception {
        Fixture fixture = new Fixture();
        ServiceUpgradeServiceImpl upgrades = spy(fixture.service);
        ServiceUpgradeAttemptEntity attempt = installAttempt();
        doReturn(attempt).when(upgrades).beginDeployment(COMMAND_ID);
        doNothing().when(upgrades).assertCommandAllowed(any(), any(), any());
        doNothing().when(upgrades).assertTargetRolesMatch(eq(attempt), any());
        doNothing().when(upgrades).pinNodePlan(attempt);
        doNothing().when(upgrades).restoreTargetRoleGroupCache(attempt);
        doNothing().when(upgrades).openCommandFence(attempt, COMMAND_ID);
        doReturn(FINGERPRINT).when(upgrades).inspectInstallDatabase(eq(attempt), any(), eq(COMMAND_ID));
        doReturn(java.util.Map.of()).when(upgrades).targetConfigFileMap(eq(attempt), nullable(ClusterServiceRoleGroupConfig.class));
        doNothing().when(upgrades).advance(anyString(), any(), any(), anyString());
        doNothing().when(upgrades).finish(anyString(), any(), any(), anyString(), anyString());
        doNothing().when(upgrades).recordOperation(anyString(), anyString(), nullable(String.class),
                nullable(String.class), anyString(), nullable(ServiceUpgradeReply.class));
        doNothing().when(upgrades).updateObservedSchema(anyString(), anyString(), anyString());
        doNothing().when(upgrades).stopWithFailure(anyString(), anyBoolean(), anyString(), anyString());

        when(fixture.workerCalls.executeServiceUpgrade(eq(HOST), any(ServiceUpgradeRequest.class), anyLong()))
                .thenAnswer(invocation -> {
                    ServiceUpgradeRequest request = invocation.getArgument(1);
                    if (request.getOperation() == ServiceUpgradeOperation.INITIALIZE_SCHEMA) {
                        return schemaReply(ServiceUpgradeResult.SCHEMA_INITIALIZED, FINGERPRINT);
                    }
                    return schemaReply(ServiceUpgradeResult.SCHEMA_VERIFIED, "c".repeat(64));
                });
        ServiceRoleExecutor roleExecutor = mock(ServiceRoleExecutor.class);
        StatefulFullStopUpgradeStrategy strategy = new StatefulFullStopUpgradeStrategy(upgrades,
                fixture.workerCalls, roleExecutor, mock(ClusterServiceRoleGroupConfigService.class));
        ServiceRoleInfo role = targetMaster();
        ServiceNode node = new ServiceNode();
        node.setServiceName("DS");
        node.setCommandType(CommandType.INSTALL_SERVICE);
        node.setCommandId(COMMAND_ID);
        node.setMasterRoles(List.of(role));

        try (
                MockedConstruction<ServiceUpgradeHandler> installHandlers = mockConstruction(
                        ServiceUpgradeHandler.class, (handler, context) -> when(handler.handlerRequest(any())).thenReturn(ExecResult.success("installed")));
                MockedConstruction<ServiceConfigureHandler> configureHandlers = mockConstruction(
                        ServiceConfigureHandler.class, (handler, context) -> when(handler.handlerRequest(any())).thenReturn(ExecResult.success("configured")));
                MockedConstruction<ServiceStartHandler> startHandlers = mockConstruction(ServiceStartHandler.class,
                        (handler, context) -> when(handler.handlerRequest(any()))
                                .thenReturn(ExecResult.success("started")));
                MockedConstruction<ServiceStatusHandler> statusHandlers = mockConstruction(ServiceStatusHandler.class,
                        (handler, context) -> when(handler.handlerRequest(any()))
                                .thenReturn(ExecResult.success("running")))) {
            assertThatThrownBy(() -> strategy.execute(node))
                    .isInstanceOf(com.datasophon.api.exceptions.BusinessException.class)
                    .hasMessageContaining("VERIFY_SCHEMA");

            assertThat(startHandlers.constructed()).isEmpty();
            assertThat(statusHandlers.constructed()).isEmpty();
            assertThat(installHandlers.constructed()).hasSize(1);
            assertThat(configureHandlers.constructed()).hasSize(1);
        }

        ArgumentCaptor<ServiceUpgradeRequest> requests = ArgumentCaptor.forClass(ServiceUpgradeRequest.class);
        verify(fixture.workerCalls, org.mockito.Mockito.times(2)).executeServiceUpgrade(eq(HOST), requests.capture(), anyLong());
        List<ServiceUpgradeRequest> dispatched = requests.getAllValues();
        assertThat(dispatched).extracting(ServiceUpgradeRequest::getOperation)
                .containsExactly(ServiceUpgradeOperation.INITIALIZE_SCHEMA, ServiceUpgradeOperation.VERIFY_SCHEMA);
        assertThat(dispatched.get(1).getExpectedSchemaFingerprint()).isEqualTo(FINGERPRINT);
    }

    @Test
    void publicInstallStrategyCompletesInitializeVerifyStartAndMetadataPath() throws Exception {
        Fixture fixture = new Fixture();
        ServiceUpgradeServiceImpl upgrades = spy(fixture.service);
        ServiceUpgradeAttemptEntity attempt = installAttempt();
        doReturn(attempt).when(upgrades).beginDeployment(COMMAND_ID);
        doNothing().when(upgrades).assertCommandAllowed(any(), any(), any());
        doNothing().when(upgrades).assertTargetRolesMatch(eq(attempt), any());
        doNothing().when(upgrades).pinNodePlan(attempt);
        doNothing().when(upgrades).restoreTargetRoleGroupCache(attempt);
        doNothing().when(upgrades).openCommandFence(attempt, COMMAND_ID);
        doReturn(FINGERPRINT).when(upgrades).inspectInstallDatabase(eq(attempt), any(), eq(COMMAND_ID));
        doReturn(java.util.Map.of()).when(upgrades).targetConfigFileMap(eq(attempt), nullable(ClusterServiceRoleGroupConfig.class));
        doNothing().when(upgrades).advance(anyString(), any(), any(), anyString());
        doNothing().when(upgrades).finish(anyString(), any(), any(), anyString(), anyString());
        doNothing().when(upgrades).recordOperation(anyString(), anyString(), nullable(String.class),
                nullable(String.class), anyString(), nullable(ServiceUpgradeReply.class));
        doNothing().when(upgrades).updateObservedSchema(anyString(), anyString(), anyString());
        doNothing().when(upgrades).stopWithFailure(anyString(), anyBoolean(), anyString(), anyString());
        when(fixture.workerCalls.executeServiceUpgrade(eq(HOST), any(ServiceUpgradeRequest.class), anyLong()))
                .thenAnswer(invocation -> {
                    ServiceUpgradeRequest request = invocation.getArgument(1);
                    return schemaReply(request.getOperation() == ServiceUpgradeOperation.INITIALIZE_SCHEMA
                            ? ServiceUpgradeResult.SCHEMA_INITIALIZED
                            : ServiceUpgradeResult.SCHEMA_VERIFIED, FINGERPRINT);
                });
        StatefulFullStopUpgradeStrategy strategy = new StatefulFullStopUpgradeStrategy(upgrades,
                fixture.workerCalls, mock(ServiceRoleExecutor.class), mock(ClusterServiceRoleGroupConfigService.class));
        ServiceRoleInfo role = targetMaster();
        ServiceNode node = new ServiceNode();
        node.setServiceName("DS");
        node.setCommandType(CommandType.INSTALL_SERVICE);
        node.setCommandId(COMMAND_ID);
        node.setMasterRoles(List.of(role));

        try (
                var commandUtils = org.mockito.Mockito.mockStatic(ServiceCommandUtils.class);
                MockedConstruction<ServiceUpgradeHandler> installHandlers = mockConstruction(
                        ServiceUpgradeHandler.class, (handler, context) -> when(handler.handlerRequest(any())).thenReturn(ExecResult.success("installed")));
                MockedConstruction<ServiceConfigureHandler> configureHandlers = mockConstruction(
                        ServiceConfigureHandler.class, (handler, context) -> when(handler.handlerRequest(any())).thenReturn(ExecResult.success("configured")));
                MockedConstruction<ServiceStartHandler> startHandlers = mockConstruction(ServiceStartHandler.class,
                        (handler, context) -> when(handler.handlerRequest(any()))
                                .thenReturn(ExecResult.success("started")));
                MockedConstruction<ServiceStatusHandler> statusHandlers = mockConstruction(ServiceStatusHandler.class,
                        (handler, context) -> when(handler.handlerRequest(any()))
                                .thenReturn(ExecResult.success("running")))) {
            strategy.execute(node);

            assertThat(installHandlers.constructed()).hasSize(1);
            assertThat(configureHandlers.constructed()).hasSize(1);
            assertThat(startHandlers.constructed()).hasSize(1);
            assertThat(statusHandlers.constructed()).hasSize(1);
        }

        verify(upgrades).finish(UPGRADE_ID, ServiceUpgradePhase.STARTING_TARGET,
                ServiceUpgradePhase.SUCCEEDED, "START_TARGET", "SUCCEEDED");
        ArgumentCaptor<ServiceUpgradeRequest> requests = ArgumentCaptor.forClass(ServiceUpgradeRequest.class);
        verify(fixture.workerCalls, org.mockito.Mockito.times(2)).executeServiceUpgrade(eq(HOST), requests.capture(), anyLong());
        assertThat(requests.getAllValues()).extracting(ServiceUpgradeRequest::getOperation)
                .containsExactly(ServiceUpgradeOperation.INITIALIZE_SCHEMA, ServiceUpgradeOperation.VERIFY_SCHEMA);
        assertThat(requests.getAllValues().get(1).getExpectedSchemaFingerprint()).isEqualTo(FINGERPRINT);
    }

    private static ServiceUpgradeReply schemaReply(ServiceUpgradeResult result, String fingerprint) {
        return ServiceUpgradeReply.newBuilder().setUpgradeId(UPGRADE_ID).setResult(result)
                .setSchemaVersion("3.4.3").setSchemaFingerprint(fingerprint)
                .setTargetPackageSha256(PACKAGE_SHA).build();
    }

    private static ServiceUpgradeAttemptEntity installAttempt() {
        ServiceUpgradeAttemptEntity attempt = new ServiceUpgradeAttemptEntity();
        attempt.setUpgradeId(UPGRADE_ID);
        attempt.setClusterId(CLUSTER_ID);
        attempt.setServiceInstanceId(SERVICE_INSTANCE_ID);
        attempt.setServiceName("DS");
        attempt.setUpgradeMode("STATEFUL_FULL_STOP");
        attempt.setOperationKind("INSTALL");
        attempt.setPhase(ServiceUpgradePhase.PREPARED.name());
        attempt.setCommandId(COMMAND_ID);
        attempt.setTargetFrameServiceId(TARGET_FRAME_ID);
        attempt.setTargetProgramVersion("3.4.3");
        attempt.setTargetDdlMd5("target-ddl");
        attempt.setTargetPackageSha256(PACKAGE_SHA);
        attempt.setNodePlanJson("{\"" + HOST + "\":{\"nodeKind\":\"ADDED\",\"currentInstallDir\":\"\","
                + "\"targetInstallDir\":\"dolphinscheduler-3.4.3\",\"stableLink\":\"ds\"}}");
        attempt.setNodeStateJson("{}");
        attempt.setOperationHistoryJson("[]");
        return attempt;
    }

    private static ServiceRoleInfo targetMaster() {
        ServiceRoleInfo role = new ServiceRoleInfo();
        role.setName("MasterServer");
        role.setParentName("DS");
        role.setRoleType(ServiceRoleType.MASTER);
        role.setHostname(HOST);
        role.setClusterId(CLUSTER_ID);
        role.setServiceInstanceId(SERVICE_INSTANCE_ID);
        role.setCommandType(CommandType.INSTALL_SERVICE);
        return role;
    }

    private static class Fixture {

        private final ServiceUpgradeAttemptStore attempts = mock(ServiceUpgradeAttemptStore.class);
        private final WorkerCallAdapter workerCalls = mock(WorkerCallAdapter.class);
        private final FrameServiceService frameServices = mock(FrameServiceService.class);
        private final ClusterHostService hosts = mock(ClusterHostService.class);
        private final ServiceMigrationAdapter migrationAdapter = mock(ServiceMigrationAdapter.class);
        private final ServiceUpgradeAdmissionService admission = new ServiceUpgradeAdmissionServiceImpl(
                attempts, mock(ClusterInfoService.class), mock(ClusterServiceInstanceService.class),
                mock(ClusterServiceRoleInstanceService.class), mock(ClusterServiceInstanceRoleGroupService.class),
                mock(ClusterServiceRoleGroupConfigService.class), frameServices, mock(FrameServiceRoleService.class),
                hosts, mock(ClusterServiceCommandService.class), mock(ClusterServiceCommandHostService.class),
                mock(ClusterServiceCommandHostCommandService.class), mock(DAGService.class),
                null, null, workerCalls, List.of(migrationAdapter));
        private final ServiceUpgradeServiceImpl service = new ServiceUpgradeServiceImpl(attempts, admission,
                mock(ServiceUpgradeRecoveryService.class), mock(ClusterServiceRoleInstanceService.class),
                mock(ClusterServiceRoleInstanceWebuisService.class));

        private Fixture() {
            when(migrationAdapter.supports("DS")).thenReturn(true);
            when(attempts.withExecutionLock(eq(SERVICE_INSTANCE_ID), any()))
                    .thenAnswer(invocation -> invocation.getArgument(1, Supplier.class).get());
            FrameServiceEntity target = new FrameServiceEntity()
                    .setId(TARGET_FRAME_ID)
                    .setServiceName("DS")
                    .setServiceVersion("3.4.3")
                    .setServiceJson("{\"name\":\"DS\",\"version\":\"3.4.3\","
                            + "\"roles\":[],\"dependencies\":[],\"schemaUpgrade\":{"
                            + "\"minimumSourceVersion\":\"3.4.0\",\"packageSha256\":\""
                            + PACKAGE_SHA + "\"}}")
                    .setServiceJsonMd5("target-ddl")
                    .setArch("{\"amd64\":{\"packageName\":\"ds-3.4.3.tar.gz\","
                            + "\"decompressPackageName\":\"dolphinscheduler-3.4.3\"}}");
            when(frameServices.getById(TARGET_FRAME_ID)).thenReturn(target);
            ClusterHostDO host = new ClusterHostDO();
            host.setHostname(HOST);
            host.setCpuArchitecture("amd64");
            when(hosts.getClusterHostByHostname(HOST)).thenReturn(host);
        }
    }
}
