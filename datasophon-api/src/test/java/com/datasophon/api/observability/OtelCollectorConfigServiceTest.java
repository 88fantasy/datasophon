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

package com.datasophon.api.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.ClusterServiceInstanceRoleGroupService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.ClusterServiceRoleGroupConfigService;
import com.datasophon.api.service.ServiceInstallService;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore;
import com.datasophon.api.utils.PackageUtils;
import com.datasophon.common.command.GenerateServiceConfigCommand;
import com.datasophon.common.command.ServiceRoleOperateCommand;
import com.datasophon.common.model.Generators;
import com.datasophon.common.model.ServiceConfig;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.common.utils.JacksonUtils;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceRoleGroup;
import com.datasophon.dao.entity.ClusterServiceRoleGroupConfig;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.dao.enums.ServiceRoleState;
import com.datasophon.dao.mapper.ClusterServiceRoleInstanceMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

class OtelCollectorConfigServiceTest {

    private final ClusterServiceInstanceService instances = mock(ClusterServiceInstanceService.class);
    private final ClusterServiceRoleInstanceMapper roles = mock(ClusterServiceRoleInstanceMapper.class);
    private final ServiceUpgradeAttemptStore attempts = mock(ServiceUpgradeAttemptStore.class);
    private final ClusterServiceRoleInstanceEntity role = new ClusterServiceRoleInstanceEntity();

    @org.junit.jupiter.api.BeforeEach
    void runningCollector() {
        var instance = new ClusterServiceInstanceEntity();
        instance.setId(9);
        when(instances.getServiceInstanceByClusterIdAndServiceName(1, "OTELCOLLECTOR")).thenReturn(instance);
        role.setServiceId(9);
        role.setServiceRoleState(ServiceRoleState.RUNNING);
        when(roles.getOneServiceRole("OtelCollector", "app1", 1)).thenReturn(role);
        when(attempts.withExecutionLock(eq(9), any())).thenAnswer(inv -> inv.getArgument(1, Supplier.class).get());
    }

    @Test
    void activeUpgradeOrPendingCommandBlocksRefreshBeforeAnyWorkerCall() {
        var adapter = mock(WorkerCallAdapter.class);
        var svc = service(adapter);
        var attempt = new ServiceUpgradeAttemptEntity();
        when(attempts.findActive(9)).thenReturn(attempt);
        for (String phase : List.of("PREPARED", "AWAITING_ACCEPTANCE", "STOPPED_OPERATOR", "INDETERMINATE")) {
            attempt.setPhase(phase);
            assertFalse(svc.pushNodeConfig(1, "app1", Map.of()).getExecResult());
        }
        when(attempts.findActive(9)).thenReturn(null);
        when(attempts.hasPendingCommand(9)).thenReturn(true);
        assertFalse(svc.pushNodeConfig(1, "app1", Map.of("exporterMode", "doris")).getExecResult());
        org.mockito.Mockito.verifyNoInteractions(adapter);
    }

    @Test
    void stoppedOrReplacedRoleAndChangedVersionCannotBeRestarted() {
        var adapter = mock(WorkerCallAdapter.class);
        var svc = service(adapter);
        role.setServiceRoleState(ServiceRoleState.STOP);
        assertFalse(svc.pushNodeConfig(1, "app1", Map.of()).getExecResult());
        role.setServiceRoleState(ServiceRoleState.RUNNING);
        role.setServiceId(10);
        assertFalse(svc.pushNodeConfig(1, "app1", Map.of()).getExecResult());
        role.setServiceId(9);
        var next = new ClusterServiceInstanceEntity();
        next.setId(9);
        next.setFrameServiceId(12);
        var old = instances.getServiceInstanceByClusterIdAndServiceName(1, "OTELCOLLECTOR");
        when(instances.getServiceInstanceByClusterIdAndServiceName(1, "OTELCOLLECTOR")).thenReturn(old, next);
        assertFalse(svc.pushNodeConfig(1, "app1", Map.of()).getExecResult());
        org.mockito.Mockito.verifyNoInteractions(adapter);
    }

