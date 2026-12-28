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

import com.datasophon.common.Constants;
import com.datasophon.common.command.InstallServiceRoleCommand;
import com.datasophon.common.storage.StorageUtils;
import com.datasophon.common.storage.vo.DownloadResult;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.common.utils.JacksonUtils;
import com.datasophon.common.utils.Md5Utils;
import com.datasophon.common.utils.PkgInstallPathUtils;
import com.datasophon.common.utils.Sha256Utils;
import com.datasophon.common.utils.ZipUtils;
import com.datasophon.worker.strategy.ServiceNodeDeployment;
import com.datasophon.worker.utils.ActionOutcome;
import com.datasophon.worker.utils.TaskConstants;

import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.hutool.core.io.FileUtil;
import cn.hutool.core.util.BooleanUtil;
import cn.hutool.core.util.StrUtil;
import lombok.Data;

@Data
public class InstallServiceHandler {

    protected String frameCode;

    protected String serviceName;

    protected String serviceRoleName;

    private Logger logger;
    private String measuredPackageSha256;
    private String packagedBinarySha256;

    private static String binaryDigest(Path archive) throws IOException {
        String digest = null;
        try (var tar = new TarArchiveInputStream(new GzipCompressorInputStream(Files.newInputStream(archive)))) {
            for (var entry = tar.getNextTarEntry(); entry != null; entry = tar.getNextTarEntry()) {
                if ("otelcol-contrib".equals(entry.getName()) || "./otelcol-contrib".equals(entry.getName())) {
                    if (!entry.isFile() || entry.isLink() || entry.isSymbolicLink() || entry.getSize() <= 0 || digest != null) {
                        throw new IOException("Invalid collector archive entry");
                    }
                    digest = Sha256Utils.sha256Hex(tar);
                }
            }
        }
        if (digest == null) {
            throw new IOException("Missing collector binary");
        }
        return digest;
    }

    public void init(InstallServiceRoleCommand command) {
        this.frameCode = command.getFrameCode();
        this.serviceName = command.getServiceName();
        this.serviceRoleName = command.getServiceRoleName();
        logger = LoggerFactory.getLogger(TaskConstants.createLoggerName(serviceName, serviceRoleName, InstallServiceHandler.class));
    }

    public boolean match(InstallServiceRoleCommand command) {
        return true;
    }

    public int getOrder() {
        return Integer.MAX_VALUE;
    }

    public ExecResult install(InstallServiceRoleCommand command) {
        return installDefault(command).result();
    }

    public ActionOutcome installWithOutcome(InstallServiceRoleCommand command) {
        // Specialized installers may execute arbitrary actions outside this method's subprocess boundaries.
        return getClass() == InstallServiceHandler.class ? installDefault(command) : ActionOutcome.uncertain(install(command));
    }

