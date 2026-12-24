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

package com.datasophon.worker.handler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mockStatic;

import com.datasophon.common.Constants;
import com.datasophon.common.command.ServiceRoleOperateCommand;
import com.datasophon.common.model.DsCommandIdentity;
import com.datasophon.common.model.ServiceRoleRunner;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.common.utils.PkgInstallPathUtils;
import com.datasophon.common.utils.ShellUtils;
import com.datasophon.worker.strategy.ServiceRoleStrategy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ServiceStopProofTest {

    static {
        System.setProperty("commonPropertiesLocation", ServiceStopProofTest.class.getResource("/common-test.properties").getPath());
    }

    @Test
    void downloadedStatusProgramsMatchTheReviewedVersions(@org.junit.jupiter.api.io.TempDir Path folder) throws Exception {
        Path meta = Path.of("../package/raw/meta/datacluster-physical");
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        int count = 0;
        try (var files = Files.walk(meta)) {
            for (var ddl : files.filter(path -> path.endsWith("service_ddl.json")).toList()) {
                var definition = mapper.readTree(ddl.toFile());
                String service = definition.path("name").asText();
                for (var role : definition.path("roles")) {
                    var status = role.path("statusRunner");
                    if (!status.hasNonNull("program")) {
                        continue;
                    }
                    String program = status.path("program").asText();
                    Path source = "YARN".equals(service) ? meta.resolve("HDFS/script/control_hadoop.sh") : null;
                    for (var hook : role.path("hooks")) {
                        var params = hook.path("params");
                        if ("download".equals(hook.path("action").asText()) && program.equals(params.path("to").asText())) {
                            source = ddl.getParent().resolve(params.path("from").asText());
                        }
                    }
                    if (source != null) {
                        Path home = Files.createDirectory(folder.resolve("role-" + count++));
                        Files.createDirectories(home.resolve(program).getParent());
                        Files.copy(source, home.resolve(program));
                        var runner = new ServiceRoleRunner();
                        runner.setProgram(program);
                        runner.setArgs(List.of(mapper.treeToValue(status.get("args"), String[].class)));
                        assertThat(StatusProgram.trusted(service, role.path("name").asText(), home, runner)).as(source.toString()).isTrue();
                    }
                }
            }
        }
        assertThat(count).isEqualTo(21);
    }

    @Test
    void executionKeepsExitCodesDistinctFromTimeoutAndStartFailure(@org.junit.jupiter.api.io.TempDir Path home) {
        var logger = org.slf4j.LoggerFactory.getLogger(getClass());
        for (int code : List.of(0, 1, 3, 4)) {
            var execution = ShellUtils.executeWithExitCode(home.toString(), List.of("sh", "-c", "exit " + code), 5, logger);
            assertThat(execution.exitCode()).isEqualTo(code);
            assertThat(execution.result().isSuccess()).isEqualTo(code == 0);
        }
        var timeout = ShellUtils.executeWithExitCode(home.toString(), List.of("sleep", "5"), 0, logger);
        assertThat(timeout.timedOut()).isTrue();
        assertThat(timeout.exitCode()).isNull();
        var error = ShellUtils.executeWithExitCode(home.toString(), List.of("./no-such-script"), 1, logger);
        assertThat(error.timedOut()).isFalse();
        assertThat(error.exitCode()).isNull();
        assertThat(error.result().isSuccess()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 3, 4})
    void onlyReviewedStatusExitThreeProvesStopBeforeAndAfterStop(int code) throws Exception {
        var cmd = new ServiceRoleOperateCommand();
        cmd.setServiceName("APISIX");
        cmd.setServiceRoleName("Apisix");
        cmd.setDsCommandIdentity(new DsCommandIdentity(1, 2, "upgrade", "cmd"));
        var runner = new ServiceRoleRunner();
        runner.setProgram("control.sh");
        runner.setArgs(List.of("status"));
        runner.setTimeout("1");
        var stop = new ServiceRoleRunner();
        stop.setProgram("control.sh");
        stop.setArgs(List.of("stop"));
        stop.setTimeout("1");
        var handler = new ServiceHandler("APISIX", "Apisix");
        var home = Files.createTempDirectory(Files.createDirectories(Path.of(Constants.INSTALL_PATH)), "verified-");
        cmd.setDecompressPackageName(home.getFileName().toString());
        var script = home.resolve("control.sh");
        Files.copy(Path.of("../package/raw/meta/datacluster-physical/APISIX/script/control.sh"), script);
        try (var shell = mockStatic(ShellUtils.class)) {
            var running = new ShellUtils.Execution(ExecResult.success(), 0, false);
            var checked = code == 0 ? running : new ShellUtils.Execution(ExecResult.error("failed"), code, false);
            shell.when(() -> ShellUtils.executeWithExitCode(any(), any(), anyLong(), any())).thenReturn(checked);
            var result = handler.status(runner, cmd);
            assertThat(result.isSuccess()).isEqualTo(code == 0);
            assertThat("STOP_VERIFIED".equals(result.getExecOut())).isEqualTo(code == 3);
            var initial = handler.stop(stop, runner, cmd, null);
            assertThat(initial.isSuccess()).isEqualTo(code == 3);
            assertThat("STOP_VERIFIED".equals(initial.getExecOut())).isEqualTo(code == 3);
            shell.when(() -> ShellUtils.executeWithExitCode(any(), any(), anyLong(), any())).thenReturn(running, running, checked);
            var after = handler.stop(stop, runner, cmd, null);
            assertThat(after.isSuccess()).isEqualTo(code == 3);
            assertThat("STOP_VERIFIED".equals(after.getExecOut())).isEqualTo(code == 3);
            assertThat(StatusProgram.trusted("APISIX", "Other", home, runner)).isFalse();
            runner.setArgs(List.of("stop"));
            assertThat(StatusProgram.trusted("APISIX", "Apisix", home, runner)).isFalse();
        } finally {
            Files.deleteIfExists(script);
            Files.delete(home);
        }
    }

    @Test
    void exhaustedRetryPreservesOnlyExplicitStopProof() {
        var role = new ServiceRoleOperateCommand();
        role.setTimes(1);
        ServiceRoleStrategy strategy = new ServiceRoleStrategy() {
            @Override
            public ExecResult statusOnce(ServiceRoleOperateCommand cmd) {
                return ExecResult.error("STOP_VERIFIED");
            }
        };
        ExecResult status = strategy.status(role);
        assertThat(status.isSuccess()).isFalse();
        assertThat(status.getExecOut()).isEqualTo("STOP_VERIFIED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"exit 3", "exit 1", "exit 4", "sleep 5", "missing"})
    void unknownStatusCannotAuthorizeUpgradeStop(String action) throws Exception {
        var cmd = new ServiceRoleOperateCommand();
        cmd.setServiceName("APISIX");
        cmd.setServiceRoleName("Apisix");
        cmd.setDsCommandIdentity(new DsCommandIdentity(1, 2, "upgrade", "cmd"));
        var runner = new ServiceRoleRunner();
        runner.setProgram("control.sh");
        runner.setArgs(List.of("status"));
        runner.setTimeout("1");
        var handler = new ServiceHandler("APISIX", "Apisix");
        var root = Files.createTempDirectory(Files.createDirectories(Path.of(Constants.INSTALL_PATH)), "stop-check-");
        var script = root.resolve("control.sh");
        cmd.setDecompressPackageName(root.getFileName().toString());
        try (var paths = mockStatic(PkgInstallPathUtils.class)) {
            paths.when(() -> PkgInstallPathUtils.getLinkDirName(cmd)).thenReturn(cmd.getDecompressPackageName());
            if (!action.equals("missing")) {
                Files.writeString(script, "#!/bin/sh\necho STOP_VERIFIED\n" + action + "\n");
            }
            var status = handler.status(runner, cmd);
            assertThat(status.isSuccess()).isFalse();
            assertThat(status.getExecOut()).isNotEqualTo("STOP_VERIFIED");
            assertThat(handler.stop(runner, runner, cmd, null).isSuccess()).isFalse();
            if (action.startsWith("exit")) {
                cmd.setDsCommandIdentity(null);
                ExecResult legacy = handler.stop(runner, runner, cmd, null);
                assertThat(legacy.isSuccess()).isTrue();
                assertThat(legacy.getExecOut()).isNotEqualTo("STOP_VERIFIED");
            }
        } finally {
            Files.deleteIfExists(script);
            Files.delete(root);
        }
    }
}