    @Test
    void lostLockAfterConfigurationPreventsRestart() {
        var adapter = mock(WorkerCallAdapter.class);
        when(adapter.configureServiceRole(eq("app1"), any())).thenReturn(ok());
        org.mockito.Mockito.doNothing().doThrow(new ServiceUpgradeAttemptStore.ExecutionLockLostException("lost"))
                .when(attempts).assertExecutionLockHeld(9);
        assertFalse(service(adapter).pushNodeConfig(1, "app1", Map.of()).getExecResult());
        verify(adapter).configureServiceRole(eq("app1"), any());
        verify(adapter, never()).restartServiceRole(any(), any());
    }

    @Test
    void builds_command_with_two_generators() {
        Map<String, String> params = new HashMap<>();
        params.put("s3Endpoint", "http://mw1:9040");
        GenerateServiceConfigCommand cmd =
                service(null).buildConfigCommand(1, "app1", params);

        assertEquals("OTELCOLLECTOR", cmd.getServiceName());
        assertEquals("OtelCollector", cmd.getServiceRoleName());
        assertEquals(Integer.valueOf(1), cmd.getClusterId());

        // 双 generator 不得塌缩:Generators.equals 以 filename 为键，碰撞会让两条塌成一条
        assertEquals(2, cmd.getCofigFileMap().size(), "应有 2 个独立 generator(otelcol.yaml + otelcol.env)");
        Set<String> files = cmd.getCofigFileMap().keySet().stream()
                .map(Generators::getFilename)
                .collect(Collectors.toSet());
        assertTrue(files.contains("otelcol.yaml"), "缺 otelcol.yaml generator");
        assertTrue(files.contains("otelcol.env"), "缺 otelcol.env generator(凭据)");
    }

    @Test
    void missingCollectorCannotReceiveConfigurationOrRestart() {
        WorkerCallAdapter adapter = mock(WorkerCallAdapter.class);
        var svc = service(adapter);
        assertFalse(svc.pushNodeConfig(1, "uninstalled", Map.of()).getExecResult());
        org.mockito.Mockito.verifyNoInteractions(adapter);
    }

    @Test
    void push_configures_then_restarts_in_order() {
        WorkerCallAdapter adapter = mock(WorkerCallAdapter.class);
        when(adapter.configureServiceRole(eq("app1"), any())).thenReturn(ok());
        when(adapter.restartServiceRole(eq("app1"), any())).thenReturn(ok());

        OtelCollectorConfigService svc = service(adapter);
        ExecResult r = svc.pushNodeConfig(1, "app1", new HashMap<>());

        assertTrue(r.getExecResult());
        InOrder o = inOrder(adapter);
        o.verify(adapter).configureServiceRole(eq("app1"), any(GenerateServiceConfigCommand.class));
        o.verify(adapter).restartServiceRole(eq("app1"), any(ServiceRoleOperateCommand.class));
        org.mockito.Mockito.verifyNoMoreInteractions(adapter);
    }

    /**
     * decompressPackageName 缺失时 Worker 会把配置写到字面量 "null" 目录，不落到 otelcol 实际安装目录，
     * 生产环境曾因此实测复现。
     */
    @Test
    void builds_command_with_decompress_package_name_from_package_utils() {
        PackageUtils.putServicePackageName(OtelSchema.FRAMEWORK, "OTELCOLLECTOR", "otelcol-contrib_0.156.0");

        GenerateServiceConfigCommand cmd = service(null).buildConfigCommand(1, "app1", new HashMap<>());

        assertEquals("otelcol-contrib_0.156.0", cmd.getDecompressPackageName());
    }

