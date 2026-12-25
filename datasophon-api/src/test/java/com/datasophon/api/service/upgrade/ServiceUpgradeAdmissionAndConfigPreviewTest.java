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

import static com.datasophon.api.service.upgrade.UpgradeAdmissionFixture.definition;
import static com.datasophon.api.service.upgrade.UpgradeAdmissionFixture.host;
import static com.datasophon.api.service.upgrade.UpgradeAdmissionFixture.installed;
import static com.datasophon.api.service.upgrade.UpgradeAdmissionFixture.prepareStatefulWithoutMigration;
import static com.datasophon.api.service.upgrade.UpgradeTestFixtures.baseAttempt;
import static com.datasophon.api.service.upgrade.UpgradeTestFixtures.preparedUpgrade;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datasophon.api.controller.v2.ServiceUpgradeV2Controller;
import com.datasophon.api.dto.upgrade.ServiceUpgradeConfigPreviewRequest;
import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.security.ClusterManagerGuard;
import com.datasophon.api.service.upgrade.impl.ServiceUpgradeServiceImpl;
import com.datasophon.common.model.ServiceUpgradePolicy;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.dao.enums.ClusterState;
import com.datasophon.grpc.api.ServiceUpgradeOperation;
import com.datasophon.grpc.api.ServiceUpgradeReply;
import com.datasophon.grpc.api.ServiceUpgradeRequest;
import com.datasophon.grpc.api.ServiceUpgradeResult;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.fasterxml.jackson.databind.ObjectMapper;

class ServiceUpgradeAdmissionAndConfigPreviewTest {

    static {
        System.setProperty("commonPropertiesLocation", java.nio.file.Path.of("..", "conf", "api.properties").toAbsolutePath().toString());
    }
    private static final String SHA = "a".repeat(64);

    @Test
    void missingDeclaredAdapterRejectsPreparationBeforeReservingInstance() {
        var f = new UpgradeAdmissionFixture();
        f.target.setServiceJson(f.target.getServiceJson().replace("STATELESS_DIRECT", "STATEFUL_FULL_STOP")
                .replace("\"mode\":", "\"migrationAdapter\":\"NOPE\",\"mode\":"));
        var request = f.request();
        request.setBackupReference("verified-backup");
        request.setBackupRecoverabilityConfirmed(true);
        when(f.attempts.createAfterAdmission(any())).thenAnswer(inv -> inv.getArgument(0));

        assertThatThrownBy(() -> f.service.prepare(5, request, "operator"))
                .isInstanceOf(BusinessException.class).hasMessageContaining("NOPE").hasMessageContaining("未注册");
        verify(f.attempts, never()).createAfterAdmission(any());
    }

    @Test
    void missingDeclaredAdapterBlocksExecutionBeforeBindingDag() {
        var f = new UpgradeAdmissionFixture();
        f.target.setServiceJson(f.target.getServiceJson().replace("STATELESS_DIRECT", "STATEFUL_FULL_STOP")
                .replace("\"mode\":", "\"migrationAdapter\":\"NOPE\",\"mode\":"));
        var attempt = preparedUpgrade("prepared", 5, 17, f.target);
        when(f.attempts.findByUpgradeId("prepared")).thenReturn(attempt);

        assertThatThrownBy(() -> f.service.executeUpgrade(5, "prepared", "operator"))
                .isInstanceOf(BusinessException.class).hasMessageContaining("NOPE");
        verify(f.attempts, never()).bindDeployment(any(), any(), any(), any(), any());
        assertThat(attempt.getPhase()).isEqualTo("PREPARED");
    }

    @Test
    void explicitAdapterNeverFallsBackToServiceName() {
        var f = new UpgradeAdmissionFixture();
        var adapter = mock(ServiceMigrationAdapter.class);
        when(adapter.supports("DS")).thenReturn(true);
        f.adapters.add(adapter);
        var policy = new ServiceUpgradePolicy();
        assertThat(f.service.resolveMigrationAdapter("DS", policy)).isSameAs(adapter);
        assertThat(f.service.resolveMigrationAdapter("OTHER", null)).isNull();
        policy.setMigrationAdapter("NOPE");
        assertThatThrownBy(() -> f.service.resolveMigrationAdapter("DS", policy))
                .isInstanceOf(BusinessException.class).hasMessageContaining("NOPE");
        policy.setMigrationAdapter("DS");
        assertThat(f.service.resolveMigrationAdapter("OTHER", policy)).isSameAs(adapter);
    }

