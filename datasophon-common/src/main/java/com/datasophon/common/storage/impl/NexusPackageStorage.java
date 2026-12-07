package com.datasophon.common.storage.impl;

import com.datasophon.common.Constants;
import com.datasophon.common.storage.PackageStorage;
import com.datasophon.common.storage.vo.DownloadResult;
import com.datasophon.common.utils.NexusFileUtils;
import com.datasophon.common.utils.PathUtils;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Supplier;

import cn.hutool.crypto.digest.DigestUtil;
import lombok.extern.slf4j.Slf4j;

/**
 * @author zhanghuangbin
 */
@Slf4j
public class NexusPackageStorage extends NexusStorageSupport implements PackageStorage {

    private static final Map<String, ReentrantLock> LOCK_MAP = new ConcurrentHashMap<>();

    private final String localPackageDir;

    public NexusPackageStorage() {
        this(Constants.MASTER_MANAGE_PACKAGE_PATH);
    }

    NexusPackageStorage(String localPackageDir) {
        this.localPackageDir = localPackageDir;
    }

    @Override
    @SuppressWarnings("deprecated")
    public void moveToStorage(File src, boolean includeDir) throws IOException {
        ensureDirValid(src);
        ensureNexusEnable();
        Files.walkFileTree(src.toPath(), new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path path, BasicFileAttributes attrs) throws IOException {
                String relative = PathUtils.relative(path.getParent().toFile(), src.getAbsolutePath());
                if (includeDir) {
                    relative = src.getName() + "/" + relative;
                }
                relative = PathUtils.unixStyle(relative);

                log.info("upload {} to raw repo, path: {}", path, relative);
                NexusFileUtils.uploadFileToRawRepo(relative, path.toFile());
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exc) throws IOException {
                throw exc;
            }
        });
    }

    @Override
    @SuppressWarnings("deprecated")
    public void moveToStorage(File file, Function<File, String> relativePathHandler) throws IOException {
        if (!file.exists()) {
            throw new FileNotFoundException(file.getAbsolutePath() + " not exists");
        }
        if (!file.isFile()) {
            throw new IllegalArgumentException(file.getAbsolutePath() + " is not file");
        }

        String relativePath = relativePathHandler.apply(file);
        relativePath = PathUtils.unixStyle(relativePath);

        log.info("upload {} to raw repo, path: {}", file, relativePath);
        NexusFileUtils.uploadFileToRawRepo(relativePath, file);
    }

    @Override
    @SuppressWarnings("deprecated")
    public String readPackageMd5(String packageName) {
        ensureNexusEnable();
        String fileName = getPkgMd5FileName(packageName);
        String path = "packages/" + fileName;

        log.info("read the md5 of package:{}", packageName);
        try {
            String md5 = NexusFileUtils.downloadAsString(NexusFileUtils.getNexusRawObjectUrl(path));
            log.info("read the md5 of package:{}, content: {}", packageName, md5);
            return md5.replaceAll("\\s", "");
        } catch (FileNotFoundException e) {
            throw new IllegalStateException(String.format("package %s does not exists at %s", fileName, NexusFileUtils.getNexusRawObjectUrl(path)), e);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private String getPkgMd5FileName(String packageName) {
        return packageName.endsWith(".md5") ? packageName : packageName + ".md5";
    }

    @Override
    public DownloadResult downloadPackageToLocal(String packageName) {
        return doDownload(packageName, () -> readPackageMd5(packageName));
    }

    @Override
    @SuppressWarnings("deprecated")
    public DownloadResult downloadResourceToLocal(String resourceName) {
        return doDownload(resourceName, () -> NexusFileUtils.getAssertMd5FromRawRepo("/packages/" + resourceName));
    }

    @Override
    @SuppressWarnings("deprecated")
    public void deletePackage(String packageName) {
        File pkgFile = Paths.get(localPackageDir, packageName).toFile();
        if (pkgFile.exists()) {
            pkgFile.delete();
        }
        File md5File = Paths.get(localPackageDir, getPkgMd5FileName(packageName)).toFile();
        if (md5File.exists()) {
            md5File.delete();
        }
        NexusFileUtils.removeFileFromRawRepo("/packages/" + packageName);
        NexusFileUtils.removeFileFromRawRepo("/packages/" + getPkgMd5FileName(packageName));
    }

    @SuppressWarnings("deprecated")
    private DownloadResult doDownload(String resourceName, Supplier<String> remoteResourceMd5) {
        ensureNexusEnable();
        // 锁对象常驻不回收（数量以包名为界）：解锁前 remove 会让后到线程拿到新锁，与仍在等旧锁的线程同时进入临界区
        Lock lock = LOCK_MAP.computeIfAbsent(resourceName, k -> new ReentrantLock());
        lock.lock();
        Path temporary = null;
        try {
            DownloadResult result = new DownloadResult();
            String remoteMd5 = remoteResourceMd5.get();
            result.setMd5(remoteMd5);
            Path base = Path.of(localPackageDir).toAbsolutePath().normalize();
            Path target = base.resolve(resourceName).toAbsolutePath().normalize();
            if (!target.startsWith(base)) {
                throw new IllegalArgumentException("resource path escapes package directory: " + resourceName);
            }
            boolean remoteMd5Present = remoteMd5 != null && !remoteMd5.isBlank();
            boolean needDownload = !Files.exists(target);
            if (!needDownload && remoteMd5Present) {
                needDownload = !DigestUtil.md5Hex(target.toFile()).equalsIgnoreCase(remoteMd5);
            }
            if (needDownload) {
                String path = "packages/" + resourceName;
                log.info("download package: {}, path is {}", resourceName, path);
                Files.createDirectories(target.getParent());
                temporary = Files.createTempFile(target.getParent(), target.getFileName().toString(), ".download");
                try (OutputStream out = Files.newOutputStream(temporary)) {
                    NexusFileUtils.downStream(NexusFileUtils.getNexusRawObjectUrl(path), out);
                } catch (FileNotFoundException e) {
                    throw new IllegalStateException(String.format("package %s does not exists at %s", resourceName, NexusFileUtils.getNexusRawObjectUrl(path)), e);
                }
                if (remoteMd5Present && !remoteMd5.equalsIgnoreCase(DigestUtil.md5Hex(temporary.toFile()))) {
                    throw new IllegalStateException("package md5 mismatch: " + resourceName);
                }
                try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                    channel.force(true);
                } catch (UnsupportedOperationException ignored) {
                    // 个别文件系统不支持对普通文件 force。
                }
                try {
                    Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
                }
                temporary = null;
            } else {
                log.info("package {} exists, we do need to download", resourceName);
            }

            result.setChange(needDownload);
            result.setTarget(target.toFile().getAbsolutePath());
            return result;
        } catch (FileNotFoundException e) {
            throw new IllegalStateException(String.format("package %s does not exists at %s", resourceName,
                    NexusFileUtils.getNexusRawObjectUrl("packages/" + resourceName)), e);
        } catch (IOException e) {
            throw new RuntimeException(e);
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException ignored) {
                    log.warn("清理安装包临时文件失败: {}", temporary);
                }
            }
            lock.unlock();
        }
    }

}
