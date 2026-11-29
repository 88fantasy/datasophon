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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.load.GlobalVariables;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.ClusterInfoService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.service.ClusterServiceRoleInstanceWebuisService;
import com.datasophon.api.service.FrameServiceRoleService;
import com.datasophon.api.service.FrameServiceService;
import com.datasophon.api.service.host.ClusterHostService;
import com.datasophon.api.utils.ServiceConfigUtils;
import com.datasophon.common.Constants;
import com.datasophon.common.model.ExternalLink;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceWebuis;
import com.datasophon.dao.entity.DsUpgradeAttemptEntity;
import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.dao.entity.FrameServiceRoleEntity;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;

class DsUpgradeRoleMetadataTest {

    static {
        System.setProperty("commonPropertiesLocation", java.nio.file.Path.of("..", "conf", "api.properties").toAbsolutePath().toString());
    }

    private static final Integer CLUSTER_ID = 5;
    private static final Integer SERVICE_INSTANCE_ID = 17;
    private static final String UPGRADE_ID = "upgrade-17";
    private static final String INSTALL_HOME = Constants.INSTALL_PATH + Constants.SLASH + "ds-3.4.1";

    @Test
    void createdTargetRoleAndWebUiProofSurvivesServiceRecreationAndDeletesOnlyProvenIds() {
        Fixture fixture = new Fixture(sourceSnapshot("old-worker", "Worker"));
        ServiceRoleInfo source = role("Worker", "old-worker");
        ServiceRoleInfo target = role("Worker", "new-worker");
        assertTrue(fixture.service.beginTargetRoleMetadataSave(fixture.attempt, target));
        assertEquals("IN_PROGRESS", fixture.service.operationState(fixture.attempt, "new-worker", "Worker",
                "TARGET_ROLE_METADATA_CREATE"));

        ClusterServiceRoleInstanceEntity original = roleRow(101, "Worker", "old-worker");
        ClusterServiceRoleInstanceEntity created = roleRow(201, "Worker", "new-worker");
        ClusterServiceRoleInstanceWebuis originalUi = webUi(301, 101, "http://old", "Old UI");
        ClusterServiceRoleInstanceWebuis createdUi = webUi(401, 201, "http://new", "New UI");
        fixture.addRole(original);
        fixture.addRole(created);
        fixture.addWebUi(originalUi);
        fixture.addWebUi(createdUi);

        fixture.service.recordTargetRoleMetadataCreated(fixture.attempt, target);
        JSONObject proof = JSON.parseObject(fixture.service.operationState(fixture.attempt, "new-worker", "Worker",
                "TARGET_ROLE_METADATA_CREATE"));
        assertEquals(201, proof.getInteger("roleInstanceId"));
        assertEquals(401, proof.getInteger("webUiId"));
        assertEquals(SERVICE_INSTANCE_ID, proof.getInteger("serviceInstanceId"));

        DsUpgradeService restartedService = fixture.newService();
        restartedService.removeCreatedTargetRoleMetadata(fixture.attempt, List.of(source, target));

        assertEquals(List.of(201), fixture.deletedRoleIds);
        assertEquals(List.of(401), fixture.deletedWebUiIds);
        assertNotNull(fixture.rolesById.get(101));
        assertNull(fixture.rolesById.get(201));
        assertNotNull(fixture.webUisById.get(301));
        assertNull(fixture.webUisById.get(401));
        assertEquals("DELETED:201", restartedService.operationState(fixture.attempt, "new-worker", "Worker",
                "TARGET_ROLE_METADATA_DELETE"));
        assertEquals("DELETED:401", restartedService.operationState(fixture.attempt, "new-worker", "Worker",
                "TARGET_ROLE_WEBUI_DELETE"));

        fixture.newService().removeCreatedTargetRoleMetadata(fixture.attempt, List.of(source, target));
        assertEquals(List.of(201), fixture.deletedRoleIds);
        assertEquals(List.of(401), fixture.deletedWebUiIds);

        fixture.addRole(roleRow(202, "Worker", "new-worker"));
        assertThrows(BusinessException.class,
                () -> fixture.newService().removeCreatedTargetRoleMetadata(fixture.attempt, List.of(source, target)));
        assertNotNull(fixture.rolesById.get(202));
    }

