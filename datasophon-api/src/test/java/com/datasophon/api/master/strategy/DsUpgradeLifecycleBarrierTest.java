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
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.master.handler.service.ServiceConfigureHandler;
import com.datasophon.api.master.handler.service.ServiceStartHandler;
import com.datasophon.api.master.handler.service.ServiceStatusHandler;
import com.datasophon.api.master.handler.service.ServiceUpgradeHandler;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.ClusterServiceRoleGroupConfigService;
import com.datasophon.api.service.upgrade.ServiceUpgradeAdmissionService;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore;
import com.datasophon.api.service.upgrade.ServiceUpgradePhase;
import com.datasophon.api.service.upgrade.ServiceUpgradeService;
import com.datasophon.api.service.upgrade.impl.ServiceUpgradeServiceImpl;
import com.datasophon.api.utils.ServiceCommandUtils;
import com.datasophon.api.utils.ServiceLifecycleUtils;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.enums.ServiceRoleType;
import com.datasophon.common.model.ServiceNode;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.grpc.api.ServiceNodeKind;
import com.datasophon.grpc.api.ServiceUpgradeOperation;
import com.datasophon.grpc.api.ServiceUpgradeReply;
import com.datasophon.grpc.api.ServiceUpgradeRequest;
import com.datasophon.grpc.api.ServiceUpgradeResult;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;

class DsUpgradeLifecycleBarrierTest {

    static {
        System.setProperty("commonPropertiesLocation", Path.of("..", "conf", "api.properties")
                .toAbsolutePath().toString());
    }

    private static final Integer CLUSTER_ID = 5;
    private static final Integer SERVICE_INSTANCE_ID = 17;
    private static final String COMMAND_ID = "upgrade-command";
    private static final String UPGRADE_ID = "ds-upgrade-attempt";
    private static final String SOURCE_VERSION = "3.4.1";
    private static final String SOURCE_SCHEMA_VERSION = "3.4.1";
    private static final String TARGET_VERSION = "3.4.3";
    private static final String TARGET_INSTALL_DIR = "dolphinscheduler-3.4.3";
    private static final String SOURCE_INSTALL_DIR = "dolphinscheduler-3.4.1";
    private static final String STABLE_LINK = "ds";
    private static final String TARGET_PACKAGE = "ds-3.4.3.tar.gz";
    private static final String PACKAGE_SHA = "a".repeat(64);
    private static final String WRONG_PACKAGE_SHA = "c".repeat(64);
    private static final String SCHEMA_FINGERPRINT = "b".repeat(64);
    private static final String NEW_WORKER = "new-worker";
    private static final String OLD_MASTER = "old-master";
    private static final String OLD_WORKER = "old-worker";

