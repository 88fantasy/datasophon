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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.datasophon.common.Constants;
import com.datasophon.common.command.InstallServiceRoleCommand;
import com.datasophon.common.storage.PackageStorage;
import com.datasophon.common.storage.StorageUtils;
import com.datasophon.common.storage.vo.DownloadResult;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.worker.strategy.ServiceNodeDeployment;

import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;

class InstallServiceHandlerSha256Test {

    private static final byte[] PACKAGE_BYTES = "verified-dolphinscheduler-package".getBytes(StandardCharsets.UTF_8);

    static {
        URL url = InstallServiceHandlerSha256Test.class.getClassLoader().getResource("common-test.properties");
        if (url != null) {
            System.setProperty("commonPropertiesLocation", url.getPath());
        }
    }

    @TempDir
    Path tempDir;

    @Test
    void onlyDefaultInstallerPureJavaFailureIsConfirmed() throws Exception {
        var command = command("0".repeat(64));
        var handler = new InstallServiceHandler();
        handler.init(command);
        var storage = storageReturning(packageFile());
        try (var storages = mockStatic(StorageUtils.class)) {
            storages.when(StorageUtils::getPackageStorage).thenReturn(storage);
            var outcome = handler.installWithOutcome(command);
            assertThat(outcome.result().isSuccess()).isFalse();
            assertThat(outcome.result().getExecOut()).contains("SHA-256");
            assertThat(outcome.exitConfirmed()).isTrue();
            var specialized = new RecordingInstallHandler(new AtomicBoolean());
            specialized.init(command);
            assertThat(specialized.installWithOutcome(command).exitConfirmed()).isFalse();
        }
    }

