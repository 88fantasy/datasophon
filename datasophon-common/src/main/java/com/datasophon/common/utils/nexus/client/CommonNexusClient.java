package com.datasophon.common.utils.nexus.client;

import com.datasophon.common.http.HttpStatusException;
import com.datasophon.common.http.JdkHttpClients;
import com.datasophon.common.model.uni.NexusUri;
import com.datasophon.common.utils.JacksonUtils;
import com.datasophon.common.utils.nexus.NexusFacade;
import com.datasophon.common.utils.nexus.dto.AssertQueryDTO;
import com.datasophon.common.utils.nexus.vo.Assert;
import com.datasophon.common.utils.nexus.vo.AssertResponse;
import com.datasophon.common.utils.nexus.vo.Component;
import com.datasophon.common.utils.nexus.vo.ComponentResponse;
import com.datasophon.common.utils.nexus.vo.ExecResult;

import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.core.JsonProcessingException;

import cn.hutool.core.collection.CollectionUtil;
import cn.hutool.core.util.StrUtil;
import lombok.extern.slf4j.Slf4j;

/**
 * @author zhanghuangbin
 */
@Slf4j
public class CommonNexusClient {

    protected NexusUri uri;

    public CommonNexusClient() {
        uri = NexusFacade.getNexusUri();
    }

    protected static final int CONNECT_TIMEOUT_MS = 30_000;
    protected static final int TRANSFER_TIMEOUT_MS = 600_000;
    private static final int QUERY_TIMEOUT_MS = 30_000;

    protected HttpRequest.Builder authenticated(String url, int timeoutMs) {
        return JdkHttpClients.basicAuth(JdkHttpClients.request(url, timeoutMs), uri.getUser(), uri.getPassword());
    }

    protected JdkHttpClients.Response openDownload(String url) throws IOException {
        return JdkHttpClients.download(authenticated(url, TRANSFER_TIMEOUT_MS).GET().build(), CONNECT_TIMEOUT_MS);
    }

    public void download(String url, OutputStream out) throws IOException {
        String realUrl = url.startsWith("http") ? url : uri.getUri() + url;
        try (var response = openDownload(realUrl)) {
            response.requireSuccess();
            response.body().transferTo(out);
        } catch (HttpStatusException e) {
            if (e.getStatusCode() == 404) {
                throw new FileNotFoundException("Nexus asset not found (HTTP 404)");
            }
            if (e.getStatusCode() == 401) {
                throw new IllegalArgumentException("Nexus authentication failed", e);
            }
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    protected ExecResult upload(HttpRequest request) throws IOException {
        try (var response = JdkHttpClients.send(request, CONNECT_TIMEOUT_MS)) {
            response.requireStatus(200);
            return ExecResult.success(response.text());
        } catch (HttpStatusException e) {
            return ExecResult.fail(e.getMessage());
        }
    }

    public String downloadAsString(String url) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        download(url, out);
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    public List<Component> listMatchedItem(String repo, String namePattern) throws IOException {
        String encodedFolder = encodePath(namePattern);
        String nameParam = StrUtil.EMPTY.equals(encodedFolder) ? "*" : encodedFolder;
        String baseUrl = String.format("%s/service/rest/v1/search?repository=%s&name=%s", uri.getUri(), repo, nameParam);
        return doListMatchedItem(baseUrl);
    }

    public void removeFolder(String repo, String folder) {
        String baseUrl = String.format("%s/service/rest/v1/components?repository=%s", uri.getUri(), repo);
        try {
            List<Component> components = doListMatchedItem(baseUrl);
            for (Component comp : components) {
                if (comp.getName().startsWith(folder)) {
                    for (Assert asset : comp.getAssets()) {
                        deleteAssert(asset.getId());
                    }
                }
            }
        } catch (IOException e) {
            log.warn("Nexus folder removal failed ({})", e.getClass().getSimpleName());
        }
    }

    /**
     * 对路径进行 URL 编码，保留斜杠分隔符
     * 例如：输入 "releases/app/v1.0" 输出 "releases/app/v1.0"（各部分编码后重组）
     */
    protected String encodePath(String path) {
        if (StrUtil.isBlank(path) || path.equals("/")) {
            return "";
        }
        String[] parts = path.split("/");
        StringBuilder encoded = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) {
                encoded.append("/");
            }
            try {
                encoded.append(URLEncoder.encode(parts[i], StandardCharsets.UTF_8.toString()));
            } catch (Exception e) {
                encoded.append(parts[i]);
            }
        }
        return encoded.toString();
    }

    private <T> T query(String url, Class<T> type) throws IOException {
        try (var response = JdkHttpClients.download(authenticated(url, QUERY_TIMEOUT_MS).GET().build(), CONNECT_TIMEOUT_MS)) {
            response.requireStatus(200);
            return JacksonUtils.getInstance().readValue(response.text(), type);
        } catch (HttpStatusException e) {
            throw new IllegalStateException(e.getMessage(), e);
        } catch (JsonProcessingException e) {
            throw new IOException("Invalid Nexus response");
        }
    }

    protected Assert getAssert(String repo, AssertQueryDTO query) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("%s/service/rest/v1/search/assets?repository=%s", uri.getUri(), repo));
        if (StrUtil.isNotBlank(query.getGroup())) {
            sb.append("&group=").append(URLEncoder.encode(query.getGroup(), StandardCharsets.UTF_8));
        }
        if (StrUtil.isNotBlank(query.getName())) {
            sb.append("&name=").append(URLEncoder.encode(query.getName(), StandardCharsets.UTF_8));
        }
        if (StrUtil.isNotBlank(query.getFormat())) {
            sb.append("&format=").append(URLEncoder.encode(query.getFormat(), StandardCharsets.UTF_8));
        }
        AssertResponse response = query(sb.toString(), AssertResponse.class);
        return CollectionUtil.isNotEmpty(response.getItems()) ? response.getItems().get(0) : null;
    }

    protected void deleteAssert(String assertId) throws IOException {
        String url = String.format("%s/service/rest/v1/assets/%s", uri.getUri(), assertId);
        try (var response = JdkHttpClients.send(authenticated(url, QUERY_TIMEOUT_MS).DELETE().build(), CONNECT_TIMEOUT_MS)) {
            response.requireSuccess();
        } catch (HttpStatusException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    protected List<Component> doListMatchedItem(String baseUrl) throws IOException {
        List<Component> components = new ArrayList<>();
        String continuationToken = null;
        do {
            String url = baseUrl;
            if (StrUtil.isNotBlank(continuationToken)) {
                url += "&continuationToken=" + URLEncoder.encode(continuationToken, StandardCharsets.UTF_8);
            }
            ComponentResponse response = query(url, ComponentResponse.class);
            components.addAll(response.getItems());
            continuationToken = response.getContinuationToken();
        } while (StrUtil.isNotBlank(continuationToken));
        return components;
    }
}
