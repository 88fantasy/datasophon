package com.datasophon.worker.hook.resource;

import com.datasophon.common.storage.MetaStorage;
import com.datasophon.common.storage.StorageUtils;
import com.datasophon.common.storage.vo.ServiceMetaItem;
import com.datasophon.common.utils.ExecResult;
import com.datasophon.common.utils.FileUtils;
import com.datasophon.common.utils.PkgInstallPathUtils;
import com.datasophon.worker.hook.HookAction;
import com.datasophon.worker.hook.HookContext;
import com.datasophon.worker.utils.TaskConstants;

import org.apache.commons.lang3.StringUtils;

import java.io.FileNotFoundException;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.bean.copier.CopyOptions;
import lombok.Data;

@Data
public class DownloadStrategy implements HookAction {

    public static final String DOWNLOAD_TYPE = "download";

    private String from;

    private String to;

    private String md5;

    private void download(MetaStorage storage, ServiceMetaItem item, Path target) throws java.io.IOException {
        try (OutputStream out = Files.newOutputStream(target)) {
            storage.downResource(item, from, () -> out);
        }
    }

    @Override
    public String getType() {
        return DOWNLOAD_TYPE;
    }

    @Override
    public ExecResult invoke(HookContext context) {
        BeanUtil.fillBeanWithMap(context.getParams(), this, CopyOptions.create().ignoreError());
        Logger logger = LoggerFactory.getLogger(
                TaskConstants.createLoggerName(context.getServiceName(), context.getServiceRoleName(), getClass()));
        String basePath = PkgInstallPathUtils.getInstallHome(context);
        String frameCode = context.getGlobalVariables().get("${__frameCode__}");

        logger.info("开始执行资源策略:{}...", DOWNLOAD_TYPE);
        Path base = Path.of(basePath).toAbsolutePath().normalize();
        Path target = base.resolve(to == null ? "" : to).toAbsolutePath().normalize();
        if (!target.startsWith(base)) {
            return ExecResult.error("资源路径越界: " + to);
        }
        if (Files.exists(target) && StringUtils.isNotBlank(md5)
                && md5.equalsIgnoreCase(FileUtils.md5(target.toFile()))) {
            logger.info("资源 {} 已经存在, 无需下载", to);
            return ExecResult.success();
        }

        logger.info("start to download resource : {}", from);
        Path tempFile = null;
        try {
            Files.createDirectories(target.getParent());
            tempFile = Files.createTempFile(target.getParent(), target.getFileName() + ".", ".tmp");

            ServiceMetaItem item = new ServiceMetaItem();
            item.setFramework(frameCode);
            item.setServiceName(context.getServiceName());
            item.setType(MetaStorage.PHYSICAL);
            String metaPath = ServiceMetaItem.normalizeVersionPath(context.getMetaPath());
            if (!metaPath.isEmpty() && !StringUtils.isNotBlank(md5)) {
                return ExecResult.error("版本化资源缺少 MD5: " + from);
            }
            MetaStorage metaStorage = StorageUtils.getMetaStorage();
            if (!metaPath.isEmpty()) {
                item.setVersionPath(metaPath);
            }
            try {
                download(metaStorage, item, tempFile);
            } catch (FileNotFoundException missingVersionResource) {
                if (metaPath.isEmpty()) {
                    throw missingVersionResource;
                }
                item.setVersionPath(null);
                download(metaStorage, item, tempFile);
            }

            String actualMd5 = FileUtils.md5(tempFile.toFile());
            if (!StringUtils.isNotBlank(md5)) {
                logger.warn("资源 {} 未配置 md5，跳过完整性校验", to);
            } else if (!md5.equalsIgnoreCase(actualMd5)) {
                logger.error("下载资源 {} MD5 校验失败，期望值: {}，实际值: {}", to, md5, actualMd5);
                return ExecResult.error(String.format("下载资源 %s MD5 校验失败", to));
            }
            try {
                Files.move(tempFile, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tempFile, target, StandardCopyOption.REPLACE_EXISTING);
            }
            tempFile = null;
            try {
                Set<PosixFilePermission> mode = EnumSet.of(
                        PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE,
                        PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_EXECUTE,
                        PosixFilePermission.OTHERS_READ, PosixFilePermission.OTHERS_EXECUTE);
                Files.setPosixFilePermissions(target, mode);
            } catch (UnsupportedOperationException ignored) {
                logger.warn("资源 {} 所在文件系统不支持 POSIX 权限", to);
            }
            logger.info("end to download resource {} to {} ", from, to);
            return ExecResult.success();
        } catch (Exception e) {
            logger.error("下载资源 {} 失败，原因: {}", from, e.getMessage(), e);
            return ExecResult.error(String.format("下载资源 %s 失败，原因: %s", from, e.getMessage()));
        } finally {
            if (tempFile != null) {
                try {
                    Files.deleteIfExists(tempFile);
                } catch (Exception e) {
                    logger.warn("清理资源下载临时文件 {} 失败", tempFile, e);
                }
            }
        }
    }
}