    @Test
    void publicUpgradeExecutesMigrationPrepareInstallVerifyStartAndAwaitsAcceptance() throws Exception {
        Fixture fixture = new Fixture(false);
        assertThat(fixture.addedWorker.getCommandType()).isEqualTo(CommandType.INSTALL_SERVICE);

        try (
                MockedStatic<ServiceLifecycleUtils> lifecycle = mockStatic(ServiceLifecycleUtils.class);
                MockedStatic<ServiceCommandUtils> commandUtils = mockStatic(ServiceCommandUtils.class)) {
            stubVerifiedStops(lifecycle, fixture.trace);
            try (
                    MockedConstruction<ServiceUpgradeHandler> installs = mockConstruction(
                            ServiceUpgradeHandler.class, (handler, context) -> when(handler.handlerRequest(any(ServiceRoleInfo.class))).thenAnswer(invocation -> {
                                addRoleEvent(fixture.trace, "INSTALL", invocation.getArgument(0));
                                return ExecResult.success("installed");
                            }));
                    MockedConstruction<ServiceConfigureHandler> configurations = mockConstruction(
                            ServiceConfigureHandler.class, (handler, context) -> when(handler.handlerRequest(any(ServiceRoleInfo.class))).thenAnswer(invocation -> {
                                addRoleEvent(fixture.trace, "CONFIGURE", invocation.getArgument(0));
                                return ExecResult.success("configured");
                            }));
                    MockedConstruction<ServiceStartHandler> starts = mockConstruction(
                            ServiceStartHandler.class, (handler, context) -> when(handler.handlerRequest(any(ServiceRoleInfo.class))).thenAnswer(invocation -> {
                                addRoleEvent(fixture.trace, "START", invocation.getArgument(0));
                                return ExecResult.success("started");
                            }));
                    MockedConstruction<ServiceStatusHandler> statuses = mockConstruction(
                            ServiceStatusHandler.class, (handler, context) -> when(handler.handlerRequest(any(ServiceRoleInfo.class))).thenAnswer(invocation -> {
                                addRoleEvent(fixture.trace, "STATUS", invocation.getArgument(0));
                                return ExecResult.success("running");
                            }))) {
                java.util.concurrent.atomic.AtomicBoolean finished = new java.util.concurrent.atomic.AtomicBoolean();
                doAnswer(inv -> {
                    finished.set(true);
                    return null;
                }).when(fixture.upgrades).finish(
                        UPGRADE_ID, ServiceUpgradePhase.STARTING_TARGET, ServiceUpgradePhase.AWAITING_ACCEPTANCE,
                        "START_TARGET", "AWAITING_ACCEPTANCE");
                commandUtils.when(() -> ServiceCommandUtils.handleCommandResult(anyString(), eq(true), eq("success")))
                        .thenAnswer(inv -> {
                            assertThat(finished).as("待验收台账必须先于命令完成").isTrue();
                            return null;
                        });
                fixture.strategy.execute(fixture.node);

                assertThat(installs.constructed()).hasSize(3);
                assertThat(configurations.constructed()).hasSize(3);
                assertThat(starts.constructed()).hasSize(3);
                assertThat(statuses.constructed()).hasSize(3);
            }

            assertThat(fixture.trace).filteredOn(event -> event.startsWith("STOP:")).hasSize(2);
            assertThat(fixture.trace).contains("STOP:" + OLD_MASTER + "/MasterServer",
                    "STOP:" + OLD_WORKER + "/WorkerServer");
            assertThat(fixture.trace).filteredOn(event -> event.startsWith("PREPARE_NODE:")).hasSize(3);
            assertThat(fixture.trace).filteredOn(event -> event.startsWith("VERIFY_SCHEMA:")).hasSize(3);

            int lastStop = lastIndexWithPrefix(fixture.trace, "STOP:");
            int migrate = fixture.trace.indexOf("MIGRATE_SCHEMA:" + OLD_MASTER);
            int firstPrepare = firstIndexWithPrefix(fixture.trace, "PREPARE_NODE:");
            int lastPrepare = lastIndexWithPrefix(fixture.trace, "PREPARE_NODE:");
            int firstInstall = firstIndexWithPrefix(fixture.trace, "INSTALL:");
            int lastInstall = lastIndexWithPrefix(fixture.trace, "INSTALL:");
            int firstConfigure = firstIndexWithPrefix(fixture.trace, "CONFIGURE:");
            int lastConfigure = lastIndexWithPrefix(fixture.trace, "CONFIGURE:");
            int firstVerify = firstIndexWithPrefix(fixture.trace, "VERIFY_SCHEMA:");
            int lastVerify = lastIndexWithPrefix(fixture.trace, "VERIFY_SCHEMA:");
            int firstStart = firstIndexWithPrefix(fixture.trace, "START:");
            assertThat(fixture.trace.indexOf("SOURCE_RECHECK")).isLessThan(firstIndexWithPrefix(fixture.trace, "STOP:"));
            assertThat(lastStop).isLessThan(migrate);
            assertThat(migrate).isLessThan(firstPrepare);
            assertThat(lastPrepare).isLessThan(firstInstall);
            assertThat(lastInstall).isLessThan(firstConfigure);
            assertThat(lastConfigure).isLessThan(firstVerify);
            assertThat(lastVerify).isLessThan(firstStart);
            commandUtils.verify(() -> ServiceCommandUtils.saveServiceInstallInfo(fixture.targetMaster));
            commandUtils.verify(() -> ServiceCommandUtils.saveServiceInstallInfo(fixture.targetWorker));
            commandUtils.verify(() -> ServiceCommandUtils.saveServiceInstallInfo(fixture.addedWorker));

        }

        ArgumentCaptor<String> hostCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<ServiceUpgradeRequest> requestCaptor = ArgumentCaptor.forClass(ServiceUpgradeRequest.class);
        verify(fixture.workerCalls, times(7)).executeServiceUpgrade(hostCaptor.capture(), requestCaptor.capture(), anyLong());
        List<String> calledHosts = hostCaptor.getAllValues();
        List<ServiceUpgradeRequest> requests = requestCaptor.getAllValues();
        assertThat(requests).extracting(ServiceUpgradeRequest::getOperation).containsExactly(
                ServiceUpgradeOperation.MIGRATE_SCHEMA,
                ServiceUpgradeOperation.PREPARE_NODE,
                ServiceUpgradeOperation.PREPARE_NODE,
                ServiceUpgradeOperation.PREPARE_NODE,
                ServiceUpgradeOperation.VERIFY_SCHEMA,
                ServiceUpgradeOperation.VERIFY_SCHEMA,
                ServiceUpgradeOperation.VERIFY_SCHEMA);
        assertThat(calledHosts).containsExactly(OLD_MASTER, NEW_WORKER, OLD_MASTER, OLD_WORKER,
                NEW_WORKER, OLD_MASTER, OLD_WORKER);

        ServiceUpgradeRequest migration = requests.getFirst();
        assertThat(migration.getUpgradeId()).isEqualTo(UPGRADE_ID);
        assertThat(migration.getTargetVersion()).isEqualTo(TARGET_VERSION);
        assertThat(migration.getTargetPackageSha256()).isEqualTo(PACKAGE_SHA);
        assertThat(migration.getExpectedSchemaFingerprint()).isEqualTo(SCHEMA_FINGERPRINT);
        assertThat(migration.getSourceProgramVersion()).isEqualTo(SOURCE_VERSION);
        assertThat(migration.getSourceSchemaVersion()).isEqualTo(SOURCE_SCHEMA_VERSION);
        assertThat(migration.getCurrentInstallDir()).isEqualTo(SOURCE_INSTALL_DIR);

        assertNodeRequest(requests.get(1), NEW_WORKER, ServiceNodeKind.ADDED);
        assertNodeRequest(requests.get(2), OLD_MASTER, ServiceNodeKind.EXISTING);
        assertNodeRequest(requests.get(3), OLD_WORKER, ServiceNodeKind.EXISTING);
        for (int index = 4; index < requests.size(); index++) {
            ServiceUpgradeRequest request = requests.get(index);
            assertThat(request.getTargetVersion()).isEqualTo(TARGET_VERSION);
            assertThat(request.getTargetPackageSha256()).isEqualTo(PACKAGE_SHA);
            assertThat(request.getExpectedSchemaFingerprint()).isEqualTo(SCHEMA_FINGERPRINT);
        }
        ServiceUpgradeReply migrated = fixture.replyByOperationAndHost
                .get(key(ServiceUpgradeOperation.MIGRATE_SCHEMA, OLD_MASTER));
        assertThat(migrated.getResult()).isEqualTo(ServiceUpgradeResult.SCHEMA_MIGRATED);
        assertThat(migrated.getUpgradeId()).isEqualTo(UPGRADE_ID);
        assertThat(migrated.getSchemaVersion()).isEqualTo(TARGET_VERSION);
        assertThat(migrated.getSchemaFingerprint()).isEqualTo(SCHEMA_FINGERPRINT);
        assertThat(migrated.getTargetPackageSha256()).isEqualTo(PACKAGE_SHA);
        for (String hostname : List.of(NEW_WORKER, OLD_MASTER, OLD_WORKER)) {
            ServiceUpgradeReply prepared = fixture.replyByOperationAndHost
                    .get(key(ServiceUpgradeOperation.PREPARE_NODE, hostname));
            assertThat(prepared.getResult()).isEqualTo(ServiceUpgradeResult.NODE_PREPARED);
            assertThat(prepared.getUpgradeId()).isEqualTo(UPGRADE_ID);
            assertThat(prepared.getTargetPackageSha256()).isEqualTo(PACKAGE_SHA);
            assertThat(prepared.getNodeKind()).isEqualTo(hostname.equals(NEW_WORKER)
                    ? ServiceNodeKind.ADDED
                    : ServiceNodeKind.EXISTING);
        }
        for (String hostname : List.of(NEW_WORKER, OLD_MASTER, OLD_WORKER)) {
            ServiceUpgradeReply verified = fixture.replyByOperationAndHost
                    .get(key(ServiceUpgradeOperation.VERIFY_SCHEMA, hostname));
            assertThat(verified.getResult()).isEqualTo(ServiceUpgradeResult.SCHEMA_VERIFIED);
            assertThat(verified.getUpgradeId()).isEqualTo(UPGRADE_ID);
            assertThat(verified.getSchemaVersion()).isEqualTo(TARGET_VERSION);
            assertThat(verified.getSchemaFingerprint()).isEqualTo(SCHEMA_FINGERPRINT);
            assertThat(verified.getTargetPackageSha256()).isEqualTo(PACKAGE_SHA);
        }

        verify(fixture.upgrades).finish(UPGRADE_ID, ServiceUpgradePhase.STARTING_TARGET,
                ServiceUpgradePhase.AWAITING_ACCEPTANCE, "START_TARGET", "AWAITING_ACCEPTANCE");
        verify(fixture.admission, never()).nodeRequest(eq(fixture.attempt),
                eq(ServiceUpgradeOperation.INITIALIZE_SCHEMA), any(ServiceRoleInfo.class));
        verify(fixture.workerCalls, never()).executeServiceUpgrade(anyString(),
                argThat((ServiceUpgradeRequest request) -> request.getOperation() == ServiceUpgradeOperation.INITIALIZE_SCHEMA),
                anyLong());
        verify(fixture.attempts, times(3)).nodeReceiptMatches(eq(UPGRADE_ID), anyString(),
                eq(ServiceUpgradeOperation.PREPARE_NODE), any(ServiceUpgradeReply.class));
        verify(fixture.upgrades).updateObservedSchema(UPGRADE_ID, TARGET_VERSION, SCHEMA_FINGERPRINT);
        verify(fixture.upgrades).recordTargetRoleMetadataCreated(fixture.attempt, fixture.addedWorker);
    }

