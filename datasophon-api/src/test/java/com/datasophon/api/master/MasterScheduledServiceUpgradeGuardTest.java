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

package com.datasophon.api.master;

import static com.datasophon.api.grpc.CommandReplyFixtures.otelExit;
import static com.datasophon.api.grpc.CommandReplyFixtures.statusOutcome;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.grpc.CommandReplyFixtures;
import com.datasophon.api.load.Application;
import com.datasophon.api.master.service.ClusterStatusService;
import com.datasophon.api.master.service.HostCheckService;
import com.datasophon.api.master.service.ServiceRoleStatusCheckService;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.ClusterAlertHistoryService;
import com.datasophon.api.service.ClusterServiceInstanceRoleGroupService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.service.ClusterServiceRoleInstanceWebuisService;
import com.datasophon.api.service.frame.ServiceDefinitionResolver;
import com.datasophon.api.service.impl.ClusterServiceInstanceServiceImpl;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore;
import com.datasophon.api.service.upgrade.ServiceUpgradeMutationGuard;
import com.datasophon.api.service.upgrade.impl.ServiceUpgradeAttemptStoreImpl;
import com.datasophon.api.strategy.ServiceRoleStrategy;
import com.datasophon.api.strategy.ServiceRoleStrategyContext;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.model.ServiceRoleRunner;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.common.utils.ProbeOutcome;
import com.datasophon.common.utils.Result;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.dao.enums.ServiceRoleState;
import com.datasophon.dao.enums.ServiceState;
import com.datasophon.dao.mapper.ClusterServiceInstanceMapper;
import com.datasophon.dao.mapper.ClusterServiceRoleInstanceMapper;
import com.datasophon.dao.mapper.FrameServiceMapper;
import com.datasophon.dao.mapper.ServiceUpgradeAttemptMapper;
import com.datasophon.dao.mapper.cmd.ClusterServiceCommandMapper;
import com.datasophon.grpc.api.ExecResultPb.ProbeStatus;

import org.apache.ibatis.builder.MapperBuilderAssistant;

import java.io.Serializable;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationContext;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * 巡检在升级占位期间不得改写角色状态，写库时必须同步状态码。
 */
class MasterScheduledServiceUpgradeGuardTest {

