package com.datasophon.common.utils;

import com.datasophon.common.Constants;
import com.datasophon.common.enums.ArchType;
import com.datasophon.common.enums.OsType;
import com.datasophon.common.enums.RepositoriesType;
import com.datasophon.common.http.HttpStatusException;
import com.datasophon.common.http.JdkHttpClients;
import com.datasophon.common.http.MultipartBodyPublisher;
import com.datasophon.common.utils.nexus.NexusFacade;

import org.apache.commons.lang3.tuple.Pair;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.util.HashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.hutool.core.io.FileUtil;
import lombok.Data;

/**
 * @deprecated
 * @see NexusFacade
 */
@Deprecated
public class NexusFileUtils {

    private static final Logger log = LoggerFactory.getLogger(NexusFileUtils.class);

    /**
     * 下载文件
     * @deprecated
     * @see #downStream(String, OutputStream)
     * @param url:     http://ip:port/repository/raw/linux/x86_64/centos7/tree-1.6.0-10.el7.x86_64.rpm
     */
    @Deprecated
    public static InputStream downStream(String url, String username, String password) throws FileNotFoundException {
        var request = JdkHttpClients.basicAuth(JdkHttpClients.request(url, 600_000), username, password).GET().build();
        try {
            var response = JdkHttpClients.send(request, 30_000);
            if (response.statusCode() == 200) {
                return response.body(); // The caller owns the stream.
            }
            try (response) {
                throw new HttpStatusException(response.statusCode());
            }
        } catch (HttpStatusException e) {
            if (e.getStatusCode() == 404) {
                throw new FileNotFoundException("Nexus asset not found (HTTP 404)");
            }
            if (e.getStatusCode() == 401) {
                throw new IllegalArgumentException("Nexus authentication failed", e);
            }
            throw new IllegalStateException(e.getMessage(), e);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static void downStream(String url, OutputStream out) throws IOException {
        NexusFacade.getCommonClient().download(url, out);
    }

    public static String downloadAsString(String url) throws IOException {
        return NexusFacade.getCommonClient().downloadAsString(url);
    }

    public static String getNexusRawObjectUrl(String objectName) {
        return NexusFacade.getRawRepoClient().getNexusRawObjectUrl(objectName);
    }

    /**
     * 批量上传仓库文件:
     *
     * @param packageFullDir: /data/packages
     * @param baseUrl:        http://ip:port
     */
    public static Pair<Map<String, String>, Map<String, String>> repositoryUploadBatch(String packageFullDir, String baseUrl,
                                                                                       String username, String password, boolean isSuccessDelete) {
        File[] repoFiles = FileUtil.ls(packageFullDir);
        Map<String, String> uploadSucess = new HashMap<>();
        Map<String, String> uploadFails = new HashMap<>();

        for (File repoFile : repoFiles) {
            log.info("repoFile:{}", repoFile.getAbsolutePath());
            RepositoriesType repositoriesType = RepositoriesType.of(repoFile.getName());
            switch (repositoriesType) {
                case YUM:
                case APT:
                    File[] archTypes = FileUtil.ls(repoFile.getAbsolutePath());
                    for (File archFile : archTypes) {
                        log.info("archFile:{}", archFile.getAbsolutePath());
                        ArchType archType = ArchType.of(archFile.getName());
                        File[] osFiles = FileUtil.ls(archFile.getAbsolutePath());

                        for (File osFile : osFiles) {
                            log.info("osFile:{}", osFile.getAbsolutePath());
                            File[] files = FileUtil.ls(osFile.getAbsolutePath());
                            OsType osType = OsType.of(osFile.getName());

                            for (File file : files) {
                                repositoryUploadFile(baseUrl, repositoriesType, archType, osType, file, username, password, uploadSucess, uploadFails, isSuccessDelete);
                            }
                        }
                    }
                    break;
                case RAW:
                    String packagesPath = repoFile.getAbsolutePath() + Constants.SLASH + "packages";
                    File[] files = FileUtil.ls(packagesPath);
                    for (File file : files) {
                        repositoryUploadFile(baseUrl, repositoriesType, null, null, file, username, password, uploadSucess, uploadFails, isSuccessDelete);
                    }
                    String osArmPath = repoFile.getAbsolutePath() + Constants.SLASH + "os" + Constants.SLASH + ArchType.AARCH64.getArch();
                    if (FileUtil.exist(osArmPath)) {
                        for (File file : files) {
                            repositoryUploadFile(baseUrl, repositoriesType, null, null, file, username, password, uploadSucess, uploadFails, isSuccessDelete);
                        }
                    }
                    String osX86Path = repoFile.getAbsolutePath() + Constants.SLASH + "os" + Constants.SLASH + ArchType.X86_64.getArch();
                    if (FileUtil.exist(osX86Path)) {
                        for (File file : files) {
                            repositoryUploadFile(baseUrl, repositoriesType, null, null, file, username, password, uploadSucess, uploadFails, isSuccessDelete);
                        }
                    }
                    break;
                case DOCKER:
                    // 单独命令推送
                    break;
                case HELM:
                    String helmPath = repoFile.getAbsolutePath();
                    File[] helmFiles = FileUtil.ls(helmPath);
                    for (File helmFile : helmFiles) {
                        repositoryUploadFile(baseUrl, repositoriesType, null, null, helmFile, username, password, uploadSucess, uploadFails, isSuccessDelete);
                    }
                    break;
                default:
                    log.info("不支持:{},跳过", repositoriesType.getDesc());
            }
        }
        return Pair.of(uploadSucess, uploadFails);
    }

    private static void repositoryUploadFile(String baseUrl, RepositoriesType repository, ArchType archType,
                                             OsType os, File file, String username, String password,
                                             Map<String, String> uploadSuccess, Map<String, String> uploadFails, boolean isSuccessDelete) {
        if (file.isDirectory()) {
            return;
        }

        String url = String.format("%s/service/rest/internal/ui/upload/%s", baseUrl, repository.getDesc());

        try {
            var multipart = new MultipartBodyPublisher();
            switch (repository) {
                case YUM:
                case RAW:
                    String directory = repository == RepositoriesType.RAW ? "/packages" : archType.getArch() + "/" + os.getDesc();
                    multipart.file("asset0", file).text("asset0.filename", file.getName()).text("directory", directory);
                    break;
                case APT:
                    multipart.text("asset0.filename", file.getName()).file("asset0", file);
                    break;
                case HELM:
                    multipart.file("chart", file);
                    break;
                default:
                    return;
            }
            // Preserve the batch uploader's configured Nexus identity and original POST endpoint.
            var request = multipart.post(JdkHttpClients.basicAuth(JdkHttpClients.request(url, 600_000),
                    Constants.NEXUS_USERNAME, Constants.NEXUS_PASSWORD));
            try (var response = JdkHttpClients.send(request, 30_000)) {
                response.requireStatus(200);
                uploadSuccess.put(file.getAbsolutePath(), response.text());
                if (file.getAbsolutePath().contains(Constants.PACKAGES_NAME) && isSuccessDelete) {
                    FileUtil.del(file);
                }
            }
        } catch (Exception e) {
            String reason = e instanceof HttpStatusException ? e.getMessage() : e.getClass().getSimpleName();
            log.error("Nexus upload failed ({})", reason);
            uploadFails.put(file.getAbsolutePath(), reason);
        }
    }

    public static ExecResult uploadFileToRawRepo(String path, File file) throws IOException {
        com.datasophon.common.utils.nexus.vo.ExecResult result = NexusFacade.getRawRepoClient().uploadFileToRawRepo(path, file);
        return new ExecResult(result.isSuccess(), result.getMessage());
    }

    public static ExecResult uploadFileToRawRepo(String path, String fileName, String content) throws IOException {
        com.datasophon.common.utils.nexus.vo.ExecResult result = NexusFacade.getRawRepoClient().uploadFileToRawRepo(path, fileName, content);
        return new ExecResult(result.isSuccess(), result.getMessage());
    }

    public static String getAssertMd5FromRawRepo(String relativePathFromRawRepo) {
        return NexusFacade.getRawRepoClient().getAssertMd5FromRawRepo(relativePathFromRawRepo);
    }

    public static void removeFileFromRawRepo(String relativePathFromRawRepo) {
        NexusFacade.getRawRepoClient().removeFileFromRawRepo(relativePathFromRawRepo);
    }

    public static void removeFolderFromRawRepo(String folder) {
        NexusFacade.getRawRepoClient().removeFolderFromRawRepo(folder);

    }

    @Data
    public static class ExecResult {

        private final boolean success;

        private final String message;

        public static ExecResult success(String message) {
            return new ExecResult(true, message);
        }

        public static ExecResult fail(String message) {
            return new ExecResult(false, message);
        }

    }

}
