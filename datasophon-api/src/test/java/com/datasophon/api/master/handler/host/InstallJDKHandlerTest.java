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

package com.datasophon.api.master.handler.host;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.datasophon.common.Constants;
import com.datasophon.common.enums.ArchType;
import com.datasophon.common.enums.InstallState;
import com.datasophon.common.model.HostInfo;
import com.datasophon.common.storage.PackageStorage;
import com.datasophon.common.storage.vo.DownloadResult;
import com.datasophon.common.utils.ExecResult;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.jcraft.jsch.Session;

class InstallJDKHandlerTest {

    private static final String INSTALL = "/data/install datasophon";
    private static final String ROOT = "'/data/install datasophon'";
    private static final String CHECK_8 = "test -x /usr/local/jdk8/bin/java";
    private static final String CHECK_17 = "test -x /usr/local/jdk17/bin/java";
    private static final String CHECK_21 = "test -x /usr/local/jdk21/bin/java";
    private static final String UPLOAD_17 = "upload " + Constants.JDK17_X86;
    private static final String EXTRACT_17 = "tar -zxf " + ROOT + "/" + Constants.JDK17_X86 + " -C " + ROOT;
    private static final String TARGET_17 = "test -x " + ROOT + "/jdk-17.0.19+10/bin/java";
    private static final String LINK_17 = "rm -rf /usr/local/jdk17 && ln -s " + ROOT + "/jdk-17.0.19+10 /usr/local/jdk17";
    private static final List<String> REINSTALL_17 = List.of(CHECK_8, CHECK_17, UPLOAD_17, EXTRACT_17, TARGET_17, LINK_17, CHECK_17, CHECK_21);

    @TempDir
    Path packages;
    private final HostInfo host = new HostInfo();
    private final PackageStorage storage = mock(PackageStorage.class);
    private final RecordingRemote remote = new RecordingRemote();
    private InstallJDKHandler handler;

    @BeforeEach
    void setup() {
        host.setHostname("node1");
        host.setInstallState(InstallState.RUNNING);
        handler = new InstallJDKHandler(packages, INSTALL, () -> storage, remote);
    }

    @Test
    void skipsAllThreeExecutableAliasesWithoutResolvingStorage() {
        var installed = new InstallJDKHandler(packages, INSTALL, () -> {
            throw new AssertionError("Storage must not be resolved for installed JDKs");
        }, remote);
        assertThat(installed.handle(null, host)).isTrue();
        assertThat(remote.calls).containsExactly(CHECK_8, CHECK_17, CHECK_21);
        assertThat(host.getProgress()).isEqualTo(60);
    }

    @ParameterizedTest
    @EnumSource(value = ArchType.class, names = {"X86_64", "AARCH64"})
    void downloadsAndInstallsEachMissingJdkInOrder(ArchType arch) throws IOException {
        remote.arch = arch;
        remote.missing.addAll(List.of(CHECK_8, CHECK_17, CHECK_21));
        List<String> names = arch == ArchType.X86_64
                ? List.of(Constants.X86JDK, Constants.JDK17_X86, Constants.JDK21_X86)
                : List.of(Constants.ARMJDK, Constants.JDK17_ARM, Constants.JDK21_ARM);
        Path cache = Files.createDirectory(packages.resolve("cache"));
        List<String> downloads = new ArrayList<>();
        when(storage.downloadPackageToLocal(anyString())).thenAnswer(call -> {
            String pkg = call.getArgument(0);
            downloads.add(pkg);
            return download(Files.writeString(cache.resolve(pkg), "archive"));
        });

        assertThat(handler.handle(null, host)).isTrue();
        assertThat(downloads).containsExactlyElementsOf(names);
        assertThat(remote.uploads).containsExactlyElementsOf(names.stream().map(cache::resolve).toList());
        List<String> expected = new ArrayList<>();
        List<String> aliases = List.of("/usr/local/jdk8", "/usr/local/jdk17", "/usr/local/jdk21");
        List<String> directories = List.of("jdk8u492-b09", "jdk-17.0.19+10", "jdk-21.0.11+10");
        for (int i = 0; i < names.size(); i++) {
            String alias = aliases.get(i);
            String target = ROOT + "/" + directories.get(i);
            expected.add("test -x " + alias + "/bin/java");
            expected.add("upload " + names.get(i));
            expected.add("tar -zxf " + ROOT + "/" + names.get(i) + " -C " + ROOT);
            expected.add("test -x " + target + "/bin/java");
            expected.add("rm -rf " + alias + " && ln -s " + target + " " + alias);
            expected.add("test -x " + alias + "/bin/java");
        }
        assertThat(remote.calls).containsExactlyElementsOf(expected);
    }

    @Test
    void danglingJdk17AliasIsReinstalledFromTheLocalArchive() throws IOException {
        remote.missing.add(CHECK_17);
        Path archive = Files.writeString(packages.resolve(Constants.JDK17_X86), "archive");

        assertThat(handler.handle(null, host)).isTrue();
        verifyNoInteractions(storage);
        assertThat(remote.uploads).containsExactly(archive);
        assertThat(remote.calls).containsExactlyElementsOf(REINSTALL_17);
    }

    @Test
    void zeroLengthLocalPackageIsReplacedBeforeUpload() throws IOException {
        remote.missing.add(CHECK_17);
        Path archive = Files.createFile(packages.resolve(Constants.JDK17_X86));
        when(storage.downloadPackageToLocal(Constants.JDK17_X86)).thenAnswer(call -> download(Files.writeString(archive, "archive")));

        assertThat(handler.handle(null, host)).isTrue();
        verify(storage).downloadPackageToLocal(Constants.JDK17_X86);
        assertThat(remote.calls).containsExactlyElementsOf(REINSTALL_17);
    }