    /** {@code control.sh} 只认 start/stop/status/restart，restartRunner 缺失会让 Worker 侧空指针。 */
    @Test
    void push_sets_restart_runner_so_worker_does_not_npe() {
        WorkerCallAdapter adapter = mock(WorkerCallAdapter.class);
        when(adapter.configureServiceRole(eq("app1"), any())).thenReturn(ok());
        when(adapter.restartServiceRole(eq("app1"), any())).thenReturn(ok());

        OtelCollectorConfigService svc = service(adapter);
        svc.pushNodeConfig(1, "app1", new HashMap<>());

        ArgumentCaptor<ServiceRoleOperateCommand> captor =
                ArgumentCaptor.forClass(ServiceRoleOperateCommand.class);
        verify(adapter).restartServiceRole(eq("app1"), captor.capture());
        assertThat(captor.getValue().getRestartRunner()).isNotNull();
        assertThat(captor.getValue().getRestartRunner().getProgram()).isEqualTo("control.sh");
        assertThat(captor.getValue().getRestartRunner().getArgs()).containsExactly("restart");
    }

    @Test
    void push_does_not_restart_when_configure_fails() {
        WorkerCallAdapter adapter = mock(WorkerCallAdapter.class);
        when(adapter.configureServiceRole(eq("app1"), any())).thenReturn(fail());

        OtelCollectorConfigService svc = service(adapter);
        ExecResult r = svc.pushNodeConfig(1, "app1", new HashMap<>());

        assertFalse(r.getExecResult());
        verify(adapter, never()).restartServiceRole(any(), any());
    }

    /**
     * 现场复现过：carbonReceiverPort 是 OTELCOLLECTOR 装好之后才加进 DDL 的，持久化配置里没有它，
     * otelcol.ftl 第 16 行渲染 ${carbonReceiverPort} 直接抛 "evaluated to null or missing"，
     * 整个配置下发失败 —— 现象是 otelcol.yaml 停留在旧版本、没有 carbon receiver 段，
     * Spark 任务流速指标静默收不到。
     */
    @Test
    void service_params_fall_back_to_ddl_for_params_added_after_install() {
        WorkerCallAdapter adapter = mock(WorkerCallAdapter.class);
        when(adapter.configureServiceRole(eq("app1"), any())).thenReturn(ok());
        when(adapter.restartServiceRole(eq("app1"), any())).thenReturn(ok());
        ServiceInstallService installService = mock(ServiceInstallService.class);
        when(installService.getServiceConfigOption(any(), any()))
                .thenReturn(List.of(config("otelSelfMetricsPort", "8888")));
        when(installService.getServiceConfigFromDdl(any(), any()))
                .thenReturn(new ArrayList<>(List.of(
                        config("otelSelfMetricsPort", "8888"),
                        config("carbonReceiverPort", "2003"))));
        OtelScrapeConfigBuilder builder = mock(OtelScrapeConfigBuilder.class);
        when(builder.build(any(), any())).thenReturn("");
        OtelCollectorConfigService svc = new OtelCollectorConfigService(adapter, installService, builder,
                instances,
                mock(ClusterServiceInstanceRoleGroupService.class),
                mock(ClusterServiceRoleGroupConfigService.class), null, roles, attempts);

        svc.pushNodeConfig(1, "app1", new HashMap<>());

        assertEquals("2003", pushedParam(adapter, "carbonReceiverPort"));
    }

    /**
     * 现场实际形态：DDL 刷新把 carbonReceiverPort 这个条目写进了持久化配置，但 value 是 null、
     * 只有 defaultValue。这时 addAll 按名字判断"已存在"不会补，取值处若只看 value 就整个跳过，
     * 参数凭空消失 —— 必须用 defaultValue 兜住。(ddh 沙箱 2026-09-20 实测形态)
     */
    @Test
    void service_params_fall_back_to_default_when_persisted_value_is_null() {
        WorkerCallAdapter adapter = mock(WorkerCallAdapter.class);
        when(adapter.configureServiceRole(eq("app1"), any())).thenReturn(ok());
        when(adapter.restartServiceRole(eq("app1"), any())).thenReturn(ok());
        ServiceInstallService installService = mock(ServiceInstallService.class);
        ServiceConfig valueless = new ServiceConfig();
        valueless.setName("carbonReceiverPort");
        valueless.setValue(null);
        valueless.setDefaultValue("2003");
        when(installService.getServiceConfigOption(any(), any())).thenReturn(List.of(valueless));
        when(installService.getServiceConfigFromDdl(any(), any()))
                .thenReturn(new ArrayList<>(List.of(config("carbonReceiverPort", "2003"))));
        OtelScrapeConfigBuilder builder = mock(OtelScrapeConfigBuilder.class);
        when(builder.build(any(), any())).thenReturn("");
        OtelCollectorConfigService svc = new OtelCollectorConfigService(adapter, installService, builder,
                instances,
                mock(ClusterServiceInstanceRoleGroupService.class),
                mock(ClusterServiceRoleGroupConfigService.class), null, roles, attempts);

        svc.pushNodeConfig(1, "app1", new HashMap<>());

        assertEquals("2003", pushedParam(adapter, "carbonReceiverPort"));
    }

