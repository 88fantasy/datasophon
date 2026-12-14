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
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.datasophon.api.dto.upgrade.ServiceUpgradeCandidateResponse.Candidate;
import com.datasophon.api.dto.upgrade.ServiceUpgradePrepareRequest;
import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.master.DAGExecutor;
import com.datasophon.api.service.ClusterInfoService;
import com.datasophon.api.service.ClusterServiceInstanceRoleGroupService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.service.FrameServiceRoleService;
import com.datasophon.api.service.FrameServiceService;
import com.datasophon.api.service.cmd.ClusterServiceCommandHostCommandService;
import com.datasophon.api.service.cmd.ClusterServiceCommandHostService;
import com.datasophon.api.service.cmd.ClusterServiceCommandService;
import com.datasophon.api.service.dag.DAGService;
import com.datasophon.api.service.host.ClusterHostService;
import com.datasophon.api.service.upgrade.impl.ServiceUpgradeAdmissionServiceImpl;
import com.datasophon.api.utils.ServiceCommandUtils;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.model.ServiceNode;
import com.datasophon.dao.entity.ClusterHostDO;
import com.datasophon.dao.entity.ClusterInfoEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceRoleGroup;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.dao.entity.FrameServiceRoleEntity;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.dao.entity.cmd.ClusterServiceCommandEntity;
import com.datasophon.dao.entity.cmd.ClusterServiceCommandHostCommandEntity;
import com.datasophon.dao.entity.cmd.ClusterServiceCommandHostEntity;
import com.datasophon.dao.entity.dag.NodeDefinitionEntity;
import com.datasophon.dao.enums.ClusterArchType;
import com.datasophon.dao.enums.RoleType;
import com.datasophon.dao.enums.ServiceState;
import com.datasophon.grpc.api.ServiceUpgradeReply;
import com.datasophon.grpc.api.ServiceUpgradeResult;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper;

@ExtendWith(MockitoExtension.class)
class ServiceUpgradeExecuteTest {

    @Mock
    private ServiceUpgradeAttemptStore attempts;
    @Mock
    private ClusterInfoService clusters;
    @Mock
    private ClusterServiceInstanceRoleGroupService roleGroups;
    @Mock
    private ClusterServiceRoleInstanceService roleInstances;
    @Mock
    private FrameServiceService frameServices;
    @Mock
    private FrameServiceRoleService frameServiceRoles;
    @Mock
    private ClusterServiceCommandService commandService;
    @Mock
    private ClusterServiceCommandHostService commandHostService;
    @Mock
    private ClusterServiceCommandHostCommandService hostCommandService;
    @Mock
    private DAGService dagService;
    @Mock
    private ClusterHostService hosts;
    @Mock
    private PlatformTransactionManager transactionManager;
    @Mock
    private DAGExecutor dagExecutor;
    @Mock
    private ClusterServiceInstanceService serviceInstances;
    @InjectMocks
    private ServiceUpgradeAdmissionServiceImpl admission;

    private static final String OTEL_SHA = "d33177515a244a2393f03ffd66ab3e68a8fc11a56bc145ec4d0ca2644ee95504";
    private static final String DS_SHA = "ce60f2be4985de3aa9e643a2dda6b4b14013f6b853e8b1759e6782425e0dc7da";
    private static final String OTHER_SHA = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    @Test
    void ordinaryLifecycleGuardFollowsTheActiveAttemptAndTheBoundDefinitionPolicy() {
        when(attempts.findActive(17)).thenReturn(new ServiceUpgradeAttemptEntity());
        assertThat(admission.requiresLifecycleGuard(17)).isTrue();
        verifyNoInteractions(serviceInstances, frameServices);
        when(attempts.findActive(17)).thenReturn(null);
        ClusterServiceInstanceEntity instance = new ClusterServiceInstanceEntity();
        instance.setFrameServiceId(23);
        when(serviceInstances.getById(17)).thenReturn(instance);
        FrameServiceEntity definition = new FrameServiceEntity();
        definition.setServiceVersion("3.8.4");
        definition.setServiceJson("{\"name\":\"ZOOKEEPER\",\"version\":\"3.8.4\",\"upgradePolicy\":{\"mode\":\"STATELESS_DIRECT\"}}");
        when(frameServices.getById(23)).thenReturn(definition);
        assertThat(admission.requiresLifecycleGuard(17)).isTrue();
        definition.setServiceJson("{\"name\":\"ZOOKEEPER\",\"version\":\"3.8.4\"}");
        assertThat(admission.requiresLifecycleGuard(17)).isFalse();
    }