    @Test
    void preparePackageDigestMismatchBlocksEveryTargetSideEffect() throws Exception {
        Fixture fixture = new Fixture(true);

        try (
                MockedStatic<ServiceLifecycleUtils> lifecycle = mockStatic(ServiceLifecycleUtils.class);
                MockedStatic<ServiceCommandUtils> commandUtils = mockStatic(ServiceCommandUtils.class)) {
            stubVerifiedStops(lifecycle, fixture.trace);
            try (
                    MockedConstruction<ServiceUpgradeHandler> installs = mockConstruction(ServiceUpgradeHandler.class);
                    MockedConstruction<ServiceConfigureHandler> configurations = mockConstruction(
                            ServiceConfigureHandler.class);
                    MockedConstruction<ServiceStartHandler> starts = mockConstruction(ServiceStartHandler.class);
                    MockedConstruction<ServiceStatusHandler> statuses = mockConstruction(ServiceStatusHandler.class)) {
                assertThatThrownBy(() -> fixture.strategy.execute(fixture.node))
                        .isInstanceOf(BusinessException.class)
                        .hasMessageContaining("回执与固定尝试不匹配");

                assertThat(installs.constructed()).isEmpty();
                assertThat(configurations.constructed()).isEmpty();
                assertThat(starts.constructed()).isEmpty();
                assertThat(statuses.constructed()).isEmpty();
            }
            commandUtils.verify(() -> ServiceCommandUtils.saveServiceInstallInfo(any(ServiceRoleInfo.class)), never());
        }

        assertThat(fixture.trace).filteredOn(event -> event.startsWith("STOP:")).hasSize(2);
        assertThat(fixture.trace).contains("STOP:" + OLD_MASTER + "/MasterServer",
                "STOP:" + OLD_WORKER + "/WorkerServer");
        assertThat(fixture.trace).contains("MIGRATE_SCHEMA:" + OLD_MASTER, "PREPARE_NODE:" + NEW_WORKER);
        assertThat(fixture.trace).noneMatch(event -> event.startsWith("INSTALL:")
                || event.startsWith("CONFIGURE:") || event.startsWith("VERIFY_SCHEMA:")
                || event.startsWith("START:") || event.startsWith("STATUS:"));
        assertThat(lastIndexWithPrefix(fixture.trace, "STOP:"))
                .isLessThan(fixture.trace.indexOf("MIGRATE_SCHEMA:" + OLD_MASTER));
        assertThat(fixture.trace.indexOf("MIGRATE_SCHEMA:" + OLD_MASTER))
                .isLessThan(fixture.trace.indexOf("PREPARE_NODE:" + NEW_WORKER));

        ArgumentCaptor<String> hostCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<ServiceUpgradeRequest> requestCaptor = ArgumentCaptor.forClass(ServiceUpgradeRequest.class);
        verify(fixture.workerCalls, times(2)).executeServiceUpgrade(hostCaptor.capture(), requestCaptor.capture(), anyLong());
        assertThat(hostCaptor.getAllValues()).containsExactly(OLD_MASTER, NEW_WORKER);
        assertThat(requestCaptor.getAllValues()).extracting(ServiceUpgradeRequest::getOperation)
                .containsExactly(ServiceUpgradeOperation.MIGRATE_SCHEMA, ServiceUpgradeOperation.PREPARE_NODE);
        ServiceUpgradeReply badPrepare = fixture.replyByOperationAndHost
                .get(key(ServiceUpgradeOperation.PREPARE_NODE, NEW_WORKER));
        assertThat(badPrepare.getResult()).isEqualTo(ServiceUpgradeResult.NODE_PREPARED);
        assertThat(badPrepare.getUpgradeId()).isEqualTo(UPGRADE_ID);
        assertThat(badPrepare.getNodeKind()).isEqualTo(ServiceNodeKind.ADDED);
        assertThat(badPrepare.getTargetPackageSha256()).isEqualTo(WRONG_PACKAGE_SHA);
        assertThat(requestCaptor.getAllValues().get(1).getTargetPackageSha256()).isEqualTo(PACKAGE_SHA);

        verify(fixture.attempts).stopWithFailure(UPGRADE_ID, true, "PREPARE_NODE", "INDETERMINATE");
        verify(fixture.attempts, never()).nodeReceiptMatches(eq(UPGRADE_ID), anyString(),
                eq(ServiceUpgradeOperation.PREPARE_NODE), any(ServiceUpgradeReply.class));
        verify(fixture.admission, never()).nodeRequest(eq(fixture.attempt),
                eq(ServiceUpgradeOperation.VERIFY_SCHEMA), any(ServiceRoleInfo.class));
        verify(fixture.admission, never()).nodeRequest(eq(fixture.attempt),
                eq(ServiceUpgradeOperation.INITIALIZE_SCHEMA), any(ServiceRoleInfo.class));
        // 仅停旧角色前的配置预检（3 个目标角色各一次）；未进入安装阶段
        verify(fixture.roleExecutor, times(3)).prepareRoleInfoWithoutConfig(any(ServiceRoleInfo.class));
        verify(fixture.upgrades, never()).finish(eq(UPGRADE_ID), eq(ServiceUpgradePhase.STARTING_TARGET),
                eq(ServiceUpgradePhase.AWAITING_ACCEPTANCE), anyString(), anyString());
    }