    @Test
    void neverCreatedTargetWithNoCurrentRowIsRecordedUntouchedAndSkipped() {
        Fixture fixture = new Fixture("{\"source\":[],\"target\":[]}");
        ServiceRoleInfo target = role("Worker", "new-worker");

        fixture.service.removeCreatedTargetRoleMetadata(fixture.attempt, List.of(target));

        assertEquals("NOT_CREATED_UNTOUCHED", fixture.service.operationState(fixture.attempt, "new-worker", "Worker",
                "TARGET_ROLE_METADATA_CREATE"));
        assertTrue(fixture.deletedRoleIds.isEmpty());
        assertTrue(fixture.deletedWebUiIds.isEmpty());
        assertTrue(fixture.rolesById.isEmpty());
    }

    @Test
    void unknownCreationCannotDeletePossibleTargetMetadata() {
        Fixture fixture = new Fixture("{\"source\":[],\"target\":[]}");
        ServiceRoleInfo target = role("Worker", "new-worker");
        ClusterServiceRoleInstanceEntity possibleCreatedRow = roleRow(201, "Worker", "new-worker");
        ClusterServiceRoleInstanceWebuis possibleCreatedUi = webUi(401, 201, "http://new", "New UI");
        fixture.addRole(possibleCreatedRow);
        fixture.addWebUi(possibleCreatedUi);
        fixture.service.markTargetRoleMetadataSaveUnknown(fixture.attempt, target);

        assertThrows(BusinessException.class,
                () -> fixture.service.removeCreatedTargetRoleMetadata(fixture.attempt, List.of(target)));

        assertEquals("INDETERMINATE", fixture.service.operationState(fixture.attempt, "new-worker", "Worker",
                "TARGET_ROLE_METADATA_CREATE"));
        assertTrue(fixture.rolesById.containsKey(201));
        assertTrue(fixture.webUisById.containsKey(401));
        assertTrue(fixture.deletedRoleIds.isEmpty());
        assertTrue(fixture.deletedWebUiIds.isEmpty());
    }

    @Test
    void mismatchedCurrentRoleIdentityBlocksDeletionOfRoleAndWebUi() {
        Fixture fixture = new Fixture("{\"source\":[],\"target\":[]}");
        ServiceRoleInfo target = role("Worker", "new-worker");
        assertTrue(fixture.service.beginTargetRoleMetadataSave(fixture.attempt, target));
        ClusterServiceRoleInstanceEntity created = roleRow(201, "Worker", "new-worker");
        ClusterServiceRoleInstanceWebuis createdUi = webUi(401, 201, "http://new", "New UI");
        fixture.addRole(created);
        fixture.addWebUi(createdUi);
        fixture.service.recordTargetRoleMetadataCreated(fixture.attempt, target);
        created.setServiceId(999);

        assertThrows(BusinessException.class,
                () -> fixture.service.removeCreatedTargetRoleMetadata(fixture.attempt, List.of(target)));

        assertTrue(fixture.rolesById.containsKey(201));
        assertTrue(fixture.webUisById.containsKey(401));
        assertTrue(fixture.deletedRoleIds.isEmpty());
        assertTrue(fixture.deletedWebUiIds.isEmpty());
    }

    @Test
    void secondUnknownTargetIsPreflightedBeforeAnyEarlierTargetIsDeleted() {
        Fixture fixture = new Fixture("{\"source\":[],\"target\":[]}");
        ServiceRoleInfo first = role("Worker", "new-worker-a");
        ServiceRoleInfo second = role("Worker", "new-worker-b");
        assertTrue(fixture.service.beginTargetRoleMetadataSave(fixture.attempt, first));
        assertTrue(fixture.service.beginTargetRoleMetadataSave(fixture.attempt, second));
        fixture.addRole(roleRow(201, "Worker", "new-worker-a"));
        fixture.addWebUi(webUi(401, 201, "http://new-a", "New UI A"));
        fixture.service.recordTargetRoleMetadataCreated(fixture.attempt, first);
        fixture.addRole(roleRow(202, "Worker", "new-worker-b"));
        fixture.addWebUi(webUi(402, 202, "http://new-b", "New UI B"));
        fixture.service.markTargetRoleMetadataSaveUnknown(fixture.attempt, second);

        assertThrows(BusinessException.class,
                () -> fixture.service.removeCreatedTargetRoleMetadata(fixture.attempt, List.of(first, second)));

        assertTrue(fixture.rolesById.containsKey(201));
        assertTrue(fixture.rolesById.containsKey(202));
        assertTrue(fixture.webUisById.containsKey(401));
        assertTrue(fixture.webUisById.containsKey(402));
        assertTrue(fixture.deletedRoleIds.isEmpty());
        assertTrue(fixture.deletedWebUiIds.isEmpty());
    }