    @ParameterizedTest
    @ValueSource(strings = {"exception", "null", "no-target", "blank", "absent", "empty", "directory", "wrong-name"})
    void rejectsFailedOrUnusableDownloadsBeforeUploading(String scenario) throws IOException {
        remote.missing.add(CHECK_17);
        Path file = packages.resolve(Constants.JDK17_X86);
        var task = when(storage.downloadPackageToLocal(Constants.JDK17_X86));
        switch (scenario) {
            case "exception" -> task.thenThrow(new IllegalStateException("sensitive details"));
            case "null" -> task.thenReturn(null);
            case "no-target" -> task.thenReturn(new DownloadResult());
            case "blank" -> task.thenReturn(download(Path.of(" ")));
            case "absent" -> task.thenReturn(download(file));
            case "empty" -> task.thenReturn(download(Files.createFile(file)));
            case "directory" -> task.thenReturn(download(Files.createDirectory(file)));
            case "wrong-name" -> task.thenReturn(download(Files.writeString(packages.resolve("other.tar.gz"), "archive")));
            default -> throw new AssertionError(scenario);
        }

        assertFailure("下载");
        verify(storage).downloadPackageToLocal(Constants.JDK17_X86);
        assertThat(host.getMessage()).contains(Constants.JDK17_X86);
        assertThat(remote.calls).containsExactly(CHECK_8, CHECK_17);
    }

    @Test
    void unavailableStorageProviderStopsTheChain() {
        remote.missing.add(CHECK_17);
        handler = new InstallJDKHandler(packages, INSTALL, () -> {
            throw new IllegalStateException("sensitive details");
        }, remote);
        assertFailure("下载");
        assertThat(remote.calls).containsExactly(CHECK_8, CHECK_17);
    }

    static Stream<Arguments> remoteFailures() {
        return Stream.of(arguments(UPLOAD_17, "上传"), arguments(EXTRACT_17, "解压"),
                arguments(TARGET_17, "缺少可执行文件"), arguments(LINK_17, "创建 JDK 软链"), arguments(CHECK_17, "校验 JDK 软链"));
    }

    @ParameterizedTest
    @MethodSource("remoteFailures")
    void stopsAtTheFirstFailedRemoteOperation(String failure, String message) throws IOException {
        remote.missing.add(CHECK_17);
        remote.failure = failure;
        Files.writeString(packages.resolve(Constants.JDK17_X86), "archive");

        assertFailure(message);
        verifyNoInteractions(storage);
        assertThat(remote.calls).containsExactlyElementsOf(REINSTALL_17.subList(0, REINSTALL_17.lastIndexOf(failure) + 1));
    }

    @Test
    void unsupportedArchitectureStopsBeforePackageLookup() {
        remote.arch = ArchType.OTHER;
        remote.missing.add(CHECK_8);
        assertFailure("架构");
        verifyNoInteractions(storage);
        assertThat(remote.calls).containsExactly(CHECK_8);
    }

    @Test
    void architectureProbeExceptionIsReportedWithoutExposingConnectionDetails() {
        var ssh = mock(InstallJDKHandler.Remote.class);
        when(ssh.getArch(null)).thenThrow(new IllegalStateException("sensitive details"));
        handler = new InstallJDKHandler(packages, INSTALL, () -> storage, ssh);

        assertFailure("获取主机架构");
        verify(ssh).getArch(null);
        verifyNoMoreInteractions(ssh);
        verifyNoInteractions(storage);
    }

    @Test
    void connectionFailureDuringAliasCheckIsNotTreatedAsAMissingJdk() {
        var ssh = mock(InstallJDKHandler.Remote.class);
        when(ssh.getArch(null)).thenReturn(ArchType.X86_64);
        when(ssh.execCmd(null, CHECK_8)).thenThrow(new IllegalStateException("sensitive details"));
        handler = new InstallJDKHandler(packages, INSTALL, () -> storage, ssh);

        assertFailure("检查 /usr/local/jdk8");
        verify(ssh).getArch(null);
        verify(ssh).execCmd(null, CHECK_8);
        verifyNoMoreInteractions(ssh);
        verifyNoInteractions(storage);
    }

    private void assertFailure(String message) {
        assertThat(handler.handle(null, host)).isFalse();
        assertThat(host.getMessage()).contains(message).doesNotContain("sensitive details");
        assertThat(host.getErrMsg()).isEqualTo(host.getMessage());
        assertThat(host.getInstallState()).isEqualTo(InstallState.FAILED);
        assertThat(host.getInstallStateCode()).isEqualTo(InstallState.FAILED.getValue());
    }

    private static DownloadResult download(Path path) {
        var result = new DownloadResult();
        result.setTarget(path.toString());
        return result;
    }

    private static final class RecordingRemote extends InstallJDKHandler.Remote {

        private ArchType arch = ArchType.X86_64;
        private final List<String> calls = new ArrayList<>();
        private final List<Path> uploads = new ArrayList<>();
        private final Set<String> missing = new HashSet<>();
        private String failure;

        @Override
        ArchType getArch(Session session) {
            return arch;
        }

        @Override
        ExecResult execCmd(Session session, String command) {
            calls.add(command);
            return missing.remove(command) || command.equals(failure) ? ExecResult.error("sensitive details") : ExecResult.success();
        }

        @Override
        boolean uploadFile(Session session, String directory, String file) {
            Path path = Path.of(file);
            assertThat(directory).isEqualTo(INSTALL);
            assertThat(path).isRegularFile().isNotEmptyFile();
            uploads.add(path);
            String upload = "upload " + path.getFileName();
            calls.add(upload);
            return !upload.equals(failure);
        }
    }
}
