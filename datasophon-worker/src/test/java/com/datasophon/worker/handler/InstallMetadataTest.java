package com.datasophon.worker.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.datasophon.common.command.InstallServiceRoleCommand;
import com.datasophon.common.storage.vo.DownloadResult;

import org.junit.jupiter.api.Test;

import cn.hutool.crypto.digest.MD5;

class InstallMetadataTest {
    @Test
    void existingInstallMarkersRemainValidForMissingAndExplicitOptions() {
        var handler = new InstallServiceHandler();
        var result = new DownloadResult();
        result.setMd5("file-digest");
        var command = new InstallServiceRoleCommand();
        command.setDecompressPackageName("sample");
        assertEquals(MD5.create().digestHex("""
                {"decompressPackageName":"sample","md5":"file-digest"}"""), handler.getInstallMetaSign(result, command));
        command.setCreateDecompressDir(false);
        assertEquals(MD5.create().digestHex("""
                {"createDecompressDir":false,"decompressPackageName":"sample","md5":"file-digest"}"""), handler.getInstallMetaSign(result, command));
    }
}