    @Test
    void missingTopologyRollsBackCommandAndAttemptBindingWithoutDispatchingDag() {
        var cluster = new ClusterInfoEntity();
        cluster.setId(5);
        cluster.setArchType(ClusterArchType.physical);
        cluster.setClusterCode("phase4-execute-test");
        doReturn(cluster).when(clusters).getById(5);
        var instance = new ClusterServiceInstanceEntity();
        instance.setId(17);
        instance.setServiceName("DS");
        when(attempts.lockServiceInstance(17)).thenReturn(instance);
        var attempt = new ServiceUpgradeAttemptEntity();
        attempt.setUpgradeId("u");
        attempt.setServiceInstanceId(17);
        attempt.setClusterId(5);
        attempt.setOperationKind("UPGRADE");
        attempt.setPhase("PREPARED");
        attempt.setTargetFrameServiceId(23);
        attempt.setTargetDdlMd5("digest");
        when(attempts.findByUpgradeId("u")).thenReturn(attempt);
        when(attempts.withExecutionLock(eq(17), any())).thenAnswer(call -> call.<Supplier<?>>getArgument(1).get());
        var target = new FrameServiceEntity();
        target.setId(23);
        target.setServiceVersion("3.4.3");
        target.setServiceJsonMd5("digest");
        doReturn(target).when(frameServices).getById(23);
        var defaultGroup = new ClusterServiceInstanceRoleGroup();
        defaultGroup.setId(8);
        when(roleGroups.getDefaultRoleGroupByServiceInstanceId(17)).thenReturn(defaultGroup);
        when(roleInstances.getServiceRoleInstanceListByServiceId(17)).thenReturn(new ArrayList<>());
        when(frameServiceRoles.getAllServiceRoleList(23)).thenReturn(new ArrayList<>());
        when(commandService.save(any())).thenReturn(true);
        var transaction = mock(TransactionStatus.class);
        when(transactionManager.getTransaction(any())).thenReturn(transaction);

        var command = new ClusterServiceCommandEntity();
        command.setCommandId("cmd");
        try (var commandFactory = mockStatic(ServiceCommandUtils.class)) {
            commandFactory.when(() -> ServiceCommandUtils.generateCommandEntity(5, CommandType.UPGRADE_SERVICE, "DS"))
                    .thenReturn(command);
            assertThatThrownBy(() -> admission.executeUpgrade(5, "u", "operator"))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("缺少可升级角色主机拓扑");
        }

        var order = inOrder(attempts, transactionManager, commandService);
        order.verify(attempts).withExecutionLock(eq(17), any());
        order.verify(transactionManager).getTransaction(any());
        order.verify(commandService).save(argThat(cmd -> cmd.getServiceInstanceId() == 17
                && "operator".equals(cmd.getCreateBy())));
        order.verify(attempts).bindDeployment(eq("u"), eq(23), eq("3.4.3"), eq("digest"), eq("cmd"));
        order.verify(transactionManager).rollback(transaction);
        verifyNoInteractions(dagService, dagExecutor);
    }

