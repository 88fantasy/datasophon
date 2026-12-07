package com.datasophon.worker.utils;

import org.apache.commons.lang3.StringUtils;

import java.io.ByteArrayInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.net.URLEncoder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

import cn.hutool.http.HttpRequest;
import cn.hutool.http.HttpResponse;
import cn.hutool.http.HttpUtil;
import freemarker.cache.TemplateLoader;

/**
 * @author zhanghuangbin
 */
public class RemoteTemplateLoader implements TemplateLoader {

    public static final int DEFAULT_CONNECT_TIMEOUT_MS = 5_000;

    public static final int DEFAULT_READ_TIMEOUT_MS = 30_000;

    private final String baseUrl;

    private final String frameCode;

    private final String serviceName;

    private final String metaPath;

    private final int connectTimeoutMs;

    private final int readTimeoutMs;

    public RemoteTemplateLoader(String baseUrl) {
        this(baseUrl, null, null);
    }

    /**
     * @param frameCode   所属框架代码（如 datacluster-physical），用于 Master 按服务坐标解析 meta 存储中的模板路径，可为空
     * @param serviceName 服务名，与 frameCode 配合使用，可为空
     */
    public RemoteTemplateLoader(String baseUrl, String frameCode, String serviceName) {
        this(baseUrl, frameCode, serviceName, null);
    }

    public RemoteTemplateLoader(String baseUrl, String frameCode, String serviceName, String metaPath) {
        this(baseUrl, frameCode, serviceName, metaPath, DEFAULT_CONNECT_TIMEOUT_MS, DEFAULT_READ_TIMEOUT_MS);
    }

    public RemoteTemplateLoader(String baseUrl, String frameCode, String serviceName, String metaPath,
                                int connectTimeoutMs, int readTimeoutMs) {
        this.baseUrl = baseUrl;
        this.frameCode = frameCode;
        this.serviceName = serviceName;
        this.metaPath = metaPath;
        this.connectTimeoutMs = connectTimeoutMs;
        this.readTimeoutMs = readTimeoutMs;
    }

    public int getConnectTimeoutMs() {
        return connectTimeoutMs;
    }

    public int getReadTimeoutMs() {
        return readTimeoutMs;
    }

    protected HttpRequest createRequest(String url) {
        return HttpUtil.createGet(url)
                .setConnectionTimeout(connectTimeoutMs)
                .setReadTimeout(readTimeoutMs);
    }

    @Override
    public Object findTemplateSource(String name) throws FileNotFoundException {
        StringBuilder downloadUrl = new StringBuilder(
                String.format("%s/ddh/api/service/install/downloadTemplate?templateName=%s", baseUrl, URLEncoder.encode(name, StandardCharsets.UTF_8)));
        if (StringUtils.isNotBlank(frameCode)) {
            downloadUrl.append("&frameCode=").append(URLEncoder.encode(frameCode, StandardCharsets.UTF_8));
        }
        if (StringUtils.isNotBlank(serviceName)) {
            downloadUrl.append("&serviceName=").append(URLEncoder.encode(serviceName, StandardCharsets.UTF_8));
        }
        if (StringUtils.isNotBlank(metaPath)) {
            downloadUrl.append("&metaPath=").append(URLEncoder.encode(metaPath, StandardCharsets.UTF_8));
        }
        try (HttpResponse resp = createRequest(downloadUrl.toString()).execute()) {
            if (resp.getStatus() < 200 || resp.getStatus() >= 300) {
                return null;
            }
            byte[] content = resp.bodyBytes();
            return content.length == 0 ? null : new ByteArrayInputStream(content);
        }
    }

    @Override
    public long getLastModified(Object templateSource) {
        return -1;
    }

    @Override
    public Reader getReader(Object templateSource, String encoding) {
        return new InputStreamReader((InputStream) templateSource, Charset.forName(encoding));
    }

    @Override
    public void closeTemplateSource(Object templateSource) throws IOException {
        if (templateSource instanceof AutoCloseable) {
            try {
                ((AutoCloseable) templateSource).close();
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException(e.getMessage(), e);
            }
        }
    }

}