    private ActionOutcome installDefault(InstallServiceRoleCommand command) {
        boolean exitConfirmed = true;
        ExecResult execResult = new ExecResult();
        Path hashDirectory = null;
        try {
            String linkName = getLinkName(command);
            if (command.getNormalPkgDir().equals(linkName)) {
                throw new IllegalStateException(String.format("软件%s安装目录和软链目录名字一致，无法解压", command.getServiceName()));
            }
            String upgradeId = command.getUpgradeId();
            String expectedSha256 = command.getExpectedPackageSha256();
            validatePinnedInstall(command, upgradeId, expectedSha256);

            logger.info("开始下载安装包{}....", command.getPackageName());
            DownloadResult downloadResult = StorageUtils.getPackageStorage().downloadPackageToLocal(command.getPackageName());
            if (downloadResult.isChange()) {
                logger.info("下载安装包{}完毕....", command.getPackageName());
            } else {
                logger.info("安装包{}没有变更，无需下载", command.getPackageName());
            }

            if (expectedSha256 != null && !expectedSha256.isBlank()) {
                Path sourcePackage = Paths.get(downloadResult.getTarget());
                hashDirectory = Files.createTempDirectory(sourcePackage.getParent(), ".pkg-hash-");
                Path isolated = isolatePackage(sourcePackage, hashDirectory);
                String actualSha256 = sha256(isolated.toString());
                measuredPackageSha256 = actualSha256;
                if (!Sha256Utils.constantTimeEquals(expectedSha256, actualSha256)) {
                    throw new IllegalStateException("安装包 SHA-256 与升级尝试固定摘要不匹配");
                }
                if (command.getInstallTarget() != null) {
                    packagedBinarySha256 = binaryDigest(isolated);
                }
                downloadResult.setTarget(isolated.toString());
            }
            if (upgradeId != null && !upgradeId.isBlank()) {
                Path installDir = Paths.get(Constants.INSTALL_PATH, command.getNormalPkgDir());
                if (!ServiceNodeDeployment.isOwnedTarget(installDir, upgradeId, expectedSha256)) {
                    throw new IllegalStateException("安装目标不属于当前升级尝试");
                }
            }

            boolean goon = true;
            boolean unpackPkg = needDecompressPkg(command, downloadResult);
            if (unpackPkg) {
                logger.info("开始解压安装包{}->{}", command.getPackageName(), command.getNormalPkgDir());
                exitConfirmed = "zip".equals(FileUtil.getSuffix(command.getPackageName()));
                try {
                    goon = decompressPkg(command, downloadResult);
                } catch (ReservedMarkerException e) {
                    // 解压已结束，包内容校验失败，未向安装目录写入任何文件。
                    return ActionOutcome.confirmedExit(ExecResult.error(e.getMessage()));
                }
                if (goon) {
                    exitConfirmed = true;
                }
                if (!goon) {
                    logger.error("解压安装包{}失败，请查看解压命令的输出提示信息", command.getPackageName());
                    execResult.setExecOut(String.format("解压安装包%s失败，请查看日志", command.getPackageName()));
                }
            } else {
                logger.info("安装包{}没有变更，无需解压", command.getPackageName());
            }
            if (goon) {
                String normalPkgDir = PkgInstallPathUtils.getInstallHomeName(command);
                String installHome = Constants.INSTALL_PATH + Constants.SLASH + normalPkgDir;
                if (command.getRunAs() != null && command.getRunAs().hasOwner()) {
                    exitConfirmed = false;
                    ExecResult chownResult = runCommand(List.of("chown", "-R", command.getRunAs().getOwner(), installHome));
                    if (chownResult.isSuccess()) {
                        exitConfirmed = true;
                        logger.info("chown {} success", normalPkgDir);
                    } else {
                        logger.warn("chown {} fail", normalPkgDir);
                        execResult = chownResult;
                        goon = false;
                    }
                }
                if (goon) {
                    exitConfirmed = false;
                    ExecResult chmodResult = runCommand(List.of("chmod", "-R", "775", installHome));
                    logger.info("chmod {} {}", normalPkgDir, chmodResult.getExecResult() ? "success" : "fail");
                    execResult = chmodResult;
                    exitConfirmed = chmodResult.isSuccess();
                }
            }
        } catch (Exception e) {
            logger.error("安装服务{} {}失败,  {}", command.getServiceName(), command.getServiceRoleName(), e.getMessage(), e);
            execResult.setExecOut(e.getMessage());
        } finally {
            if (hashDirectory != null) {
                deleteTree(hashDirectory);
            }
        }
        return new ActionOutcome(execResult, exitConfirmed);
    }

    private static Path isolatePackage(Path source, Path directory) throws IOException {
        Path isolated = directory.resolve(source.getFileName()).normalize();
        if (!isolated.startsWith(directory)) {
            throw new IOException("安装包隔离路径越界");
        }
        try {
            Files.createLink(isolated, source);
        } catch (UnsupportedOperationException | IOException e) {
            Files.copy(source, isolated);
        }
        return isolated;
    }