    @Test
    @SuppressWarnings("unchecked")
    void executeUpgradePropagatesCreateDecompressDirIntoSerializedDagNode() {
        var cluster = new ClusterInfoEntity();
        cluster.setId(1);
        cluster.setArchType(ClusterArchType.physical);
        cluster.setClusterCode("phase6-otel-test");
        doReturn(cluster).when(clusters).getById(1);

        var instance = new ClusterServiceInstanceEntity();
        instance.setId(30);
        instance.setServiceName("OTELCOLLECTOR");
        when(attempts.lockServiceInstance(30)).thenReturn(instance);

        var attempt = new ServiceUpgradeAttemptEntity();
        attempt.setUpgradeId("otel-u1");
        attempt.setServiceInstanceId(30);
        attempt.setClusterId(1);
        attempt.setServiceName("OTELCOLLECTOR");
        attempt.setUpgradeMode("STATELESS_DIRECT");
        attempt.setOperationKind("UPGRADE");
        attempt.setPhase("PREPARED");
        attempt.setTargetFrameServiceId(23);
        attempt.setTargetDdlMd5("md5-0157");
        attempt.setTargetPackageSha256("a".repeat(64));
        when(attempts.findByUpgradeId("otel-u1")).thenReturn(attempt);
        when(attempts.withExecutionLock(eq(30), any())).thenAnswer(call -> call.<Supplier<?>>getArgument(1).get());

        var target = new FrameServiceEntity();
        target.setId(23);
        target.setFrameCode("DATACLUSTER-1.0");
        target.setServiceName("OTELCOLLECTOR");
        target.setServiceVersion("0.157.0");
        target.setMetaPath("0.157.0");
        target.setServiceJsonMd5("md5-0157");
        target.setArch("""
                {
                  "x86_64": {
                    "packageName": "otelcol-contrib_0.157.0_linux_amd64.tar.gz",
                    "decompressPackageName": "otelcol-contrib_0.157.0"
                  }
                }
                """);
        target.setServiceJson("""
                {
                  "name": "OTELCOLLECTOR",
                  "version": "0.157.0",
                  "createDecompressDir": true,
                  "arch": {
                    "x86_64": {
                      "packageName": "otelcol-contrib_0.157.0_linux_amd64.tar.gz",
                      "decompressPackageName": "otelcol-contrib_0.157.0"
                    }
                  }
                }
                """);
        doReturn(target).when(frameServices).getById(23);

        var defaultGroup = new ClusterServiceInstanceRoleGroup();
        defaultGroup.setId(9);
        when(roleGroups.getDefaultRoleGroupByServiceInstanceId(30)).thenReturn(defaultGroup);

        var installedRole = new ClusterServiceRoleInstanceEntity();
        installedRole.setServiceRoleName("OtelCollector");
        installedRole.setHostname("phase6-worker");
        ClusterHostDO host = new ClusterHostDO();
        host.setCpuArchitecture("x86_64");
        when(hosts.getClusterHostByHostname("phase6-worker")).thenReturn(host);
        when(roleInstances.getServiceRoleInstanceListByServiceId(30)).thenReturn(new ArrayList<>(List.of(installedRole)));

        var roleDef = new FrameServiceRoleEntity();
        roleDef.setServiceRoleName("OtelCollector");
        roleDef.setServiceRoleType(RoleType.WORKER);
        roleDef.setServiceRoleJson("""
                {
                  "name": "OtelCollector",
                  "roleType": "worker"
                }
                """);
        when(frameServiceRoles.getAllServiceRoleList(23)).thenReturn(new ArrayList<>(List.of(roleDef)));

        when(commandService.save(any())).thenReturn(true);
        when(commandHostService.saveBatch(any())).thenReturn(true);
        when(hostCommandService.saveBatch(any())).thenReturn(true);
        when(dagService.saveDAG(eq(1), any())).thenReturn("dag-1");
        var transaction = mock(TransactionStatus.class);
        when(transactionManager.getTransaction(any())).thenReturn(transaction);

        var cmd = new ClusterServiceCommandEntity();
        cmd.setCommandId("cmd-otel-1");
        var hostEntity = new ClusterServiceCommandHostEntity();
        hostEntity.setHostname("phase6-worker");
        var hostCmd = new ClusterServiceCommandHostCommandEntity();
        hostCmd.setHostCommandId("hcmd-1");
        hostCmd.setHostname("phase6-worker");
        hostCmd.setServiceRoleName("OtelCollector");
        hostCmd.setCommandType(CommandType.UPGRADE_SERVICE.getValue());

        try (var commandFactory = mockStatic(ServiceCommandUtils.class)) {
            commandFactory.when(() -> ServiceCommandUtils.generateCommandEntity(1, CommandType.UPGRADE_SERVICE, "OTELCOLLECTOR"))
                    .thenReturn(cmd);
            commandFactory.when(() -> ServiceCommandUtils.generateCommandHostEntity("cmd-otel-1", "phase6-worker"))
                    .thenReturn(hostEntity);
            commandFactory.when(() -> ServiceCommandUtils.generateCommandHostCommandEntity(
                    CommandType.UPGRADE_SERVICE, "cmd-otel-1", "OtelCollector", RoleType.WORKER, hostEntity))
                    .thenReturn(hostCmd);

            admission.executeUpgrade(1, "otel-u1", "admin");
        }

        ArgumentCaptor<List<NodeDefinitionEntity>> nodesCaptor = ArgumentCaptor.forClass(List.class);
        verify(dagService).saveNodes(eq("dag-1"), nodesCaptor.capture());
        ServiceNode savedNode = JSONObject.parseObject(nodesCaptor.getValue().get(0).getNodeConfig(), ServiceNode.class);
        assertThat(savedNode.getWorkerRoles()).hasSize(1);
        assertThat(savedNode.getWorkerRoles().get(0).getCreateDecompressDir()).isTrue();
        assertThat(savedNode.getWorkerRoles().get(0).getMetaPath()).isEqualTo("0.157.0");
    }

