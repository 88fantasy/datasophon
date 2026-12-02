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

package com.datasophon.api.service.dsupgrade;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.datasophon.api.dto.dsupgrade.DsUpgradePrepareRequest;
import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.ClusterInfoService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.service.ClusterServiceRoleInstanceWebuisService;
import com.datasophon.api.service.FrameServiceRoleService;
import com.datasophon.api.service.FrameServiceService;
import com.datasophon.api.service.host.ClusterHostService;
import com.datasophon.common.enums.CommandType;
import com.datasophon.dao.entity.ClusterHostDO;
import com.datasophon.dao.entity.ClusterInfoEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.entity.DsUpgradeAttemptEntity;
import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.dao.entity.FrameServiceRoleEntity;
import com.datasophon.dao.enums.ClusterArchType;
import com.datasophon.grpc.api.DsUpgradeOperation;
import com.datasophon.grpc.api.DsUpgradeReply;
import com.datasophon.grpc.api.DsUpgradeResult;

import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.alibaba.fastjson2.JSON;

class DsUpgradeBackupProofTest {

    static {
        System.setProperty("commonPropertiesLocation", java.nio.file.Path.of("..", "conf", "api.properties").toAbsolutePath().toString());
    }

    private static final int CLUSTER = 5;
    private static final int INSTANCE = 17;
    private static final String HOST = "old-master";
    private static final String SHA = "a".repeat(64);
    private static final String FINGERPRINT = "b".repeat(64);

    @Test
    void missingFalseOrNullProofAndMissingReferenceRejectBeforeAnyWorkerOrStoreCall() {
        Fixture f = new Fixture();
        for (Boolean proof : Arrays.asList(null, false)) {
            DsUpgradePrepareRequest request = request();
            request.setBackupRecoverabilityConfirmed(proof);
            assertThatThrownBy(() -> f.service().prepare(CLUSTER, request, "operator"))
                    .isInstanceOf(BusinessException.class).hasMessageContaining("备份可恢复");
        }
        for (String reference : Arrays.asList(null, "", "  ")) {
            DsUpgradePrepareRequest request = request();
            request.setBackupReference(reference);
            assertThatThrownBy(() -> f.service().prepare(CLUSTER, request, "operator"))
                    .isInstanceOf(BusinessException.class);
        }
        DsUpgradePrepareRequest notDrained = request();
        notDrained.setSchedulingDrained(false);
        assertThatThrownBy(() -> f.service().prepare(CLUSTER, notDrained, "operator"))
                .isInstanceOf(BusinessException.class);
        verifyNoInteractions(f.attempts, f.worker, f.instances, f.roles, f.frames, f.frameRoles, f.clusters, f.hosts);
    }

    @Test
    void confirmationIsBoundToServerActorTimeInstanceAndReadBackAfterServiceRecreation() {
        Fixture f = new Fixture();
        f.baseline();
        long before = System.currentTimeMillis();
        var response = f.service().prepare(CLUSTER, request(), "authenticated-operator");
        long after = System.currentTimeMillis();
        assertThat(f.saved.getBackupRecoverabilityConfirmed()).isTrue();
        assertThat(f.saved.getBackupConfirmedBy()).isEqualTo("authenticated-operator");
        assertThat(f.saved.getBackupConfirmedTime().getTime()).isBetween(before, after);
        assertThat(f.saved.getServiceInstanceId()).isEqualTo(INSTANCE);
        assertThat(f.saved.getSchemaFingerprint()).isEqualTo(FINGERPRINT);
        assertThat(f.saved.getBackupReference()).isEqualTo("backup-proof");
        var source = JSON.parseObject(f.saved.getRoleSnapshotJson()).getJSONArray("source").getJSONObject(0);
        assertThat(source.getInteger("roleInstanceId")).isEqualTo(11);
        assertThat(source.getInteger("roleGroupId")).isEqualTo(4);
        var recreatedStatus = f.service().status(CLUSTER, response.getUpgradeId());
        assertThat(recreatedStatus.getBackupRecoverabilityConfirmed()).isTrue();
        assertThat(recreatedStatus.getBackupConfirmedBy()).isEqualTo(f.saved.getBackupConfirmedBy());
        assertThat(recreatedStatus.getBackupConfirmedTime()).isEqualTo(f.saved.getBackupConfirmedTime());
        assertThat(recreatedStatus.getSchemaFingerprint()).isEqualTo(FINGERPRINT);
        ArgumentCaptor<com.datasophon.grpc.api.DsUpgradeRequest> requests = ArgumentCaptor.forClass(com.datasophon.grpc.api.DsUpgradeRequest.class);
        verify(f.worker).executeDsUpgrade(eq(HOST), requests.capture(), anyLong());
        assertThat(requests.getValue().getOperation()).isEqualTo(DsUpgradeOperation.INSPECT_SCHEMA);
    }

    @Test
    void k8sClusterIsRejectedBeforeLoadingDefinitionsOrContactingAWorker() {
        Fixture f = new Fixture();
        f.baseline();
        ClusterInfoEntity cluster = new ClusterInfoEntity();
        cluster.setClusterFrame("physical");
        cluster.setArchType(ClusterArchType.k8s);
        when(f.clusters.getById(CLUSTER)).thenReturn(cluster);

        assertThatThrownBy(() -> f.service().prepare(CLUSTER, request(), "operator"))
                .isInstanceOf(BusinessException.class).hasMessageContaining("仅支持物理集群");
        verifyNoInteractions(f.frames, f.roles, f.worker, f.attempts);
    }

