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

package com.datasophon.api.master.strategy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.load.Application;
import com.datasophon.api.load.GlobalVariables;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.ClusterInfoService;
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
import com.datasophon.api.service.upgrade.ServiceUpgradeAdmissionService;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore;
import com.datasophon.api.service.upgrade.ServiceUpgradeRecoveryService;
import com.datasophon.api.service.upgrade.impl.ServiceUpgradeAdmissionServiceImpl;
import com.datasophon.api.service.upgrade.impl.ServiceUpgradeServiceImpl;
import com.datasophon.api.utils.ServiceCommandUtils;
import com.datasophon.api.utils.ServiceConfigUtils;
import com.datasophon.api.utils.ServiceLifecycleUtils;
import com.datasophon.common.cache.CacheUtils;
import com.datasophon.common.command.GenerateServiceConfigCommand;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.enums.ServiceRoleType;
import com.datasophon.common.model.ArchInfo;
import com.datasophon.common.model.Generators;
import com.datasophon.common.model.ServiceConfig;
import com.datasophon.common.model.ServiceNode;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.dao.entity.ClusterHostDO;
import com.datasophon.dao.entity.ClusterServiceRoleGroupConfig;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.dao.enums.NeedRestart;
import com.datasophon.grpc.api.ServiceUpgradeOperation;
import com.datasophon.grpc.api.ServiceUpgradeReply;
import com.datasophon.grpc.api.ServiceUpgradeRequest;
import com.datasophon.grpc.api.ServiceUpgradeResult;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import com.alibaba.fastjson2.JSON;

import cn.hutool.crypto.SecureUtil;

class DsTargetConfigurationLifecycleTest {

    static {
        System.setProperty("commonPropertiesLocation", Path.of("..", "conf", "api.properties").toAbsolutePath().toString());
    }

    private static final int CLUSTER_ID = 654;
    private static final int INSTANCE_ID = 655;
    private static final int ROLE_GROUP_ID = 656;
    private static final String HOST = "target-config-host";
    private static final String UPGRADE_ID = "target-config-upgrade";
    private static final String PACKAGE_SHA = "a".repeat(64);
    private static final String FINGERPRINT = "b".repeat(64);

    @AfterEach
    void clearTestState() {
        CacheUtils.removeKey("UseRoleGroup_" + INSTANCE_ID);
        GlobalVariables.put(CLUSTER_ID, Map.of());
    }

