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

import static com.datasophon.api.service.upgrade.UpgradeTestFixtures.instance;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.datasophon.api.dto.upgrade.ServiceUpgradePrepareRequest;
import com.datasophon.api.master.DAGExecutor;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.ClusterInfoService;
import com.datasophon.api.service.ClusterServiceInstanceRoleGroupService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.ClusterServiceRoleGroupConfigService;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.service.FrameServiceRoleService;
import com.datasophon.api.service.FrameServiceService;
import com.datasophon.api.service.cmd.ClusterServiceCommandHostCommandService;
import com.datasophon.api.service.cmd.ClusterServiceCommandHostService;
import com.datasophon.api.service.cmd.ClusterServiceCommandService;
import com.datasophon.api.service.dag.DAGService;
import com.datasophon.api.service.host.ClusterHostService;
import com.datasophon.api.service.upgrade.impl.ServiceUpgradeAdmissionServiceImpl;
import com.datasophon.dao.entity.ClusterHostDO;
import com.datasophon.dao.entity.ClusterInfoEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceRoleGroup;
import com.datasophon.dao.entity.ClusterServiceRoleGroupConfig;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.dao.entity.FrameServiceRoleEntity;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.dao.enums.ClusterArchType;
import com.datasophon.dao.enums.ClusterState;
import com.datasophon.dao.enums.RoleType;
import com.datasophon.dao.enums.ServiceState;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import org.springframework.transaction.PlatformTransactionManager;

import com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper;

final class UpgradeAdmissionFixture {

    private static final String SHA = "a".repeat(64);
    final ServiceUpgradeAttemptStore attempts = mock(ServiceUpgradeAttemptStore.class);
    final ClusterInfoService clusters = mock(ClusterInfoService.class);
    final ClusterServiceInstanceService instances = mock(ClusterServiceInstanceService.class);
    final ClusterServiceRoleInstanceService roles = mock(ClusterServiceRoleInstanceService.class);
    final ClusterServiceInstanceRoleGroupService groups = mock(ClusterServiceInstanceRoleGroupService.class);
    final ClusterServiceRoleGroupConfigService configs = mock(ClusterServiceRoleGroupConfigService.class);
    final FrameServiceService definitions = mock(FrameServiceService.class);
    final FrameServiceRoleService roleDefinitions = mock(FrameServiceRoleService.class);
    final ClusterHostService hosts = mock(ClusterHostService.class);
    final WorkerCallAdapter workerCalls = mock(WorkerCallAdapter.class);
    final ClusterInfoEntity cluster = physicalCluster(5);
    final ClusterServiceInstanceEntity instance = instance(17, "ZOOKEEPER");
    final FrameServiceEntity source = definition(1, "3.6.3");
    final FrameServiceEntity target = definition(2, "3.8.4");
    final List<ServiceMigrationAdapter> adapters = new ArrayList<>();
    final ServiceUpgradeAdmissionServiceImpl service = new ServiceUpgradeAdmissionServiceImpl(
            attempts, clusters, instances, roles, groups, configs, definitions, roleDefinitions, hosts,
            mock(ClusterServiceCommandService.class), mock(ClusterServiceCommandHostService.class),
            mock(ClusterServiceCommandHostCommandService.class), mock(DAGService.class),
            mock(PlatformTransactionManager.class), mock(DAGExecutor.class), workerCalls, adapters);

    UpgradeAdmissionFixture() {
        cluster.setClusterState(ClusterState.STOP);
        cluster.setClusterFrame("DDH");
        when(clusters.getById(5)).thenReturn(cluster);
        instance.setClusterId(5);
        instance.setFrameServiceId(1);
        instance.setServiceState(ServiceState.RUNNING);
        when(instances.getById(17)).thenReturn(instance);
        when(attempts.lockServiceInstance(17)).thenReturn(instance);
        stubExecutionLock(attempts, 17);
        when(definitions.getById(1)).thenReturn(source);
        when(definitions.getById(2)).thenReturn(target);
        stubVersions(definitions, source, target);
        stubMasterDefinitions(roleDefinitions, 1, 2);
        when(roles.getServiceRoleInstanceListByServiceId(17)).thenReturn(List.of(installed("x86-node")));
        var defaultGroup = new ClusterServiceInstanceRoleGroup();
        defaultGroup.setId(88);
        when(groups.getDefaultRoleGroupByServiceInstanceId(17)).thenReturn(defaultGroup);
        var saved = new ClusterServiceRoleGroupConfig();
        saved.setRoleGroupId(88);
        saved.setServiceName("ZOOKEEPER");
        saved.setConfigJson("[{\"name\":\"port\",\"value\":\"2183\"}]");
        when(configs.getConfigByRoleGroupId(88)).thenReturn(saved);
        hostsOnCluster(List.of(host("x86-node", "x86_64")));
    }