    /** DDL 默认值只补缺口，不能把用户改过的端口盖回去。 */
    @Test
    void service_params_keep_persisted_value_over_ddl_default() {
        WorkerCallAdapter adapter = mock(WorkerCallAdapter.class);
        when(adapter.configureServiceRole(eq("app1"), any())).thenReturn(ok());
        when(adapter.restartServiceRole(eq("app1"), any())).thenReturn(ok());
        ServiceInstallService installService = mock(ServiceInstallService.class);
        when(installService.getServiceConfigOption(any(), any()))
                .thenReturn(List.of(config("carbonReceiverPort", "2999")));
        when(installService.getServiceConfigFromDdl(any(), any()))
                .thenReturn(new ArrayList<>(List.of(config("carbonReceiverPort", "2003"))));
        OtelScrapeConfigBuilder builder = mock(OtelScrapeConfigBuilder.class);
        when(builder.build(any(), any())).thenReturn("");
        OtelCollectorConfigService svc = new OtelCollectorConfigService(adapter, installService, builder,
                instances,
                mock(ClusterServiceInstanceRoleGroupService.class),
                mock(ClusterServiceRoleGroupConfigService.class), null, roles, attempts);

        svc.pushNodeConfig(1, "app1", new HashMap<>());

        assertEquals("2999", pushedParam(adapter, "carbonReceiverPort"));
    }

    private static ServiceConfig config(String name, String value) {
        ServiceConfig c = new ServiceConfig();
        c.setName(name);
        c.setValue(value);
        return c;
    }

    /** 取下发命令里 otelcol.yaml 这一份配置中指定参数的值。 */
    private static String pushedParam(WorkerCallAdapter adapter, String name) {
        ArgumentCaptor<GenerateServiceConfigCommand> captor =
                ArgumentCaptor.forClass(GenerateServiceConfigCommand.class);
        verify(adapter).configureServiceRole(eq("app1"), captor.capture());
        return captor.getValue().getCofigFileMap().entrySet().stream()
                .filter(e -> "otelcol.yaml".equals(e.getKey().getFilename()))
                .flatMap(e -> e.getValue().stream())
                .filter(c -> name.equals(c.getName()))
                .map(c -> String.valueOf(c.getValue()))
                .findFirst()
                .orElse(null);
    }

    private static ExecResult ok() {
        ExecResult e = new ExecResult();
        e.setExecResult(true);
        return e;
    }

    private static ExecResult fail() {
        ExecResult e = new ExecResult();
        e.setExecResult(false);
        return e;
    }

    private OtelCollectorConfigService service(WorkerCallAdapter adapter) {
        ServiceInstallService installService = mock(ServiceInstallService.class);
        when(installService.getServiceConfigOption(any(), any())).thenReturn(List.of());
        OtelScrapeConfigBuilder builder = mock(OtelScrapeConfigBuilder.class);
        when(builder.build(any(), any())).thenReturn("");
        return new OtelCollectorConfigService(adapter, installService, builder,
                instances,
                mock(ClusterServiceInstanceRoleGroupService.class),
                mock(ClusterServiceRoleGroupConfigService.class), null, roles, attempts);
    }

