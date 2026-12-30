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

import com.datasophon.api.utils.CommonUtils;
import com.datasophon.api.utils.MinaUtils;
import com.datasophon.common.Constants;
import com.datasophon.common.enums.ArchType;
import com.datasophon.common.enums.InstallState;
import com.datasophon.common.model.HostInfo;
import com.datasophon.common.storage.PackageStorage;
import com.datasophon.common.storage.StorageUtils;
import com.datasophon.common.storage.vo.DownloadResult;
import com.datasophon.common.utils.ExecResult;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.jcraft.jsch.Session;

public class InstallJDKHandler implements DispatcherWorkerHandler {

    private static final Logger logger = LoggerFactory.getLogger(InstallJDKHandler.class);

    private final Path packageDir;
    private final String installPath;
    private final Supplier<PackageStorage> storage;
    private final Remote remote;

    public InstallJDKHandler() {
        this(Path.of(Constants.MASTER_MANAGE_PACKAGE_PATH), Constants.INSTALL_PATH, StorageUtils::getPackageStorage, new Remote());
    }

    InstallJDKHandler(Path packageDir, String installPath, Supplier<PackageStorage> storage, Remote remote) {
        this.packageDir = packageDir;
        this.installPath = installPath;
        this.storage = storage;
        this.remote = remote;
    }

    @Override
    public boolean handle(Session session, HostInfo hostInfo) {
        hostInfo.setProgress(60);
        hostInfo.setMessage("开始安装JDK");
        ArchType arch;
        try {
            arch = remote.getArch(session);
        } catch (RuntimeException e) {
            return fail(hostInfo, "安装 JDK 失败，无法获取主机架构（" + e.getClass().getSimpleName() + "）");
        }
        // JDK 8 供 Hadoop 等组件使用，JDK 17 供 Doris、Gravitino 等服务使用，JDK 21 运行 Worker。
        return installJdk(session, hostInfo, arch, Constants.X86JDK, Constants.ARMJDK,
                Constants.JDK8_EXTRACT_DIR_NAME, Constants.JDK8_HOME_ALIAS)
                && installJdk(session, hostInfo, arch, Constants.JDK17_X86, Constants.JDK17_ARM,
                        Constants.JDK17_EXTRACT_DIR_NAME, Constants.JDK17_HOME_ALIAS)
                && installJdk(session, hostInfo, arch, Constants.JDK21_X86, Constants.JDK21_ARM,
                        Constants.JDK21_EXTRACT_DIR_NAME, Constants.JDK21_HOME_ALIAS);
    }

    private boolean installJdk(Session session, HostInfo hostInfo, ArchType arch, String x86Pkg, String armPkg,
                               String extractDirName, String homeAlias) {
        String checkAlias = "test -x " + homeAlias + "/bin/java";
        String operation = "检查 " + homeAlias;
        try {
            if (remote.execCmd(session, checkAlias).getExecResult()) {
                return true;
            }

            String pkg;
            if (arch == ArchType.X86_64) {
                pkg = x86Pkg;
            } else if (arch == ArchType.AARCH64) {
                pkg = armPkg;
            } else {
                return fail(hostInfo, "未找到适配架构 " + arch + " 的 JDK 安装包");
            }

            operation = "下载 JDK 安装包 " + pkg;
            Path file = resolvePackage(pkg);
            if (file == null) {
                return fail(hostInfo, operation + " 失败，未获得有效的本地文件");
            }
            operation = "上传 JDK 安装包 " + pkg;
            if (!remote.uploadFile(session, installPath, file.toString())) {
                return fail(hostInfo, operation + " 失败");
            }

            String root = "'" + installPath.replace("'", "'\\''") + "'";
            String target = root + "/" + extractDirName;
            operation = "解压 JDK 安装包 " + pkg;
            if (!remote.execCmd(session, "tar -zxf " + root + "/" + pkg + " -C " + root).getExecResult()) {
                return fail(hostInfo, operation + " 失败");
            }
            operation = "校验 " + extractDirName + "/bin/java";
            if (!remote.execCmd(session, "test -x " + target + "/bin/java").getExecResult()) {
                return fail(hostInfo, operation + " 失败，解压后缺少可执行文件");
            }
            operation = "创建 JDK 软链 " + homeAlias;
            if (!remote.execCmd(session, "rm -rf " + homeAlias + " && ln -s " + target + " " + homeAlias).getExecResult()) {
                return fail(hostInfo, operation + " 失败");
            }
            operation = "校验 JDK 软链 " + homeAlias + "/bin/java";
            if (!remote.execCmd(session, checkAlias).getExecResult()) {
                return fail(hostInfo, operation + " 失败");
            }
            return true;
        } catch (IOException | RuntimeException e) {
            return fail(hostInfo, operation + " 失败（" + e.getClass().getSimpleName() + "）");
        }
    }

    private Path resolvePackage(String pkg) throws IOException {
        Path local = packageDir.resolve(pkg);
        if (isNonEmptyFile(local)) {
            return local;
        }
        DownloadResult result = storage.get().downloadPackageToLocal(pkg);
        if (result == null || result.getTarget() == null || result.getTarget().isBlank()) {
            return null;
        }
        Path target = Path.of(result.getTarget());
        // SFTP 保留本地文件名，必须与后续解压的包名一致。
        return target.endsWith(pkg) && isNonEmptyFile(target) ? target : null;
    }

    private static boolean isNonEmptyFile(Path file) throws IOException {
        return Files.isRegularFile(file) && Files.size(file) > 0;
    }

    private static boolean fail(HostInfo hostInfo, String message) {
        logger.warn("主机 {}，{}", hostInfo.getHostname(), message);
        hostInfo.setMessage(message);
        hostInfo.setErrMsg(message);
        CommonUtils.updateInstallState(InstallState.FAILED, hostInfo);
        return false;
    }

    static class Remote {

        ArchType getArch(Session session) {
            return MinaUtils.getArch(session);
        }

        ExecResult execCmd(Session session, String command) {
            return MinaUtils.execCmd(session, command);
        }

        boolean uploadFile(Session session, String directory, String file) {
            return MinaUtils.uploadFile(session, directory, file);
        }
    }
}
