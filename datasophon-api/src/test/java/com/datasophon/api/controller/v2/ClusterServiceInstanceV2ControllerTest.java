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

package com.datasophon.api.controller.v2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.datasophon.api.dto.ApiResponse;
import com.datasophon.api.dto.v2.ServiceInstanceResponse;
import com.datasophon.api.dto.v2.ServiceInstanceResponse.ServiceUpgradeSummary;
import com.datasophon.api.security.ClusterManagerGuard;
import com.datasophon.api.security.ImportedReadOnly;
import com.datasophon.api.service.ClusterInfoService;
import com.datasophon.api.service.ClusterRoleUserService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.FrameServiceService;
import com.datasophon.api.service.impl.ClusterServiceInstanceServiceImpl;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore;
import com.datasophon.common.Constants;
import com.datasophon.common.utils.Result;
import com.datasophon.dao.entity.ClusterInfoEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.dao.entity.UserInfoEntity;
import com.datasophon.dao.entity.cmd.ClusterServiceCommandEntity;
import com.datasophon.dao.enums.ClusterArchType;
import com.datasophon.dao.enums.ServiceState;
import com.datasophon.dao.mapper.cmd.ClusterServiceCommandMapper;

import java.util.Date;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * Verifies thin controller delegation (HV-3) and version/upgrade summary enrichment
 * in {@link ClusterServiceInstanceServiceImpl}.
 */
class ClusterServiceInstanceV2ControllerTest {

    private final ClusterServiceInstanceService service = mock(ClusterServiceInstanceService.class);
    private final ClusterRoleUserService managers = mock(ClusterRoleUserService.class);
    private final ClusterServiceInstanceV2Controller controller = new ClusterServiceInstanceV2Controller();

    private final FrameServiceService frames = mock(FrameServiceService.class);
    private final ServiceUpgradeAttemptStore attempts = mock(ServiceUpgradeAttemptStore.class);
    private final ClusterServiceCommandMapper commands = mock(ClusterServiceCommandMapper.class);
    private final ClusterInfoService clusters = mock(ClusterInfoService.class);
    private final ClusterServiceInstanceServiceImpl serviceImpl = spy(new ClusterServiceInstanceServiceImpl());

    ClusterServiceInstanceV2ControllerTest() {
        ReflectionTestUtils.setField(controller, "clusterServiceInstanceService", service);
        ReflectionTestUtils.setField(controller, "clusterManagerGuard", new ClusterManagerGuard(managers));
        ReflectionTestUtils.setField(serviceImpl, "frameServiceService", frames);
        ReflectionTestUtils.setField(serviceImpl, "serviceUpgradeAttempts", attempts);
        ReflectionTestUtils.setField(serviceImpl, "commandMapper", commands);
        ReflectionTestUtils.setField(serviceImpl, "clusterInfoService", clusters);
    }

