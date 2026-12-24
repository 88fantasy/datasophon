package com.datasophon.common.storage.impl;

import com.datasophon.common.Constants;
import com.datasophon.common.k8s.spec.helm.HelmUtils;
import com.datasophon.common.storage.MetaStorage;
import com.datasophon.common.storage.vo.ServiceMetaItem;
import com.datasophon.common.utils.NexusFileUtils;
import com.datasophon.common.utils.PathUtils;
import com.datasophon.common.utils.nexus.NexusFacade;
import com.datasophon.common.utils.nexus.client.RawRepoClient;
import com.datasophon.common.utils.nexus.vo.Component;

import org.apache.commons.lang3.StringUtils;
import org.apache.http.client.HttpResponseException;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.HttpPut;
import org.apache.http.entity.ContentType;
import org.apache.http.entity.StringEntity;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import cn.hutool.core.io.FileUtil;
import lombok.extern.slf4j.Slf4j;

/**
 * @author zhanghuangbin
 */
@Slf4j
public class NexusMetaStorage extends NexusStorageSupport implements MetaStorage {

    public static final String REPO = "raw";
    private static final String VERSIONS_DIR = "versions";

    @Override
    public List<ServiceMetaItem> listService(String type) {
        validType(type);
        try {
            String ddlName = PHYSICAL.equals(type) ? Constants.SERVICE_DDL : Constants.MANIFEST_DDL;
            Map<String, ServiceMetaItem> deduplicated = new LinkedHashMap<>();
            List<Component> flatComponents = NexusFacade.getCommonClient().listMatchedItem(REPO, String.format("/meta/*/*/%s", ddlName));
            collectParsedItems(flatComponents, type, ddlName, deduplicated);
            if (PHYSICAL.equals(type)) {
                List<Component> standardComponents = NexusFacade.getCommonClient().listMatchedItem(
                        REPO, String.format("/meta/*/*/*/%s", ddlName));
                collectParsedItems(standardComponents, type, ddlName, deduplicated);
                List<Component> versionedComponents = NexusFacade.getCommonClient().listMatchedItem(
                        REPO, String.format("/meta/*/*/%s/*/%s", VERSIONS_DIR, ddlName));
                collectParsedItems(versionedComponents, type, ddlName, deduplicated);
            }
            return new ArrayList<>(deduplicated.values());
        } catch (IOException e) {
            throw new IllegalStateException(String.format("IO异常，%s", e.getMessage()), e);
        }
    }

    @Override
    public String readServiceDdlForEdit(ServiceMetaItem item) throws IOException {
        var client = new PhysicalDdlClient();
        return client.downloadAsString(client.getNexusRawObjectUrl(physicalDdlPath(item)));
    }

    @Override
    public void saveServiceDdl(ServiceMetaItem item, String content) throws IOException {
        new PhysicalDdlClient().put(physicalDdlPath(item), content);
    }

    private String physicalDdlPath(ServiceMetaItem item) {
        if (!PHYSICAL.equals(item.getType()) || !isSafeSegment(item.getFramework()) || !isSafeSegment(item.getServiceName())) {
            throw new IllegalArgumentException("Invalid physical DDL path");
        }
        String path = baseMetaPath(item) + "/" + Constants.SERVICE_DDL;
        if (path.contains("?") || path.contains("#") || path.contains("%")) {
            throw new IllegalArgumentException("Invalid physical DDL path");
        }
        return path;
    }

    /** Small JSON edits run under a definition lock. Never replay a PUT or pre-delete the current asset. */
    private static final class PhysicalDdlClient extends RawRepoClient {
        private PhysicalDdlClient() {
            super(REPO);
        }

        @Override
        protected CloseableHttpClient newLongTimeClient() {
            RequestConfig timeouts = RequestConfig.custom().setConnectTimeout(5000).setSocketTimeout(15000).build();
            return HttpClients.custom().setDefaultRequestConfig(timeouts)
                    .disableAutomaticRetries().disableRedirectHandling().build();
        }

        private void put(String path, String content) throws IOException {
            HttpPut request = new HttpPut(getNexusRawObjectUrl(path));
            prepareAuth(request);
            request.setEntity(new StringEntity(content, ContentType.APPLICATION_JSON));
            try (var client = newLongTimeClient(); var response = client.execute(request)) {
                int status = response.getStatusLine().getStatusCode();
                if (status < 200 || status >= 300) {
                    throw new HttpResponseException(status, "Nexus DDL PUT failed");
                }
            }
        }
    }

    @Override
    public String getHelmValuesYaml(ServiceMetaItem item, String chartName) throws IOException {
        File tmp = null;
        String extractDir = null;
        try {
            tmp = PathUtils.createTmpFile("helm", "_" + chartName);
            try (OutputStream out = Files.newOutputStream(tmp.toPath())) {
                downResource(item, chartName, () -> out);
            }
            extractDir = HelmUtils.unzip(tmp);
            File valueFile = HelmUtils.getValueFile(extractDir);
            if (!valueFile.exists()) {
                throw new IllegalStateException("chart 中未找到 values.yaml 文件");
            }
            if (valueFile.length() == 0) {
                return null;
            }
            return FileUtil.readString(valueFile, StandardCharsets.UTF_8);
        } finally {
            FileUtil.del(tmp);
            FileUtil.del(extractDir);
        }
    }

