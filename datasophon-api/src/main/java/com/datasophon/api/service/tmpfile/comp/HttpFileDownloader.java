package com.datasophon.api.service.tmpfile.comp;

import com.datasophon.api.vo.extrepo.DownloadProgressVO;
import com.datasophon.common.http.JdkHttpClients;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpRequest;

import cn.hutool.core.util.StrUtil;
import lombok.extern.slf4j.Slf4j;

/**
 * HTTP/HTTPS 文件下载器
 */
@Slf4j
public class HttpFileDownloader implements RemoteFileDownloader {

    private static final int CONNECT_TIMEOUT = 30000;
    private static final int READ_TIMEOUT = 300000;
    private static final int BUFFER_SIZE = 8192;

    @Override
    public boolean supports(String url) {
        return url != null && (url.startsWith("http://") || url.startsWith("https://"));
    }

    @Override
    public void download(String url, File destFile, DownloadProgressVO progress) throws IOException {
        HttpRequest request;
        try {
            URI uri = new URI(url);
            String userInfo = uri.getUserInfo();
            // Keep the raw path/query (including escaped separators in signed URLs) byte-for-byte.
            String cleanUrl = url;
            if (uri.getRawUserInfo() != null) {
                int start = url.indexOf("://") + 3;
                cleanUrl = url.substring(0, start) + url.substring(start + uri.getRawUserInfo().length() + 1);
            }
            var builder = JdkHttpClients.request(cleanUrl, READ_TIMEOUT);
            if (StrUtil.isNotBlank(userInfo)) {
                String[] parts = userInfo.split(":", 2);
                JdkHttpClients.basicAuth(builder, parts[0], parts.length > 1 ? parts[1] : "");
            }
            request = builder.GET().build();
        } catch (URISyntaxException | IllegalArgumentException e) {
            throw new IOException("无效的 HTTP 下载地址");
        }

        try (var response = JdkHttpClients.download(request, CONNECT_TIMEOUT)) {
            response.requireStatus(200);
            progress.setTotal(response.headers().firstValueAsLong("Content-Length").orElse(-1));
            progress.setContentType(response.headers().firstValue("Content-Type").orElse(null));
            try (var out = new FileOutputStream(destFile)) {
                byte[] buffer = new byte[BUFFER_SIZE];
                int bytesRead;
                while ((bytesRead = response.body().read(buffer)) != -1) {
                    if (progress.isCancel()) {
                        progress.setState(-2);
                        progress.setError("用户取消下载");
                        return;
                    }
                    out.write(buffer, 0, bytesRead);
                    progress.plusDownloaded(bytesRead);
                }
            }
            log.info("下载完成：{} bytes", progress.getDownloaded());
        }
    }
}
