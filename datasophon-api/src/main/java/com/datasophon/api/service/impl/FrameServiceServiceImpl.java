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

package com.datasophon.api.service.impl;

import com.datasophon.api.exceptions.BusinessHintException;
import com.datasophon.api.load.ServiceDefinitionMutex;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.FrameServiceRoleService;
import com.datasophon.api.service.FrameServiceService;
import com.datasophon.api.service.ddl.DdlMetaService;
import com.datasophon.common.Constants;
import com.datasophon.common.model.ArchInfo;
import com.datasophon.common.storage.MetaStorage;
import com.datasophon.common.storage.PackageStorage;
import com.datasophon.common.storage.StorageUtils;
import com.datasophon.common.storage.vo.ServiceMetaItem;
import com.datasophon.common.utils.Result;
import com.datasophon.common.utils.SemanticVersionUtils;
import com.datasophon.dao.entity.ClusterInfoEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.DsUpgradeAttemptEntity;
import com.datasophon.dao.entity.FrameInfoEntity;
import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.dao.entity.FrameServiceRoleEntity;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.dao.enums.ServiceState;
import com.datasophon.dao.mapper.ClusterInfoMapper;
import com.datasophon.dao.mapper.DsUpgradeAttemptMapper;
import com.datasophon.dao.mapper.FrameInfoMapper;
import com.datasophon.dao.mapper.FrameServiceMapper;
import com.datasophon.dao.mapper.ServiceUpgradeAttemptMapper;

import org.apache.commons.lang3.StringUtils;

import java.io.FileNotFoundException;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.TypeReference;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;

import cn.hutool.core.collection.CollectionUtil;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Service("frameServiceService")
public class FrameServiceServiceImpl extends ServiceImpl<FrameServiceMapper, FrameServiceEntity> implements FrameServiceService {

    @Autowired
    FrameInfoMapper frameInfoMapper;

    @Autowired
    ClusterInfoMapper clusterInfoMapper;

    @Autowired
    ClusterServiceInstanceService serviceInstanceService;

    @Autowired
    private FrameServiceRoleService frameServiceRoleService;

    @Autowired
    private ClusterServiceInstanceService clusterServiceInstanceService;
    @Autowired
    private DdlMetaService ddlMetaService;

    @Autowired(required = false)
    private DsUpgradeAttemptMapper upgradeAttemptMapper;

    @Autowired
    private ServiceUpgradeAttemptMapper serviceUpgradeAttemptMapper;

    @Override
    public List<FrameServiceEntity> getFrameServiceList(Integer clusterId) {
        ClusterInfoEntity clusterInfo = clusterInfoMapper.selectById(clusterId);
        FrameInfoEntity frameInfo = frameInfoMapper.getFrameInfoByFrameCode(clusterInfo.getClusterFrame());
        List<FrameServiceEntity> list = this.lambdaQuery()
                .eq(FrameServiceEntity::getFrameId, frameInfo.getId())
                .orderByAsc(FrameServiceEntity::getServiceName)
                .list();
        setInstalled(clusterId, list);
        return list;
    }

    @Override
    public List<FrameServiceEntity> getBasicFrameServiceList(Integer clusterId) {
        ClusterInfoEntity clusterInfo = clusterInfoMapper.selectById(clusterId);
        FrameInfoEntity frameInfo = frameInfoMapper.getFrameInfoByFrameCode(clusterInfo.getClusterFrame());
        List<FrameServiceEntity> list = this.lambdaQuery()
                .eq(FrameServiceEntity::getFrameId, frameInfo.getId())
                .in(FrameServiceEntity::getServiceName, Arrays.asList("OTELCOLLECTOR"))
                .orderByAsc(FrameServiceEntity::getServiceName)
                .list();
        list = selectableVersions(list, Map.of());
        setInstalled(clusterId, list);
        return list;
    }

    @Override
    public List<FrameServiceEntity> listNewest(Integer clusterId, Boolean newest) {
        return listNewest(clusterId, newest, Map.of());
    }

