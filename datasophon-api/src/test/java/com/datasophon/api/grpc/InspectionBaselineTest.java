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
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datasophon.api.master.service.ServiceRoleStatusCheckService;
import com.datasophon.api.master.transport.GrpcWorkerCallAdapter;
import com.datasophon.api.service.ClusterAlertHistoryService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.frame.ServiceDefinitionResolver;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.model.ServiceRoleRunner;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.common.utils.ProbeOutcome;
import com.datasophon.dao.entity.ClusterAlertHistory;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.enums.ServiceRoleState;
import com.datasophon.dao.mapper.ClusterServiceRoleInstanceMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.transaction.PlatformTransactionManager;

import com.fasterxml.jackson.databind.ObjectMapper;

class InspectionBaselineTest {

    private final WorkerRegistry registry = mock(WorkerRegistry.class);
    private final WorkerCommandClient client = new WorkerCommandClient(registry, new ObjectMapper(), mock(CommandDispatchStore.class));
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
        report.add("operation,mode,alive,ready,events,role_write,alert,probe,reason");
        inspect("00", "legacy", "request execute effect reply");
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
        inspect("09", "legacy", "request execute reply");
        Files.write(output.resolve("observations.csv"), report);
        Files.copy(directory.resolve("events"), output.resolve("events.csv"), StandardCopyOption.REPLACE_EXISTING);
    }

    private String events(String id) throws IOException {
        return String.join(" ", Files.readAllLines(directory.resolve("events")).stream()
                .filter(line -> line.startsWith(id + ",")).map(line -> line.split(",")[1]).toList());
    }

    private void inspect(String id, String mode, String expectedEvents) throws Exception {
        boolean stopped = mode.equals("stopped") || id.equals("09");
        boolean success = mode.equals("success");
        ClusterServiceRoleInstanceEntity entity = new ClusterServiceRoleInstanceEntity();
        entity.setId(1);
        entity.setServiceId(1);
        entity.setClusterId(1);
        entity.setServiceName("PROBE");
        entity.setServiceRoleName("Echo");
        entity.setHostname(mode.equals("unsent") ? "unregistered" : "local");
        entity.setServiceRoleState(success || id.equals("00") ? ServiceRoleState.STOP : ServiceRoleState.RUNNING);
        ServiceRoleRunner runner = new ServiceRoleRunner();
        runner.setProgram("status");
        runner.setArgs(List.of(id, mode));
        ServiceRoleInfo definition = new ServiceRoleInfo();
        definition.setParentName("PROBE");
        definition.setStatusRunner(runner);
        ClusterServiceInstanceService services = mock(ClusterServiceInstanceService.class);
        ClusterServiceInstanceEntity instance = new ClusterServiceInstanceEntity();
        instance.setId(1);
        when(services.updateById(any())).thenReturn(true);
        ServiceUpgradeAttemptStore attempts = mock(ServiceUpgradeAttemptStore.class);
        when(attempts.lockServiceInstance(1)).thenReturn(instance);
        ServiceDefinitionResolver resolver = mock(ServiceDefinitionResolver.class);
        when(resolver.resolveRoleInfoForInstance(instance, entity.getServiceRoleName())).thenReturn(definition);
        ClusterServiceRoleInstanceMapper roles = mock(ClusterServiceRoleInstanceMapper.class);
        ClusterAlertHistoryService alerts = mock(ClusterAlertHistoryService.class);
        List<String> writes = new ArrayList<>();
        List<String> alarms = new ArrayList<>();
        when(roles.reserveProbe(entity)).thenReturn(1);
        when(roles.probeSequence(1)).thenReturn(1L);
        when(roles.selectById(1)).thenReturn(entity);
        when(roles.recordObservation(any())).thenAnswer(call -> {
            ClusterServiceRoleInstanceEntity update = call.getArgument(0);
            if (update.getServiceRoleStateCode() != null) {
                writes.add(update.getServiceRoleState().name());
            }
            return 1;
        });
        when(alerts.save(any(ClusterAlertHistory.class))).thenAnswer(call -> {
            alarms.add(call.<ClusterAlertHistory>getArgument(0).getAlertTargetName());
            return true;
        });

        ServiceRoleStatusCheckService inspection = new ServiceRoleStatusCheckService(
                resolver, services, attempts, new GrpcWorkerCallAdapter(client), roles, alerts, mock(PlatformTransactionManager.class));
        assertThat(inspection.checkStatusRunner(entity)).isOne();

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
        // 无契约但明确退出时按退出码判断。旧回包缺结构化字段，即使独立进程确已退出也不能据此写停机。
        if (success) {
            assertThat(writes).containsExactly("RUNNING");
            assertThat(alarms).isEmpty();
        } else if (mode.equals("stopped") || mode.equals("failure")) {
            assertThat(writes).containsExactly("STOP");
            assertThat(alarms).containsExactly("Echo Survive");
        } else {
            assertThat(writes).isEmpty();
            verify(alerts, never()).updateById(any());
            assertThat(entity.getLastProbeStatus()).isEqualTo(ProbeOutcome.UNKNOWN);
            assertThat(entity.getLastReliableTime()).isNull();
            assertThat(entity.getLastProbeReason()).isEqualTo(switch (mode) {
                case "unsent" -> "WORKER_NOT_REGISTERED";
                case "timeout" -> "TRANSPORT_DEADLINE_EXCEEDED";
                case "lost" -> "TRANSPORT_UNAVAILABLE";
                default -> "MISSING_CONTRACT_FIELDS";
            });
            assertThat(alarms).isEmpty();
            assertThat(entity.getServiceRoleState()).isEqualTo(id.equals("00") ? ServiceRoleState.STOP : ServiceRoleState.RUNNING);
        }
        report.add(String.join(",", id, mode, String.valueOf(role.isAlive()), String.valueOf(ready), events(id),
                String.join("|", writes), String.join("|", alarms), entity.getLastProbeStatus().name(), entity.getLastProbeReason()));
    }
}
