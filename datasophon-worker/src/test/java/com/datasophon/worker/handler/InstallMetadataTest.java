package com.datasophon.worker.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.datasophon.common.command.InstallServiceRoleCommand;
import com.datasophon.common.storage.vo.DownloadResult;

import org.junit.jupiter.api.Test;

class InstallMetadataTest {
    @Test
    void existingInstallMarkersRemainValidForMissingAndExplicitOptions() {
        var handler = new InstallServiceHandler();
        var result = new DownloadResult();
        result.setMd5("file-digest");
        var command = new InstallServiceRoleCommand();
        command.setDecompressPackageName("sample");
        // Recorded before the digest migration, including the original JSON field order.
        assertEquals("01feb47b716f12189cc5943b0ecfe229", handler.getInstallMetaSign(result, command));
        command.setCreateDecompressDir(false);
        assertEquals("366cf4643d2ac6ed46ac74e48e300025", handler.getInstallMetaSign(result, command));
    }
}