    /**
     * 这条推送路径绕开配置向导的保存动作，不补回写的话配置 Tab 和后续正常重启都会读到旧值，
     * 把这次切换悄悄覆盖回去(现场实测复现过)。
     */
    @Test
    void push_persists_pushed_params_into_role_group_config_after_successful_restart() {
        WorkerCallAdapter adapter = mock(WorkerCallAdapter.class);
        when(adapter.configureServiceRole(eq("app1"), any())).thenReturn(ok());
        when(adapter.restartServiceRole(eq("app1"), any())).thenReturn(ok());
        ServiceInstallService installService = mock(ServiceInstallService.class);
        when(installService.getServiceConfigOption(any(), any())).thenReturn(List.of());
        OtelScrapeConfigBuilder builder = mock(OtelScrapeConfigBuilder.class);
        when(builder.build(any(), any())).thenReturn("");
        ClusterServiceInstanceService serviceInstanceService = mock(ClusterServiceInstanceService.class);
        ClusterServiceInstanceRoleGroupService roleGroupService = mock(ClusterServiceInstanceRoleGroupService.class);
        ClusterServiceRoleGroupConfigService roleGroupConfigService = mock(ClusterServiceRoleGroupConfigService.class);
        ClusterServiceInstanceEntity instance = new ClusterServiceInstanceEntity();
        instance.setId(9);
        when(serviceInstanceService.getServiceInstanceByClusterIdAndServiceName(1, "OTELCOLLECTOR"))
                .thenReturn(instance);
        ClusterServiceInstanceRoleGroup roleGroup = new ClusterServiceInstanceRoleGroup();
        roleGroup.setId(3);
        when(roleGroupService.getDefaultRoleGroupByServiceInstanceId(9)).thenReturn(roleGroup);
        ClusterServiceRoleGroupConfig config = new ClusterServiceRoleGroupConfig();
        ServiceConfig existing = new ServiceConfig();
        existing.setName("exporterMode");
        existing.setValue("s3");
        config.setConfigJson(JacksonUtils.write(List.of(existing)));
        when(roleGroupConfigService.getConfigByRoleGroupId(3)).thenReturn(config);
        OtelCollectorConfigService svc = new OtelCollectorConfigService(adapter, installService, builder,
                serviceInstanceService, roleGroupService, roleGroupConfigService, null, roles, attempts);

        Map<String, String> params = new HashMap<>();
        params.put("exporterMode", "doris");
        svc.pushNodeConfig(1, "app1", params);

        ArgumentCaptor<ClusterServiceRoleGroupConfig> captor =
                ArgumentCaptor.forClass(ClusterServiceRoleGroupConfig.class);
        verify(roleGroupConfigService).updateById(captor.capture());
        List<ServiceConfig> saved = JacksonUtils.readList(captor.getValue().getConfigJson(), ServiceConfig.class);
        assertThat(saved).extracting(ServiceConfig::getName, ServiceConfig::getValue)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("exporterMode", "doris"));
    }

    @Test
    void push_does_not_persist_when_restart_fails() {
        WorkerCallAdapter adapter = mock(WorkerCallAdapter.class);
        when(adapter.configureServiceRole(eq("app1"), any())).thenReturn(ok());
        when(adapter.restartServiceRole(eq("app1"), any())).thenReturn(fail());
        ClusterServiceRoleGroupConfigService roleGroupConfigService = mock(ClusterServiceRoleGroupConfigService.class);
        ServiceInstallService installService = mock(ServiceInstallService.class);
        when(installService.getServiceConfigOption(any(), any())).thenReturn(List.of());
        OtelScrapeConfigBuilder builder = mock(OtelScrapeConfigBuilder.class);
        when(builder.build(any(), any())).thenReturn("");
        OtelCollectorConfigService svc = new OtelCollectorConfigService(adapter, installService, builder,
                instances,
                mock(ClusterServiceInstanceRoleGroupService.class),
                roleGroupConfigService, null, roles, attempts);

        Map<String, String> params = new HashMap<>();
        params.put("exporterMode", "doris");
        svc.pushNodeConfig(1, "app1", params);

        verify(roleGroupConfigService, never()).updateById(any());
    }
}
