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

import com.datasophon.api.master.service.ClusterStatusService;
import com.datasophon.api.master.service.HostCheckService;
import com.datasophon.api.master.service.ServiceRoleStatusCheckService;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore;
import com.datasophon.api.strategy.ServiceRoleStrategy;
import com.datasophon.api.strategy.ServiceRoleStrategyContext;
import com.datasophon.common.model.HostInfo;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;

import lombok.extern.slf4j.Slf4j;

/**
 * Master 侧周期性巡检 Spring Service（Pekko 移除后替代原 ActorUtils 中的三个
 * scheduleWithFixedDelay 调用）。
 *
 *
 * <ul>
 *   <li>节点检测：初始延迟 30s，间隔 60s（1 分钟）</li>
 *   <li>服务角色检测：初始延迟 15s，间隔 30s</li>
 *   <li>集群状态检测：初始延迟 30s，间隔 60s（1 分钟）</li>
 * </ul>
 */
@Slf4j
@Service
public class MasterScheduledService {

    private final HostCheckService hostCheckService;
    private final ClusterStatusService clusterStatusService;
    private final ClusterServiceRoleInstanceService roleInstanceService;
    private final ServiceRoleStatusCheckService serviceRoleStatusCheckService;
    private final InspectionDispatcher inspections;
    private final TaskScheduler taskScheduler;
    private final ServiceUpgradeAttemptStore upgradeAttemptStore;

    public MasterScheduledService(HostCheckService hostCheckService,
                                  ClusterStatusService clusterStatusService,
                                  @Lazy ClusterServiceRoleInstanceService roleInstanceService,
                                  ServiceRoleStatusCheckService serviceRoleStatusCheckService,
                                  InspectionDispatcher inspections,
                                  @Qualifier("taskScheduler") TaskScheduler taskScheduler,
                                  ServiceUpgradeAttemptStore upgradeAttemptStore) {
        this.hostCheckService = hostCheckService;
        this.clusterStatusService = clusterStatusService;
        this.roleInstanceService = roleInstanceService;
        this.serviceRoleStatusCheckService = serviceRoleStatusCheckService;
        this.inspections = inspections;
        this.taskScheduler = taskScheduler;
        this.upgradeAttemptStore = upgradeAttemptStore;
    }

    /**
     * 节点检测任务，每 1 分钟巡检一次所有集群主机的在线状态和资源指标。
     * 等价于原 ActorUtils: scheduleWithFixedDelay(30s, 60s, hostCheckActor)
     */
    @Scheduled(initialDelayString = "30000", fixedDelayString = "60000")
    public void checkHosts() {
        log.debug("Scheduled: start host check");
        try {
            hostCheckService.checkHosts(null);
        } catch (Throwable e) {
            log.error("Scheduled host check failed: {}", e.getMessage(), e);
        }
    }

    /**
     * 服务角色状态检测，每 30s 巡检一次所有服务角色实例。
     * 等价于原 ActorUtils: scheduleWithFixedDelay(15s, 30s, serviceRoleCheckActor)
     *
     * <p>原 {@code ServiceRoleCheckActor.doOnReceive()} 逻辑内联于此，
     * 规避跨包 protected 访问限制。</p>
     */
    @Scheduled(initialDelayString = "15000", fixedDelayString = "30000")
    public void checkServiceRoles() {
        log.debug("Scheduled: start service role check, cumulative inspections: {}", inspections.counts());
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            Set<Integer> upgradingIds = upgradeAttemptStore.findActiveServiceInstanceIds();
            List<ClusterServiceRoleInstanceEntity> list =
                    roleInstanceService.list(new QueryWrapper<>()).stream()
                            .filter(role -> role.getServiceId() == null
                                    || upgradingIds == null
                                    || !upgradingIds.contains(role.getServiceId()))
                            .collect(Collectors.toCollection(ArrayList::new));
            // Custom strategies mutate sibling hosts through this map. Drop upgrading
            // instances here so a check of another service cannot write them as a side effect.
            Map<String, ClusterServiceRoleInstanceEntity> map = list.stream()
                    .collect(Collectors.toMap(
                            e -> e.getHostname() + e.getServiceRoleName(),
                            e -> e,
                            (v1, v2) -> v1));
            // Shuffle only the dispatch order. A consistently slow first role must not
            // consume every round's deadline before the same siblings get a turn.
            Collections.shuffle(list);
            Map<String, List<Runnable>> batches = new LinkedHashMap<>();
            for (ClusterServiceRoleInstanceEntity role : list) {
                String host = InspectionDispatcher.hostKey(role.getHostname());
                batches.computeIfAbsent(host, ignored -> new ArrayList<>()).add(() -> {
                    ServiceRoleStrategy handler = ServiceRoleStrategyContext.getServiceRoleHandler(role.getServiceRoleName());
                    if (handler != null && handler.hasCustomRoleCheck()) {
                        // Missing siblings can stop the BE traversal. Keep even the skipped
                        // siblings in the shared non-upgrading map for an admitted check.
                        handler.handlerServiceRoleCheck(role, map);
                    } else {
                        serviceRoleStatusCheckService.checkStatusRunner(role);
                    }
                });
            }
            batches.forEach((host, checks) -> inspections.submit(host, deadline, checks));
        } catch (Throwable e) {
            log.error("Scheduled service role check failed: {}", e.getMessage(), e);
        }
    }

    /**
     * 集群整体状态检测，每 60s 检查一次所有集群的运行状态。
     * 等价于原 ActorUtils: scheduleWithFixedDelay(30s, 60s, clusterCheckActor)
     */
    @Scheduled(initialDelayString = "30000", fixedDelayString = "60000")
    public void checkClusterStatus() {
        log.debug("Scheduled: start cluster status check");
        try {
            // K8s state lookup also performs blocking I/O. It has no individual host.
            inspections.submit("#cluster-status", System.nanoTime() + TimeUnit.SECONDS.toNanos(60),
                    () -> clusterStatusService.checkClusterStatus(null));
        } catch (Throwable e) {
            log.error("Scheduled cluster status check failed: {}", e.getMessage(), e);
        }
    }

    /**
     * 延迟后对单个主机执行状态检测（替代 actorSystem.scheduler().scheduleOnce + HostCheckActor）。
     * 用于 generateHostAgentCommand 等场景：等待 worker 重启后再检测状态。
     *
     * @param hostInfo     要检测的主机信息
     * @param delaySeconds 延迟秒数
     */
    public void checkHostWithDelay(HostInfo hostInfo, long delaySeconds) {
        taskScheduler.schedule(() -> {
            try {
                hostCheckService.checkHosts(hostInfo);
            } catch (Throwable e) {
                log.warn("Delayed host check for {} failed: {}", hostInfo.getHostname(), e.getMessage(), e);
            }
        }, Instant.now().plusSeconds(Math.max(0, delaySeconds)));
    }
}