    @Test
    void sourceIdentityRecheckFailureDoesNotStopAnyOldRoleOrSendWorkerMutation() throws Exception {
        Fixture fixture = new Fixture(false);
        doThrow(new BusinessException("source identity drift"))
                .when(fixture.upgrades).verifySourceBeforeMutation(fixture.attempt);
        try (MockedStatic<ServiceLifecycleUtils> lifecycle = mockStatic(ServiceLifecycleUtils.class)) {
            assertThatThrownBy(() -> fixture.strategy.execute(fixture.node))
                    .isInstanceOf(BusinessException.class).hasMessageContaining("source identity drift");
            lifecycle.verifyNoInteractions();
        }
        org.mockito.Mockito.verifyNoInteractions(fixture.workerCalls);
    }

    private static void assertNodeRequest(ServiceUpgradeRequest request, String hostname, ServiceNodeKind kind) {
        assertThat(request.getOperation()).isEqualTo(ServiceUpgradeOperation.PREPARE_NODE);
        assertThat(request.getUpgradeId()).isEqualTo(UPGRADE_ID);
        assertThat(request.getTargetVersion()).isEqualTo(TARGET_VERSION);
        assertThat(request.getTargetPackageSha256()).isEqualTo(PACKAGE_SHA);
        assertThat(request.getExpectedSchemaFingerprint()).isEqualTo(SCHEMA_FINGERPRINT);
        assertThat(request.getNodeKind()).isEqualTo(kind);
        assertThat(request.getTargetInstallDir()).isEqualTo(TARGET_INSTALL_DIR);
        assertThat(request.getStableLink()).isEqualTo(STABLE_LINK);
        if (kind == ServiceNodeKind.EXISTING) {
            assertThat(request.getCurrentInstallDir()).isEqualTo(SOURCE_INSTALL_DIR);
        } else {
            assertThat(request.getCurrentInstallDir()).isEmpty();
        }
        assertThat(request.getNodeKind()).as("PREPARE_NODE kind for %s", hostname).isEqualTo(kind);
    }