    @Test
    void roleDeleteFailureRemainsVisibleAfterWebUiDeletion() {
        Fixture fixture = new Fixture("{\"source\":[],\"target\":[]}");
        ServiceRoleInfo target = role("Worker", "new-worker");
        assertTrue(fixture.service.beginTargetRoleMetadataSave(fixture.attempt, target));
        fixture.addRole(roleRow(201, "Worker", "new-worker"));
        fixture.addWebUi(webUi(401, 201, "http://new", "New UI"));
        fixture.service.recordTargetRoleMetadataCreated(fixture.attempt, target);
        fixture.failRoleDelete = true;

        assertThrows(BusinessException.class,
                () -> fixture.service.removeCreatedTargetRoleMetadata(fixture.attempt, List.of(target)));

        assertTrue(fixture.rolesById.containsKey(201));
        assertNull(fixture.webUisById.get(401));
        assertEquals(List.of(401), fixture.deletedWebUiIds);
        assertTrue(fixture.deletedRoleIds.isEmpty());
        assertEquals("IN_PROGRESS", fixture.service.operationState(fixture.attempt, "new-worker", "Worker",
                "TARGET_ROLE_METADATA_DELETE"));
    }

    @Test
    void sourceInstallPathAndWebUiAreRestoredFromFrozenRoleDefinition() {
        Fixture fixture = sourceFixture();
        ClusterServiceRoleInstanceEntity sourceRow = roleRow(501, "MasterServer", "old-master");
        ClusterServiceRoleInstanceWebuis targetUi = webUi(601, 501, "http://target-master", "Target UI");
        fixture.addRole(sourceRow);
        fixture.addWebUi(targetUi);
        List<ServiceRoleInfo> frozenSources = fixture.service.sourceRoles(fixture.attempt);
        List<String> generatedVariables = new ArrayList<>();

        try (
                MockedStatic<ServiceConfigUtils> config = mockStatic(ServiceConfigUtils.class);
                MockedStatic<GlobalVariables> variables = mockStatic(GlobalVariables.class)) {
            config.when(() -> ServiceConfigUtils.generateClusterVariable(CLUSTER_ID, GlobalVariables.ROOT,
                    "DS.INSTALL_PATH", INSTALL_HOME)).thenAnswer(invocation -> {
                        generatedVariables.add("ROOT.DS.INSTALL_PATH=" + INSTALL_HOME);
                        return null;
                    });
            config.when(() -> ServiceConfigUtils.generateClusterVariable(CLUSTER_ID, "DS",
                    "MasterServer.INSTALL_PATH", INSTALL_HOME)).thenAnswer(invocation -> {
                        generatedVariables.add("DS.MasterServer.INSTALL_PATH=" + INSTALL_HOME);
                        return null;
                    });
            variables.when(() -> GlobalVariables.getValue(CLUSTER_ID, "DS.MasterServer.INSTALL_PATH"))
                    .thenReturn(INSTALL_HOME);
            variables.when(() -> GlobalVariables.getValue(CLUSTER_ID, "ROOT.DS.INSTALL_PATH"))
                    .thenReturn(INSTALL_HOME);

            fixture.service.restoreSourceMetadata(fixture.attempt, frozenSources);
        }

        assertEquals("http://old-master:8080", fixture.webUisById.get(601).getWebUrl());
        assertEquals("Master Console(old-master)", fixture.webUisById.get(601).getName());
        assertEquals(List.of("ROOT.DS.INSTALL_PATH=" + INSTALL_HOME,
                "DS.MasterServer.INSTALL_PATH=" + INSTALL_HOME,
                "ROOT.DS.INSTALL_PATH=" + INSTALL_HOME), generatedVariables);
        JSONObject roleRestore = JSON.parseObject(fixture.service.operationState(fixture.attempt, "old-master",
                "MasterServer", "RESTORE_SOURCE_METADATA"));
        assertEquals(INSTALL_HOME, roleRestore.getString("installHome"));
        JSONObject rootRestore = JSON.parseObject(fixture.service.operationState(fixture.attempt, "old-master",
                "_service", "RESTORE_SOURCE_GLOBAL_PATH"));
        assertEquals(INSTALL_HOME, rootRestore.getString("installHome"));
    }