    @Test
    void candidatesAndPrepareRejectUndeclaredOrUnsignedUpgradePolicies() {
        Candidate doris = candidate("DORIS", "2.1.0", "2.1.6", "{\"name\":\"DORIS\",\"version\":\"2.1.6\"}");
        Candidate kafka = candidate("KAFKA", "3.4.0", "3.6.0", "{\"name\":\"KAFKA\",\"version\":\"3.6.0\"}");
        Candidate missingMode = candidate("KAFKA", "3.4.0", "3.6.0", """
                {"name":"KAFKA","version":"3.6.0","upgradePolicy":{"mode":null,"packageSha256":"%s"}}
                """.formatted(OTHER_SHA));
        Candidate missingSha = candidate("OTELCOLLECTOR", "0.156.0", "0.157.0", """
                {"name":"OTELCOLLECTOR","version":"0.157.0","upgradePolicy":{"mode":"STATELESS_DIRECT"}}
                """);
        Candidate invalidSha = candidate("OTELCOLLECTOR", "0.156.0", "0.157.0", """
                {"name":"OTELCOLLECTOR","version":"0.157.0","upgradePolicy":{"mode":"STATELESS_DIRECT","packageSha256":"abcd"}}
                """);

        assertThat(doris.isCompatible()).isFalse();
        assertThat(doris.getIncompatibleReason()).isEqualTo("目标版本 DDL 未声明 upgradePolicy，暂不支持平台自动升级");
        assertThat(kafka.getIncompatibleReason()).isEqualTo(doris.getIncompatibleReason());
        assertThat(missingMode.getIncompatibleReason()).isEqualTo("目标版本 upgradePolicy 缺少有效的 mode 配置");
        assertThat(missingSha.getIncompatibleReason()).isEqualTo("目标版本 DDL 缺少有效的 upgradePolicy.packageSha256");
        assertThat(invalidSha.getIncompatibleReason()).isEqualTo(missingSha.getIncompatibleReason());

        assertThatThrownBy(() -> prepare("KAFKA", "3.4.0", "3.6.0",
                "{\"name\":\"KAFKA\",\"version\":\"3.6.0\"}", false, null, false))
                .isInstanceOf(BusinessException.class)
                .hasMessage("目标版本 DDL 未声明 upgradePolicy，暂不支持平台自动升级");
        assertThatThrownBy(() -> prepare("OTELCOLLECTOR", "0.156.0", "0.157.0", """
                {"name":"OTELCOLLECTOR","version":"0.157.0","upgradePolicy":{"mode":"STATELESS_DIRECT"}}
                """, false, null, false))
                .isInstanceOf(BusinessException.class)
                .hasMessage("目标版本 DDL 缺少有效的 upgradePolicy.packageSha256");
        verify(attempts, never()).createAfterAdmission(any());
    }

