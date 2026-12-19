/*
 * MIT License
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package com.datasophon.api.load;

import com.datasophon.api.service.ClusterInfoService;
import com.datasophon.api.service.ClusterVariableService;
import com.datasophon.api.service.FrameInfoService;
import com.datasophon.api.service.FrameServiceService;
import com.datasophon.api.service.ddl.DdlMetaService;
import com.datasophon.common.model.ServiceUpgradePolicy;
import com.datasophon.common.storage.MetaStorage;
import com.datasophon.common.storage.StorageUtils;
import com.datasophon.common.storage.vo.ServiceMetaItem;
import com.datasophon.dao.entity.ClusterInfoEntity;
import com.datasophon.dao.entity.ClusterVariable;
import com.datasophon.dao.entity.FrameInfoEntity;
import com.datasophon.dao.entity.FrameServiceEntity;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;

import cn.hutool.core.collection.CollUtil;

@Component
public class LoadServiceMeta implements ApplicationRunner {

    private static final Logger logger = LoggerFactory.getLogger(LoadServiceMeta.class);

    private final ReentrantLock reloadLock = new ReentrantLock();

    @Autowired
    private FrameInfoService frameInfoService;

    @Autowired
    private ClusterVariableService variableService;

    @Autowired
    private ClusterInfoService clusterInfoService;

    @Autowired
    private DdlMetaService ddlMetaService;

    @Autowired(required = false)
    private FrameServiceService frameServiceService;

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void run(ApplicationArguments args) {
        reloadAllMeta();
    }

    /**
     * 从已启用的元数据存储全量重新加载服务定义。
     *
     * @return 本次加载的统计与单服务错误信息；无可用存储时返回跳过结果
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public MetaReloadResult reloadAllMeta() {
        reloadLock.lock();
        try {
            MetaReloadResult result = new MetaReloadResult();
            List<ClusterInfoEntity> clusters = clusterInfoService.list();
            loadGlobalVariables(clusters);

            Map<String, FrameInfoEntity> frameworkCache = new HashMap<>();

            MetaStorage metaStorage;
            try {
                metaStorage = openMetaStorage();
            } catch (IllegalStateException e) {
                logger.warn("No MetaStorage available, skipping service meta load: {}", e.getMessage());
                result.setMetaStorageAvailable(false);
                return result;
            }
            Map<String, String> existingPhysicalDigests = snapshotPhysicalDigests();
            List<ServiceMetaItem> physicalDdlItems = metaStorage.listService(MetaStorage.PHYSICAL);
            loadPhysicalItems(metaStorage, physicalDdlItems, clusters, frameworkCache, existingPhysicalDigests, result);
            List<ServiceMetaItem> k8sItems = metaStorage.listService(MetaStorage.K8S);
            Map<String, List<ServiceMetaItem>> groupedK8sMap = k8sItems.stream().collect(Collectors.groupingBy(ServiceMetaItem::getFramework));
            groupedK8sMap.forEach((frameCode, items) -> {
                FrameInfoEntity frameInfo = frameworkCache.computeIfAbsent(frameCode, c -> frameInfoService.saveFrameIfAbsent(frameCode));
                for (ServiceMetaItem item : items) {
                    result.setK8sTotal(result.getK8sTotal() + 1);
                    try {
                        String serviceDdl = metaStorage.getServiceDdL(item);
                        ddlMetaService.loadServiceK8sDdl(frameInfo, item.getServiceName(), serviceDdl);
                        result.setK8sLoaded(result.getK8sLoaded() + 1);
                    } catch (Exception e) {
                        logger.error("invalid service ddl file: {} {}", frameCode, item.getServiceName(), e);
                        result.getErrors().add(formatError(frameCode, item.getServiceName(), e));
                    }
                }
            });
            return result;
        } finally {
            reloadLock.unlock();
        }
    }

    MetaStorage openMetaStorage() {
        return StorageUtils.getMetaStorage();
    }

    private record PhysicalDdl(ServiceMetaItem item, String content, boolean validTimeouts) {
    }

    private void loadPhysicalItems(MetaStorage storage, List<ServiceMetaItem> items,
                                   List<ClusterInfoEntity> clusters, Map<String, FrameInfoEntity> frameworkCache,
                                   Map<String, String> existingDigests, MetaReloadResult result) {
        Map<String, List<PhysicalDdl>> definitions = new LinkedHashMap<>();
        result.setPhysicalTotal(items.size());
        for (ServiceMetaItem item : items) {
            try {
                String content = storage.getServiceDdL(item);
                JSONObject ddl = JSONObject.parseObject(content);
                if (ddl == null || !item.getServiceName().equals(ddl.getString("name"))) {
                    throw new IllegalArgumentException("元数据目录与 DDL 的服务名称不一致");
                }
                String version = ddl.getString("version");
                if (version == null || version.isBlank()) {
                    throw new IllegalArgumentException("服务定义缺少 version");
                }
                String key = digestKey(item.getFramework(), item.getServiceName(), version);
                definitions.computeIfAbsent(key, ignored -> new ArrayList<>()).add(new PhysicalDdl(item, content, ServiceUpgradePolicy.validDeclaredTimeouts(ddl)));
            } catch (Exception e) {
                recordPhysicalError(result, item, e);
            }
        }
        definitions.forEach((key, entries) -> {
            PhysicalDdl entry = entries.getFirst();
            ServiceMetaItem item = entry.item();
            if (entries.size() > 1) {
                List<String> paths = entries.stream().map(ddl -> Objects.toString(ddl.item().getVersionPath(), ""))
                        .map(path -> path.isEmpty() ? "." : path).toList();
                recordPhysicalError(result, item, new IllegalStateException(key + " 在多个元数据路径定义 " + paths));
                return;
            }
            try {
                // A bad policy in one path must not hide a duplicate definition of the same version.
                if (!entry.validTimeouts()) {
                    throw new IllegalArgumentException("migrationTimeoutSeconds 必须为 60–86400 的整数");
                }
                String frameCode = item.getFramework();
                FrameInfoEntity frame = frameworkCache.computeIfAbsent(frameCode, frameInfoService::saveFrameIfAbsent);
                FrameServiceEntity loaded = ddlMetaService.loadServicePhysicalDdl(
                        clusters, frame, item.getServiceName(), entry.content(), item.getVersionPath());
                result.setPhysicalLoaded(result.getPhysicalLoaded() + 1);
                recordPhysicalDiff(result, existingDigests, frameCode, item, loaded);
            } catch (Exception e) {
                recordPhysicalError(result, item, e);
            }
        });
    }

    private void recordPhysicalError(MetaReloadResult result, ServiceMetaItem item, Exception error) {
        logger.error("invalid service ddl file: {} {}", item.getFramework(), item.getServiceName(), error);
        result.getErrors().add(formatError(item.getFramework(), item.getServiceName(), error));
    }

    private Map<String, String> snapshotPhysicalDigests() {
        if (frameServiceService == null) {
            return new HashMap<>();
        }
        List<FrameServiceEntity> all = frameServiceService.list();
        if (all == null || all.isEmpty()) {
            return new HashMap<>();
        }
        Map<String, String> digests = new HashMap<>(all.size());
        for (FrameServiceEntity entity : all) {
            digests.put(digestKey(entity.getFrameCode(), entity.getServiceName(), entity.getServiceVersion()),
                    entity.getServiceJsonMd5());
        }
        return digests;
    }

    private void recordPhysicalDiff(MetaReloadResult result,
                                    Map<String, String> previousDigests,
                                    String frameCode,
                                    ServiceMetaItem item,
                                    FrameServiceEntity loaded) {
        if (loaded == null) {
            return;
        }
        String key = digestKey(frameCode, loaded.getServiceName(), loaded.getServiceVersion());
        String label = frameCode + "/" + loaded.getServiceName() + "@" + loaded.getServiceVersion();
        if (!previousDigests.containsKey(key)) {
            result.getCreated().add(label);
            previousDigests.put(key, loaded.getServiceJsonMd5());
        } else if (!Objects.equals(previousDigests.get(key), loaded.getServiceJsonMd5())) {
            result.getUpdated().add(label);
            previousDigests.put(key, loaded.getServiceJsonMd5());
        }
    }

    private String digestKey(String frameCode, String serviceName, String version) {
        return frameCode + "/" + serviceName + "@" + version;
    }

    private String formatError(String frameCode, String serviceName, Exception exception) {
        return frameCode + "/" + serviceName + ": " + exception.getMessage();
    }

    public void loadGlobalVariables(List<ClusterInfoEntity> clusters) {
        if (CollUtil.isNotEmpty(clusters)) {
            for (ClusterInfoEntity cluster : clusters) {
                ConcurrentHashMap<String, String> globalVariables = GlobalVariables.genDefaultGlobalVariables();
                List<ClusterVariable> variables = variableService.list(Wrappers.<ClusterVariable>lambdaQuery()
                        .eq(ClusterVariable::getClusterId, cluster.getId()));
                for (ClusterVariable variable : variables) {
                    globalVariables.put(GlobalVariables.surroundKey(variable.getServiceName() + "." + variable.getVariableName()), variable.getVariableValue());
                }
                globalVariables.put(GlobalVariables.surroundKey(GlobalVariables.CLUSTER_CODE), cluster.getClusterFrame());
                GlobalVariables.put(cluster.getId(), globalVariables);
            }
        }
    }

}
