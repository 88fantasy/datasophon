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

package com.datasophon.api.master.service;

import static com.datasophon.api.grpc.CommandReplyFixtures.failure;
import static com.datasophon.api.grpc.CommandReplyFixtures.statusOutcome;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.ClusterAlertHistoryService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.frame.ServiceDefinitionResolver;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.model.ServiceRoleRunner;
import com.datasophon.common.utils.ProbeOutcome;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.enums.ServiceRoleState;
import com.datasophon.dao.mapper.ClusterServiceRoleInstanceMapper;
import com.datasophon.grpc.api.ExecResultPb.ExecutionStatus;
import com.datasophon.grpc.api.ExecResultPb.ReasonCode;

import java.util.List;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.transaction.PlatformTransactionManager;

class ServiceRoleStatusCheckServiceTest {

    @ParameterizedTest
    @EnumSource(value = ReasonCode.class, names = {"INVALID_COMMAND", "WORKER_OVERLOADED"})
    void lazyAdapterRecordsOneRejectionWithoutChangingRoleOrAlert(ReasonCode reason) {
        var worker = mock(WorkerCallAdapter.class);
        var resolver = mock(ServiceDefinitionResolver.class);
        var attempts = mock(ServiceUpgradeAttemptStore.class);
        var roles = mock(ClusterServiceRoleInstanceMapper.class);
        var alerts = mock(ClusterAlertHistoryService.class);
        var instances = mock(ClusterServiceInstanceService.class);
        var role = new ClusterServiceRoleInstanceEntity();
        role.setId(17);
        role.setServiceId(29);
        role.setHostname("node-a");
        role.setServiceRoleName("MasterServer");
        role.setServiceRoleState(ServiceRoleState.RUNNING);
        var instance = new ClusterServiceInstanceEntity();
        var definition = new ServiceRoleInfo();
        definition.setParentName("DS");
        var runner = new ServiceRoleRunner();
        runner.setProgram("status.sh");
        runner.setArgs(List.of("master"));
        definition.setStatusRunner(runner);
        when(attempts.lockServiceInstance(29)).thenReturn(instance);
        when(resolver.resolveRoleInfoForInstance(instance, "MasterServer")).thenReturn(definition);
        when(roles.reserveProbe(role)).thenReturn(1);
        when(roles.probeSequence(17)).thenReturn(3L);
        when(roles.recordObservation(any())).thenReturn(1);
        var commands = List.of("ds/status.sh", "master");
        when(worker.executeCmdOutcome("node-a", commands, 30L)).thenReturn(statusOutcome(failure(ExecutionStatus.REJECTED, reason)));

        // Exercise Spring's lazy proxy without registering a concrete transport client.
        try (var context = new AnnotationConfigApplicationContext()) {
            context.register(ServiceRoleStatusCheckService.class);
            context.registerBean(WorkerCallAdapter.class, () -> worker);
            context.registerBean(ServiceDefinitionResolver.class, () -> resolver);
            context.registerBean(ServiceUpgradeAttemptStore.class, () -> attempts);
            context.registerBean(ClusterServiceRoleInstanceMapper.class, () -> roles);
            context.registerBean(ClusterAlertHistoryService.class, () -> alerts);
            context.registerBean(ClusterServiceInstanceService.class, () -> instances);
            context.registerBean(PlatformTransactionManager.class, () -> mock(PlatformTransactionManager.class));
            context.refresh();
            assertThat(context.getBean(ServiceRoleStatusCheckService.class).checkStatusRunner(role)).isOne();
        }

        verify(worker).executeCmdOutcome("node-a", commands, 30L);
        verifyNoMoreInteractions(worker);
        var update = ArgumentCaptor.forClass(ClusterServiceRoleInstanceEntity.class);
        verify(roles).recordObservation(update.capture());
        assertThat(update.getValue().getLastProbeStatus()).isEqualTo(ProbeOutcome.UNKNOWN);
        assertThat(update.getValue().getLastProbeReason()).isEqualTo(reason.name());
        assertThat(update.getValue().getServiceRoleState()).isNull();
        assertThat(update.getValue().getLastReliableTime()).isNull();
        assertThat(role.getServiceRoleState()).isEqualTo(ServiceRoleState.RUNNING);
        verifyNoInteractions(instances, alerts);
    }
}