    @Test
    void statefulPrepareWithoutMigrationAdapterDoesNotInventSchemaVersions() {
        var prepared = prepareStatefulWithoutMigration();
        assertThat(prepared.getUpgradeMode()).isEqualTo("STATEFUL_FULL_STOP");
        assertThat(prepared.getSourceSchemaVersion()).isNull();
        assertThat(prepared.getObservedSchemaVersion()).isNull();
    }

    @Test
    void candidatesRejectMissingArm64PackageBeforePreparation() {
        var f = new UpgradeAdmissionFixture();
        f.target.setArch("{\"x86_64\":{\"packageName\":\"zk.tar.gz\",\"decompressPackageName\":\"zk-3.8.4\"}}");
        f.hostsOnCluster(List.of(host("arm-node", "arm64")));
        var candidate = f.service.candidates(5, 17).getCandidates().getFirst();
        assertThat(candidate.isCompatible()).isFalse();
        assertThat(candidate.getIncompatibleReason()).contains("arm64", "arm-node");
    }

    @Test
    void prepareRejectsForeignInstanceBeforeAcquiringItsExecutionLock() {
        var f = new UpgradeAdmissionFixture();
        f.instance.setClusterId(9);
        when(f.attempts.withExecutionLock(eq(17), any())).thenThrow(new ServiceUpgradeAttemptStore.ExecutionLockBusyException());
        assertThatThrownBy(() -> f.service.prepare(5, f.request(), "operator"))
                .isInstanceOf(BusinessException.class).hasMessageContaining("不属于指定集群");
        verify(f.attempts, never()).withExecutionLock(any(), any());
    }

    @Test
    void commonPackageCoversArm64ButMissingArchitectureIsNotAssumed() {
        var f = new UpgradeAdmissionFixture();
        f.hostsOnCluster(List.of(host("arm-node", "arm64")));
        assertThat(f.service.candidates(5, 17).getCandidates().getFirst().isCompatible()).isTrue();
        f.hostsOnCluster(List.of(host("unknown-node", null)));
        var unknown = f.service.candidates(5, 17).getCandidates().getFirst();
        assertThat(unknown.isCompatible()).isFalse();
        assertThat(unknown.getIncompatibleReason()).contains("unknown-node", "CPU 架构");
    }

    @Test
    void fullStopWithoutSchemaAdapterExposesTheDeclaredAcceptancePolicy() {
        var f = new UpgradeAdmissionFixture();
        f.target.setServiceJson(f.target.getServiceJson().replace("STATELESS_DIRECT", "STATEFUL_FULL_STOP")
                .replace("\"mode\":", "\"requiresAcceptance\":false,\"mode\":"));
        var candidate = f.service.candidates(5, 17).getCandidates().getFirst();
        assertThat(candidate.isCompatible()).isTrue();
        assertThat(candidate.isRequiresAcceptance()).isFalse();
    }

    @Test
    void prepareRejectsDeletingClusterWithoutCreatingAttempt() {
        var f = new UpgradeAdmissionFixture();
        f.cluster.setClusterState(ClusterState.DELETING);
        assertThatThrownBy(() -> f.service.prepare(5, f.request(), "operator")).hasMessageContaining("集群正在删除");
        verify(f.attempts, never()).createAfterAdmission(any());
        verify(f.attempts, never()).lockServiceInstance(any());
    }

    @Test
    void prepareCannotBypassMissingPackageArchitecture() {
        var f = new UpgradeAdmissionFixture();
        var installed = installed("arm-node");
        f.hostsOnCluster(List.of(host("arm-node", "arm64")));
        when(f.roles.getServiceRoleInstanceListByServiceId(17)).thenReturn(List.of(installed));
        f.target.setArch("{\"x86_64\":{\"packageName\":\"zk.tar.gz\",\"decompressPackageName\":\"zk-3.8.4\"}}");
        assertThatThrownBy(() -> f.service.prepare(5, f.request(), "operator"))
                .hasMessageContaining("主机架构对应的包名或解压目录");
        verify(f.attempts, never()).createAfterAdmission(any());
    }

    @Test
    void prepareRejectsDistinctArchitecturePackagesWithASinglePinnedDigest() {
        var f = new UpgradeAdmissionFixture();
        f.hostsOnCluster(List.of(host("x86-node", "x86_64"), host("arm-node", "arm64")));
        when(f.roles.getServiceRoleInstanceListByServiceId(17)).thenReturn(List.of(installed("x86-node"), installed("arm-node")));
        f.target.setArch("""
                {"x86_64":{"packageName":"zk-x86.tar.gz","decompressPackageName":"zk-3.8.4"},
                 "arm64":{"packageName":"zk-arm.tar.gz","decompressPackageName":"zk-3.8.4"}}
                """);
        assertThatThrownBy(() -> f.service.prepare(5, f.request(), "operator"))
                .hasMessageContaining("暂不支持跨架构集群升级");
        verify(f.attempts, never()).createAfterAdmission(any());
    }