    void hostsOnCluster(List<ClusterHostDO> values) {
        when(hosts.getHostListByClusterId(5)).thenReturn(values);
        for (var host : values) {
            when(hosts.getClusterHostByHostname(host.getHostname())).thenReturn(host);
        }
    }

    static ClusterHostDO host(String name, String arch) {
        ClusterHostDO host = new ClusterHostDO();
        host.setHostname(name);
        host.setCpuArchitecture(arch);
        return host;
    }

    static FrameServiceEntity definition(int id, String version) {
        return definition(id, "ZOOKEEPER", version, "ddl-" + version)
                .setServiceJson(zookeeperDdl(version, SHA))
                .setArch("{\"common\":{\"packageName\":\"zk-" + version + ".tar.gz\",\"decompressPackageName\":\"zk-" + version + "\"}}")
                .setServiceConfig("[{\"name\":\"port\",\"value\":\"2181\"}]");
    }

    ServiceUpgradePrepareRequest request() {
        return prepareRequest(17, 2);
    }

    static String zookeeperDdl(String version, String sha) {
        return """
                {"name":"ZOOKEEPER","version":"%s","upgradePolicy":{"mode":"STATELESS_DIRECT","packageSha256":"%s","stableLink":"zookeeper"}}""".formatted(version, sha);
    }

    static FrameServiceEntity definition(int id, String service, String version, String digest) {
        return new FrameServiceEntity().setId(id).setFrameCode("DDH").setServiceName(service)
                .setServiceVersion(version).setServiceJsonMd5(digest);
    }

    static ServiceUpgradePrepareRequest prepareRequest(int instanceId, int targetId) {
        var request = new ServiceUpgradePrepareRequest();
        request.setServiceInstanceId(instanceId);
        request.setTargetFrameServiceId(targetId);
        request.setSchedulingDrained(true);
        return request;
    }

    static ClusterInfoEntity physicalCluster(int id) {
        var cluster = new ClusterInfoEntity();
        cluster.setId(id);
        cluster.setArchType(ClusterArchType.physical);
        return cluster;
    }

    static void stubExecutionLock(ServiceUpgradeAttemptStore attempts, int id) {
        when(attempts.withExecutionLock(eq(id), any())).thenAnswer(inv -> inv.getArgument(1, Supplier.class).get());
    }

    @SuppressWarnings("unchecked")
    static void stubVersions(FrameServiceService definitions, FrameServiceEntity source, FrameServiceEntity target) {
        LambdaQueryChainWrapper<FrameServiceEntity> query = mock(LambdaQueryChainWrapper.class);
        when(definitions.lambdaQuery()).thenReturn(query);
        when(query.eq(any(), any())).thenReturn(query);
        when(query.list()).thenReturn(List.of(source, target));
    }

    static void stubMasterDefinitions(FrameServiceRoleService roles, int sourceId, int targetId) {
        var master = new FrameServiceRoleEntity().setServiceRoleName("FixtureMaster").setServiceRoleType(RoleType.MASTER)
                .setServiceRoleJson("{\"name\":\"FixtureMaster\",\"roleType\":\"MASTER\"}");
        when(roles.getAllServiceRoleList(sourceId)).thenReturn(new ArrayList<>(List.of(master)));
        when(roles.getAllServiceRoleList(targetId)).thenReturn(new ArrayList<>(List.of(master)));
    }

    static ClusterServiceRoleInstanceEntity installed(String hostname) {
        return installed(hostname, "FixtureMaster");
    }

    static ClusterServiceRoleInstanceEntity installed(String hostname, String roleName) {
        var role = new ClusterServiceRoleInstanceEntity();
        role.setId(99);
        role.setRoleGroupId(88);
        role.setServiceRoleName(roleName);
        role.setHostname(hostname);
        role.setRoleType(RoleType.MASTER);
        return role;
    }

    static ServiceUpgradeAttemptEntity prepareStatefulWithoutMigration() {
        var f = new UpgradeAdmissionFixture();
        f.target.setServiceJson(f.target.getServiceJson().replace("STATELESS_DIRECT", "STATEFUL_FULL_STOP"));
        var request = f.request();
        request.setBackupReference("verified-backup");
        request.setBackupRecoverabilityConfirmed(true);
        var prepared = org.mockito.ArgumentCaptor.forClass(ServiceUpgradeAttemptEntity.class);
        when(f.attempts.createAfterAdmission(prepared.capture())).thenAnswer(inv -> inv.getArgument(0));

        f.service.prepare(5, request, "operator");

        return prepared.getValue();
    }
}