    @Override
    public void downResource(ServiceMetaItem item, String relativePath, OutputStreamSupplier supplier) throws IOException {
        String normalizedRelative = StringUtils.stripStart(relativePath, "/");
        String downloadUrl = baseMetaPath(item) + "/" + normalizedRelative;
        downloadUrl = NexusFacade.getRawRepoClient().getNexusRawObjectUrl(downloadUrl);
        NexusFacade.getCommonClient().download(downloadUrl, supplier.get());
    }

    @Override
    @SuppressWarnings("deprecated")
    public void moveToStorage(File dir, Function<String, String> relativePathHandler) throws IOException {
        ensureDirValid(dir);
        ensureNexusEnable();
        Files.walkFileTree(dir.toPath(), new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path path, BasicFileAttributes attrs) throws IOException {
                String relative = PathUtils.relative(path.getParent().toFile(), dir.getAbsolutePath());
                relative = relativePathHandler.apply(relative);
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
    public void removeMeta(String frameCode, String serviceName, String type) {
        NexusFileUtils.removeFolderFromRawRepo(String.format("/meta/%s/%s", frameCode, serviceName));
    }

    @Override
    @SuppressWarnings("deprecated")
    public void removeMetaByPath(String frameCode, String serviceName, String metaPath) {
        String base = physicalServicePath(frameCode, serviceName);
        String path = ServiceMetaItem.normalizeVersionPath(metaPath);
        if (!path.isEmpty()) {
            NexusFileUtils.removeFolderFromRawRepo(base + "/" + path + "/");
        } else if (listService(PHYSICAL).stream().anyMatch(item -> frameCode.equals(item.getFramework())
                && serviceName.equals(item.getServiceName()) && StringUtils.isNotEmpty(item.getVersionPath()))) {
            removeFlatPhysicalDdl(frameCode, serviceName);
        } else {
            NexusFileUtils.removeFolderFromRawRepo(base + "/");
        }
    }

    @Override
    @SuppressWarnings("deprecated")
    public void removeFlatPhysicalDdl(String frameCode, String serviceName) {
        NexusFileUtils.removeFileFromRawRepo(physicalServicePath(frameCode, serviceName) + "/" + Constants.SERVICE_DDL);
    }

    private String physicalServicePath(String frameCode, String serviceName) {
        if (!isSafeSegment(frameCode) || !isSafeSegment(serviceName)) {
            throw new IllegalArgumentException("Invalid physical service metadata coordinates");
        }
        return String.format("/meta/%s/%s", frameCode, serviceName);
    }

    private void collectParsedItems(List<Component> components, String type, String ddlName,
                                    Map<String, ServiceMetaItem> deduplicated) {
        if (components == null) {
            return;
        }
        for (Component component : components) {
            if (component == null || StringUtils.isBlank(component.getName())) {
                continue;
            }
            ServiceMetaItem item = parseServiceMetaItem(component.getName(), type, ddlName);
            if (item == null) {
                log.warn("ddl file: {} matched query pattern, but can not be parsed, ignore it", component.getName());
                continue;
            }
            String key = item.getFramework() + "/" + item.getServiceName() + "/"
                    + StringUtils.defaultString(item.getVersionPath());
            deduplicated.putIfAbsent(key, item);
        }
    }

    private ServiceMetaItem parseServiceMetaItem(String rawName, String type, String ddlName) {
        String[] parts = StringUtils.strip(rawName, "/").split("/");
        if (parts.length < 4 || !"meta".equals(parts[0]) || !ddlName.equals(parts[parts.length - 1])
                || !isSafeSegment(parts[1]) || !isSafeSegment(parts[2])) {
            return null;
        }
        String path;
        if (parts.length == 4) {
            path = "";
        } else if (PHYSICAL.equals(type) && parts.length == 5 && ServiceMetaItem.isVersionSegment(parts[3])) {
            path = parts[3];
        } else if (PHYSICAL.equals(type) && parts.length == 6 && VERSIONS_DIR.equals(parts[3])
                && ServiceMetaItem.isVersionSegment(parts[4])) {
            path = VERSIONS_DIR + "/" + parts[4];
        } else {
            return null;
        }
        ServiceMetaItem item = new ServiceMetaItem();
        item.setType(type);
        item.setFramework(parts[1]);
        item.setServiceName(parts[2]);
        item.setVersionPath(path);
        return item;
    }

    private String baseMetaPath(ServiceMetaItem item) {
        String base = String.format("/meta/%s/%s", item.getFramework(), item.getServiceName());
        String versionPath = ServiceMetaItem.normalizeVersionPath(item.getVersionPath());
        return versionPath.isEmpty() ? base : base + "/" + versionPath;
    }

    private boolean isSafeSegment(String segment) {
        return StringUtils.isNotBlank(segment)
                && !".".equals(segment)
                && !"..".equals(segment)
                && !segment.contains("/")
                && !segment.contains("\\");
    }

    private void validType(String type) {
        if (!Arrays.asList(PHYSICAL, K8S).contains(type)) {
            throw new IllegalArgumentException(String.format("type %s is allowed", type));
        }
    }

}