    @Test
    void candidatesRejectRollingButAllowDeclaredFullStopWithoutSchemaAdapter() {
        Candidate rolling = candidate("KAFKA", "3.4.0", "3.6.0", """
                {"name":"KAFKA","version":"3.6.0","upgradePolicy":{"mode":"ROLLING_STATEFUL","packageSha256":"%s"}}
                """.formatted(OTHER_SHA));
        Candidate hive = candidate("HIVE", "3.1.3", "4.0.0", """
                {"name":"HIVE","version":"4.0.0","upgradePolicy":{"mode":"STATEFUL_FULL_STOP","packageSha256":"%s"}}
                """.formatted(OTHER_SHA));

        assertThat(rolling.isCompatible()).isFalse();
        assertThat(rolling.getIncompatibleReason()).isEqualTo("当前平台尚未实现 ROLLING_STATEFUL 滚动升级策略");
        assertThat(hive.isCompatible()).isTrue();

        assertThat(prepare("HIVE", "3.1.3", "4.0.0", """
                {"name":"HIVE","version":"4.0.0","upgradePolicy":{"mode":"STATEFUL_FULL_STOP","packageSha256":"%s"}}
                """.formatted(OTHER_SHA), true, null, true).getPhase()).isEqualTo("PREPARED");
    }