    @Test
    void prepareRejectsAStableLinkThatDiffersFromThePlatformLink() {
        var f = new UpgradeAdmissionFixture();
        f.target.setServiceJson(f.target.getServiceJson().replace("\"stableLink\":\"zookeeper\"", "\"stableLink\":\"other-link\""));
        assertThatThrownBy(() -> f.service.prepare(5, f.request(), "operator"))
                .hasMessageContaining("stableLink").hasMessageContaining("不一致");
        verify(f.attempts, never()).createAfterAdmission(any());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            3.6.3 | 3.8.4 | "minSourceVersion":"3.6.4" | 最低源版本
            3.6.3 | 3.8.4 | "maxSourceVersionExclusive":"3.6.3" | 版本上限
            3.6.3 | 3.8.4 | "blockedSourceRanges":[{"minimumInclusive":"3.6.3","maximumExclusive":"3.7.0"}] | 受阻升级区间
            v3.6.3 | 3.8.4 | "minSourceVersion":"3.7.0" | 三段数字
            v3.6.3 | v3.8.4 | "minSourceVersion":"3.7.0" | 三段数字
            3.6.3 | v3.5.0 | "minSourceVersion":"3.0.0" | 三段数字
            3.6.3 | 3.8.4-SNAPSHOT | "minSourceVersion":"3.0.0" | 三段数字
            3.6.3-SNAPSHOT | 3.8.4 | "minSourceVersion":"3.0.0" | 三段数字
            3.6.3 | 3.08.4 | "minSourceVersion":"3.0.0" | 三段数字
            3.6.3 | 3.9 | "minSourceVersion":"3.0.0" | 三段数字
            3.6.3 | 3.9.2147483648 | "minSourceVersion":"3.0.0" | 三段数字
            3.6.3 | 3.8.4 | "minSourceVersion":"v3.1.0" | 三段数字
            3.6.3 | 3.8.4 | "minimumSourceVersion":"3.1.0-rc1" | 三段数字
            3.6.3 | 3.8.4 | "minSourceVersion":"" | 三段数字
            3.6.3 | 3.8.4 | "maxSourceVersionExclusive":"v3.6.3" | 三段数字
            3.6.3 | 3.8.4 | "blockedSourceRanges":[{"minimumInclusive":"v3.6.3","maximumExclusive":"3.7.0"}] | 三段数字
            3.6.3 | 3.8.4 | "blockedSourceRanges":[{"minimumInclusive":"3.6.3","maximumExclusive":"3.7"}] | 三段数字
            3.6.3 | 3.8.4 | "minSourceVersion":"3.7.0","maxSourceVersionExclusive":"3.6.0" | 下限必须小于上限
            3.6.3 | 3.8.4 | "blockedSourceRanges":[{"minimumInclusive":"3.6.3","maximumExclusive":"3.6.3"}] | 下限必须小于上限
            3.6.3 | 3.8.4 | "blockedSourceRanges":[{"minimumInclusive":"3.7.0","maximumExclusive":"3.6.0"}] | 下限必须小于上限
            """)
    void candidatesAndPrepareRejectInvalidVersionsAndBounds(String source, String target, String policy, String reason) {
        var f = new UpgradeAdmissionFixture();
        f.source.setServiceVersion(source).setServiceJson(definition(1, source).getServiceJson());
        f.target.setServiceVersion(target).setServiceJson(definition(2, target).getServiceJson()
                .replace("\"mode\":", policy + ",\"mode\":"));
        var candidate = f.service.candidates(5, 17).getCandidates().getFirst();
        assertThat(candidate.isCompatible()).isFalse();
        assertThat(candidate.getIncompatibleReason()).contains(reason);
        assertThatThrownBy(() -> f.service.prepare(5, f.request(), "operator"))
                .isInstanceOf(BusinessException.class).hasMessage(candidate.getIncompatibleReason());
        verify(f.attempts, never()).createAfterAdmission(any());
    }

    @Test
    void admissionIncludesMinimumAndExcludesEndOfBlockedRange() {
        var f = new UpgradeAdmissionFixture();
        f.target.setServiceJson(f.target.getServiceJson().replace("\"mode\":",
                "\"minSourceVersion\":\"3.6.3\",\"maxSourceVersionExclusive\":\"3.7.0\","
                        + "\"blockedSourceRanges\":[{\"minimumInclusive\":\"3.6.0\",\"maximumExclusive\":\"3.6.3\"}],\"mode\":"));
        var prepared = org.mockito.ArgumentCaptor.forClass(ServiceUpgradeAttemptEntity.class);
        when(f.attempts.createAfterAdmission(prepared.capture())).thenAnswer(inv -> inv.getArgument(0));

        assertThat(f.service.candidates(5, 17).getCandidates().getFirst().isCompatible()).isTrue();
        f.service.prepare(5, f.request(), "operator");

        assertThat(prepared.getValue().getSourceProgramVersion()).isEqualTo("3.6.3");
        assertThat(prepared.getValue().getTargetProgramVersion()).isEqualTo("3.8.4");
        assertThat(prepared.getValue().getLastResult()).isEqualTo("PREPARED");
    }

    @Test
    void prepareRejectsSensitiveOverridesBeforeCreatingAnAttempt() {
        var f = new UpgradeAdmissionFixture();
        f.target.setServiceConfig("""
                [{"name":"port","type":"input"},{"name":"connection","type":"password"}]
                """);
        when(f.attempts.createAfterAdmission(any())).thenAnswer(inv -> inv.getArgument(0));
        var request = f.request();
        for (Map<String, Object> override : List.<Map<String, Object>>of(
                Map.of("connection", "probe-change"), Map.of("s3.access-key", "probe-change"),
                Map.of("port", List.of(Map.of("key", "api_token", "value", "probe-change"))))) {
            request.setConfigOverrides(override);
            assertThatThrownBy(() -> f.service.prepare(5, request, "operator"))
                    .isInstanceOf(BusinessException.class).hasMessageContaining("敏感").hasMessageNotContaining("probe-change");
        }
        verify(f.attempts, never()).createAfterAdmission(any());
        request.setConfigOverrides(Map.of("port", "2184"));
        f.service.prepare(5, request, "operator");
        var prepared = org.mockito.ArgumentCaptor.forClass(ServiceUpgradeAttemptEntity.class);
        verify(f.attempts).createAfterAdmission(prepared.capture());
        assertThat(prepared.getValue().getMergedConfigJson()).isEqualTo(UpgradeJson.toJson(request.getConfigOverrides()));
    }

    @Test
    void previewResponseRedactsAllValueChannels() {
        var f = new UpgradeAdmissionFixture();
        f.source.setServiceConfig("""
                [{"name":"connection","type":"password","value":"probe-old"}]
                """);
        f.configs.getConfigByRoleGroupId(88).setConfigJson("""
                [{"name":"connection","type":"input","value":"probe-current"},
                 {"name":"retired","type":"password","value":"probe-retired"}]
                """);
        f.target.setServiceConfig("""
                [{"name":"connection","type":"input","defaultValue":"probe-default","selectValue":["probe-option"]},
                 {"name":"apiToken","type":"input","value":"probe-token"},
                 {"name":"aws.s3.access.key.id","type":"input","value":"probe-key"},
                 {"name":"newField","type":"password","hidden":true,"value":"probe-new"},
                 {"name":"custom","type":"custom","value":[{"nested":{"password":"probe-nested"}}]},
                 {"name":"public","type":"input","value":"visible"}]
                """);
        var guard = mock(ClusterManagerGuard.class);
        var controller = new ServiceUpgradeV2Controller(
                new ServiceUpgradeServiceImpl(f.attempts, f.service, null, f.roles, null), guard);
        var request = new ServiceUpgradeConfigPreviewRequest();
        request.setTargetFrameServiceId(2);
        var response = controller.configPreview(5, 17, request, null);
        verify(guard).requireClusterManager(5, null);
        var data = new ObjectMapper().valueToTree(response).path("data");
        assertThat(data.path("added").toString()).contains("visible");
        assertThat(data.toString()).doesNotContain("probe-");
        var preview = response.getData();
        assertThat(preview.preserved().getFirst().sensitive()).isTrue();
        assertThat(preview.changedDefaults().getFirst().customized()).isTrue();
        assertThat(preview.removed().getFirst().sensitive()).isTrue();
        assertThat(preview.added()).filteredOn(item -> item.sensitive()).extracting(item -> item.name())
                .containsExactly("apiToken", "aws.s3.access.key.id", "newField", "custom");
        assertThat(preview.mergedParameters()).filteredOn(item -> "newField".equals(item.getName()))
                .singleElement().satisfies(item -> {
                    assertThat(item.isHidden()).isTrue();
                    assertThat(item.getType()).isEqualTo("password");
                });
    }

    @Test
    void configPreviewPreservesCustomValuesAndShowsTheNewDefaults() {
        var f = new UpgradeAdmissionFixture();
        f.target.setServiceConfig("""
                [{"name":"port","value":"2182"},{"name":"added","value":"new-default"}]
                """);
        var preview = f.service.configPreview(5, 17, 2);
        assertThat(preview.sourceVersion()).isEqualTo("3.6.3");
        assertThat(preview.targetVersion()).isEqualTo("3.8.4");
        assertThat(preview.changedDefaults()).singleElement().satisfies(item -> {
            assertThat(item.name()).isEqualTo("port");
            assertThat(item.currentValue()).isEqualTo("2183");
            assertThat(item.targetDefaultValue()).isEqualTo("2182");
            assertThat(item.mergedValue()).isEqualTo("2183");
            assertThat(item.customized()).isTrue();
        });
        assertThat(preview.added()).singleElement().satisfies(item -> {
            assertThat(item.name()).isEqualTo("added");
            assertThat(item.mergedValue()).isEqualTo("new-default");
        });
        verify(f.attempts, never()).withExecutionLock(any(), any());
    }

    @Test
    void failedOperatorStopRevokesPartialEnrollmentWithoutTouchingMainCommand() {
        var f = new UpgradeAdmissionFixture();
        var attempt = baseAttempt("upgrade", 5, 17);
        attempt.setTargetPackageSha256(SHA);
        attempt.setNodePlanJson("{\"lab01\":{},\"lab05\":{}}");
        attempt.setServiceName("OTELCOLLECTOR");
        attempt.setOperationKind("UPGRADE");
        attempt.setCommandId("main");
        attempt.setOperatorStopCommandId("stop");
        attempt.setPhase("STOPPING_OPERATOR");
        when(f.attempts.requireCommandFenceEnrollment("upgrade", "stop")).thenReturn(attempt);
        var calls = new java.util.ArrayList<String>();
        when(f.workerCalls.executeServiceUpgrade(any(), any(), eq(30L))).thenAnswer(inv -> {
            ServiceUpgradeRequest request = inv.getArgument(1);
            String host = inv.getArgument(0);
            calls.add(host + ":" + request.getOperation() + ":" + request.getCommandId());
            if (host.equals("lab05")) {
                throw io.grpc.Status.UNAVAILABLE.asRuntimeException();
            }
            return ServiceUpgradeReply.newBuilder().setCommandId("stop").setUpgradeId("upgrade")
                    .setTargetPackageSha256(SHA)
                    .setResult(request.getOperation() == ServiceUpgradeOperation.OPEN_COMMAND
                            ? ServiceUpgradeResult.COMMAND_FENCE_READY
                            : ServiceUpgradeResult.COMMAND_REVOKED_QUIESCENT)
                    .build();
        });
        assertThatThrownBy(() -> f.service.openCommandFence(attempt, "stop")).hasMessageContaining("UNAVAILABLE");
        assertThat(calls).containsExactly("lab01:OPEN_COMMAND:stop", "lab05:OPEN_COMMAND:stop",
                "lab01:REVOKE_COMMAND:stop", "lab05:REVOKE_COMMAND:stop");
        verify(f.attempts, never()).pinCommandFenceReady(any(), any(), any(), any());
    }

    @Test
    void unsupportedWorkerFenceIsExplicitlyRejectedWithoutPersistingReady() {
        var f = new UpgradeAdmissionFixture();
        var attempt = baseAttempt("fence-unsupported", 5, 17);
        attempt.setTargetPackageSha256(SHA);
        attempt.setNodePlanJson("{\"x86-node\":{}}");
        attempt.setServiceName("ZOOKEEPER");
        attempt.setCommandId("fence-command");
        attempt.setPhase("PREPARED");
        when(f.attempts.requireCommandFenceEnrollment("fence-unsupported", "fence-command")).thenReturn(attempt);
        when(f.workerCalls.executeServiceUpgrade(eq("x86-node"), any(), org.mockito.ArgumentMatchers.anyLong()))
                .thenThrow(io.grpc.Status.UNIMPLEMENTED.asRuntimeException());
        assertThatThrownBy(() -> f.service.openCommandFence(attempt, "fence-command"))
                .hasMessageContaining("不支持命令围栏协议").hasMessageContaining("请先升级 Worker");
        verify(f.attempts, never()).pinCommandFenceReady(any(), any(), any(), any());
    }
}