    @Test
    void sourceWebUiSaveFailureDoesNotRecordSuccessfulMetadataRestore() {
        Fixture fixture = sourceFixture();
        fixture.addRole(roleRow(501, "MasterServer", "old-master"));
        fixture.saveWebUiSucceeds = false;
        List<ServiceRoleInfo> frozenSources = fixture.service.sourceRoles(fixture.attempt);

        try (
                MockedStatic<ServiceConfigUtils> config = mockStatic(ServiceConfigUtils.class);
                MockedStatic<GlobalVariables> variables = mockStatic(GlobalVariables.class)) {
            config.when(() -> ServiceConfigUtils.generateClusterVariable(CLUSTER_ID, GlobalVariables.ROOT,
                    "DS.INSTALL_PATH", INSTALL_HOME)).thenAnswer(invocation -> null);
            config.when(() -> ServiceConfigUtils.generateClusterVariable(CLUSTER_ID, "DS",
                    "MasterServer.INSTALL_PATH", INSTALL_HOME)).thenAnswer(invocation -> null);
            variables.when(() -> GlobalVariables.getValue(CLUSTER_ID, "DS.MasterServer.INSTALL_PATH"))
                    .thenReturn(INSTALL_HOME);
            variables.when(() -> GlobalVariables.getValue(CLUSTER_ID, "ROOT.DS.INSTALL_PATH"))
                    .thenReturn(INSTALL_HOME);

            assertThrows(BusinessException.class,
                    () -> fixture.service.restoreSourceMetadata(fixture.attempt, frozenSources));
        }

        assertNull(fixture.webUisByRoleId.get(501));
        assertEquals("IN_PROGRESS", fixture.service.operationState(fixture.attempt, "old-master", "MasterServer",
                "RESTORE_SOURCE_METADATA"));
        assertEquals(DsUpgradePhase.ROLLBACK_RESTORING_NODES.name(), fixture.attempt.getPhase());
        assertEquals("INDETERMINATE", fixture.attempt.getLastResult());
    }

    private static Fixture sourceFixture() {
        Fixture fixture = new Fixture("{\"source\":[{\"roleName\":\"MasterServer\","
                + "\"hostname\":\"old-master\"}],\"target\":[]}");
        fixture.attempt.setNodePlanJson("{\"old-master\":{\"currentInstallDir\":\"ds-3.4.1\"}}");
        return fixture;
    }

    private static String sourceSnapshot(String hostname, String roleName) {
        return "{\"source\":[{\"roleName\":\"" + roleName + "\",\"hostname\":\"" + hostname
                + "\"}],\"target\":[]}";
    }

    private static ServiceRoleInfo role(String roleName, String hostname) {
        ServiceRoleInfo role = new ServiceRoleInfo();
        role.setName(roleName);
        role.setHostname(hostname);
        return role;
    }

    private static ClusterServiceRoleInstanceEntity roleRow(Integer id, String roleName, String hostname) {
        ClusterServiceRoleInstanceEntity row = new ClusterServiceRoleInstanceEntity();
        row.setId(id);
        row.setServiceId(SERVICE_INSTANCE_ID);
        row.setClusterId(CLUSTER_ID);
        row.setServiceRoleName(roleName);
        row.setHostname(hostname);
        return row;
    }

    private static ClusterServiceRoleInstanceWebuis webUi(Integer id, Integer roleInstanceId, String url, String name) {
        ClusterServiceRoleInstanceWebuis webUi = new ClusterServiceRoleInstanceWebuis();
        webUi.setId(id);
        webUi.setServiceRoleInstanceId(roleInstanceId);
        webUi.setServiceInstanceId(SERVICE_INSTANCE_ID);
        webUi.setWebUrl(url);
        webUi.setName(name);
        return webUi;
    }