    @Test
    void otelAndDsDefinitionsWithRealDigestsStillPrepare() {
        String otelJson = """
                {"name":"OTELCOLLECTOR","version":"0.157.0","upgradePolicy":{"mode":"STATELESS_DIRECT","minSourceVersion":"0.156.0","packageSha256":"%s","requiresAcceptance":true}}
                """.formatted(OTEL_SHA);
        var otel = prepare("OTELCOLLECTOR", "0.156.0", "0.157.0", otelJson, false, null, true);
        assertThat(otel.getPhase()).isEqualTo("PREPARED");
        assertThat(otel.getTargetPackageSha256()).isEqualTo(OTEL_SHA);
        assertThat(candidate("OTELCOLLECTOR", "0.156.0", "0.157.0", otelJson).isCompatible()).isTrue();

        ServiceMigrationAdapter adapter = mock(ServiceMigrationAdapter.class);
        when(adapter.supports(any())).thenAnswer(call -> "DS".equalsIgnoreCase(call.getArgument(0)));
        when(adapter.inspectBeforeMutation(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(ServiceUpgradeReply.newBuilder()
                        .setSchemaVersion("3.4.1")
                        .setSchemaFingerprint("f".repeat(64))
                        .setResult(ServiceUpgradeResult.SCHEMA_VERSION_READ)
                        .build());
        String dsJson = """
                {"name":"DS","version":"3.4.3","schemaUpgrade":{"minimumSourceVersion":"3.0.0","packageSha256":"%s"}}
                """.formatted(DS_SHA);
        var ds = prepare("DS", "3.4.1", "3.4.3", dsJson, true, adapter, true);
        assertThat(ds.getPhase()).isEqualTo("PREPARED");
        assertThat(ds.getTargetPackageSha256()).isEqualTo(DS_SHA);
        assertThat(candidate("DS", "3.4.1", "3.4.3", dsJson).isCompatible()).isTrue();
    }

    private Candidate candidate(String serviceName, String currentVersion, String targetVersion, String targetJson) {
        physicalCluster();
        var instance = new ClusterServiceInstanceEntity();
        instance.setId(17);
        instance.setClusterId(5);
        instance.setServiceName(serviceName);
        instance.setFrameServiceId(11);
        when(serviceInstances.getById(17)).thenReturn(instance);
        FrameServiceEntity current = definition(11, serviceName, currentVersion, "{\"name\":\"" + serviceName
                + "\",\"version\":\"" + currentVersion + "\"}");
        FrameServiceEntity target = definition(23, serviceName, targetVersion, targetJson);
        when(frameServices.getById(11)).thenReturn(current);
        target.setArch(arch(targetVersion));
        var host = new ClusterHostDO();
        host.setHostname("node-1");
        host.setCpuArchitecture("x86_64");
        when(hosts.getHostListByClusterId(5)).thenReturn(List.of(host));
        stubVersions(current, target);
        return admission.candidates(5, 17).getCandidates().get(0);
    }

    private com.datasophon.api.dto.upgrade.ServiceUpgradeStatusResponse prepare(String serviceName, String currentVersion,
                                                                                String targetVersion, String targetJson,
                                                                                boolean backup, ServiceMigrationAdapter adapter,
                                                                                boolean reachInstall) {
        physicalCluster();
        ReflectionTestUtils.setField(admission, "migrationAdapters", adapter == null ? List.of() : List.of(adapter));
        when(attempts.withExecutionLock(eq(17), any())).thenAnswer(call -> call.<Supplier<?>>getArgument(1).get());
        var instance = new ClusterServiceInstanceEntity();
        instance.setId(17);
        instance.setClusterId(5);
        instance.setServiceName(serviceName);
        instance.setFrameServiceId(11);
        instance.setServiceState(ServiceState.RUNNING);
        when(serviceInstances.getById(17)).thenReturn(instance);
        when(attempts.hasPendingCommand(17)).thenReturn(false);
        when(attempts.findActive(17)).thenReturn(null);
        if (reachInstall) {
            doAnswer(call -> {
                ServiceUpgradeAttemptEntity saved = call.getArgument(0);
                saved.setPhase("PREPARED");
                return saved;
            }).when(attempts).createAfterAdmission(any());
        }
        FrameServiceEntity source = definition(11, serviceName, currentVersion, "{\"name\":\"" + serviceName
                + "\",\"version\":\"" + currentVersion + "\"}");
        source.setArch(arch(currentVersion));
        FrameServiceEntity target = definition(23, serviceName, targetVersion, targetJson);
        target.setArch(arch(targetVersion));
        when(frameServices.getById(11)).thenReturn(source);
        when(frameServices.getById(23)).thenReturn(target);
        if (reachInstall) {
            var installed = new ClusterServiceRoleInstanceEntity();
            installed.setId(99);
            installed.setRoleGroupId(88);
            installed.setServiceRoleName("FixtureRole");
            installed.setHostname("node-1");
            installed.setRoleType(RoleType.MASTER);
            when(roleInstances.getServiceRoleInstanceListByServiceId(17)).thenReturn(List.of(installed));
            var role = new FrameServiceRoleEntity().setServiceRoleName("FixtureRole")
                    .setServiceRoleJson("{\"name\":\"FixtureRole\",\"roleType\":\"MASTER\"}");
            when(frameServiceRoles.getAllServiceRoleList(11)).thenReturn(List.of(role));
            when(frameServiceRoles.getAllServiceRoleList(23)).thenReturn(List.of(role));
            var host = new ClusterHostDO();
            host.setCpuArchitecture("x86_64");
            when(hosts.getClusterHostByHostname("node-1")).thenReturn(host);
        }

        var request = new ServiceUpgradePrepareRequest();
        request.setServiceInstanceId(17);
        request.setTargetFrameServiceId(23);
        request.setSchedulingDrained(true);
        request.setBackupRecoverabilityConfirmed(backup);
        request.setBackupReference(backup ? "backup-1" : null);
        return admission.prepare(5, request, "operator");
    }

    private void stubVersions(FrameServiceEntity current, FrameServiceEntity target) {
        @SuppressWarnings("rawtypes")
        LambdaQueryChainWrapper query = mock(LambdaQueryChainWrapper.class);
        doReturn(query).when(frameServices).lambdaQuery();
        doReturn(query).when(query).eq(any(), any());
        doReturn(List.of(current, target)).when(query).list();
    }

    private ClusterInfoEntity physicalCluster() {
        var cluster = new ClusterInfoEntity();
        cluster.setId(5);
        cluster.setArchType(ClusterArchType.physical);
        cluster.setClusterFrame("DDH");
        cluster.setClusterCode("admission-gate");
        doReturn(cluster).when(clusters).getById(5);
        return cluster;
    }

    private static FrameServiceEntity definition(int id, String serviceName, String version, String json) {
        var entity = new FrameServiceEntity();
        entity.setId(id);
        entity.setFrameCode("DDH");
        entity.setServiceName(serviceName);
        entity.setServiceVersion(version);
        entity.setServiceJson(json);
        entity.setServiceJsonMd5("md5-" + id);
        entity.setMetaPath(version);
        return entity;
    }

    private static String arch(String version) {
        return """
                {"common":{"packageName":"pkg-%s.tar.gz","decompressPackageName":"pkg-%s"}}
                """.formatted(version, version);
    }
}
