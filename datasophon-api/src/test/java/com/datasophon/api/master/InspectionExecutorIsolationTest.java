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

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.datasophon.api.configuration.MasterAsyncConfig;
import com.datasophon.api.master.service.ClusterStatusService;
import com.datasophon.api.master.service.HostCheckService;
import com.datasophon.api.master.service.ServiceRoleStatusCheckService;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.observability.OtelMetricsQueryService;
import com.datasophon.api.service.ClusterInfoService;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.service.host.ClusterHostService;
import com.datasophon.api.service.upgrade.InspectionBusinessLoad;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore;
import com.datasophon.common.model.HostInfo;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.dao.entity.ClusterHostDO;
import com.datasophon.dao.entity.ClusterInfoEntity;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.enums.ClusterArchType;
import com.datasophon.dao.enums.ServiceRoleState;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.context.support.TestPropertySourceUtils;

import com.baomidou.mybatisplus.core.conditions.Wrapper;

@Timeout(45)
class InspectionExecutorIsolationTest {

    @EnableAsync
    static class AsyncConfig {
    }

    private static AnnotationConfigApplicationContext context(boolean small) {
        var context = new AnnotationConfigApplicationContext();
        if (small) {
            TestPropertySourceUtils.addInlinedPropertiesToEnvironment(context,
                    "datasophon.inspection.core-size=1", "datasophon.inspection.max-size=1", "datasophon.inspection.queue-capacity=1");
        }
        context.register(MasterAsyncConfig.class, InspectionDispatcher.class, AsyncConfig.class);
        return context;
    }

    private static long deadline() {
        return System.nanoTime() + SECONDS.toNanos(30);
    }

    @Test
    void saturatedHostAndQueueNeverRunRejectedChecksOnSchedulerOrFlushTheirSnapshots() throws Exception {
        try (var context = context(true)) {
            context.refresh();
            var dispatcher = context.getBean(InspectionDispatcher.class);
            var scheduler = context.getBean(TaskScheduler.class);
            var pool = context.getBean("inspectionExecutor", ThreadPoolTaskExecutor.class);
            var master = context.getBean("masterExecutor", ThreadPoolTaskExecutor.class);
            var cluster = new ClusterInfoEntity();
            cluster.setId(7);
            cluster.setArchType(ClusterArchType.physical);
            var clusters = mock(ClusterInfoService.class);
            when(clusters.getReadyClusterList()).thenReturn(List.of(cluster));
            var hosts = mock(ClusterHostService.class);
            var slow = new ClusterHostDO();
            slow.setHostname("slow");
            var rejected = new ClusterHostDO();
            rejected.setHostname("rejected");
            when(hosts.getHostListByClusterId(7)).thenReturn(List.of(slow));
            when(hosts.updateById(slow)).thenReturn(true);
            var worker = mock(WorkerCallAdapter.class);
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var rpcThread = new AtomicReference<String>();
            when(worker.ping("slow")).thenAnswer(call -> {
                rpcThread.set(Thread.currentThread().getName());
                entered.countDown();
                waitFor(release);
                return ExecResult.success("ok");
            });
            var hostChecks = new HostCheckService(clusters, hosts, worker, mock(OtelMetricsQueryService.class), dispatcher);
            var roles = mock(ClusterServiceRoleInstanceService.class);
            var checks = mock(ServiceRoleStatusCheckService.class);
            var sibling = role("slow", 1);
            var denied = role("rejected", 2);
            when(roles.list(any(Wrapper.class))).thenReturn(List.of(sibling, denied));
            var scheduled = new MasterScheduledService(hostChecks, mock(ClusterStatusService.class),
                    roles, checks, dispatcher, scheduler, mock(ServiceUpgradeAttemptStore.class));
            try {
                scheduler.schedule(scheduled::checkHosts, Instant.now()).get(5, SECONDS);
                assertThat(entered.await(5, SECONDS)).isTrue();
                assertThat(rpcThread.get()).startsWith("master-inspection-");
                var queued = dispatcher.submit("queued", deadline(), () -> waitFor(release));
                when(hosts.getHostListByClusterId(7)).thenReturn(List.of(rejected));
                scheduler.schedule(scheduled::checkServiceRoles, Instant.now()).get(5, SECONDS);
                var info = new HostInfo();
                info.setHostname("rejected");
                scheduled.checkHostWithDelay(info, 0);
                await().until(() -> dispatcher.counts().rejected() == 2);
                assertThat(pool.getActiveCount()).isOne();
                assertThat(pool.getQueueSize()).isOne();
                assertThat(dispatcher.counts()).isEqualTo(new InspectionDispatcher.Counts(1, 1, 0, 2, 0, 0));
                assertThat(master.submit(() -> Thread.currentThread().getName()).get(5, SECONDS)).startsWith("master-async-");
                release.countDown();
                queued.get(5, SECONDS);
                verify(hosts).updateById(slow);
                verify(hosts, never()).updateById(rejected);
                verify(worker, never()).ping("rejected");
                verifyNoInteractions(checks);
                assertThat(denied.getServiceRoleState()).isEqualTo(ServiceRoleState.RUNNING);
                assertThat(denied.getLastReliableTime()).isNull();
                assertThat(rejected.getCheckTime()).isNull();
            } finally {
                release.countDown();
            }
        }
    }