    private static FrameServiceEntity service(Integer id, String version, String digest) {
        return new FrameServiceEntity()
                .setId(id)
                .setServiceName("DS")
                .setFrameCode("datacluster-physical")
                .setServiceVersion(version)
                .setServiceJson("{\"name\":\"DS\",\"version\":\"" + version
                        + "\",\"roles\":[],\"dependencies\":[]}")
                .setServiceJsonMd5(digest);
    }

    private static FrameServiceRoleEntity sourceRoleDefinition() {
        ServiceRoleInfo definition = role("MasterServer", null);
        ExternalLink link = new ExternalLink();
        link.setName("Master Console");
        link.setUrl("http://old-master:8080");
        definition.setExternalLink(link);
        return new FrameServiceRoleEntity()
                .setServiceRoleName("MasterServer")
                .setServiceRoleJson(JSON.toJSONString(definition));
    }

    private static class Fixture {

        private final DsUpgradeAttemptStore attempts = mock(DsUpgradeAttemptStore.class);
        private final ClusterServiceInstanceService serviceInstances = mock(ClusterServiceInstanceService.class);
        private final ClusterServiceRoleInstanceService roleInstances = mock(ClusterServiceRoleInstanceService.class);
        private final ClusterInfoService clusters = mock(ClusterInfoService.class);
        private final FrameServiceService frameServices = mock(FrameServiceService.class);
        private final FrameServiceRoleService frameServiceRoles = mock(FrameServiceRoleService.class);
        private final ClusterHostService hosts = mock(ClusterHostService.class);
        private final WorkerCallAdapter workerCalls = mock(WorkerCallAdapter.class);
        private final ClusterServiceRoleInstanceWebuisService roleWebuis =
                mock(ClusterServiceRoleInstanceWebuisService.class);
        private final Map<Integer, ClusterServiceRoleInstanceEntity> rolesById = new HashMap<>();
        private final Map<String, ClusterServiceRoleInstanceEntity> rolesByIdentity = new HashMap<>();
        private final Map<Integer, ClusterServiceRoleInstanceWebuis> webUisById = new HashMap<>();
        private final Map<Integer, ClusterServiceRoleInstanceWebuis> webUisByRoleId = new HashMap<>();
        private final List<Integer> deletedRoleIds = new ArrayList<>();
        private final List<Integer> deletedWebUiIds = new ArrayList<>();
        private final DsUpgradeAttemptEntity attempt = new DsUpgradeAttemptEntity();
        private final DsUpgradeService service;
        private boolean failRoleDelete;
        private boolean saveWebUiSucceeds = true;