    private static void stubVerifiedStops(MockedStatic<ServiceLifecycleUtils> lifecycle, List<String> trace) throws Exception {
        lifecycle.when(() -> ServiceLifecycleUtils.stopService(any(ServiceRoleInfo.class))).thenAnswer(invocation -> {
            ServiceRoleInfo role = invocation.getArgument(0);
            addRoleEvent(trace, "STOP", role);
            return ExecResult.success("DS_STOP_VERIFIED");
        });
    }

    private static void addRoleEvent(List<String> trace, String operation, ServiceRoleInfo role) {
        trace.add(operation + ":" + role.getHostname() + "/" + role.getName());
    }

    private static int firstIndexWithPrefix(List<String> events, String prefix) {
        for (int index = 0; index < events.size(); index++) {
            if (events.get(index).startsWith(prefix)) {
                return index;
            }
        }
        return -1;
    }

    private static int lastIndexWithPrefix(List<String> events, String prefix) {
        for (int index = events.size() - 1; index >= 0; index--) {
            if (events.get(index).startsWith(prefix)) {
                return index;
            }
        }
        return -1;
    }

    private static String key(ServiceUpgradeOperation operation, String hostname) {
        return operation.name() + ":" + hostname;
    }

    private static ServiceUpgradeAttemptEntity upgradeAttempt() {
        ServiceUpgradeAttemptEntity attempt = new ServiceUpgradeAttemptEntity();
        attempt.setUpgradeId(UPGRADE_ID);
        attempt.setClusterId(CLUSTER_ID);
        attempt.setServiceInstanceId(SERVICE_INSTANCE_ID);
        attempt.setServiceName("DS");
        attempt.setUpgradeMode("STATEFUL_FULL_STOP");
        attempt.setOperationKind("UPGRADE");
        attempt.setPhase(ServiceUpgradePhase.PREPARED.name());
        attempt.setCommandId(COMMAND_ID);
        attempt.setSourceFrameServiceId(21);
        attempt.setSourceDdlMd5("source-ddl-md5");
        attempt.setTargetFrameServiceId(22);
        attempt.setSourceProgramVersion(SOURCE_VERSION);
        attempt.setSourceSchemaVersion(SOURCE_SCHEMA_VERSION);
        attempt.setObservedSchemaVersion(SOURCE_SCHEMA_VERSION);
        attempt.setTargetProgramVersion(TARGET_VERSION);
        attempt.setTargetDdlMd5("target-ddl-md5");
        attempt.setTargetPackageSha256(PACKAGE_SHA);
        attempt.setCurrentInstallDir(SOURCE_INSTALL_DIR);
        attempt.setTargetInstallDir(TARGET_INSTALL_DIR);
        attempt.setStableLink(STABLE_LINK);
        attempt.setSchemaFingerprint(SCHEMA_FINGERPRINT);
        attempt.setBackupReference("backup-reference");
        attempt.setBackupRecoverabilityConfirmed(true);
        attempt.setBackupConfirmedBy("test-operator");
        attempt.setBackupConfirmedTime(new java.util.Date());
        attempt.setDrainConfirmed(true);
        attempt.setNodePlanJson(""
                + "{\"" + OLD_MASTER + "\":{\"nodeKind\":\"EXISTING\","
                + "\"currentInstallDir\":\"" + SOURCE_INSTALL_DIR + "\","
                + "\"targetInstallDir\":\"" + TARGET_INSTALL_DIR + "\","
                + "\"stableLink\":\"" + STABLE_LINK + "\"},"
                + "\"" + OLD_WORKER + "\":{\"nodeKind\":\"EXISTING\","
                + "\"currentInstallDir\":\"" + SOURCE_INSTALL_DIR + "\","
                + "\"targetInstallDir\":\"" + TARGET_INSTALL_DIR + "\","
                + "\"stableLink\":\"" + STABLE_LINK + "\"},"
                + "\"" + NEW_WORKER + "\":{\"nodeKind\":\"ADDED\","
                + "\"currentInstallDir\":\"\","
                + "\"targetInstallDir\":\"" + TARGET_INSTALL_DIR + "\","
                + "\"stableLink\":\"" + STABLE_LINK + "\"}}");
        attempt.setNodeStateJson("{}");
        attempt.setOperationHistoryJson("[]");
        return attempt;
    }