    private static void deleteTree(Path root) {
        if (root == null || !Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try {
            if (Files.isSymbolicLink(root)) {
                Files.deleteIfExists(root);
                return;
            }
            try (var children = Files.walk(root)) {
                children.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                });
            }
        } catch (Exception ignored) {
            // 隔离副本清理失败不掩盖安装结果。
        }
    }

    private static final long COMMAND_TIMEOUT_SECONDS = 120L;
    private static final int MAX_COMMAND_OUTPUT_BYTES = 64 * 1024;

    protected ExecResult runCommand(List<String> command) {
        return runCommand(command, COMMAND_TIMEOUT_SECONDS);
    }

    protected ExecResult runCommand(List<String> command, long timeoutSeconds) {
        ExecResult result = new ExecResult();
        Process process = null;
        Thread drainer = null;
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try {
            process = new ProcessBuilder(command).redirectErrorStream(true).start();
            InputStream stream = process.getInputStream();
            drainer = new Thread(() -> drainCommandOutput(stream, output), "install-cmd-output");
            drainer.setDaemon(true);
            drainer.start();
            boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                destroyProcessTree(process);
                drainer.join(2_000);
                result.setExecOut("command timed out: " + command.get(0));
                return result;
            }
            drainer.join(2_000);
            String commandOutput = output.toString(StandardCharsets.UTF_8).trim();
            result.setExecResult(process.exitValue() == 0);
            if (!result.isSuccess()) {
                String message = commandOutput.isEmpty()
                        ? command.get(0) + " exited " + process.exitValue()
                        : command.get(0) + " exited " + process.exitValue() + ": " + commandOutput;
                if (logger != null) {
                    logger.error("Command {} failed: {}", command.get(0), message);
                }
                result.setExecOut(message);
            }
            return result;
        } catch (InterruptedException e) {
            destroyProcessTree(process);
            Thread.currentThread().interrupt();
            result.setExecOut("command interrupted: " + command.get(0));
            return result;
        } catch (Exception e) {
            destroyProcessTree(process);
            result.setExecOut(e.getMessage());
            return result;
        }
    }

    private static void drainCommandOutput(InputStream stream, ByteArrayOutputStream output) {
        byte[] buffer = new byte[4096];
        int captured = 0;
        try (InputStream in = stream) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                if (captured < MAX_COMMAND_OUTPUT_BYTES) {
                    int toWrite = Math.min(read, MAX_COMMAND_OUTPUT_BYTES - captured);
                    output.write(buffer, 0, toWrite);
                    captured += toWrite;
                }
            }
        } catch (IOException ignored) {
            // 进程终止关闭管道后结束排空即可。
        }
    }

    private static void destroyProcessTree(Process process) {
        if (process == null) {
            return;
        }
        try {
            process.toHandle().descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            process.waitFor(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    protected boolean needDecompressPkg(InstallServiceRoleCommand command, DownloadResult downloadResult) {
        String upgradeId = command.getUpgradeId();
        String expectedSha256 = command.getExpectedPackageSha256();
        if (upgradeId != null && !upgradeId.isBlank()) {
            try {
                Path installDir = Paths.get(Constants.INSTALL_PATH, command.getNormalPkgDir());
                String state = ServiceNodeDeployment.getTargetOwnerState(installDir);
                if ("INSTALLED".equals(state)) {
                    return false;
                }
                if ("RESERVED".equals(state)) {
                    return true;
                }
            } catch (Exception e) {
                throw new IllegalStateException("安装目标的升级归属状态不可读", e);
            }
        } else if (expectedSha256 != null && !expectedSha256.isBlank()) {
            File installHome = new File(Constants.INSTALL_PATH + Constants.SLASH + command.getNormalPkgDir());
            if (!installHome.isDirectory() || isEmptyDirectory(installHome.toPath())) {
                return true;
            }
        }
        if (downloadResult.isChange()) {
            return true;
        }
        File installHome = new File(Constants.INSTALL_PATH + Constants.SLASH + command.getNormalPkgDir());
        if (!installHome.exists()) {
            return true;
        }
        File metaFile = getMetaFile(command);
        if (!metaFile.exists()) {
            return true;
        }
        String content = FileUtil.readString(metaFile, StandardCharsets.UTF_8);
        String md5 = getInstallMetaSign(downloadResult, command);
        return !md5.equalsIgnoreCase(content);
    }

    private void validatePinnedInstall(InstallServiceRoleCommand command, String upgradeId, String expectedSha256) throws IOException {
        boolean hasUpgradeId = upgradeId != null && !upgradeId.isBlank();
        boolean hasExpectedSha = expectedSha256 != null && !expectedSha256.isBlank();
        if (hasUpgradeId && !hasExpectedSha) {
            throw new IllegalArgumentException("升级安装必须同时提供 upgradeId 和 expectedPackageSha256");
        }
        if (hasExpectedSha && !Sha256Utils.isValidHex(expectedSha256)) {
            throw new IllegalArgumentException("expectedPackageSha256 必须是 64 位十六进制 SHA-256");
        }
        ServiceNodeDeployment.rejectMissingUpgradeIdForAttempt(Paths.get(Constants.INSTALL_PATH),
                command.getServiceName(), upgradeId, expectedSha256, command.getNormalPkgDir());
    }

    private boolean isEmptyDirectory(Path directory) {
        try (java.util.stream.Stream<Path> children = Files.list(directory)) {
            return children.findAny().isEmpty();
        } catch (Exception e) {
            throw new IllegalStateException("无法读取安装目标目录", e);
        }
    }

    private String sha256(String path) throws Exception {
        Path packagePath = Paths.get(path);
        if (!Files.isRegularFile(packagePath)) {
            throw new IllegalStateException("下载的安装包不是普通文件");
        }
        return Sha256Utils.sha256Hex(packagePath);
    }

    private File getMetaDir() {
        File dir = new File(Constants.INSTALL_PATH + Constants.SLASH + ".install_meta");
        if (!dir.exists()) {
            FileUtil.mkdir(dir);
        }
        return dir;
    }

    protected File getMetaFile(InstallServiceRoleCommand command) {
        return new File(getMetaDir(), command.getNormalPkgDir() + ".md5");
    }

    protected String getInstallMetaSign(DownloadResult result, InstallServiceRoleCommand command) {
        // mete表示会影响解压文件内容的配置项
        PackageMeta meta = new PackageMeta(result, command);
        return Md5Utils.md5Hex(JacksonUtils.write(meta));
    }

    private static final class ReservedMarkerException extends IllegalArgumentException {
        ReservedMarkerException() {
            super("安装包解压根目录禁止包含保留标记 " + ServiceNodeDeployment.OWNER_MARKER);
        }
    }

    protected boolean decompressPkg(InstallServiceRoleCommand instCmd, DownloadResult downloadResult) {
        String packageName = instCmd.getPackageName();
        String decompressPackageName = instCmd.getDecompressPackageName();

        String sourceFile = downloadResult.getTarget();
        String suffix = FileUtil.getSuffix(packageName);
        boolean success;
        // 安装软件的临时解压目录
        String serviceDecompressDir = null;
        try {
            ArrayList<String> command = new ArrayList<>();

            boolean needParentDir = BooleanUtil.isTrue(instCmd.getCreateDecompressDir());

            String baseTempDir = Constants.INSTALL_PATH + Constants.SLASH + "temp";
            serviceDecompressDir = baseTempDir + Constants.SLASH + decompressPackageName;
            checkIfPathOutOfBox(baseTempDir, serviceDecompressDir);

            FileUtil.del(serviceDecompressDir);
            FileUtil.mkdir(new File(serviceDecompressDir));

            boolean needTrimDirName = !needParentDir;
            ExecResult execResult = new ExecResult();
            if ("tar.gz".equals(suffix) || "tgz".equals(suffix)) {
                command.add("tar");
                command.add("-zxf");
                command.add(sourceFile);
                command.add("-C");
                command.add(serviceDecompressDir);
                if (needTrimDirName) {
                    command.add("--strip-components=1");
                }
                logger.info("exec decompress cmd :{}", StrUtil.join(" ", command));
                execResult = runCommand(command);
            } else if ("zip".equals(suffix)) {
                try {
                    ZipUtils.unzip(sourceFile, serviceDecompressDir, needTrimDirName ? 1 : 0);
                    execResult.setExecResult(true);
                } catch (Exception e) {
                    logger.error("解压文件{}失败，{}", sourceFile, e.getMessage(), e);
                    execResult.setExecOut(String.format("解压文件%s失败，失败原因：%s，请检查ddl配置的文件解压结构是否正确", sourceFile, e.getMessage()));
                }
            } else {
                throw new UnsupportedOperationException(String.format("unsupported file type %s", suffix));
            }

            success = execResult.getExecResult();
            if (success) {
                Path marker = Path.of(serviceDecompressDir, ServiceNodeDeployment.OWNER_MARKER);
                if (!Files.notExists(marker, LinkOption.NOFOLLOW_LINKS)) {
                    throw new ReservedMarkerException();
                }
                String targetDir = Constants.INSTALL_PATH + Constants.SLASH + instCmd.getNormalPkgDir();
                checkIfPathOutOfBox(Constants.INSTALL_PATH, targetDir);
                FileUtil.mkdir(targetDir);
                // 将临时目录，重命名为安装目录
                FileUtil.moveContent(new File(serviceDecompressDir), new File(targetDir), true);

                // 写入本次安装的信息，用于下一次检测安装包是否发生变更
                FileUtil.writeString(getInstallMetaSign(downloadResult, instCmd), getMetaFile(instCmd), StandardCharsets.UTF_8);
            }
        } finally {
            // 删除临时解压目录
            if (serviceDecompressDir != null) {
                FileUtil.del(serviceDecompressDir);
            }
        }
        return success;
    }

    /**
     * 检查是否越权，防止innerDir存在 ../../之类的路径，造成越权
     *
     */
    protected void checkIfPathOutOfBox(String baseTempDir, String innerDir) {
        Path base = Paths.get(baseTempDir).toAbsolutePath().normalize();
        Path inner = Paths.get(innerDir).toAbsolutePath().normalize();
        if (!inner.startsWith(base)) {
            throw new SecurityException(String.format("can operation dir %s out of %s", innerDir, baseTempDir));
        }
    }

    public ExecResult createLink(InstallServiceRoleCommand command) {
        String appLinkHome = getLinkName(command);
        if (appLinkHome == null) {
            logger.info("服务{} {}无需创建软链...", command.getServiceName(), command.getServiceRoleName());
            return ExecResult.success();
        }

        String appHome = Constants.INSTALL_PATH + Constants.SLASH + command.getNormalPkgDir();
        if (appLinkHome.equals(appHome)) {
            // 服务名与 decompressPackageName 同名（如 NACOS 解压目录本身就叫 nacos）时，
            // 软链目标和软链路径是同一个目录，无需也不能再建一次软链
            logger.info("服务{} {}解压目录与软链目录一致({})，跳过创建软链...", command.getServiceName(), command.getServiceRoleName(), appHome);
            return ExecResult.success();
        }

        logger.info("安装服务{} {}成功，准备创建软链...", command.getServiceName(), command.getServiceRoleName());
        return doCreateLink(appLinkHome, appHome);
    }

    protected ExecResult doCreateLink(String linkPath, String targetPath) {
        Path link = Paths.get(linkPath);
        Path target = Paths.get(targetPath);
        Path temporary = null;
        try {
            if (Files.exists(link, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(link)) {
                throw new IllegalStateException(String.format(" %s exist but  not a link file, it is that true?", linkPath));
            }
            Path parent = link.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            temporary = Files.createTempFile(parent, ".link-", ".tmp");
            Files.delete(temporary);
            Files.createSymbolicLink(temporary, target);
            try {
                Files.move(temporary, link, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temporary, link, StandardCopyOption.REPLACE_EXISTING);
            }
            temporary = null;
            logger.info("创建软链：{} -> {} 成功", linkPath, targetPath);
            return ExecResult.success();
        } catch (Exception e) {
            logger.error("创建软链失败：{} -> {}", linkPath, targetPath, e);
            return ExecResult.error(e.getMessage());
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException ignored) {
                    // 临时软链清理失败不影响已经返回的结果。
                }
            }
        }
    }

    protected String getLinkName(InstallServiceRoleCommand command) {
        return Constants.INSTALL_PATH + Constants.SLASH + PkgInstallPathUtils.getLinkDirName(command);
    }

    @Data
    protected static class PackageMeta {
        private String md5;
        private Object createDecompressDir;
        private String decompressPackageName;

        protected PackageMeta() {
        }

        protected PackageMeta(DownloadResult result, InstallServiceRoleCommand command) {
            md5 = result.getMd5();
            createDecompressDir = command.getCreateDecompressDir();
            decompressPackageName = command.getDecompressPackageName();
        }

    }
}