    @BeforeAll
    static void initAttemptTables() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "upgrade-guard");
        TableInfoHelper.initTableInfo(assistant, ServiceUpgradeAttemptEntity.class);
    }

    @Test
    void statusWriteIsAbandonedWhenUpgradeStartsDuringTheProbe() {
        Fixture fixture = new Fixture();
        fixture.role.setServiceRoleStateCode(null);
        ServiceUpgradeAttemptEntity started = new ServiceUpgradeAttemptEntity();
        started.setUpgradeId("upg-late");
        started.setPhase("INSTALLING_TARGET");
        started.setActiveServiceInstanceId(29);
        when(fixture.attempts.findActive(29)).thenReturn(null, started);
        when(fixture.worker.executeCmdOutcome(anyString(), any(), anyLong())).thenReturn(statusOutcome(otelExit(0, ProbeStatus.RUNNING)));

        fixture.checker.checkStatusRunner(fixture.role);

        assertThat(fixture.role.getServiceRoleState()).isEqualTo(ServiceRoleState.STOP);
        assertThat(fixture.role.getServiceRoleStateCode()).isNull();
        verify(fixture.roleInstances, never()).recordObservation(any());
        verify(fixture.alertHistories, never()).save(any());
        verify(fixture.alertHistories, never()).updateById(any());
        verify(fixture.instances, never()).updateById(any());
    }

    @Test
    void roleLockContentionIsNeitherScheduledDowntimeNorVerifiedStop() {
        Fixture fixture = new Fixture();
        var busy = ExecResult.error("检查服务状态失败: 节点有操作正在执行，请稍后重试");
        when(fixture.worker.serviceRoleStatus(anyString(), any())).thenReturn(busy);
        when(fixture.worker.executeCmdOutcome(anyString(), any(), anyLong())).thenReturn(statusOutcome(otelExit(0, ProbeStatus.RUNNING)));

        fixture.checker.checkStatusRunner(fixture.role);

        verify(fixture.worker).executeCmdOutcome("old-master", List.of("ds/old-status.sh", "master"), 30L);
        verify(fixture.worker, never()).serviceRoleStatus(anyString(), any());
        verify(fixture.alertHistories, never()).save(any());
        assertThat(fixture.role.getServiceRoleState()).isEqualTo(ServiceRoleState.RUNNING);
        assertThat(com.datasophon.api.service.upgrade.ServiceRoleStopHelper.isStoppedStatus(busy, true)).isFalse();
        assertThat(com.datasophon.api.service.upgrade.ServiceRoleStopHelper.isStoppedStatus(busy, false)).isFalse();
    }

    @Test
    void failedRunnerDuringUpgradeAdmissionDoesNotWriteAnAlert() {
        Fixture fixture = new Fixture();
        var started = new ServiceUpgradeAttemptEntity();
        started.setPhase("INSTALLING_TARGET");
        started.setActiveServiceInstanceId(29);
        when(fixture.attempts.findActive(29)).thenReturn(null, started);
        when(fixture.worker.executeCmdOutcome(anyString(), any(), anyLong())).thenReturn(statusOutcome(otelExit(3, ProbeStatus.STOPPED)));
        fixture.role.setServiceRoleState(ServiceRoleState.RUNNING);

        fixture.checker.checkStatusRunner(fixture.role);

        verify(fixture.worker).executeCmdOutcome("old-master", List.of("ds/old-status.sh", "master"), 30L);
        verify(fixture.alertHistories, never()).save(any());
        verify(fixture.roleInstances, never()).recordObservation(any());
        verify(fixture.instances, never()).updateById(any());
        assertThat(fixture.role.getServiceRoleState()).isEqualTo(ServiceRoleState.RUNNING);
    }

    @Test
    void recoveryPersistsRoleStateCodeAlongsideTheEnum() {
        Fixture fixture = new Fixture();
        when(fixture.worker.executeCmdOutcome(anyString(), any(), anyLong())).thenReturn(statusOutcome(otelExit(0, ProbeStatus.RUNNING)));

        fixture.checker.checkStatusRunner(fixture.role);

        assertThat(fixture.role.getServiceRoleState()).isEqualTo(ServiceRoleState.RUNNING);
        assertThat(fixture.role.getServiceRoleStateCode()).isEqualTo(ServiceRoleState.RUNNING.getValue());
        verify(fixture.roleInstances).recordObservation(any());
    }

    @Test
    void ambiguousFailurePreservesRunningAndDoesNotRaiseDowntime() throws Exception {
        Fixture fixture = new Fixture();
        fixture.role.setServiceRoleState(ServiceRoleState.RUNNING);
        fixture.role.setServiceRoleStateCode(ServiceRoleState.RUNNING.getValue());
        when(fixture.worker.executeCmdOutcome(anyString(), any(), anyLong())).thenReturn(statusOutcome(CommandReplyFixtures.legacy(false, "", "down")));

        fixture.checker.checkStatusRunner(fixture.role);

        assertThat(fixture.role.getServiceRoleState()).isEqualTo(ServiceRoleState.RUNNING);
        assertThat(fixture.role.getServiceRoleStateCode()).isEqualTo(ServiceRoleState.RUNNING.getValue());
        assertThat(fixture.role.getLastProbeStatus()).isEqualTo(ProbeOutcome.UNKNOWN);
        assertThat(fixture.role.getLastProbeReason()).isEqualTo("MISSING_CONTRACT_FIELDS");
        assertThat(fixture.role.getLastReliableTime()).isNull();
        assertThat(fixture.role.getObservationSeq()).isEqualTo(1L);
        assertThat(fixture.instance.getServiceState()).isEqualTo(ServiceState.RUNNING);
        verify(fixture.alertHistories, never()).save(any());
        verify(fixture.alertHistories, never()).updateById(any());
    }

    @Test
    void confirmedStopPersistsStopStateCodeAlongsideTheEnum() {
        Fixture fixture = new Fixture();
        fixture.role.setServiceRoleState(ServiceRoleState.RUNNING);
        fixture.role.setServiceRoleStateCode(ServiceRoleState.RUNNING.getValue());
        when(fixture.worker.executeCmdOutcome(anyString(), any(), anyLong())).thenReturn(statusOutcome(otelExit(3, ProbeStatus.STOPPED)));

        fixture.checker.checkStatusRunner(fixture.role);

        var alert = ArgumentCaptor.forClass(com.datasophon.dao.entity.ClusterAlertHistory.class);
        verify(fixture.alertHistories).save(alert.capture());
        assertThat(alert.getValue().getAlertTargetName()).isEqualTo("MasterServer Survive");
        assertThat(fixture.role.getServiceRoleState()).isEqualTo(ServiceRoleState.STOP);
        assertThat(fixture.role.getServiceRoleStateCode()).isEqualTo(ServiceRoleState.STOP.getValue());
        assertThat(fixture.instance.getServiceState()).isEqualTo(ServiceState.EXISTS_EXCEPTION);
    }

    @Test
    void ordinaryNonZeroExitStillRaisesDowntime() {
        Fixture fixture = new Fixture();
        fixture.role.setServiceRoleState(ServiceRoleState.RUNNING);
        when(fixture.worker.executeCmdOutcome(anyString(), any(), anyLong()))
                .thenReturn(statusOutcome(CommandReplyFixtures.noContractExit(4)));

        fixture.checker.checkStatusRunner(fixture.role);

        assertThat(fixture.role.getServiceRoleState()).isEqualTo(ServiceRoleState.STOP);
        assertThat(fixture.role.getServiceRoleStateCode()).isEqualTo(2);
        assertThat(fixture.role.getLastProbeStatus()).isEqualTo(ProbeOutcome.STOPPED);
        assertThat(fixture.role.getLastProbeReason()).isEqualTo("NO_CONTRACT_EXIT_NONZERO");
        assertThat(fixture.role.getLastReliableTime()).isNotNull();
        assertThat(fixture.instance.getServiceState()).isEqualTo(ServiceState.EXISTS_EXCEPTION);
        verify(fixture.alertHistories).save(any());
    }

    @Test
    void registeredContractUnknownNeverFallsBackToExitCode() {
        Fixture fixture = new Fixture();
        fixture.role.setServiceRoleState(ServiceRoleState.RUNNING);
        when(fixture.worker.executeCmdOutcome(anyString(), any(), anyLong()))
                .thenReturn(statusOutcome(otelExit(4, ProbeStatus.PROBE_UNKNOWN)));

        fixture.checker.checkStatusRunner(fixture.role);

        assertThat(fixture.role.getServiceRoleState()).isEqualTo(ServiceRoleState.RUNNING);
        verify(fixture.alertHistories, never()).save(any());
        verify(fixture.alertHistories, never()).updateById(any());
    }

    @Test
    void probeFailureDoesNotSaveAlertWhenUpgradeStartsDuringTheCall() {
        Fixture fixture = new Fixture();
        ServiceUpgradeAttemptEntity started = new ServiceUpgradeAttemptEntity();
        started.setUpgradeId("upg-late");
        started.setPhase("INSTALLING_TARGET");
        when(fixture.attempts.findActive(29)).thenReturn(null, started);
        when(fixture.worker.executeCmdOutcome(anyString(), any(), anyLong())).thenThrow(new IllegalStateException("grpc down"));

        fixture.checker.checkStatusRunner(fixture.role);

        assertThat(fixture.role.getServiceRoleState()).isEqualTo(ServiceRoleState.STOP);
        verify(fixture.alertHistories, never()).save(any());
        verify(fixture.roleInstances, never()).recordObservation(any());
    }

    @Test
    void activeAttemptSkipsInspectionAndLogsAtDebug() {
        Fixture fixture = new Fixture();
        var active = new ServiceUpgradeAttemptEntity();
        active.setUpgradeId("upg-active");
        active.setPhase("INSTALLING_TARGET");
        when(fixture.attempts.findActive(29)).thenReturn(active);
        Logger logger = (Logger) LoggerFactory.getLogger(ServiceRoleStatusCheckService.class);
        Level previous = logger.getLevel();
        logger.setLevel(Level.DEBUG);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            fixture.checker.checkStatusRunner(fixture.role);
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(previous);
        }

        verify(fixture.worker, never()).executeCmdOutcome(anyString(), any(), anyLong());
        assertThat(appender.list).anyMatch(event -> event.getLevel() == Level.DEBUG
                && event.getFormattedMessage().contains("活动升级尝试 upg-active"));
        assertThat(appender.list).noneMatch(event -> event.getLevel() == Level.INFO);
    }

    @Test
    void scheduledCheckDropsUpgradingRolesFromDispatchAndFromTheSharedMap() {
        ClusterServiceRoleInstanceService roles = mock(ClusterServiceRoleInstanceService.class);
        ServiceRoleStatusCheckService checks = mock(ServiceRoleStatusCheckService.class);
        ServiceUpgradeAttemptStore attempts = mock(ServiceUpgradeAttemptStore.class);
        when(attempts.findActiveServiceInstanceIds()).thenReturn(Set.of(10));
        ClusterServiceRoleInstanceEntity upgrading = role("host-a", "DorisFE", 10);
        ClusterServiceRoleInstanceEntity sibling = role("host-b", "DorisFE", 11);
        ClusterServiceRoleInstanceEntity plain = role("host-c", "WorkerServer", 12);
        var skipped = role("host-d", "DorisFE", 11);
        var sameHost = role("host-c", "MasterServer", 12);
        when(roles.list(any(Wrapper.class))).thenReturn(List.of(upgrading, sibling, plain, skipped, sameHost));
        ServiceRoleStrategy custom = mock(ServiceRoleStrategy.class);
        when(custom.hasCustomRoleCheck()).thenReturn(true);
        var queue = new ArrayDeque<Runnable>();
        InspectionDispatcher inspections = new InspectionDispatcher(queue::add);
        inspections.submit("host-d", System.nanoTime() + TimeUnit.SECONDS.toNanos(30), () -> {
            // Hold this host's permit through dispatch.
        });
        MasterScheduledService scheduled = new MasterScheduledService(
                mock(HostCheckService.class), mock(ClusterStatusService.class), roles, checks, inspections, mock(TaskScheduler.class), attempts);

        try (MockedStatic<ServiceRoleStrategyContext> strategies = mockStatic(ServiceRoleStrategyContext.class)) {
            strategies.when(() -> ServiceRoleStrategyContext.getServiceRoleHandler("DorisFE")).thenReturn(custom);
            strategies.when(() -> ServiceRoleStrategyContext.getServiceRoleHandler("WorkerServer")).thenReturn(null);
            scheduled.checkServiceRoles();
            assertThat(queue).hasSize(3);
            queue.forEach(Runnable::run);
        }

        assertThat(inspections.counts().skippedInFlight()).isOne();
        verify(custom, never()).handlerServiceRoleCheck(eq(skipped), any());
        verify(checks, never()).checkStatusRunner(skipped);
        verify(checks).checkStatusRunner(sameHost);
        verify(checks, never()).checkStatusRunner(upgrading);
        verify(checks).checkStatusRunner(plain);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, ClusterServiceRoleInstanceEntity>> mapCaptor = ArgumentCaptor.forClass(Map.class);
        verify(custom).handlerServiceRoleCheck(eq(sibling), mapCaptor.capture());
        assertThat(mapCaptor.getValue()).containsEntry("host-bDorisFE", sibling).containsEntry("host-dDorisFE", skipped);
        assertThat(mapCaptor.getValue()).doesNotContainKey("host-aDorisFE");
    }

    @Test
    void activeIdsComeFromTheAttemptTableAndIgnoreClosedRows() {
        ServiceUpgradeAttemptMapper attempts = mock(ServiceUpgradeAttemptMapper.class);
        when(attempts.selectList(any())).thenAnswer(invocation -> {
            Wrapper<?> wrapper = invocation.getArgument(0);
            assertThat(wrapper.getSqlSegment().toLowerCase()).contains("is not null");
            ServiceUpgradeAttemptEntity row = new ServiceUpgradeAttemptEntity();
            row.setActiveServiceInstanceId(3);
            ServiceUpgradeAttemptEntity active = new ServiceUpgradeAttemptEntity();
            active.setActiveServiceInstanceId(9);
            ServiceUpgradeAttemptEntity closed = new ServiceUpgradeAttemptEntity();
            closed.setServiceInstanceId(4);
            closed.setActiveServiceInstanceId(null);
            return List.of(row, active, closed);
        });
        ServiceUpgradeAttemptStoreImpl store = new ServiceUpgradeAttemptStoreImpl(
                mock(ClusterServiceInstanceMapper.class), mock(ClusterServiceCommandMapper.class),
                mock(ClusterServiceRoleInstanceMapper.class), mock(FrameServiceMapper.class), mock(DataSource.class));
        ReflectionTestUtils.setField(store, "baseMapper", attempts);

        assertThat(store.findActiveServiceInstanceIds()).containsExactlyInAnyOrder(3, 9);
    }

    @Test
    void deletingInstanceRemovesTerminalAttemptsAndRollsBackWhenRoleDeleteFails() {
        ClusterServiceInstanceServiceImpl subject = spy(new ClusterServiceInstanceServiceImpl());
        ServiceUpgradeMutationGuard guard = mock(ServiceUpgradeMutationGuard.class);
        ClusterServiceRoleInstanceMapper roles = mock(ClusterServiceRoleInstanceMapper.class);
        ClusterServiceInstanceRoleGroupService groups = mock(ClusterServiceInstanceRoleGroupService.class);
        ClusterServiceRoleInstanceWebuisService webuis = mock(ClusterServiceRoleInstanceWebuisService.class);
        ServiceUpgradeAttemptMapper attempts = mock(ServiceUpgradeAttemptMapper.class);
        ReflectionTestUtils.setField(subject, "serviceUpgradeMutationGuard", guard);
        ReflectionTestUtils.setField(subject, "roleInstanceMapper", roles);
        ReflectionTestUtils.setField(subject, "roleGroupService", groups);
        ReflectionTestUtils.setField(subject, "webuisService", webuis);
        ReflectionTestUtils.setField(subject, "serviceUpgradeAttemptMapper", attempts);
        when(guard.lockMutableInstance(8, "删除服务实例")).thenReturn(new ClusterServiceInstanceEntity());
        when(roles.getRunningServiceRoleInstanceListByServiceId(8)).thenReturn(List.of());
        when(groups.listRoleGroupByServiceInstanceId(8)).thenReturn(List.of());

        ClusterServiceRoleInstanceEntity role = new ClusterServiceRoleInstanceEntity();
        role.setId(3);
        when(roles.getServiceRoleInstanceListByServiceId(8)).thenReturn(List.of(role));
        ClusterServiceRoleInstanceService roleService = mock(ClusterServiceRoleInstanceService.class);
        when(roleService.deleteServiceRole(List.of("3"))).thenReturn(Result.error("仍有运行角色"));
        ApplicationContext context = mock(ApplicationContext.class);
        when(context.getBean(ClusterServiceRoleInstanceService.class)).thenReturn(roleService);
        ReflectionTestUtils.setField(Application.class, "context", context);
        try {
            assertThatThrownBy(() -> subject.delServiceInstance(8))
                    .isInstanceOf(BusinessException.class)
                    .hasMessageContaining("仍有运行角色");
            verify(subject, never()).removeById(any(Serializable.class));
            verify(attempts, never()).delete(any());
        } finally {
            ReflectionTestUtils.setField(Application.class, "context", null);
        }

        when(roles.getServiceRoleInstanceListByServiceId(8)).thenReturn(List.of());
        doReturn(true).when(subject).removeById(any(Serializable.class));
        assertThat(subject.delServiceInstance(8).isSuccess()).isTrue();
        assertTerminalDelete(attempts, 8);
        verify(webuis).removeByServiceInsId(8);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void assertTerminalDelete(ServiceUpgradeAttemptMapper attempts, int serviceInstanceId) {
        ArgumentCaptor captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(attempts).delete((Wrapper) captor.capture());
        Wrapper wrapper = (Wrapper) captor.getValue();
        String sql = wrapper.getSqlSegment().toLowerCase();
        assertThat(sql).contains("service_instance_id").contains("is null");
        assertThat(sql).doesNotContain("is not null");
        assertThat(((AbstractWrapper<?, ?, ?>) wrapper).getParamNameValuePairs())
                .containsValue(serviceInstanceId);
    }

    private static ClusterServiceRoleInstanceEntity role(String hostname, String roleName, int serviceId) {
        ClusterServiceRoleInstanceEntity role = new ClusterServiceRoleInstanceEntity();
        role.setHostname(hostname);
        role.setServiceRoleName(roleName);
        role.setServiceId(serviceId);
        role.setServiceRoleState(ServiceRoleState.RUNNING);
        return role;
    }

    private static final class Fixture {
        private final WorkerCallAdapter worker = mock(WorkerCallAdapter.class);
        private final ServiceUpgradeAttemptStore attempts = mock(ServiceUpgradeAttemptStore.class);
        private final ClusterServiceInstanceService instances = mock(ClusterServiceInstanceService.class);
        private final ClusterServiceRoleInstanceMapper roleInstances = mock(ClusterServiceRoleInstanceMapper.class);
        private final ClusterAlertHistoryService alertHistories = mock(ClusterAlertHistoryService.class);
        private final ServiceDefinitionResolver resolver = mock(ServiceDefinitionResolver.class);
        private final ServiceRoleStatusCheckService checker;
        private final ClusterServiceRoleInstanceEntity role = new ClusterServiceRoleInstanceEntity();
        private final ClusterServiceInstanceEntity instance = new ClusterServiceInstanceEntity();

        private Fixture() {
            role.setId(17);
            role.setClusterId(5);
            role.setServiceId(29);
            role.setServiceName("DS");
            role.setServiceRoleName("MasterServer");
            role.setHostname("old-master");
            role.setServiceRoleState(ServiceRoleState.STOP);

            instance.setId(29);
            instance.setClusterId(5);
            instance.setServiceName("DS");
            instance.setServiceState(ServiceState.RUNNING);
            when(attempts.lockServiceInstance(29)).thenReturn(instance);
            when(roleInstances.reserveProbe(role)).thenReturn(1);
            when(roleInstances.probeSequence(17)).thenReturn(1L);
            when(roleInstances.recordObservation(any())).thenReturn(1);
            when(roleInstances.selectById(17)).thenReturn(role);
            when(instances.updateById(any())).thenReturn(true);
            when(alertHistories.save(any())).thenReturn(true);

            ServiceRoleRunner runner = new ServiceRoleRunner();
            runner.setProgram("old-status.sh");
            runner.setArgs(List.of("master"));
            ServiceRoleInfo info = new ServiceRoleInfo();
            info.setParentName("DS");
            info.setStatusRunner(runner);
            when(resolver.resolveRoleInfoForInstance(instance, "MasterServer")).thenReturn(info);

            checker = new ServiceRoleStatusCheckService(
                    resolver, instances, attempts, worker, roleInstances, alertHistories, mock(PlatformTransactionManager.class));
        }
    }
}