    @Test
    void controllerDelegatesListAndInfoWithoutDaoOrUpgradeStoreFields() throws Exception {
        ServiceInstanceResponse summary = ServiceInstanceResponse.from(instance(17, "DS", 4));
        summary.setRegisteredProgramVersion("3.4.1");
        summary.setLatestAvailableVersion("3.4.3");
        summary.setUpgradeAvailable(true);
        when(service.listResponses(5)).thenReturn(List.of(summary));
        when(service.infoResponse(5, 17)).thenReturn(summary);
        when(service.infoResponse(6, 17)).thenReturn(null);

        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        mvc.perform(get("/v2/cluster/5/service/instance/list").requestAttr(Constants.SESSION_USER, admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].registeredProgramVersion").value("3.4.1"))
                .andExpect(jsonPath("$.data[0].latestAvailableVersion").value("3.4.3"))
                .andExpect(jsonPath("$.data[0].upgradeAvailable").value(true));
        mvc.perform(get("/v2/cluster/5/service/instance/17").requestAttr(Constants.SESSION_USER, admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.registeredProgramVersion").value("3.4.1"));
        assertThat(controller.info(6, 17, admin()).getErrorCode()).isEqualTo(404);
    }

    @Test
    void deleteRejectsInstanceFromAnotherCluster() {
        ClusterServiceInstanceEntity entity = new ClusterServiceInstanceEntity();
        entity.setId(9);
        entity.setClusterId(2);
        when(service.getById(9)).thenReturn(entity);

        ApiResponse<Void> response = controller.delete(1, 9, admin());

        assertThat(response.isSuccess()).isFalse();
        assertThat(response.getErrorCode()).isEqualTo(404);
        verify(service, never()).delServiceInstance(9);
    }

    @Test
    void deleteRemovesInstanceFromRequestedCluster() {
        ClusterServiceInstanceEntity entity = new ClusterServiceInstanceEntity();
        entity.setId(9);
        entity.setClusterId(1);
        when(service.getById(9)).thenReturn(entity);
        when(service.delServiceInstance(9)).thenReturn(Result.success());

        ApiResponse<Void> response = controller.delete(1, 9, admin());

        assertThat(response.isSuccess()).isTrue();
        verify(service).delServiceInstance(9);
    }

    @Test
    void listAndDetailExposeOnlyReadOnlySummaryAndUpgradeBadge() {
        var ds = instance(17, "DS", 4);
        var otherDs = instance(18, "DS", 21);
        var hdfs = instance(19, "HDFS", 7);
        var attempt = new ServiceUpgradeAttemptEntity();
        attempt.setUpgradeId("upg-17");
        attempt.setUpgradeMode("STATEFUL_FULL_STOP");
        attempt.setPhase("AWAITING_ACCEPTANCE");
        attempt.setOperationKind("UPGRADE");
        attempt.setActiveServiceInstanceId(17);
        attempt.setSourceProgramVersion("3.4.1");
        attempt.setTargetProgramVersion("3.4.3");
        attempt.setObservedSchemaVersion("3.4.3");
        attempt.setBackupReference("private-backup");
        attempt.setLastError("private-error");
        attempt.setNodeStateJson("private-node-receipt");

        ClusterInfoEntity cluster = new ClusterInfoEntity();
        cluster.setId(5);
        cluster.setArchType(ClusterArchType.physical);
        cluster.setClusterFrame("DDH-1.0");
        when(clusters.getById(5)).thenReturn(cluster);
        doReturn(List.of(ds, otherDs, hdfs)).when(serviceImpl).listAll(5);
        doReturn(ds).when(serviceImpl).getById(17);
        when(attempts.findCurrentSummaries(5, List.of(17, 18, 19))).thenReturn(Map.of(17, attempt));
        when(attempts.findCurrentSummaries(5, List.of(17))).thenReturn(Map.of(17, attempt));

        var source = new FrameServiceEntity().setId(4).setServiceName("DS").setServiceVersion("3.4.1");
        var target = new FrameServiceEntity().setId(21).setServiceName("DS").setServiceVersion("3.4.3");
        var hdfsDef = new FrameServiceEntity().setId(7).setServiceName("HDFS").setServiceVersion("3.3.6");
        when(frames.listByIds(List.of(4, 21, 7))).thenReturn(List.of(source, target, hdfsDef));
        when(frames.listByIds(List.of(4))).thenReturn(List.of(source));
        when(frames.getAllFrameServiceByFrameCode("DDH-1.0")).thenReturn(List.of(source, target, hdfsDef));

        List<ServiceInstanceResponse> responses = serviceImpl.listResponses(5);
        assertThat(responses).hasSize(3);
        assertThat(responses.get(0).getRegisteredProgramVersion()).isEqualTo("3.4.1");
        assertThat(responses.get(0).getLatestAvailableVersion()).isEqualTo("3.4.3");
        assertThat(responses.get(0).getUpgradeAvailable()).isTrue();
        assertThat(responses.get(0).getServiceUpgrade().getPhase()).isEqualTo("AWAITING_ACCEPTANCE");
        assertThat(responses.get(0).getServiceUpgrade().getUpgradeId()).isEqualTo("upg-17");
        assertThat(responses.get(1).getUpgradeAvailable()).isFalse();
        assertThat(responses.get(2).getServiceUpgrade()).isNull();

        ServiceInstanceResponse single = serviceImpl.infoResponse(5, 17);
        assertThat(single.getServiceUpgrade().getPhase()).isEqualTo("AWAITING_ACCEPTANCE");
        assertThat(single.getLatestAvailableVersion()).isEqualTo("3.4.3");
    }

    @Test
    void emptyAndWrongClusterResponsesShortCircuitCleanly() {
        doReturn(List.of()).when(serviceImpl).listAll(5);
        assertThat(serviceImpl.listResponses(5)).isEmpty();
        doReturn(instance(17, "DS", 4)).when(serviceImpl).getById(17);
        assertThat(serviceImpl.infoResponse(6, 17)).isNull();
        verifyNoInteractions(attempts);
    }

    @Test
    void summaryRestrictionMatchesPreparedAndClosedAttemptRules() {
        var attempt = new ServiceUpgradeAttemptEntity();
        attempt.setActiveServiceInstanceId(17);
        attempt.setOperationKind("UPGRADE");
        attempt.setPhase("PREPARED");
        assertThat(ServiceUpgradeSummary.from(attempt).isConfigRestricted()).isFalse();
        attempt.setCommandId("deployment-1");
        assertThat(ServiceUpgradeSummary.from(attempt).isConfigRestricted()).isTrue();
        attempt.setCommandId(null);
        attempt.setOperationKind("INSTALL");
        assertThat(ServiceUpgradeSummary.from(attempt).isConfigRestricted()).isTrue();
        attempt.setActiveServiceInstanceId(null);
        attempt.setPhase("SUCCEEDED");
        assertThat(ServiceUpgradeSummary.from(attempt).isConfigRestricted()).isFalse();
    }

    @Test
    void usesLatestCompletionAndAcceptedTimeWhileKeepingMissingHistoryUnknown() {
        var missing = instance(20, "KAFKA", 8);
        missing.setCreateTime(new Date(9999));
        missing.setUpdateTime(new Date(99999));
        doReturn(List.of(instance(17, "DS", 21), instance(19, "HDFS", 7), missing)).when(serviceImpl).listAll(5);
        when(frames.listByIds(List.of(21, 7, 8))).thenReturn(List.of(
                new FrameServiceEntity().setId(21).setServiceVersion("3.4.3"),
                new FrameServiceEntity().setId(7).setServiceVersion("3.3.6")));
        when(commands.selectVersionCompletions(5, List.of(17, 19, 20), 1, 7, 2)).thenReturn(List.of(
                completion(17, 1, 1000), completion(17, 7, 9000),
                completion(19, 7, 2000), completion(19, 1, 3000)));
        var ledger = new ServiceUpgradeAttemptEntity();
        ledger.setServiceInstanceId(17);
        ledger.setPhase("SUCCEEDED");
        when(attempts.findCurrentSummaries(5, List.of(17, 19, 20))).thenReturn(Map.of(17, ledger));
        var accepted = new ServiceUpgradeAttemptEntity();
        accepted.setServiceInstanceId(17);
        accepted.setAcceptedTime(new Date(5000));
        when(attempts.findAcceptedVersionTimes(5, List.of(17, 19, 20))).thenReturn(Map.of(17, accepted));

        var result = serviceImpl.listResponses(5);
        assertThat(result.get(0).getVersionTime()).isEqualTo(new Date(5000));
        assertThat(result.get(0).getVersionTimeType()).isEqualTo("UPGRADE");
        assertThat(result.get(0).getRegisteredProgramVersion()).isEqualTo("3.4.3");
        assertThat(result.get(1).getVersionTime()).isEqualTo(new Date(3000));
        assertThat(result.get(1).getVersionTimeType()).isEqualTo("INSTALL");
        assertThat(result.get(1).getRegisteredProgramVersion()).isEqualTo("3.3.6");
        assertThat(result.get(2).getVersionTime()).isNull();
        assertThat(result.get(2).getVersionTimeType()).isNull();
        assertThat(result.get(2).getRegisteredProgramVersion()).isNull();
    }

    @Test
    void anonymousListAndInfoAreForbidden() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new com.datasophon.api.controller.v2.V2ApiExceptionHandler())
                .build();
        mvc.perform(get("/v2/cluster/5/service/instance/list"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorCode").value("403"));
        mvc.perform(get("/v2/cluster/5/service/instance/9"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errorCode").value("403"));
        verifyNoInteractions(service);
    }

    @Test
    void deleteDeclaresImportedReadOnly() throws Exception {
        ImportedReadOnly annotation = ClusterServiceInstanceV2Controller.class
                .getMethod("delete", Integer.class, Integer.class, UserInfoEntity.class)
                .getAnnotation(ImportedReadOnly.class);
        assertThat(annotation).isNotNull();
        assertThat(annotation.value()).isEqualTo("删除集群服务实例");
    }

    @Test
    void authenticatedNonManagerCanReadListAndInfo() throws Exception {
        ServiceInstanceResponse detail = new ServiceInstanceResponse();
        detail.setId(9);
        detail.setServiceName("DS");
        when(service.listResponses(5)).thenReturn(List.of());
        when(service.infoResponse(5, 9)).thenReturn(detail);
        when(managers.isClusterManager(8, "5")).thenReturn(false);
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();

        mvc.perform(get("/v2/cluster/5/service/instance/list").requestAttr(Constants.SESSION_USER, user(8)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
        mvc.perform(get("/v2/cluster/5/service/instance/9").requestAttr(Constants.SESSION_USER, user(8)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(9));

        verify(service).listResponses(5);
        verify(service).infoResponse(5, 9);
    }

    @Test
    void strangerCannotDeleteEvenWhenTheInstanceExists() throws Exception {
        when(managers.isClusterManager(8, "1")).thenReturn(false);
        MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new com.datasophon.api.controller.v2.V2ApiExceptionHandler())
                .build()
                .perform(delete("/v2/cluster/1/service/instance/9").requestAttr(Constants.SESSION_USER, user(8)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("403"));
        verify(service, never()).getById(9);
        verify(service, never()).delServiceInstance(9);
    }

    @Test
    void clusterManagerCanDeleteInstance() throws Exception {
        when(managers.isClusterManager(7, "1")).thenReturn(true);
        ClusterServiceInstanceEntity entity = new ClusterServiceInstanceEntity();
        entity.setId(9);
        entity.setClusterId(1);
        when(service.getById(9)).thenReturn(entity);
        when(service.delServiceInstance(9)).thenReturn(com.datasophon.common.utils.Result.success());

        MockMvcBuilders.standaloneSetup(controller).build()
                .perform(delete("/v2/cluster/1/service/instance/9").requestAttr(Constants.SESSION_USER, user(7)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
        verify(service).delServiceInstance(9);
    }

    @Test
    void anonymousDeleteIsForbidden() throws Exception {
        MockMvcBuilders.standaloneSetup(controller).build()
                .perform(delete("/v2/cluster/1/service/instance/9"))
                .andExpect(status().isForbidden());
        verify(service, never()).delServiceInstance(9);
    }

    private static ClusterServiceCommandEntity completion(int id, int type, long time) {
        var command = new ClusterServiceCommandEntity();
        command.setServiceInstanceId(id);
        command.setCommandType(type);
        command.setEndTime(new Date(time));
        return command;
    }

    private static UserInfoEntity admin() {
        return user(1);
    }

    private static UserInfoEntity user(int id) {
        UserInfoEntity user = new UserInfoEntity();
        user.setId(id);
        user.setUsername("user-" + id);
        return user;
    }

    private static ClusterServiceInstanceEntity instance(int id, String name, int frameId) {
        var instance = new ClusterServiceInstanceEntity();
        instance.setId(id);
        instance.setClusterId(5);
        instance.setServiceName(name);
        instance.setFrameServiceId(frameId);
        instance.setServiceState(ServiceState.RUNNING);
        return instance;
    }
}