    @Test
    void rejectsPackageShaMismatchBeforeDecompression() throws Exception {
        Path packageFile = packageFile();
        PackageStorage storage = storageReturning(packageFile);
        AtomicBoolean decompressed = new AtomicBoolean();
        RecordingInstallHandler handler = new RecordingInstallHandler(decompressed);
        InstallServiceRoleCommand command = command("0".repeat(64));
        handler.init(command);

        ExecResult result = install(handler, command, storage);

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getExecOut()).contains("SHA-256");
        assertThat(decompressed).isFalse();
        verify(storage).downloadPackageToLocal("dolphinscheduler-3.4.3.tar.gz");
    }

    @Test
    void acceptsPinnedPackageShaBeforeDecompression() throws Exception {
        Path packageFile = packageFile();
        PackageStorage storage = storageReturning(packageFile);
        AtomicBoolean decompressed = new AtomicBoolean();
        RecordingInstallHandler handler = new RecordingInstallHandler(decompressed);
        InstallServiceRoleCommand command = command(sha256(PACKAGE_BYTES));
        handler.init(command);

        ExecResult result = install(handler, command, storage);

        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getExecOut()).contains("解压安装包");
        assertThat(decompressed).isTrue();
    }

    @Test
    void rejectsOrdinaryInstallIntoReservedDirectoryBeforeDownload() throws Exception {
        Path installRoot = Files.createDirectories(Path.of(Constants.INSTALL_PATH));
        Path target = Files.createTempDirectory(installRoot, "reserved-install-");
        Path marker = target.resolve(ServiceNodeDeployment.OWNER_MARKER);
        try {
            Files.writeString(marker, "state=RESERVED\n");
            InstallServiceRoleCommand command = command(null);
            command.setNormalPkgDir(target.getFileName().toString());
            command.setDecompressPackageName(command.getNormalPkgDir());
            PackageStorage storage = storageReturning(packageFile());
            AtomicBoolean decompressed = new AtomicBoolean();
            RecordingInstallHandler handler = new RecordingInstallHandler(decompressed);
            handler.init(command);

            ExecResult result = install(handler, command, storage);

            assertThat(result.isSuccess()).isFalse();
            assertThat(result.getExecOut()).contains("缺少 upgradeId");
            assertThat(decompressed).isFalse();
            verifyNoInteractions(storage);
            assertThat(Files.readString(marker)).isEqualTo("state=RESERVED\n");
        } finally {
            Files.deleteIfExists(marker);
            Files.deleteIfExists(target);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"zip", "tar.gz", "tgz"})
    void refusesArchiveOwnerMarkerBeforeMergingAnyFiles(String suffix) throws Exception {
        Path archive = tempDir.resolve("service." + suffix);
        String reserved = ServiceNodeDeployment.OWNER_MARKER;
        if ("zip".equals(suffix)) {
            try (var zip = new ZipOutputStream(Files.newOutputStream(archive))) {
                for (String name : new String[]{"payload", reserved}) {
                    zip.putNextEntry(new ZipEntry(name));
                    zip.write(PACKAGE_BYTES);
                    zip.closeEntry();
                }
            }
        } else {
            Path root = Files.createDirectory(tempDir.resolve("service"));
            Files.write(root.resolve("payload"), PACKAGE_BYTES);
            if ("tgz".equals(suffix)) {
                Files.createSymbolicLink(root.resolve(reserved), Path.of("missing"));
            } else {
                Files.write(root.resolve(reserved), PACKAGE_BYTES);
            }
            assertThat(new ProcessBuilder("tar", "-czf", archive.toString(), "-C", tempDir.toString(), "service").start().waitFor()).isZero();
        }

        Path target = Files.createTempDirectory(Files.createDirectories(Path.of(Constants.INSTALL_PATH)), "reserved-archive-");
        Path marker = target.resolve(reserved);
        String digest = sha256(Files.readAllBytes(archive));
        String id = target.getFileName().toString();
        String original = "upgradeId=" + id + "\ntargetPackageSha256=" + digest + "\nstate=RESERVED\n";
        var cmd = command(digest);
        cmd.setPackageName(archive.getFileName().toString());
        cmd.setCreateDecompressDir("zip".equals(suffix));
        cmd.setNormalPkgDir(id);
        cmd.setDecompressPackageName(id);
        cmd.setUpgradeId(id);
        var handler = new InstallServiceHandler();
        handler.init(cmd);
        try (var storages = mockStatic(StorageUtils.class)) {
            Files.writeString(marker, original);
            var storage = storageReturning(archive);
            storages.when(StorageUtils::getPackageStorage).thenReturn(storage);
            var outcome = handler.installWithOutcome(cmd);
            assertThat(outcome.result().isSuccess()).isFalse();
            assertThat(outcome.result().getExecOut()).contains(reserved);
            assertThat(outcome.exitConfirmed()).isTrue();
            assertThat(Files.readString(marker)).isEqualTo(original);
            assertThat(target.resolve("payload")).doesNotExist();
            assertThat(handler.getMetaFile(cmd)).doesNotExist();
        } finally {
            Files.deleteIfExists(handler.getMetaFile(cmd).toPath());
            Files.deleteIfExists(target.resolve("payload"));
            Files.deleteIfExists(marker);
            Files.deleteIfExists(target);
        }
    }

    @Test
    void rejectsNonDsOrdinaryInstallIntoReservedDirectoryBeforeDownload() throws Exception {
        Path installRoot = Files.createDirectories(Path.of(Constants.INSTALL_PATH));
        Path target = Files.createTempDirectory(installRoot, "reserved-spark-install-");
        Path marker = target.resolve(ServiceNodeDeployment.OWNER_MARKER);
        try {
            Files.writeString(marker, "serviceName=SPARK\nstate=RESERVED\n");
            InstallServiceRoleCommand command = command(null);
            command.setServiceName("SPARK");
            command.setServiceRoleName("SparkThriftServer");
            command.setNormalPkgDir(target.getFileName().toString());
            command.setDecompressPackageName(command.getNormalPkgDir());
            PackageStorage storage = storageReturning(packageFile());
            AtomicBoolean decompressed = new AtomicBoolean();
            RecordingInstallHandler handler = new RecordingInstallHandler(decompressed);
            handler.init(command);

            ExecResult result = install(handler, command, storage);

            assertThat(result.isSuccess()).isFalse();
            assertThat(result.getExecOut()).contains("缺少 upgradeId");
            assertThat(decompressed).isFalse();
            verifyNoInteractions(storage);
            assertThat(Files.readString(marker)).contains("state=RESERVED");
        } finally {
            Files.deleteIfExists(marker);
            Files.deleteIfExists(target);
        }
    }

    private ExecResult install(InstallServiceHandler handler, InstallServiceRoleCommand command, PackageStorage storage) {
        try (MockedStatic<StorageUtils> storageUtils = mockStatic(StorageUtils.class)) {
            storageUtils.when(StorageUtils::getPackageStorage).thenReturn(storage);
            return handler.install(command);
        }
    }

    private PackageStorage storageReturning(Path packageFile) {
        DownloadResult download = new DownloadResult();
        download.setTarget(packageFile.toString());
        download.setChange(true);
        download.setMd5("ignored-by-sha-test");
        PackageStorage storage = mock(PackageStorage.class);
        when(storage.downloadPackageToLocal(packageFile.getFileName().toString())).thenReturn(download);
        return storage;
    }

    private Path packageFile() throws Exception {
        Path packageFile = tempDir.resolve("dolphinscheduler-3.4.3.tar.gz");
        Files.write(packageFile, PACKAGE_BYTES);
        return packageFile;
    }

    private InstallServiceRoleCommand command(String expectedSha256) {
        InstallServiceRoleCommand command = new InstallServiceRoleCommand();
        command.setServiceName("DS");
        command.setServiceRoleName("ApiServer");
        command.setPackageName("dolphinscheduler-3.4.3.tar.gz");
        command.setDecompressPackageName("apache-dolphinscheduler-3.4.3-bin");
        command.setNormalPkgDir("apache-dolphinscheduler-3.4.3-bin");
        command.setExpectedPackageSha256(expectedSha256);
        return command;
    }

    private String sha256(byte[] content) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
    }

    private static final class RecordingInstallHandler extends InstallServiceHandler {

        private final AtomicBoolean decompressed;

        private RecordingInstallHandler(AtomicBoolean decompressed) {
            this.decompressed = decompressed;
        }

        @Override
        protected boolean needDecompressPkg(InstallServiceRoleCommand command, DownloadResult downloadResult) {
            return true;
        }

        @Override
        protected boolean decompressPkg(InstallServiceRoleCommand command, DownloadResult downloadResult) {
            decompressed.set(true);
            return false;
        }
    }
}