    private static ServiceRoleInfo role(String hostname, String name, ServiceRoleType type,
                                        int sortNum, CommandType commandType) {
        ServiceRoleInfo role = new ServiceRoleInfo();
        role.setName(name);
        role.setParentName("DS");
        role.setRoleType(type);
        role.setSortNum(sortNum);
        role.setHostname(hostname);
        role.setClusterId(CLUSTER_ID);
        role.setServiceInstanceId(SERVICE_INSTANCE_ID);
        role.setCommandType(commandType);
        role.setHostCommandId("host-command-" + hostname + "-" + name);
        return role;
    }

    private static ServiceNode upgradeNode(ServiceRoleInfo targetMaster, ServiceRoleInfo targetWorker,
                                           ServiceRoleInfo addedWorker) {
        ServiceNode node = new ServiceNode();
        node.setServiceName("DS");
        node.setCommandType(CommandType.UPGRADE_SERVICE);
        node.setCommandId(COMMAND_ID);
        node.setMasterRoles(List.of(targetMaster));
        node.setWorkerRoles(List.of(targetWorker, addedWorker));
        return node;
    }

    private static ServiceUpgradeRequest request(ServiceUpgradeAttemptEntity attempt, ServiceUpgradeOperation operation,
                                                 ServiceRoleInfo role) {
        ServiceUpgradeRequest.Builder request = ServiceUpgradeRequest.newBuilder()
                .setOperation(operation)
                .setUpgradeId(attempt.getUpgradeId())
                .setClusterId(attempt.getClusterId())
                .setServiceInstanceId(attempt.getServiceInstanceId())
                .setTargetInstallDir(TARGET_INSTALL_DIR)
                .setTargetVersion(TARGET_VERSION)
                .setTargetPackage(TARGET_PACKAGE)
                .setTargetPackageSha256(PACKAGE_SHA)
                .setExpectedSchemaFingerprint(SCHEMA_FINGERPRINT)
                .setMinimumSourceVersion("3.4.0");
        if (operation == ServiceUpgradeOperation.MIGRATE_SCHEMA) {
            request.setCurrentInstallDir(SOURCE_INSTALL_DIR)
                    .setSourceProgramVersion(SOURCE_VERSION)
                    .setSourceSchemaVersion(SOURCE_SCHEMA_VERSION);
        } else if (operation == ServiceUpgradeOperation.PREPARE_NODE) {
            request.setStableLink(STABLE_LINK)
                    .setSourceProgramVersion(SOURCE_VERSION);
            if (NEW_WORKER.equals(role.getHostname())) {
                request.setNodeKind(ServiceNodeKind.ADDED);
            } else {
                request.setNodeKind(ServiceNodeKind.EXISTING)
                        .setCurrentInstallDir(SOURCE_INSTALL_DIR);
            }
        }
        return request.build();
    }

    private static ServiceUpgradeReply reply(ServiceUpgradeRequest request, boolean wrongPrepareSha) {
        ServiceUpgradeReply.Builder reply = ServiceUpgradeReply.newBuilder()
                .setUpgradeId(request.getUpgradeId())
                .setTargetPackageSha256(PACKAGE_SHA);
        switch (request.getOperation()) {
            case MIGRATE_SCHEMA -> reply.setResult(ServiceUpgradeResult.SCHEMA_MIGRATED)
                    .setSchemaVersion(TARGET_VERSION)
                    .setSchemaFingerprint(SCHEMA_FINGERPRINT);
            case VERIFY_SCHEMA -> reply.setResult(ServiceUpgradeResult.SCHEMA_VERIFIED)
                    .setSchemaVersion(TARGET_VERSION)
                    .setSchemaFingerprint(SCHEMA_FINGERPRINT);
            case PREPARE_NODE -> {
                reply.setResult(ServiceUpgradeResult.NODE_PREPARED)
                        .setNodeKind(request.getNodeKind())
                        .setNodeStateJson(nodeStateJson(request));
                if (wrongPrepareSha && request.getNodeKind() == ServiceNodeKind.ADDED) {
                    reply.setTargetPackageSha256(WRONG_PACKAGE_SHA);
                }
            }
            default -> throw new AssertionError("Unexpected DS upgrade operation " + request.getOperation());
        }
        return reply.build();
    }