    @Override
    public List<FrameServiceEntity> listNewest(Integer clusterId, Boolean newest, Map<String, String> preferredVersions) {
        ClusterInfoEntity clusterInfo = clusterInfoMapper.selectById(clusterId);
        FrameInfoEntity frameInfo = frameInfoMapper.getFrameInfoByFrameCode(clusterInfo.getClusterFrame());

        List<FrameServiceEntity> list = this.lambdaQuery()
                .eq(FrameServiceEntity::getFrameId, frameInfo.getId())
                .orderByAsc(FrameServiceEntity::getServiceName)
                .list();
        if (!Boolean.FALSE.equals(newest)) {
            list = selectableVersions(list, preferredVersions);
        }
        setInstalled(clusterId, list);
        return list;
    }

    static List<FrameServiceEntity> selectableVersions(List<FrameServiceEntity> definitions,
                                                       Map<String, String> preferredVersions) {
        Map<String, List<FrameServiceEntity>> byName = definitions.stream()
                .collect(Collectors.groupingBy(FrameServiceEntity::getServiceName));
        return byName.values().stream().map(versions -> {
            versions.sort((a, b) -> FrameServiceMapper.compareVersions(b.getServiceVersion(), a.getServiceVersion()));
            FrameServiceEntity latest = versions.getFirst();
            String preferred = preferredVersions.get(latest.getServiceName());
            FrameServiceEntity row = versions.stream().filter(service -> Objects.equals(preferred, service.getServiceVersion()))
                    .findFirst().orElse(latest);
            row.setAvailableVersions(versions.stream().map(service -> new FrameServiceEntity.VersionOption(
                    service.getId(), service.getServiceVersion(), service.getServiceDesc(), service == latest)).toList());
            return row;
        }).sorted(Comparator.comparing(FrameServiceEntity::getServiceName)).toList();
    }

    private void setInstalled(Integer clusterId, List<FrameServiceEntity> list) {
        List<ClusterServiceInstanceEntity> serviceInstances = serviceInstanceService.getServiceInstanceByClusterId(clusterId);
        Map<String, ClusterServiceInstanceEntity> map = serviceInstances.stream().collect(
                Collectors.toMap(ClusterServiceInstanceEntity::getServiceName, a -> a, (a, b) -> a.getUpdateTime().after(b.getUpdateTime()) ? a : b));
        for (FrameServiceEntity serviceEntity : list) {
            ClusterServiceInstanceEntity serviceInstance = map.get(serviceEntity.getServiceName());
            serviceEntity.setInstalled(serviceInstance != null && !serviceInstance.getServiceState().equals(ServiceState.WAIT_INSTALL));
        }
    }

    @Override
    public Result getServiceListByServiceIds(List<Integer> serviceIds) {
        Collection<FrameServiceEntity> list = this.listByIds(serviceIds);
        return Result.success(list);
    }

    @Override
    public FrameServiceEntity getServiceByFrameIdAndServiceNameAndVersion(Integer frameId, String serviceName, String version) {
        return this.lambdaQuery()
                .eq(FrameServiceEntity::getFrameId, frameId)
                .eq(FrameServiceEntity::getServiceName, serviceName)
                .eq(FrameServiceEntity::getServiceVersion, version)
                .one();
    }

    @Override
    public FrameServiceEntity getServiceByFrameCodeAndServiceName(String clusterFrame, String serviceName) {
        return this.getBaseMapper().getServiceByFrameCodeAndServiceName(clusterFrame, serviceName);
    }

    @Override
    public List<FrameServiceEntity> getAllFrameServiceByFrameCode(String clusterFrame) {
        return this.list(new QueryWrapper<FrameServiceEntity>().eq(Constants.FRAME_CODE_1, clusterFrame));
    }

    @Override
    public List<FrameServiceEntity> listServices(List<Integer> serviceIds) {
        if (serviceIds.isEmpty()) {
            return new ArrayList<>();
        }
        return lambdaQuery().in(FrameServiceEntity::getId, serviceIds).list();
    }

    @Override
    public List<FrameServiceEntity> listSimpleService(List<String> clusterFrames) {
        if (CollectionUtil.isEmpty(clusterFrames)) {
            return Collections.emptyList();
        }
        return lambdaQuery()
                .in(FrameServiceEntity::getFrameCode, clusterFrames)
                .select(FrameServiceEntity::getServiceName, FrameServiceEntity::getServiceVersion,
                        FrameServiceEntity::getFrameId, FrameServiceEntity::getFrameCode)
                .list();
    }