    @Test
    void legacyReferenceWithoutExplicitProofCannotBindAnUpgradeAfterServiceRecreation() {
        Fixture f = new Fixture();
        f.baseline();
        f.service().prepare(CLUSTER, request(), "operator");
        for (Boolean proof : Arrays.asList(null, false)) {
            f.saved.setBackupRecoverabilityConfirmed(proof);
            assertThatThrownBy(() -> f.service().registerDeployment(f.instance, f.target,
                    CommandType.UPGRADE_SERVICE, "upgrade-command"))
                    .isInstanceOf(BusinessException.class).hasMessageContaining("备份可恢复证明");
        }
        verify(f.attempts, never()).bindDeployment(anyString(), any(), anyString(), anyString(), anyString());
        verify(f.worker).executeDsUpgrade(eq(HOST), any(), anyLong());
    }

    private static DsUpgradePrepareRequest request() {
        DsUpgradePrepareRequest request = new DsUpgradePrepareRequest();
        request.setServiceInstanceId(INSTANCE);
        request.setTargetFrameServiceId(2);
        request.setSchedulingDrained(true);
        request.setBackupReference(" backup-proof ");
        request.setBackupRecoverabilityConfirmed(true);
        return request;
    }

    private static class Fixture {
        final DsUpgradeAttemptStore attempts = mock(DsUpgradeAttemptStore.class);
        final ClusterServiceInstanceService instances = mock(ClusterServiceInstanceService.class);
        final ClusterServiceRoleInstanceService roles = mock(ClusterServiceRoleInstanceService.class);
        final ClusterInfoService clusters = mock(ClusterInfoService.class);
        final FrameServiceService frames = mock(FrameServiceService.class);
        final FrameServiceRoleService frameRoles = mock(FrameServiceRoleService.class);
        final ClusterHostService hosts = mock(ClusterHostService.class);
        final WorkerCallAdapter worker = mock(WorkerCallAdapter.class);
        final ClusterServiceRoleInstanceWebuisService webuis = mock(ClusterServiceRoleInstanceWebuisService.class);
        ClusterServiceInstanceEntity instance;
        FrameServiceEntity target;
        DsUpgradeAttemptEntity saved;

        DsUpgradeService service() {
            return new DsUpgradeService(attempts, instances, roles, clusters, frames, frameRoles, hosts, worker, webuis);
        }

        void baseline() {
            instance = new ClusterServiceInstanceEntity();
            instance.setId(INSTANCE);
            instance.setClusterId(CLUSTER);
            instance.setServiceName("DS");
            instance.setFrameServiceId(1);
            when(instances.getById(INSTANCE)).thenReturn(instance);
            ClusterInfoEntity cluster = new ClusterInfoEntity();
            cluster.setClusterFrame("physical");
            cluster.setArchType(ClusterArchType.physical);
            when(clusters.getById(CLUSTER)).thenReturn(cluster);
            FrameServiceEntity source = frame(1, "3.4.1");
            target = frame(2, "3.4.3");
            when(frames.getById(1)).thenReturn(source);
            when(frames.getById(2)).thenReturn(target);
            ClusterServiceRoleInstanceEntity master = new ClusterServiceRoleInstanceEntity();
            master.setId(11);
            master.setServiceId(INSTANCE);
            master.setClusterId(CLUSTER);
            master.setServiceRoleName("MasterServer");
            master.setHostname(HOST);
            master.setRoleGroupId(4);
            when(roles.getServiceRoleInstanceListByServiceId(INSTANCE)).thenReturn(List.of(master));
            FrameServiceRoleEntity definition = new FrameServiceRoleEntity();
            definition.setServiceRoleName("MasterServer");
            definition.setServiceRoleJson("{\"name\":\"MasterServer\",\"roleType\":\"MASTER\"}");
            when(frameRoles.getAllServiceRoleList(1)).thenReturn(List.of(definition));
            ClusterHostDO host = new ClusterHostDO();
            host.setHostname(HOST);
            host.setCpuArchitecture("amd64");
            when(hosts.getClusterHostByHostname(HOST)).thenReturn(host);
            when(worker.executeDsUpgrade(eq(HOST), any(), anyLong())).thenAnswer(call -> {
                com.datasophon.grpc.api.DsUpgradeRequest request = call.getArgument(1);
                return DsUpgradeReply.newBuilder().setUpgradeId(request.getUpgradeId())
                        .setResult(DsUpgradeResult.SCHEMA_VERSION_READ).setSchemaVersion("3.4.1")
                        .setSchemaFingerprint(FINGERPRINT).build();
            });
            when(attempts.createAfterAdmission(any())).thenAnswer(call -> {
                saved = call.getArgument(0);
                saved.setPhase(DsUpgradePhase.PREPARED.name());
                return saved;
            });
            when(attempts.findByUpgradeId(anyString())).thenAnswer(call -> saved != null
                    && saved.getUpgradeId().equals(call.getArgument(0)) ? saved : null);
            when(attempts.findActive(INSTANCE)).thenAnswer(call -> saved);
        }

        FrameServiceEntity frame(int id, String version) {
            FrameServiceEntity frame = new FrameServiceEntity();
            frame.setId(id);
            frame.setServiceName("DS");
            frame.setServiceVersion(version);
            frame.setFrameCode("physical");
            frame.setServiceJsonMd5("ddl-" + version);
            frame.setArch("{\"amd64\":{\"packageName\":\"ds-" + version + ".tar.gz\",\"decompressPackageName\":\"dolphinscheduler-" + version + "\"}}");
            frame.setServiceJson("{\"name\":\"DS\",\"version\":\"" + version + "\",\"roles\":[],\"schemaUpgrade\":{\"minimumSourceVersion\":\"3.0.0\",\"packageSha256\":\"" + SHA
                    + "\",\"blockedSourceRanges\":[{\"minimumInclusive\":\"3.0.0\",\"maximumExclusive\":\"3.2.0\",\"reason\":\"resource rebuild\"}]}}");
            return frame;
        }
    }
}
