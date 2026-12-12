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

package com.datasophon.api.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datasophon.api.load.Application;
import com.datasophon.api.load.ServiceRoleMap;
import com.datasophon.api.service.ClusterAlertHistoryService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.utils.CheckUtils;
import com.datasophon.api.utils.ServiceConfigUtils;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.model.ServiceRoleRunner;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.dao.entity.ClusterAlertHistory;
import com.datasophon.dao.entity.ClusterInfoEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.enums.ServiceRoleState;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.util.ClassUtils;

import com.fasterxml.jackson.databind.ObjectMapper;

class InspectionBaselineTest {

    private final WorkerRegistry registry = mock(WorkerRegistry.class);
    private final WorkerCommandClient client = new WorkerCommandClient(registry, new ObjectMapper());
    private final Path output = Path.of("target", "inspection-baseline");
    private final List<String> report = new ArrayList<>();

    @TempDir
    Path directory;
    private Process role;
    private Process worker;

    private static Process start(String... args) throws IOException {
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx128m", "-cp", System.getProperty("java.class.path"), InspectionWorker.class.getName()));
        command.addAll(List.of(args));
        return new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
    }

    @AfterEach
    void cleanup() throws Exception {
        try {
            client.destroy();
        } finally {
            try {
                stop(worker);
            } finally {
                stop(role);
            }
        }
    }

