package com.datasophon.common.utils.nexus.client;

import com.datasophon.common.enums.RepositoriesType;
import com.datasophon.common.http.MultipartBodyPublisher;
import com.datasophon.common.utils.Md5Utils;
import com.datasophon.common.utils.nexus.dto.AssertQueryDTO;
import com.datasophon.common.utils.nexus.vo.Assert;
import com.datasophon.common.utils.nexus.vo.ExecResult;

import java.io.File;
import java.io.IOException;

import cn.hutool.core.util.StrUtil;
import lombok.extern.slf4j.Slf4j;

/**
 * @author zhanghuangbin
 */
@Slf4j
public class RawRepoClient extends CommonNexusClient {

    public String repo;

    public RawRepoClient(String repo) {
        this.repo = repo;
    }

    public ExecResult uploadFileToRawRepo(String path, File file) throws IOException {
        if (!file.isFile()) {
            throw new IllegalArgumentException(String.format("file %s is not a file", file.getAbsoluteFile()));
        }
        path = StrUtil.isBlank(path) ? "/" : path;
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        if (!"/".equals(path) && path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }

        Assert nexusAssert = getAssert(repo, AssertQueryDTO.builder().group(path).name(String.format("%s/%s", path, file.getName())).build());
        if (nexusAssert != null) {
            String md5 = Md5Utils.md5Hex(file.toPath());
            if (md5.equals(nexusAssert.getMd5())) {
                log.info("file {} is already exist and content is not changed", file.getAbsolutePath());
                return ExecResult.success("already exists, we do not need to upload");
            } else {
                log.warn("file {} exists, but content change, we delete it", file.getAbsolutePath());
                deleteAssert(nexusAssert.getId());
            }
        }

        String url = String.format("%s/service/rest/internal/ui/upload/%s", uri.getUri(), repo);

        return upload(new MultipartBodyPublisher()
                .file("asset0", file)
                .text("asset0.filename", file.getName())
                .text("directory", path)
                .post(authenticated(url, TRANSFER_TIMEOUT_MS)));
    }

    public ExecResult uploadFileToRawRepo(String path, String fileName, String content) throws IOException {
        path = StrUtil.isBlank(path) ? "/" : path;
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        if (!"/".equals(path) && path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }

        Assert nexusAssert = getAssert(repo, AssertQueryDTO.builder().group(path).name(String.format("%s/%s", path, fileName)).build());
        if (nexusAssert != null) {
            deleteAssert(nexusAssert.getId());
        }

        String url = String.format("%s/service/rest/internal/ui/upload/%s", uri.getUri(), RepositoriesType.RAW.getDesc());
        return upload(new MultipartBodyPublisher()
                .text("asset0", content)
                .text("asset0.filename", fileName)
                .text("directory", path)
                .post(authenticated(url, TRANSFER_TIMEOUT_MS)));
    }

    public String getAssertMd5FromRawRepo(String relativePathFromRawRepo) {
        String group = getGroupOfRaw(relativePathFromRawRepo);
        try {
            Assert assertItem = getAssert(RepositoriesType.RAW.getDesc(), AssertQueryDTO.builder().group(group).name(relativePathFromRawRepo).build());
            return assertItem == null ? null : assertItem.getMd5();
        } catch (IOException e) {
            return null;
        }
    }

    private static String getGroupOfRaw(String relativePathFromRawRepo) {
        String group = null;
        int idx = relativePathFromRawRepo.lastIndexOf("/");
        if (idx != -1) {
            group = relativePathFromRawRepo.substring(0, idx);
        }
        if (StrUtil.isBlank(group)) {
            group = "/";
        }
        if (!group.startsWith("/")) {
            group = "/" + group;
        }
        return group;
    }

    public void removeFileFromRawRepo(String relativePathFromRawRepo) {
        try {
            String group = getGroupOfRaw(relativePathFromRawRepo);
            Assert assertItem = getAssert(repo, AssertQueryDTO.builder().group(group).name(relativePathFromRawRepo).build());
            if (assertItem != null) {
                deleteAssert(assertItem.getId());
            }
        } catch (IOException e) {
            log.warn("Nexus asset removal failed ({})", e.getClass().getSimpleName());
        }
    }

    public void removeFolderFromRawRepo(String folder) {
        removeFolder(repo, folder);
    }

    public String getNexusRawObjectUrl(String objectName) {
        objectName = objectName.startsWith("/") ? objectName : "/" + objectName;
        return String.format("%s/repository/%s%s", uri.getUri(), repo, objectName);
    }

}