    private static String nodeStateJson(ServiceUpgradeRequest request) {
        boolean existing = request.getNodeKind() == ServiceNodeKind.EXISTING;
        String currentInstallDir = request.getCurrentInstallDir();
        String originalLinkTarget = existing ? "/opt/" + SOURCE_INSTALL_DIR : "";
        return "{\"nodeKind\":\"" + request.getNodeKind().name() + "\","
                + "\"currentInstallDir\":\"" + currentInstallDir + "\","
                + "\"targetInstallDir\":\"" + request.getTargetInstallDir() + "\","
                + "\"stableLink\":\"" + request.getStableLink() + "\","
                + "\"targetWasAbsent\":true,"
                + "\"sourceExisted\":" + existing + ","
                + "\"stableLinkExisted\":" + existing + ","
                + "\"originalLinkTarget\":\"" + originalLinkTarget + "\"}";
    }

    @Test
    void statefulPolicyWithoutSchemaAdapterSkipsSchemaAndAutoAcceptsBeforeCompletingCommands() throws Exception {
        Fixture fixture = new Fixture(false);
        com.datasophon.common.model.ServiceUpgradePolicy policy = new com.datasophon.common.model.ServiceUpgradePolicy();
        policy.setMode(com.datasophon.common.model.ServiceUpgradePolicy.UpgradeMode.STATEFUL_FULL_STOP);
        policy.setRequiresAcceptance(false);
        when(fixture.admission.resolveTargetPolicy(fixture.attempt)).thenReturn(policy);
        when(fixture.admission.resolveMigrationAdapter(eq("DS"), any())).thenReturn(null);
        java.util.concurrent.atomic.AtomicBoolean accepted = new java.util.concurrent.atomic.AtomicBoolean();
        doAnswer(inv -> {
            accepted.set(true);
            return null;
        }).when(fixture.upgrades).finalizeAutoAcceptance(UPGRADE_ID, "SYSTEM");
        try (
                var lifecycle = mockStatic(ServiceLifecycleUtils.class);
                var commands = mockStatic(ServiceCommandUtils.class);
                var installs = mockConstruction(ServiceUpgradeHandler.class,
                        (h, c) -> when(h.handlerRequest(any())).thenReturn(ExecResult.success("installed")));
                var configures = mockConstruction(ServiceConfigureHandler.class,
                        (h, c) -> when(h.handlerRequest(any())).thenReturn(ExecResult.success("configured")));
                var starts = mockConstruction(ServiceStartHandler.class,
                        (h, c) -> when(h.handlerRequest(any())).thenReturn(ExecResult.success("started")));
                var statuses = mockConstruction(ServiceStatusHandler.class,
                        (h, c) -> when(h.handlerRequest(any())).thenReturn(ExecResult.success("running")))) {
            stubVerifiedStops(lifecycle, fixture.trace);
            commands.when(() -> ServiceCommandUtils.handleCommandResult(anyString(), eq(true), eq("success")))
                    .thenAnswer(inv -> {
                        assertThat(accepted).isTrue();
                        return null;
                    });
            fixture.strategy.execute(fixture.node);
            commands.verify(() -> ServiceCommandUtils.handleCommandResult(anyString(), eq(true), eq("success")), times(3));
        }
        assertThat(fixture.trace).noneMatch(event -> event.startsWith("MIGRATE_SCHEMA:") || event.startsWith("VERIFY_SCHEMA:"));
        assertThat(fixture.trace).filteredOn(event -> event.startsWith("PREPARE_NODE:")).hasSize(3);
        verify(fixture.admission, never()).sourceMaster(any());
        verify(fixture.upgrades, never()).inspectInstallDatabase(any(), any(), anyString());
        verify(fixture.upgrades).finish(UPGRADE_ID, ServiceUpgradePhase.CONFIGURING_TARGET,
                ServiceUpgradePhase.STARTING_TARGET, "CONFIGURE_TARGET", "SUCCEEDED");
        verify(fixture.upgrades).finalizeAutoAcceptance(UPGRADE_ID, "SYSTEM");
    }

    @Test
    void unexpectedFailureAfterInstallClosesTheAttemptButLostLockNeverWritesFailure() throws Exception {
        for (boolean lostLock : List.of(false, true)) {
            Fixture fixture = new Fixture(false);
            fixture.attempt.setCommandId(COMMAND_ID);
            when(fixture.admission.findByCommandId(COMMAND_ID)).thenReturn(fixture.attempt);
            RuntimeException failure = lostLock
                    ? new ServiceUpgradeAttemptStore.ExecutionLockLostException("session lost")
                    : new IllegalStateException("metadata write failed");
            doThrow(failure).when(fixture.upgrades).finish(UPGRADE_ID, ServiceUpgradePhase.INSTALLING_TARGET,
                    ServiceUpgradePhase.CONFIGURING_TARGET, "INSTALL_TARGET", "SUCCEEDED");
            try (
                    var lifecycle = mockStatic(ServiceLifecycleUtils.class);
                    var commands = mockStatic(ServiceCommandUtils.class);
                    var installs = mockConstruction(ServiceUpgradeHandler.class,
                            (h, c) -> when(h.handlerRequest(any())).thenReturn(ExecResult.success("installed")))) {
                stubVerifiedStops(lifecycle, fixture.trace);
                assertThatThrownBy(() -> fixture.strategy.execute(fixture.node)).isSameAs(failure);
                commands.verify(() -> ServiceCommandUtils.handleCommandResult(anyString(), eq(true), anyString()), never());
            }
            if (lostLock) {
                verify(fixture.attempts, never()).stopWithFailure(anyString(), anyBoolean(), anyString(), anyString());
            } else {
                verify(fixture.attempts).stopWithFailure(UPGRADE_ID, true, "DEPLOYMENT", "metadata write failed");
            }
        }
    }