    @ParameterizedTest
    @ValueSource(strings = {"UPGRADE", "INSTALL"})
    void sendsTargetGeneratorsWithSavedValuesAndDefaultsWithoutChangingSourceSnapshot(String operation) throws Exception {
        Fixture fixture = new Fixture(operation);
        String sourceJson = fixture.saved.getConfigJson();
        String sourceFiles = fixture.saved.getConfigFileJson();
        String sourceMd5 = fixture.saved.getConfigFileJsonMd5();

        fixture.execute();

        ArgumentCaptor<GenerateServiceConfigCommand> command = ArgumentCaptor.forClass(GenerateServiceConfigCommand.class);
        verify(fixture.worker).configureServiceRole(eq(HOST), command.capture());
        Map<Generators, List<ServiceConfig>> sent = command.getValue().getCofigFileMap();
        assertThat(sent.keySet()).singleElement().extracting(Generators::getFilename, Generators::getOutputDirectory)
                .containsExactly("target.conf", "resolved-conf");
        assertThat(sent.values().iterator().next()).extracting(ServiceConfig::getName, ServiceConfig::getValue)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("database", "live-db"),
                        org.assertj.core.groups.Tuple.tuple("savedOnly", "saved-extra"),
                        org.assertj.core.groups.Tuple.tuple("added", "resolved-default"),
                        org.assertj.core.groups.Tuple.tuple("disabled", false),
                        org.assertj.core.groups.Tuple.tuple("empty", ""));
        assertThat(fixture.role.getConfigFileMap().keySet()).singleElement()
                .extracting(Generators::getFilename).isEqualTo("target.conf");
        assertThat(fixture.saved.getConfigJson()).isEqualTo(sourceJson);
        assertThat(fixture.saved.getConfigFileJson()).isEqualTo(sourceFiles);
        assertThat(fixture.saved.getConfigFileJsonMd5()).isEqualTo(sourceMd5);
        verify(fixture.configs, never()).save(any());
        verify(fixture.configs, never()).updateById(any(ClusterServiceRoleGroupConfig.class));
    }

    @Test
    void rejectsChangedTargetDefinitionBeforeSendingTargetCommands() {
        Fixture fixture = new Fixture("UPGRADE");
        fixture.target.setServiceJsonMd5("changed-ddl");

        assertThatThrownBy(fixture::execute).isInstanceOf(BusinessException.class).hasMessageContaining("DDL");

        verify(fixture.worker, never()).configureServiceRole(anyString(), any());
        verify(fixture.worker, never()).installServiceRole(anyString(), any());
    }

    private static ServiceConfig config(String name, Object value) {
        ServiceConfig config = new ServiceConfig();
        config.setName(name);
        config.setValue(value);
        config.setType("input");
        return config;
    }

    private static Generators generator(String filename, String directory) {
        Generators generator = new Generators();
        generator.setFilename(filename);
        generator.setOutputDirectory(directory);
        return generator;
    }

    private static class Fixture {

        private final WorkerCallAdapter worker = mock(WorkerCallAdapter.class);
        private final FrameServiceService definitions = mock(FrameServiceService.class);
        private final ClusterServiceRoleInstanceService roles = mock(ClusterServiceRoleInstanceService.class);
        private final ClusterServiceRoleGroupConfigService configs = mock(ClusterServiceRoleGroupConfigService.class);
        private final ClusterHostService hosts = mock(ClusterHostService.class);
        private final ServiceUpgradeAttemptStore attemptStore = mock(ServiceUpgradeAttemptStore.class);
        private final ServiceUpgradeAdmissionService admission = new ServiceUpgradeAdmissionServiceImpl(
                attemptStore, mock(ClusterInfoService.class), mock(ClusterServiceInstanceService.class),
                roles, mock(com.datasophon.api.service.ClusterServiceInstanceRoleGroupService.class),
                configs, definitions, mock(FrameServiceRoleService.class), hosts,
                mock(ClusterServiceCommandService.class), mock(ClusterServiceCommandHostService.class),
                mock(ClusterServiceCommandHostCommandService.class), mock(DAGService.class),
                null, null, worker, List.of());
        private final ServiceUpgradeServiceImpl upgrades = spy(new ServiceUpgradeServiceImpl(
                attemptStore, admission, mock(ServiceUpgradeRecoveryService.class),
                roles, mock(ClusterServiceRoleInstanceWebuisService.class)));
        private final ServiceRoleExecutor executor = new ServiceRoleExecutor(
                mock(ClusterServiceCommandHostCommandService.class), roles, configs);
        private final StatefulFullStopUpgradeStrategy strategy = new StatefulFullStopUpgradeStrategy(
                upgrades, worker, executor, configs);
        private final ClusterServiceRoleGroupConfig saved = new ClusterServiceRoleGroupConfig();
        private final FrameServiceEntity target = new FrameServiceEntity();
        private final ServiceUpgradeAttemptEntity attempt = new ServiceUpgradeAttemptEntity();
        private final ServiceRoleInfo role = new ServiceRoleInfo();
        private final ServiceNode node = new ServiceNode();

        private Fixture(String operation) {
            attempt.setUpgradeId(UPGRADE_ID);
            attempt.setClusterId(CLUSTER_ID);
            attempt.setServiceInstanceId(INSTANCE_ID);
            attempt.setServiceName("DS");
            attempt.setUpgradeMode("STATEFUL_FULL_STOP");
            attempt.setOperationKind(operation);
            attempt.setTargetFrameServiceId(8);
            attempt.setTargetProgramVersion("3.4.3");
            attempt.setTargetDdlMd5("target-ddl");
            attempt.setTargetPackageSha256(PACKAGE_SHA);
            attempt.setSchemaFingerprint(FINGERPRINT);
            target.setId(8);
            target.setServiceName("DS");
            target.setServiceVersion("3.4.3");
            target.setServiceJsonMd5("target-ddl");
            target.setServiceJson("{\"name\":\"DS\",\"version\":\"3.4.3\"}");
            ServiceConfig added = config("added", null);
            added.setDefaultValue("${target.default}");
            target.setConfigFileJson(JSON.toJSONString(Map.of(generator("target.conf", "${target.conf}"), List.of(
                    config("database", "target-default"), config("savedOnly", "target-extra"), added,
                    config("disabled", true), config("empty", "target-empty")))));
            when(definitions.getById(8)).thenReturn(target);
            saved.setClusterId(CLUSTER_ID);
            saved.setServiceName("DS");
            saved.setRoleGroupId(ROLE_GROUP_ID);
            saved.setConfigJson(JSON.toJSONString(List.of(config("database", "live-db"),
                    config("savedOnly", "saved-extra"), config("disabled", false), config("empty", ""))));
            saved.setConfigFileJson(ServiceConfigUtils.serializeConfigFileMap(
                    Map.of(generator("source.conf", "conf"), List.of(config("database", "live-db")))));
            saved.setConfigFileJsonMd5(SecureUtil.md5(saved.getConfigFileJson()));
            CacheUtils.put("UseRoleGroup_" + INSTANCE_ID, ROLE_GROUP_ID);
            GlobalVariables.put(CLUSTER_ID, Map.of("${target.default}", "resolved-default", "${target.conf}", "resolved-conf"));
            when(configs.getConfigByRoleGroupId(ROLE_GROUP_ID)).thenReturn(saved);
            ClusterServiceRoleInstanceEntity installed = new ClusterServiceRoleInstanceEntity();
            installed.setNeedRestart(NeedRestart.NO);
            installed.setRoleGroupId(ROLE_GROUP_ID);
            when(roles.getOneServiceRole("MasterServer", HOST, CLUSTER_ID)).thenReturn(installed);
            role.setName("MasterServer");
            role.setParentName("DS");
            role.setHostname(HOST);
            role.setClusterId(CLUSTER_ID);
            role.setServiceInstanceId(INSTANCE_ID);
            role.setRoleType(ServiceRoleType.MASTER);
            ArchInfo arch = new ArchInfo();
            arch.setPackageName("ds-3.4.3.tar.gz");
            arch.setDecompressPackageName("ds-3.4.3");
            role.setArchInfoMap(Map.of("amd64", arch));
            node.setServiceName("DS");
            node.setCommandId("target-config-command");
            node.setCommandType("UPGRADE".equals(operation) ? CommandType.UPGRADE_SERVICE : CommandType.INSTALL_SERVICE);
            node.setMasterRoles(List.of(role));
            ClusterHostDO host = new ClusterHostDO();
            host.setCpuArchitecture("amd64");
            when(hosts.getClusterHostByHostname(HOST)).thenReturn(host);
            doReturn(attempt).when(upgrades).beginDeployment(node.getCommandId());
            DsServiceLifecycleStrategyTest.runInMockedInstanceLock(upgrades);
            doNothing().when(upgrades).assertBackupConfirmation(attempt);
            doNothing().when(upgrades).assertTargetRolesMatch(eq(attempt), any());
            doNothing().when(upgrades).pinNodePlan(attempt);
            doNothing().when(upgrades).verifySourceBeforeMutation(attempt);
            doReturn(role).when(upgrades).sourceMaster(attempt);
            doReturn(new ArrayList<>(List.of(role))).when(upgrades).sourceRoles(attempt);
            doNothing().when(upgrades).advance(anyString(), any(), any(), anyString());
            doNothing().when(upgrades).finish(anyString(), any(), any(), anyString(), anyString());
            doNothing().when(upgrades).recordOperation(anyString(), anyString(), nullable(String.class),
                    nullable(String.class), anyString(), nullable(ServiceUpgradeReply.class));
            doNothing().when(upgrades).updateObservedSchema(anyString(), anyString(), anyString());
            doNothing().when(upgrades).stopWithFailure(anyString(), anyBoolean(), anyString(), anyString());
            doReturn(true).when(upgrades).nodeReceiptMatches(eq(attempt), anyString(), any(), any());
            doReturn(false).when(upgrades).beginTargetRoleMetadataSave(eq(attempt), any());
            doAnswer(invocation -> ServiceUpgradeRequest.newBuilder()
                    .setOperation(invocation.getArgument(1)).setUpgradeId(UPGRADE_ID).build())
                    .when(upgrades).nodeRequest(eq(attempt), any(), any());
            when(worker.executeServiceUpgrade(eq(HOST), any(), anyLong())).thenAnswer(invocation -> {
                ServiceUpgradeOperation op = ((ServiceUpgradeRequest) invocation.getArgument(1)).getOperation();
                ServiceUpgradeResult result = switch (op) {
                    case PREPARE_NODE -> ServiceUpgradeResult.NODE_PREPARED;
                    case MIGRATE_SCHEMA -> ServiceUpgradeResult.SCHEMA_MIGRATED;
                    case INITIALIZE_SCHEMA -> ServiceUpgradeResult.SCHEMA_INITIALIZED;
                    default -> ServiceUpgradeResult.SCHEMA_VERIFIED;
                };
                return ServiceUpgradeReply.newBuilder().setUpgradeId(UPGRADE_ID).setResult(result)
                        .setSchemaVersion("3.4.3").setSchemaFingerprint(FINGERPRINT).setTargetPackageSha256(PACKAGE_SHA).build();
            });
            when(worker.installServiceRole(eq(HOST), any())).thenReturn(ExecResult.success());
            when(worker.configureServiceRole(eq(HOST), any())).thenReturn(ExecResult.success());
            when(worker.startServiceRole(eq(HOST), any())).thenReturn(ExecResult.success());
            when(worker.serviceRoleStatus(eq(HOST), any())).thenReturn(ExecResult.success());
        }

        private void execute() throws Exception {
            try (
                    var application = mockStatic(Application.class);
                    var lifecycle = mockStatic(ServiceLifecycleUtils.class);
                    var commandUtils = mockStatic(ServiceCommandUtils.class)) {
                application.when(() -> Application.getBean(ClusterHostService.class)).thenReturn(hosts);
                application.when(() -> Application.getBean(WorkerCallAdapter.class)).thenReturn(worker);
                lifecycle.when(() -> ServiceLifecycleUtils.stopService(role)).thenReturn(ExecResult.success("DS_STOP_VERIFIED"));
                strategy.execute(node);
            }
        }
    }
}