        private Fixture(String roleSnapshotJson) {
            doAnswer(invocation -> {
                ((Runnable) invocation.getArgument(0)).run();
                return null;
            }).when(attempts).rollbackMetadata(any());
            attempt.setUpgradeId(UPGRADE_ID);
            attempt.setClusterId(CLUSTER_ID);
            attempt.setServiceInstanceId(SERVICE_INSTANCE_ID);
            attempt.setOperationKind("UPGRADE");
            attempt.setPhase(DsUpgradePhase.ROLLBACK_RESTORING_NODES.name());
            attempt.setSourceFrameServiceId(1);
            attempt.setSourceDdlMd5("source-ddl");
            attempt.setTargetFrameServiceId(2);
            attempt.setTargetDdlMd5("target-ddl");
            attempt.setTargetPackageSha256("a".repeat(64));
            attempt.setRoleSnapshotJson(roleSnapshotJson);
            attempt.setNodeStateJson("{}");
            attempt.setNodePlanJson("{}");
            attempt.setOperationHistoryJson("[]");

            FrameServiceEntity source = service(1, "3.4.1", "source-ddl");
            FrameServiceEntity target = service(2, "3.4.3", "target-ddl");
            when(frameServices.getById(1)).thenReturn(source);
            when(frameServices.getById(2)).thenReturn(target);
            when(frameServiceRoles.getAllServiceRoleList(1)).thenReturn(List.of(sourceRoleDefinition()));
            when(frameServiceRoles.getAllServiceRoleList(2)).thenReturn(List.of());

            when(attempts.findByUpgradeId(UPGRADE_ID)).thenAnswer(invocation -> attempt);
            doAnswer(invocation -> {
                attempt.setNodeStateJson(invocation.getArgument(1));
                attempt.setOperationHistoryJson(invocation.getArgument(2));
                attempt.setLastReceiptJson(invocation.getArgument(3));
                attempt.setLastOperation(invocation.getArgument(4));
                attempt.setLastResult(invocation.getArgument(5));
                attempt.setLastError(invocation.getArgument(6));
                return null;
            }).when(attempts).updateReceipts(anyString(), anyString(), anyString(), any(), any(), any(), any());
            doAnswer(invocation -> {
                attempt.setPhase(((DsUpgradePhase) invocation.getArgument(2)).name());
                attempt.setLastOperation(invocation.getArgument(3));
                attempt.setLastResult(invocation.getArgument(4));
                attempt.setLastError(invocation.getArgument(5));
                return null;
            }).when(attempts).transition(eq(UPGRADE_ID), any(DsUpgradePhase.class), any(DsUpgradePhase.class),
                    anyString(), anyString(), anyString());

            when(roleInstances.getOneServiceRole(anyString(), anyString(), anyInt())).thenAnswer(invocation -> rolesByIdentity.get(roleKey(invocation.getArgument(0), invocation.getArgument(1))));
            when(roleInstances.getById(any(Serializable.class))).thenAnswer(invocation -> rolesById.get(((Number) invocation.getArgument(0)).intValue()));
            when(roleInstances.removeById(any(Serializable.class))).thenAnswer(invocation -> {
                Integer id = ((Number) invocation.getArgument(0)).intValue();
                if (failRoleDelete) {
                    return false;
                }
                ClusterServiceRoleInstanceEntity removed = rolesById.remove(id);
                if (removed != null) {
                    rolesByIdentity.remove(roleKey(removed.getServiceRoleName(), removed.getHostname()));
                    deletedRoleIds.add(id);
                }
                return removed != null;
            });
            when(roleWebuis.getRoleInstanceWebUi(anyInt())).thenAnswer(invocation -> webUisByRoleId.get(invocation.getArgument(0)));
            when(roleWebuis.getById(any(Serializable.class))).thenAnswer(invocation -> webUisById.get(((Number) invocation.getArgument(0)).intValue()));
            when(roleWebuis.removeById(any(Serializable.class))).thenAnswer(invocation -> {
                Integer id = ((Number) invocation.getArgument(0)).intValue();
                ClusterServiceRoleInstanceWebuis removed = webUisById.remove(id);
                if (removed != null) {
                    webUisByRoleId.remove(removed.getServiceRoleInstanceId());
                    deletedWebUiIds.add(id);
                }
                return removed != null;
            });
            when(roleWebuis.saveOrUpdate(any(ClusterServiceRoleInstanceWebuis.class))).thenAnswer(invocation -> {
                if (!saveWebUiSucceeds) {
                    return false;
                }
                ClusterServiceRoleInstanceWebuis saved = invocation.getArgument(0);
                if (saved.getId() == null) {
                    saved.setId(700);
                }
                webUisById.put(saved.getId(), saved);
                webUisByRoleId.put(saved.getServiceRoleInstanceId(), saved);
                return true;
            });

            service = newService();
        }

        private DsUpgradeService newService() {
            return new DsUpgradeService(attempts, serviceInstances, roleInstances, clusters, frameServices,
                    frameServiceRoles, hosts, workerCalls, roleWebuis);
        }

        private void addRole(ClusterServiceRoleInstanceEntity row) {
            rolesById.put(row.getId(), row);
            rolesByIdentity.put(roleKey(row.getServiceRoleName(), row.getHostname()), row);
        }

        private void addWebUi(ClusterServiceRoleInstanceWebuis webUi) {
            webUisById.put(webUi.getId(), webUi);
            webUisByRoleId.put(webUi.getServiceRoleInstanceId(), webUi);
        }

        private static String roleKey(String roleName, String hostname) {
            return roleName + "@" + hostname;
        }
    }
}
