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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.datasophon.api.dto.ApiResponse;
import com.datasophon.api.dto.v2.ServiceInstanceResponse.DsUpgradeSummary;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.FrameServiceService;
import com.datasophon.api.service.dsupgrade.DsUpgradeAttemptStore;
import com.datasophon.common.utils.Result;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.DsUpgradeAttemptEntity;
import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.dao.entity.cmd.ClusterServiceCommandEntity;
import com.datasophon.dao.enums.ServiceState;
import com.datasophon.dao.mapper.cmd.ClusterServiceCommandMapper;

import java.util.Date;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class ClusterServiceInstanceV2ControllerTest {

    private final ClusterServiceInstanceService service = mock(ClusterServiceInstanceService.class);
    private final DsUpgradeAttemptStore attempts = mock(DsUpgradeAttemptStore.class);
    private final ClusterServiceCommandMapper commands = mock(ClusterServiceCommandMapper.class);
    private final FrameServiceService frames = mock(FrameServiceService.class);
    private final ClusterServiceInstanceV2Controller controller = new ClusterServiceInstanceV2Controller();

    ClusterServiceInstanceV2ControllerTest() {
        ReflectionTestUtils.setField(controller, "clusterServiceInstanceService", service);
        ReflectionTestUtils.setField(controller, "dsUpgradeAttempts", attempts);
        ReflectionTestUtils.setField(controller, "frameServiceService", frames);
        ReflectionTestUtils.setField(controller, "commands", commands);
    }

    @Test
    void deleteRejectsInstanceFromAnotherCluster() {
        ClusterServiceInstanceEntity entity = new ClusterServiceInstanceEntity();
        entity.setId(9);
        entity.setClusterId(2);
        when(service.getById(9)).thenReturn(entity);

        ApiResponse<Void> response = controller.delete(1, 9);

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

        ApiResponse<Void> response = controller.delete(1, 9);

        assertThat(response.isSuccess()).isTrue();
        verify(service).delServiceInstance(9);
    }
    @Test
    void listAndDetailExposeOnlyReadOnlySummaryAlongsideUnchangedRuntimeState() throws Exception {
        var ds = instance(17, "DS", 4);
        var otherDs = instance(18, "DS", 21);
        var hdfs = instance(19, "HDFS", 7);
        var attempt = new DsUpgradeAttemptEntity();
        attempt.setPhase("AWAITING_ACCEPTANCE");
        attempt.setOperationKind("UPGRADE");
        attempt.setActiveServiceInstanceId(17);
        attempt.setSourceProgramVersion("3.4.1");
        attempt.setTargetProgramVersion("3.4.3");
        attempt.setObservedSchemaVersion("3.4.3");
        attempt.setBackupReference("private-backup");
        attempt.setLastError("private-error");
        attempt.setNodeStateJson("private-node-receipt");
        when(service.listAll(5)).thenReturn(List.of(ds, otherDs, hdfs));
        when(service.getById(17)).thenReturn(ds);
        when(attempts.findCurrentSummaries(5, List.of(17, 18))).thenReturn(Map.of(17, attempt));
        when(attempts.findCurrentSummaries(5, List.of(17))).thenReturn(Map.of(17, attempt));
        var source = new FrameServiceEntity().setId(4).setServiceVersion("3.4.1");
        var target = new FrameServiceEntity().setId(21).setServiceVersion("3.4.3");
        when(frames.listByIds(List.of(4, 21, 7))).thenReturn(List.of(source, target));
        when(frames.listByIds(List.of(4))).thenReturn(List.of(source));
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        mvc.perform(get("/v2/cluster/5/service/instance/list"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].serviceStateCode").value(2))
                .andExpect(jsonPath("$.data[0].registeredProgramVersion").value("3.4.1"))
                .andExpect(jsonPath("$.data[0].dsUpgrade.phase").value("AWAITING_ACCEPTANCE"))
                .andExpect(jsonPath("$.data[0].dsUpgrade.targetProgramVersion").value("3.4.3"))
                .andExpect(jsonPath("$.data[0].dsUpgrade.observedSchemaVersion").value("3.4.3"))
                .andExpect(jsonPath("$.data[0].dsUpgrade.configRestricted").value(true))
                .andExpect(jsonPath("$.data[0].dsUpgrade.backupReference").doesNotExist())
                .andExpect(jsonPath("$.data[0].dsUpgrade.lastError").doesNotExist())
                .andExpect(jsonPath("$.data[0].dsUpgrade.nodeStateJson").doesNotExist())
                .andExpect(jsonPath("$.data[1].dsUpgrade").doesNotExist())
                .andExpect(jsonPath("$.data[2].dsUpgrade").doesNotExist());
        mvc.perform(get("/v2/cluster/5/service/instance/17"))
                .andExpect(jsonPath("$.data.dsUpgrade.phase").value("AWAITING_ACCEPTANCE"))
                .andExpect(jsonPath("$.data.registeredProgramVersion").value("3.4.1"));
        verify(attempts).findCurrentSummaries(5, List.of(17, 18));
        verify(frames).listByIds(List.of(4, 21, 7));
    }

    @Test
    void nonDsEmptyAndWrongClusterResponsesDoNotQueryUpgradeHistory() {
        when(service.listAll(5)).thenReturn(List.of(instance(19, "HDFS", 7)));
        assertThat(controller.list(5).getData().getFirst().getDsUpgrade()).isNull();
        when(service.listAll(5)).thenReturn(List.of());
        assertThat(controller.list(5).getData()).isEmpty();
        when(service.getById(17)).thenReturn(instance(17, "DS", 4));
        assertThat(controller.info(6, 17).getErrorCode()).isEqualTo(404);
        verifyNoInteractions(attempts);
    }

    @Test
    void summaryRestrictionMatchesPreparedAndClosedAttemptRules() {
        var attempt = new DsUpgradeAttemptEntity();
        attempt.setActiveServiceInstanceId(17);
        attempt.setOperationKind("UPGRADE");
        attempt.setPhase("PREPARED");
        assertThat(DsUpgradeSummary.from(attempt).isConfigRestricted()).isFalse();
        attempt.setCommandId("deployment-1");
        assertThat(DsUpgradeSummary.from(attempt).isConfigRestricted()).isTrue();
        attempt.setCommandId(null);
        attempt.setOperationKind("INSTALL");
        assertThat(DsUpgradeSummary.from(attempt).isConfigRestricted()).isTrue();
        attempt.setActiveServiceInstanceId(null);
        attempt.setPhase("SUCCEEDED");
        assertThat(DsUpgradeSummary.from(attempt).isConfigRestricted()).isFalse();
    }

    @Test
    void usesLatestCompletionAndAcceptedDsTimeWhileKeepingMissingHistoryUnknown() {
        var missing = instance(20, "KAFKA", 8);
        missing.setCreateTime(new Date(9999));
        missing.setUpdateTime(new Date(99999));
        when(service.listAll(5)).thenReturn(List.of(instance(17, "DS", 21), instance(19, "HDFS", 7), missing));
        when(frames.listByIds(List.of(21, 7, 8))).thenReturn(List.of(
                new FrameServiceEntity().setId(21).setServiceVersion("3.4.3"),
                new FrameServiceEntity().setId(7).setServiceVersion("3.3.6")));
        when(commands.selectVersionCompletions(5, List.of(17, 19, 20), 1, 7, 2)).thenReturn(List.of(
                completion(17, 1, 1000), completion(17, 7, 9000),
                completion(19, 7, 2000), completion(19, 1, 3000)));
        var accepted = new DsUpgradeAttemptEntity();
        accepted.setServiceInstanceId(17);
        accepted.setAcceptedTime(new Date(5000));
        when(attempts.findAcceptedVersionTimes(5, List.of(17))).thenReturn(Map.of(17, accepted));
        var result = controller.list(5).getData();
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
    void dsUpgradeCommandCompletionDoesNotSubstituteForAcceptance() {
        when(service.listAll(5)).thenReturn(List.of(instance(17, "DS", 21)));
        when(commands.selectVersionCompletions(5, List.of(17), 1, 7, 2))
                .thenReturn(List.of(completion(17, 7, 9000)));
        assertThat(controller.list(5).getData().getFirst().getVersionTime()).isNull();
    }

    private static ClusterServiceCommandEntity completion(int id, int type, long time) {
        var command = new ClusterServiceCommandEntity();
        command.setServiceInstanceId(id);
        command.setCommandType(type);
        command.setEndTime(new Date(time));
        return command;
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