    private static ClusterServiceRoleInstanceEntity role(String host, int id) {
        var role = new ClusterServiceRoleInstanceEntity();
        role.setServiceRoleState(ServiceRoleState.RUNNING);
        role.setServiceRoleName("WorkerServer");
        role.setServiceId(id);
        role.setHostname(host);
        return role;
    }

    @Test
    void singleHostCapAppliesEvenWithFreeThreadsAndDoesNotBlockOtherHosts() throws Exception {
        try (var context = context(false)) {
            context.refresh();
            var dispatcher = context.getBean(InspectionDispatcher.class);
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var simultaneous = new AtomicInteger();
            var peak = new AtomicInteger();
            Runnable onHost = () -> {
                peak.accumulateAndGet(simultaneous.incrementAndGet(), Math::max);
                entered.countDown();
                try {
                    waitFor(release);
                } finally {
                    simultaneous.decrementAndGet();
                }
            };
            try {
                var first = dispatcher.submit("slow", deadline(), onHost);
                assertThat(entered.await(5, SECONDS)).isTrue();
                for (int i = 0; i < 20; i++) {
                    dispatcher.submit("SLOW", deadline(), onHost);
                }
                var overlap = new AtomicInteger();
                dispatcher.submit("healthy", deadline(), () -> overlap.set(simultaneous.get())).get(5, SECONDS);
                assertThat(overlap).hasValue(1);
                assertThat(dispatcher.counts()).isEqualTo(new InspectionDispatcher.Counts(2, 20, 0, 0, 0, 0));
                release.countDown();
                first.get(5, SECONDS);
                dispatcher.submit("slow", deadline(), onHost).get(5, SECONDS);
                assertThat(peak).hasValue(1);
                assertThat(simultaneous).hasValue(0);
                assertThat(dispatcher.counts().started()).isEqualTo(3);
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void cancelledQueuedAndRunningWorkReleaseExactlyOnceAndStaleChecksNeverStart() throws Exception {
        try (var context = context(true)) {
            context.refresh();
            var dispatcher = context.getBean(InspectionDispatcher.class);
            var pool = context.getBean("inspectionExecutor", ThreadPoolTaskExecutor.class);
            var entered = new CountDownLatch(1);
            var interrupted = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var executed = new AtomicInteger();
            try {
                var running = dispatcher.submit("slow", deadline(), List.of(() -> {
                    entered.countDown();
                    try {
                        waitFor(release);
                    } catch (IllegalStateException ignored) {
                        interrupted.countDown();
                        waitFor(release);
                    }
                }, executed::incrementAndGet));
                assertThat(entered.await(5, SECONDS)).isTrue();
                var queued = dispatcher.submit("queued", deadline(), executed::incrementAndGet);
                assertThat(queued.cancel(false)).isTrue();
                assertThat(pool.getQueueSize()).isZero();
                long expiry = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(100);
                var stale = dispatcher.submit("queued", expiry, executed::incrementAndGet);
                assertThat(pool.getQueueSize()).isOne();
                assertThat(running.cancel(true)).isTrue();
                assertThat(interrupted.await(5, SECONDS)).isTrue();
                dispatcher.submit("SLOW", deadline(), executed::incrementAndGet);
                dispatcher.submit("full", deadline(), executed::incrementAndGet);
                await().until(() -> System.nanoTime() - expiry >= 0);
                release.countDown();
                stale.get(5, SECONDS);
                assertThat(executed).hasValue(0);
                assertThat(dispatcher.counts()).isEqualTo(new InspectionDispatcher.Counts(1, 1, 1, 1, 0, 2));

                dispatcher.submit("full", deadline(), () -> {
                    throw new IllegalStateException("injected inspection failure");
                }).get(5, SECONDS);
                for (String host : List.of("full", "slow", "queued")) {
                    dispatcher.submit(host, deadline(), executed::incrementAndGet).get(5, SECONDS);
                }
                assertThat(executed).hasValue(3);
                assertThat(dispatcher.counts()).isEqualTo(new InspectionDispatcher.Counts(5, 1, 1, 1, 1, 2));
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void drainThenRestoreDefaultsAndKeepBusinessRejectionVisible() throws Exception {
        var release = new CountDownLatch(1);
        var entered = new CountDownLatch(1);
        var completed = new AtomicInteger();
        try (var context = context(true); var closer = Executors.newSingleThreadExecutor()) {
            context.refresh();
            var pool = context.getBean("inspectionExecutor", ThreadPoolTaskExecutor.class);
            var master = context.getBean("masterExecutor", ThreadPoolTaskExecutor.class);
            var dispatcher = context.getBean(InspectionDispatcher.class);
            dispatcher.submit("one", deadline(), () -> {
                entered.countDown();
                waitFor(release);
                completed.incrementAndGet();
            });
            try {
                assertThat(entered.await(5, SECONDS)).isTrue();
                dispatcher.submit("two", deadline(), completed::incrementAndGet);
                assertThat(pool.getQueueSize()).isOne();
                var stop = closer.submit(context::close);
                await().until(() -> pool.getThreadPoolExecutor().isShutdown());
                assertThat(stop.isDone()).isFalse();
                release.countDown();
                stop.get(5, SECONDS);
                assertThat(pool.getThreadPoolExecutor().isTerminated()).isTrue();
                assertThat(completed).hasValue(2);
                dispatcher.submit("three", deadline(), completed::incrementAndGet);
                assertThat(dispatcher.counts().rejected()).isOne();
                assertThatThrownBy(() -> master.execute(completed::incrementAndGet)).isInstanceOf(TaskRejectedException.class);
            } finally {
                release.countDown();
            }
        }
        try (var restored = context(false)) {
            restored.refresh();
            var pool = restored.getBean("inspectionExecutor", ThreadPoolTaskExecutor.class);
            assertThat(pool.getCorePoolSize()).isEqualTo(10);
            assertThat(pool.getMaxPoolSize()).isEqualTo(20);
            assertThat(pool.getQueueCapacity()).isEqualTo(200);
            restored.getBean(InspectionDispatcher.class).submit("three", deadline(), completed::incrementAndGet).get(5, SECONDS);
            assertThat(completed).hasValue(3);
        }
    }

    @Test
    void physicalK8sAndUpgradeProgressWhileInspectionIsFull() throws Exception {
        try (var business = new InspectionBusinessLoad(); var context = context(true)) {
            business.register(context);
            context.refresh();
            var dispatcher = context.getBean(InspectionDispatcher.class);
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            try {
                dispatcher.submit("slow", deadline(), () -> {
                    entered.countDown();
                    waitFor(release);
                });
                assertThat(entered.await(5, SECONDS)).isTrue();
                var queued = dispatcher.submit("queue", deadline(), () -> waitFor(release));
                business.run(context);
                assertThat(queued.isDone()).isFalse();
                assertThat(dispatcher.counts().rejected()).isPositive();
                business.verifyBusinessRejection(context);
            } finally {
                release.countDown();
            }
        }
    }

    private static void waitFor(CountDownLatch latch) {
        try {
            if (!latch.await(25, SECONDS)) {
                throw new AssertionError("timed out waiting for release");
            }
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