    private static void stop(Process process) throws Exception {
        if (process != null && process.isAlive()) {
            process.getOutputStream().close();
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                assertThat(process.destroyForcibly().waitFor(5, TimeUnit.SECONDS)).isTrue();
            }
        }
    }

    @Test
    @Timeout(90)
    void compareIndependentProcessEvidenceWithInspection() throws Exception {
        Files.createDirectories(output);
        role = start("role");
        worker = start(directory.toString(), String.valueOf(role.pid()));
        Path portFile = directory.resolve("port");
        await().atMost(15, TimeUnit.SECONDS).until(() -> Files.exists(portFile) || !worker.isAlive());
        assertThat(worker.isAlive()).as("Worker startup").isTrue();
        int port = Integer.parseInt(Files.readString(portFile));
        when(registry.getEndpoint("local")).thenReturn(Optional.of(new WorkerEndpoint("local", "127.0.0.1", port, "test", 1)));
        report.add("operation,mode,alive,ready,events,role_write,alert");
        inspect("01", "success", "request execute effect reply");
        inspect("02", "unsent", "");
        inspect("03", "timeout", "request");
        inspect("04", "failure", "request execute reply");
        inspect("05", "lost", "request execute effect");
        // 显式重放一次，区分自动重试和主动重复提交。
        ExecResult replay = client.executeCmd("local", List.of("probe/status", "05", "success"), 30);
        assertThat(replay.getExecResult()).isTrue();
        assertThat(replay.getExecOut()).isEqualTo("05");
        assertThat(events("05")).isEqualTo("request execute effect request execute effect reply");
        inspect("06", "success", "request execute effect reply");
        InspectionLoad.measure(client, output);
        inspect("07", "success", "request execute effect reply");
        role.getOutputStream().close();
        assertThat(role.waitFor(5, TimeUnit.SECONDS)).isTrue();
        inspect("08", "stopped", "request execute reply");
        Files.write(output.resolve("observations.csv"), report);
        Files.copy(directory.resolve("events"), output.resolve("events.csv"), StandardCopyOption.REPLACE_EXISTING);
    }

    private String events(String id) throws IOException {
        return String.join(" ", Files.readAllLines(directory.resolve("events")).stream()
                .filter(line -> line.startsWith(id + ",")).map(line -> line.split(",")[1]).toList());
    }

    private void inspect(String id, String mode, String expectedEvents) throws Exception {
        boolean stopped = mode.equals("stopped");
        boolean success = mode.equals("success");
        ClusterServiceRoleInstanceEntity entity = new ClusterServiceRoleInstanceEntity();
        entity.setId(1);
        entity.setServiceId(1);
        entity.setClusterId(1);
        entity.setServiceName("PROBE");
        entity.setServiceRoleName("Echo");
        entity.setHostname(mode.equals("unsent") ? "unregistered" : "local");
        entity.setServiceRoleState(success ? ServiceRoleState.STOP : ServiceRoleState.RUNNING);
        ServiceRoleRunner runner = new ServiceRoleRunner();
        runner.setProgram("status");
        runner.setArgs(List.of(id, mode));
        ServiceRoleInfo definition = new ServiceRoleInfo();
        definition.setParentName("PROBE");
        definition.setStatusRunner(runner);
        ClusterServiceInstanceService services = mock(ClusterServiceInstanceService.class);
        when(services.getById(1)).thenReturn(new ClusterServiceInstanceEntity());
        ClusterServiceRoleInstanceService roles = mock(ClusterServiceRoleInstanceService.class);
        ClusterAlertHistoryService alerts = mock(ClusterAlertHistoryService.class);
        List<String> writes = new ArrayList<>();
        List<String> alarms = new ArrayList<>();
        when(roles.updateById(any(ClusterServiceRoleInstanceEntity.class))).thenAnswer(call -> {
            writes.add(call.<ClusterServiceRoleInstanceEntity>getArgument(0).getServiceRoleState().name());
            return true;
        });
        when(alerts.save(any(ClusterAlertHistory.class))).thenAnswer(call -> {
            alarms.add(call.<ClusterAlertHistory>getArgument(0).getAlertTargetName());
            return true;
        });
        runInspection(entity, definition, services, roles, alerts);

        assertThat(role.isAlive()).isEqualTo(!stopped);
        boolean ready = false;
        if (role.isAlive()) {
            role.getOutputStream().write(42);
            role.getOutputStream().flush();
            await().atMost(5, TimeUnit.SECONDS).until(() -> role.getInputStream().available() > 0);
            ready = role.getInputStream().read() == 42;
        }
        assertThat(ready).isEqualTo(!stopped);
        assertThat(events(id)).isEqualTo(expectedEvents);
        if (mode.equals("unsent")) {
            verify(registry).getEndpoint("unregistered");
        }
        // 只断言有确定证据的状态转换。通信失败时的旧错误写入只记录，不固化为期望。
        if (success) {
            assertThat(writes).containsExactly("RUNNING");
            assertThat(alarms).isEmpty();
        } else if (stopped) {
            assertThat(writes).containsExactly("STOP");
            assertThat(alarms).containsExactly("Echo Survive");
        }
        report.add(String.join(",", id, mode, String.valueOf(role.isAlive()), String.valueOf(ready), events(id),
                String.join("|", writes), String.join("|", alarms)));
    }

    // #54 删除旧静态方法并增加独立服务。只在测试中按当前类路径选择实际入口。
    private void runInspection(ClusterServiceRoleInstanceEntity entity, ServiceRoleInfo definition,
                               ClusterServiceInstanceService services, ClusterServiceRoleInstanceService roles,
                               ClusterAlertHistoryService alerts) throws Exception {
        String service = "com.datasophon.api.master.service.ServiceRoleStatusCheckService";
        if (ClassUtils.isPresent(service, getClass().getClassLoader())) {
            Class<?> resolver = Class.forName("com.datasophon.api.service.frame.ServiceDefinitionResolver");
            Class<?> store = Class.forName("com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore");
            Object definitions = mock(resolver, call -> {
                if (call.getMethod().getName().equals("resolveRoleInfoForInstance")) {
                    return definition;
                }
                throw new AssertionError(call.getMethod());
            });
            Object inspector = Class.forName(service).getConstructor(resolver, ClusterServiceInstanceService.class,
                    store, WorkerCommandClient.class, ClusterServiceRoleInstanceService.class, ClusterAlertHistoryService.class)
                    .newInstance(definitions, services, mock(store), client, roles, alerts);
            ReflectionTestUtils.invokeMethod(inspector, "checkStatusRunner", entity);
            return;
        }
        try (
                var application = mockStatic(Application.class);
                var config = mockStatic(ServiceConfigUtils.class);
                var definitions = mockStatic(ServiceRoleMap.class)) {
            ClusterInfoEntity cluster = new ClusterInfoEntity();
            cluster.setClusterFrame("test");
            config.when(() -> ServiceConfigUtils.getClusterInfo(1)).thenReturn(cluster);
            definitions.when(() -> ServiceRoleMap.get("test_PROBE_Echo")).thenReturn(definition);
            application.when(() -> Application.getBean(WorkerCommandClient.class)).thenReturn(client);
            application.when(() -> Application.getBean(ClusterServiceInstanceService.class)).thenReturn(services);
            application.when(() -> Application.getBean(ClusterServiceRoleInstanceService.class)).thenReturn(roles);
            application.when(() -> Application.getBean(ClusterAlertHistoryService.class)).thenReturn(alerts);
            ReflectionTestUtils.invokeMethod(CheckUtils.class, "handlerServiceRoleStatusRunnerCheck", entity, Map.of());
        }
    }
}