    @Override
    public FrameServiceEntity getNewestDefByName(String frameCode, String serviceName) {
        List<FrameServiceEntity> services = this.lambdaQuery()
                .eq(FrameServiceEntity::getServiceName, serviceName)
                .eq(FrameServiceEntity::getFrameCode, frameCode)
                .list();
        if (services.isEmpty()) {
            return null;
        }
        FrameServiceEntity target = services.get(0);
        for (FrameServiceEntity service : services) {
            if (SemanticVersionUtils.compareWithFallback(service.getServiceVersion(), target.getServiceVersion()) > 0) {
                target = service;
            }
        }
        return target;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public FrameServiceEntity lockDefinition(Serializable id) {
        FrameServiceEntity serviceEntity = baseMapper.selectByIdForUpdate(id);
        if (serviceEntity == null) {
            throw new BusinessHintException("Service 组件不存在。");
        }
        return serviceEntity;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean isReferencedByActiveUpgrade(Integer frameServiceId) {
        // Use a current read, since a refresh may have started with a consistent read before waiting for the definition lock.
        if (serviceUpgradeAttemptMapper != null && !serviceUpgradeAttemptMapper.selectList(
                new LambdaQueryWrapper<ServiceUpgradeAttemptEntity>()
                        .select(ServiceUpgradeAttemptEntity::getId)
                        .isNotNull(ServiceUpgradeAttemptEntity::getActiveServiceInstanceId)
                        .and(query -> query.eq(ServiceUpgradeAttemptEntity::getSourceFrameServiceId, frameServiceId)
                                .or().eq(ServiceUpgradeAttemptEntity::getTargetFrameServiceId, frameServiceId))
                        .last("LIMIT 1 FOR UPDATE"))
                .isEmpty()) {
            return true;
        }
        if (upgradeAttemptMapper == null) {
            return false;
        }
        return !upgradeAttemptMapper.selectList(new LambdaQueryWrapper<DsUpgradeAttemptEntity>()
                .select(DsUpgradeAttemptEntity::getId)
                .isNotNull(DsUpgradeAttemptEntity::getActiveServiceInstanceId)
                .and(query -> query.eq(DsUpgradeAttemptEntity::getSourceFrameServiceId, frameServiceId)
                        .or().eq(DsUpgradeAttemptEntity::getTargetFrameServiceId, frameServiceId))
                .last("LIMIT 1 FOR UPDATE")).isEmpty();
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public boolean removeById(Serializable id) {
        FrameServiceEntity serviceEntity = lockDefinition(id);
        if (isReferencedByActiveUpgrade(serviceEntity.getId())) {
            throw new BusinessHintException("服务定义已被活动升级固定，拒绝删除。");
        }
        final boolean exists = clusterServiceInstanceService.lambdaQuery()
                .eq(ClusterServiceInstanceEntity::getFrameServiceId, serviceEntity.getId())
                .exists();
        if (exists) {
            throw new BusinessHintException("Service 组件正在使用中。");
        }
        // 删除配置
        frameServiceRoleService.lambdaUpdate().eq(FrameServiceRoleEntity::getServiceId, id).remove();
        boolean removed = super.removeById(id);
        if (removed) {
            // 行锁随事务释放后再取 JVM 互斥，并在锁内重查剩余版本。
            FrameServiceEntity removedEntity = serviceEntity;
            runAfterCommit(() -> finishRemoval(removedEntity));
        }
        return removed;
    }

    private void finishRemoval(FrameServiceEntity removedEntity) {
        ServiceDefinitionMutex.lock(removedEntity.getFrameCode(), removedEntity.getServiceName());
        try {
            List<FrameServiceEntity> remaining = remainingDefinitions(removedEntity);
            cleanupUnusedMeta(removedEntity, remaining);
            cleanupUnusedPackages(removedEntity, remaining);
            refreshCachesAfterRemoval(removedEntity, remaining);
        } finally {
            ServiceDefinitionMutex.unlock(removedEntity.getFrameCode(), removedEntity.getServiceName());
        }
    }

    private void refreshCachesAfterRemoval(FrameServiceEntity removedEntity, List<FrameServiceEntity> remaining) {
        if (ddlMetaService == null || removedEntity == null) {
            return;
        }
        List<FrameServiceEntity> siblings = remaining.stream()
                .filter(other -> Objects.equals(removedEntity.getFrameCode(), other.getFrameCode())
                        && Objects.equals(removedEntity.getServiceName(), other.getServiceName()))
                .toList();
        List<ClusterInfoEntity> clusters = List.of();
        if (clusterInfoMapper != null) {
            List<ClusterInfoEntity> loaded = clusterInfoMapper.selectList(new QueryWrapper<>());
            if (loaded != null) {
                clusters = loaded;
            }
        }
        if (siblings.isEmpty()) {
            ddlMetaService.clearPhysicalCaches(removedEntity.getFrameCode(), removedEntity.getServiceName(), clusters);
            return;
        }
        if (frameInfoMapper == null) {
            return;
        }
        FrameInfoEntity frameInfo = frameInfoMapper.getFrameInfoByFrameCode(removedEntity.getFrameCode());
        if (frameInfo == null) {
            return;
        }
        FrameServiceEntity highest = siblings.get(0);
        for (FrameServiceEntity sibling : siblings) {
            if (SemanticVersionUtils.compareWithFallback(sibling.getServiceVersion(), highest.getServiceVersion()) > 0) {
                highest = sibling;
            }
        }
        ddlMetaService.republishPhysicalCaches(clusters, frameInfo, highest);
    }

    private List<FrameServiceEntity> remainingDefinitions(FrameServiceEntity removedEntity) {
        List<FrameServiceEntity> rawRemaining = this.lambdaQuery()
                .ne(FrameServiceEntity::getId, removedEntity.getId())
                .list();
        return rawRemaining == null
                ? Collections.emptyList()
                : rawRemaining.stream()
                        .filter(other -> !Objects.equals(removedEntity.getId(), other.getId()))
                        .toList();
    }

    private void runAfterCommit(Runnable action) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            action.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {

            @Override
            public void afterCommit() {
                action.run();
            }
        });
    }

    private void cleanupUnusedMeta(FrameServiceEntity removedEntity, List<FrameServiceEntity> remaining) {
        MetaStorage metaStorage;
        try {
            metaStorage = StorageUtils.getMetaStorage();
        } catch (IllegalStateException e) {
            log.debug("MetaStorage unavailable when removing frame service {}: {}", removedEntity.getId(), e.getMessage());
            return;
        }
        List<FrameServiceEntity> sameServiceRemaining = remaining.stream()
                .filter(other -> Objects.equals(removedEntity.getFrameCode(), other.getFrameCode())
                        && Objects.equals(removedEntity.getServiceName(), other.getServiceName()))
                .toList();
        String normalizedRemovedPath = ServiceMetaItem.normalizeVersionPath(removedEntity.getMetaPath());
        boolean reloadedSameVersionOrPath = sameServiceRemaining.stream()
                .anyMatch(other -> Objects.equals(removedEntity.getServiceVersion(), other.getServiceVersion())
                        || (StringUtils.isNotEmpty(normalizedRemovedPath)
                                && Objects.equals(normalizedRemovedPath,
                                        ServiceMetaItem.normalizeVersionPath(other.getMetaPath()))));
        if (reloadedSameVersionOrPath) {
            log.info("服务 {} ({}, path={}) 已被重新加载，跳过远端元数据清理",
                    removedEntity.getServiceName(), removedEntity.getServiceVersion(), normalizedRemovedPath);
            return;
        }
        boolean hasSiblingVersions = !sameServiceRemaining.isEmpty();
        try {
            if (hasSiblingVersions && StringUtils.isEmpty(normalizedRemovedPath)) {
                // 历史上平铺 DDL 曾被原地改版本号，多行可共用空路径；只有平铺文件里存的正是被删版本时才删
                String flatVersion = readRemoteDdlVersion(metaStorage, removedEntity, "");
                if (Objects.equals(flatVersion, removedEntity.getServiceVersion())) {
                    metaStorage.removeFlatPhysicalDdl(removedEntity.getFrameCode(), removedEntity.getServiceName());
                } else {
                    log.info("服务 {} 平铺 DDL 当前为版本 {}，与被删版本 {} 不符，保留",
                            removedEntity.getServiceName(), flatVersion, removedEntity.getServiceVersion());
                }
            } else if (StringUtils.isNotEmpty(normalizedRemovedPath)) {
                String remoteVersion = readRemoteDdlVersion(metaStorage, removedEntity, normalizedRemovedPath);
                if (Objects.equals(remoteVersion, removedEntity.getServiceVersion())) {
                    metaStorage.removeMetaByPath(removedEntity.getFrameCode(), removedEntity.getServiceName(), removedEntity.getMetaPath());
                } else {
                    log.info("服务 {} 路径 {} 远端 DDL 当前为版本 {}，与被删版本 {} 不符，保留",
                            removedEntity.getServiceName(), normalizedRemovedPath, remoteVersion, removedEntity.getServiceVersion());
                }
            } else {
                metaStorage.removeMetaByPath(removedEntity.getFrameCode(), removedEntity.getServiceName(), removedEntity.getMetaPath());
            }
        } catch (Exception e) {
            log.warn("清理服务 {} ({}) 元数据失败，保留库删除结果: {}",
                    removedEntity.getServiceName(), removedEntity.getServiceVersion(), e.getMessage());
        }
    }

    /** @return 远端指定路径 DDL 中声明的版本；文件不存在或内容无效时返回 null */
    private String readRemoteDdlVersion(MetaStorage metaStorage, FrameServiceEntity entity, String versionPath) {
        ServiceMetaItem item = new ServiceMetaItem();
        item.setType(MetaStorage.PHYSICAL);
        item.setFramework(entity.getFrameCode());
        item.setServiceName(entity.getServiceName());
        item.setVersionPath(versionPath);
        try {
            String raw = metaStorage.getServiceDdL(item);
            if (StringUtils.isBlank(raw)) {
                return null;
            }
            var ddl = JSON.parseObject(raw);
            return ddl == null ? null : ddl.getString("version");
        } catch (FileNotFoundException e) {
            return null;
        }
    }

    private void cleanupUnusedPackages(FrameServiceEntity removedEntity, List<FrameServiceEntity> remaining) {
        Set<String> candidatePackages = extractPackageNames(removedEntity.getArch());
        if (candidatePackages.isEmpty()) {
            return;
        }
        PackageStorage packageStorage;
        try {
            packageStorage = StorageUtils.getPackageStorage();
        } catch (IllegalStateException e) {
            log.debug("PackageStorage unavailable when removing frame service {}: {}", removedEntity.getId(), e.getMessage());
            return;
        }
        Set<String> stillReferencedPackages = new LinkedHashSet<>();
        for (FrameServiceEntity other : remaining) {
            stillReferencedPackages.addAll(extractPackageNames(other.getArch()));
        }
        for (String pkgName : candidatePackages) {
            if (stillReferencedPackages.contains(pkgName)) {
                log.info("安装包 {} 仍被其他服务定义引用，跳过删除", pkgName);
                continue;
            }
            try {
                packageStorage.deletePackage(pkgName);
            } catch (Exception e) {
                log.warn("清理未引用安装包 {} 失败: {}", pkgName, e.getMessage());
            }
        }
    }

    private Set<String> extractPackageNames(String archJson) {
        if (StringUtils.isBlank(archJson)) {
            return Collections.emptySet();
        }
        try {
            Map<String, ArchInfo> archMap = JSON.parseObject(archJson, new TypeReference<Map<String, ArchInfo>>() {
            });
            if (archMap == null || archMap.isEmpty()) {
                return Collections.emptySet();
            }
            Set<String> packages = new LinkedHashSet<>();
            for (ArchInfo info : archMap.values()) {
                if (info != null && StringUtils.isNotBlank(info.getPackageName())) {
                    packages.add(info.getPackageName().trim());
                }
            }
            return packages;
        } catch (Exception e) {
            log.warn("解析服务定义 arch 安装包失败: {}", e.getMessage());
            return Collections.emptySet();
        }
    }
}