    private static final class Fixture {

        private final ServiceUpgradeService upgrades = mock(ServiceUpgradeServiceImpl.class);
        private final ServiceUpgradeAdmissionService admission = mock(ServiceUpgradeAdmissionService.class);
        private final ServiceUpgradeAttemptStore attempts = mock(ServiceUpgradeAttemptStore.class);
        private final WorkerCallAdapter workerCalls = mock(WorkerCallAdapter.class);
        private final ServiceRoleExecutor roleExecutor = mock(ServiceRoleExecutor.class);
        private final ServiceUpgradeAttemptEntity attempt = upgradeAttempt();
        private final ServiceRoleInfo oldMaster = role(OLD_MASTER, "MasterServer", ServiceRoleType.MASTER,
                10, CommandType.STOP_SERVICE);
        private final ServiceRoleInfo oldWorker = role(OLD_WORKER, "WorkerServer", ServiceRoleType.WORKER,
                20, CommandType.STOP_SERVICE);
        private final ServiceRoleInfo targetMaster = role(OLD_MASTER, "MasterServer", ServiceRoleType.MASTER,
                1, CommandType.INSTALL_SERVICE);
        private final ServiceRoleInfo targetWorker = role(OLD_WORKER, "WorkerServer", ServiceRoleType.WORKER,
                2, CommandType.INSTALL_SERVICE);
        private final ServiceRoleInfo addedWorker = role(NEW_WORKER, "WorkerServer", ServiceRoleType.WORKER,
                3, CommandType.INSTALL_SERVICE);
        private final ServiceNode node = upgradeNode(targetMaster, targetWorker, addedWorker);
        private final StatefulFullStopUpgradeStrategy strategy = new StatefulFullStopUpgradeStrategy(
                upgrades, admission, attempts, workerCalls, roleExecutor, mock(ClusterServiceRoleGroupConfigService.class));
        private final List<String> trace = new ArrayList<>();
        private final Map<String, ServiceUpgradeReply> replyByOperationAndHost = new HashMap<>();

        private Fixture(boolean wrongPrepareSha) {
            DsServiceLifecycleStrategyTest.runInMockedInstanceLock(upgrades, admission);
            when(upgrades.beginDeployment(COMMAND_ID)).thenReturn(attempt);
            when(admission.sourceMaster(attempt)).thenReturn(oldMaster);
            when(admission.sourceRoles(attempt)).thenReturn(new ArrayList<>(List.of(oldMaster, oldWorker)));
            when(upgrades.beginTargetRoleMetadataSave(attempt, addedWorker)).thenReturn(true);
            when(admission.nodeRequest(eq(attempt), any(ServiceUpgradeOperation.class), any(ServiceRoleInfo.class)))
                    .thenAnswer(invocation -> {
                        ServiceUpgradeOperation operation = invocation.getArgument(1);
                        ServiceRoleInfo role = invocation.getArgument(2);
                        return request(attempt, operation, role);
                    });
            doCallRealMethod().when(upgrades).assertBackupConfirmation(attempt);
            doAnswer(invocation -> {
                trace.add("SOURCE_RECHECK");
                return null;
            })
                    .when(upgrades).verifySourceBeforeMutation(attempt);
            when(attempts.nodeReceiptMatches(eq(UPGRADE_ID), anyString(), eq(ServiceUpgradeOperation.PREPARE_NODE),
                    any(ServiceUpgradeReply.class))).thenAnswer(invocation -> {
                        String host = invocation.getArgument(1);
                        ServiceUpgradeReply rep = invocation.getArgument(3);
                        return rep != null && attempt.getUpgradeId().equals(rep.getUpgradeId())
                                && !host.isBlank();
                    });
            when(workerCalls.executeServiceUpgrade(anyString(), any(ServiceUpgradeRequest.class), anyLong()))
                    .thenAnswer(invocation -> {
                        String hostname = invocation.getArgument(0);
                        ServiceUpgradeRequest request = invocation.getArgument(1);
                        trace.add(request.getOperation().name() + ":" + hostname);
                        ServiceUpgradeReply response = reply(request, wrongPrepareSha);
                        replyByOperationAndHost.put(key(request.getOperation(), hostname), response);
                        return response;
                    });
        }

    }
}
