package com.datasophon.api.service.ddl.impl;

import static com.datasophon.common.Constants.FRAMEWORK_TPL;

import com.datasophon.api.ds.DsManagedConfig;
import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.exceptions.BusinessHintException;
import com.datasophon.api.load.GlobalVariables;
import com.datasophon.api.load.ServiceConfigFileMap;
import com.datasophon.api.load.ServiceConfigMap;
import com.datasophon.api.load.ServiceDefinitionMutex;
import com.datasophon.api.load.ServiceInfoMap;
import com.datasophon.api.load.ServiceRoleMap;
import com.datasophon.api.service.ClusterInfoService;
import com.datasophon.api.service.ClusterServiceInstanceRoleGroupService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.ClusterServiceRoleGroupConfigService;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.service.FrameInfoService;
import com.datasophon.api.service.FrameServiceRoleService;
import com.datasophon.api.service.FrameServiceService;
import com.datasophon.api.service.ddl.DdlMetaService;
import com.datasophon.api.service.frame.FrameK8sServiceService;
import com.datasophon.api.utils.CommonUtils;
import com.datasophon.api.utils.PackageUtils;
import com.datasophon.api.utils.ServiceConfigUtils;
import com.datasophon.api.utils.ServicePkgNameUtils;
import com.datasophon.common.Constants;
import com.datasophon.common.cache.CacheUtils;
import com.datasophon.common.model.ArchInfo;
import com.datasophon.common.model.ConfigWriter;
import com.datasophon.common.model.Generators;
import com.datasophon.common.model.ServiceConfig;
import com.datasophon.common.model.ServiceInfo;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.model.k8s.K8sServiceInfo;
import com.datasophon.common.storage.MetaStorage;
import com.datasophon.common.storage.StorageUtils;
import com.datasophon.common.storage.vo.ServiceMetaItem;
import com.datasophon.common.utils.YamlUtils;
import com.datasophon.dao.entity.ClusterInfoEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceRoleGroupConfig;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.entity.FrameInfoEntity;
import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.dao.entity.FrameServiceRoleEntity;
import com.datasophon.dao.entity.frame.FrameK8sServiceEntity;
import com.datasophon.dao.enums.NeedRestart;
import com.datasophon.dao.mapper.FrameServiceMapper;

import org.apache.commons.lang3.StringUtils;
import org.apache.http.client.HttpResponseException;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.PropertyResolver;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.alibaba.fastjson2.JSONWriter;
import com.alibaba.fastjson2.TypeReference;

import cn.hutool.core.io.FileUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.crypto.SecureUtil;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;
import lombok.extern.slf4j.Slf4j;

/**
 * @author zhanghuangbin
 */
@Slf4j
@Service("ddlMetaService")
public class DdlMetaServiceImpl implements DdlMetaService {

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private PropertyResolver propertyResolver;

    @Autowired
    private FrameServiceService frameServiceService;

    @Autowired
    private FrameServiceRoleService roleService;

    @Autowired
    private FrameInfoService frameInfoService;

    @Autowired
    private ClusterInfoService clusterInfoService;

    @Autowired
    private ClusterServiceInstanceService serviceInstanceService;

    @Autowired
    private ClusterServiceRoleInstanceService clusterServiceRoleInstanceService;

    @Autowired
    private ClusterServiceInstanceRoleGroupService roleGroupService;

    @Autowired
    private ClusterServiceRoleGroupConfigService roleGroupConfigService;

    @Autowired
    private Validator validator;

    @Autowired
    private FrameK8sServiceService frameK8sServiceService;

    private static final String HDFS = "HDFS";

    private static final String HADOOP = "HADOOP";

    /**
     * 内存数据无法回滚，在新的事务提交，防止外部事务回滚
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public FrameInfoEntity initFramework(String frameCode) {
        FrameInfoEntity exists = frameInfoService.getByFrameCode(frameCode);
        if (exists != null) {
            return exists;
        }
        FrameInfoEntity entity = frameInfoService.saveFrameIfAbsent(frameCode);
        log.info("使用框架模板{}初始化框架{}", FileUtil.file(FRAMEWORK_TPL).getAbsolutePath(), entity.getFrameCode());

        File tplDir = FileUtil.file(FRAMEWORK_TPL);
        MetaStorage metaStorage = StorageUtils.getMetaStorage();
        try {
            metaStorage.moveToStorage(tplDir, relative -> "meta/" + entity.getFrameCode() + "/" + MetaStorage.PHYSICAL + "/" + relative);
        } catch (IOException e) {
            throw new BusinessException(String.format("初始化框架失败，%s", e.getMessage()), e);
        }
        List<String> installingCmp = Arrays.stream(Objects.requireNonNull(tplDir.listFiles(File::isDirectory)))
                .map(File::getName)
                .toList();
        List<ClusterInfoEntity> clusters = clusterInfoService.list();
        for (String cmp : installingCmp) {
            ServiceMetaItem item = new ServiceMetaItem();
            item.setServiceName(cmp);
            item.setType(MetaStorage.PHYSICAL);
            item.setFramework(entity.getFrameCode());
            try {
                loadServicePhysicalDdl(clusters, entity, cmp, metaStorage.getServiceDdL(item));
            } catch (Exception e) {
                log.error("invalid service ddl file: {}/{}", entity.getFrameCode(), cmp, e);
            }
        }
        return entity;
    }

    @Override
    @Transactional
    public FrameServiceEntity loadServicePhysicalDdl(List<ClusterInfoEntity> clusters, FrameInfoEntity frameInfo, String serviceName, String serviceDdl) {
        return loadServicePhysicalDdl(clusters, frameInfo, serviceName, serviceDdl, "");
    }

    @Override
    @Transactional
    public FrameServiceEntity loadServicePhysicalDdl(List<ClusterInfoEntity> clusters, FrameInfoEntity frameInfo,
                                                     String serviceName, String serviceDdl, String metaPath) {
        return loadPhysicalDefinition(clusters, frameInfo, serviceName, serviceDdl, metaPath, null);
    }

    @Override
    @Transactional
    public FrameServiceEntity reloadServicePhysicalDdl(List<ClusterInfoEntity> clusters, FrameInfoEntity frameInfo,
                                                       ServiceMetaItem item, String snapshot, MetaStorage storage) {
        return loadPhysicalDefinition(clusters, frameInfo, item.getServiceName(), snapshot, item.getVersionPath(), () -> {
            try {
                // The duplicate check used this exact path and content. Never substitute a new version mid-scan.
                if (!snapshot.equals(storage.getServiceDdL(item))) {
                    throw new BusinessHintException("刷新期间服务定义已变更，请重新刷新。");
                }
            } catch (FileNotFoundException e) {
                throw new BusinessHintException("刷新期间服务定义已删除，请重新刷新。");
            }
        });
    }

    private FrameServiceEntity loadPhysicalDefinition(List<ClusterInfoEntity> clusters, FrameInfoEntity frameInfo,
                                                      String serviceName, String serviceDdl, String metaPath,
                                                      Runnable verifySnapshot) {
        String normalizedPath = ServiceMetaItem.normalizeVersionPath(metaPath);
        ServiceInfo serviceInfo = JSONObject.parseObject(serviceDdl, new TypeReference<ServiceInfo>() {
        });

        if (StrUtil.isNotBlank(serviceName)) {
            if (!serviceName.equals(serviceInfo.getName())) {
                throw new IllegalStateException(String.format("服务名称%s与ddl定义的不一致", serviceName));
            }
        } else {
            serviceName = serviceInfo.getName();
        }
        Set<ConstraintViolation<ServiceInfo>> errors = validator.validate(serviceInfo);
        if (!errors.isEmpty()) {
            List<String> errorList = new ArrayList<>();
            errors.forEach(e -> errorList.add(e.getMessage()));
            throw new IllegalStateException(String.format("服务%s的ddl文件不规范，存在错误:\n%s", serviceName, StrUtil.join(";", errorList)));
        }
        // @see ServiceInstallHandler#createLink
        if (Objects.isNull(serviceInfo.getArch()) || serviceInfo.getArch().isEmpty()) {
            throw new IllegalStateException(String.format("服务%s的ddl文件缺少arch字段，请为每种CPU架构配置packageName/decompressPackageName。", serviceName));
        }
        for (Map.Entry<String, ArchInfo> e : serviceInfo.getArch().entrySet()) {
            String dcp = e.getValue().getDecompressPackageName();
            if (StringUtils.isBlank(dcp)) {
                throw new IllegalStateException(String.format("服务%s的arch.%s缺少decompressPackageName字段。", serviceName, e.getKey()));
            }
            // 服务名与解压文件名同名(如 NACOS/nacos)时，InstallServiceHandler#createLink 会跳过建软链，无需在此拦截
        }
        log.info("arch:{}", serviceInfo.getArch());

        String serviceInfoMd5 = SecureUtil.md5(serviceDdl);
        FrameServiceEntity candidate = frameServiceService.getServiceByFrameIdAndServiceNameAndVersion(
                frameInfo.getId(), serviceName, serviceInfo.getVersion());
        FrameServiceEntity existing = candidate == null ? null : frameServiceService.lockDefinition(candidate.getId());
        boolean pinned = existing != null && frameServiceService.isReferencedByActiveUpgrade(existing.getId());
        if (pinned && (!Objects.equals(existing.getServiceJsonMd5(), serviceInfoMd5)
                || (StringUtils.isNotEmpty(existing.getMetaPath()) && !existing.getMetaPath().equals(normalizedPath)))) {
            throw new BusinessHintException("服务定义已被活动升级固定，拒绝覆盖。");
        }

        if (verifySnapshot != null) {
            return ServiceDefinitionMutex.withTransactionLock(frameInfo.getFrameCode(), serviceInfo.getName(), () -> {
                verifySnapshot.run();
                return persistPhysicalDefinition(clusters, frameInfo, serviceInfo, serviceDdl, serviceInfoMd5, normalizedPath, existing, pinned);
            });
        }
        return persistPhysicalDefinition(clusters, frameInfo, serviceInfo, serviceDdl, serviceInfoMd5, normalizedPath, existing, pinned);
    }

    private FrameServiceEntity persistPhysicalDefinition(List<ClusterInfoEntity> clusters, FrameInfoEntity frameInfo,
                                                         ServiceInfo serviceInfo, String serviceDdl, String serviceInfoMd5,
                                                         String normalizedPath, FrameServiceEntity existing, boolean pinned) {
        String serviceName = serviceInfo.getName();
        // save service config
        List<ServiceConfig> allParameters = serviceInfo.getParameters();
        Map<String, ServiceConfig> map = allParameters.stream().collect(
                Collectors.toMap(
                        ServiceConfig::getName,
                        serviceConfig -> serviceConfig,
                        (v1, v2) -> v1));
        Map<Generators, List<ServiceConfig>> configFileMap = buildConfigFileMap(serviceInfo, map);
        boolean latestVersion = isLatestVersionForFrame(frameInfo.getFrameCode(), serviceName, serviceInfo.getVersion());
        String representativeDcp = representativeDecompressPackageName(serviceInfo);
        // 安装目录冲突必须在事务内失败；缓存写入等到提交之后。
        List<HomeWrite> homeWrites = planServiceHomeWrites(
                frameInfo.getFrameCode(), clusters, serviceName, representativeDcp, latestVersion);

        FrameServiceEntity serviceEntity = saveFrameService(frameInfo, serviceName, serviceDdl, serviceInfo,
                serviceInfoMd5, configFileMap, existing, pinned, normalizedPath);
        saveFrameServiceRole(frameInfo.getFrameCode(), serviceName, serviceInfo, serviceEntity, pinned);
        FrameInfoEntity frameSnapshot = frameInfo;
        String publishedName = serviceName;
        runAfterCommit(() -> publishLatestCaches(frameSnapshot, publishedName, serviceInfo, representativeDcp,
                configFileMap, homeWrites));
        return serviceEntity;
    }

    private boolean isLatestVersionForFrame(String frameCode, String serviceName, String version) {
        FrameServiceEntity newest = frameServiceService.getNewestDefByName(frameCode, serviceName);
        if (newest == null || StringUtils.isBlank(newest.getServiceVersion())) {
            return true;
        }
        return FrameServiceMapper.compareVersions(version, newest.getServiceVersion()) >= 0;
    }

    /**
     * 在事务内决定安装目录写入。已绑定实例的目录与定义不一致时立即失败，不写缓存。
     */
    private List<HomeWrite> planServiceHomeWrites(String frameCode, List<ClusterInfoEntity> clusters,
                                                  String serviceName, String decompressPackageName, boolean latestVersion) {
        List<HomeWrite> writes = new ArrayList<>();
        if (clusters == null) {
            return writes;
        }
        for (ClusterInfoEntity cluster : clusters) {
            if (cluster == null || cluster.getClusterFrame() == null || !cluster.getClusterFrame().equals(frameCode)) {
                continue;
            }
            Integer clusterId = cluster.getId();
            ClusterServiceInstanceEntity instance = serviceInstanceService
                    .getServiceInstanceByClusterIdAndServiceName(clusterId, serviceName);
            String installedPackage = null;
            boolean installedBound = false;
            if (instance != null && instance.getFrameServiceId() != null) {
                FrameServiceEntity installed = frameServiceService.getById(instance.getFrameServiceId());
                if (installed == null || !serviceName.equalsIgnoreCase(installed.getServiceName())
                        || !frameCode.equals(installed.getFrameCode())) {
                    throw new BusinessException(serviceName + " 实例的源版本定义缺失或不匹配，拒绝更新安装目录变量");
                }
                installedPackage = installed.getDecompressPackageName();
                installedBound = true;
            } else if (latestVersion || StringUtils.isBlank(GlobalVariables.getValue(clusterId, "ROOT." + serviceName + ".INSTALL_PATH"))) {
                installedPackage = decompressPackageName;
            }
            if (StringUtils.isBlank(installedPackage)) {
                continue;
            }
            String installPath = Constants.INSTALL_PATH + Constants.SLASH + installedPackage;
            writes.add(new HomeWrite(clusterId, "ROOT." + serviceName + ".INSTALL_PATH", installPath, installedBound));
            if (HDFS.equals(serviceName)) {
                writes.add(new HomeWrite(clusterId, HADOOP + "_HOME", installPath, installedBound));
            }
        }
        return writes;
    }

    private static void applyHomeWrites(List<HomeWrite> writes) {
        if (writes == null) {
            return;
        }
        for (HomeWrite write : writes) {
            GlobalVariables.putValue(write.clusterId(), write.key(), write.value());
        }
    }

    /**
     * 从 arch 块中取代表性 decompressPackageName（优先 "common"，否则取第一个非空值）。
     * 用于向无架构上下文的消费者（PackageUtils、SERVICE_HOME、DB 实体列）提供单值。
     * per-arch 精确值由 ServiceHandler.resolveDecompressPackageName() 在运行期按主机架构解析。
     */
    private String representativeDecompressPackageName(ServiceInfo serviceInfo) {
        Map<String, ArchInfo> arch = serviceInfo.getArch();
        ArchInfo common = arch.get(ServicePkgNameUtils.COMMON_ARCH);
        if (common != null && StringUtils.isNotBlank(common.getDecompressPackageName())) {
            return common.getDecompressPackageName();
        }
        return arch.values().stream()
                .map(ArchInfo::getDecompressPackageName)
                .filter(StringUtils::isNotBlank)
                .findFirst()
                .orElse(null);
    }

    private void saveFrameServiceRole(String frameCode, String serviceName, ServiceInfo serviceInfo,
                                      FrameServiceEntity serviceEntity, boolean pinned) {
        List<ServiceRoleInfo> serviceRoles = serviceInfo.getRoles();

        for (int i = 0; i < serviceRoles.size(); i++) {
            ServiceRoleInfo serviceRole = serviceRoles.get(i);
            serviceRole.setParentName(serviceName);
            serviceRole.setFrameCode(frameCode);
            if (pinned) {
                continue;
            }
            String serviceRoleJson = JSONObject.toJSONString(serviceRole, JSONWriter.Feature.IgnoreErrorGetter);
            String serviceRoleJsonMd5 = SecureUtil.md5(serviceRoleJson);
            // 持久化服务角色元信息至数据库
            FrameServiceRoleEntity role = roleService.getServiceRoleByServiceIdAndServiceRoleName(serviceEntity.getId(), serviceRole.getName());
            if (role == null) {
                role = new FrameServiceRoleEntity();
            }
            role.setServiceId(serviceEntity.getId());
            role.setServiceRoleName(serviceRole.getName());
            role.setCardinality(serviceRole.getCardinality());
            role.setFrameCode(frameCode);
            role.setServiceRoleJson(serviceRoleJson);
            role.setServiceRoleType(CommonUtils.convertRoleType(serviceRole.getRoleType().getName()));
            role.setServiceRoleJsonMd5(serviceRoleJsonMd5);
            role.setLogFile(serviceRole.getLogFile());
            role.setSortNum(serviceRole.getSortNum());
            if (!roleService.saveOrUpdate(role)) {
                throw new BusinessException("服务角色定义写入失败，已取消保存。");
            }
        }
    }

    private FrameServiceEntity saveFrameService(FrameInfoEntity frameInfo, String serviceName, String serviceDdl,
                                                ServiceInfo serviceInfo, String serviceInfoMd5,
                                                Map<Generators, List<ServiceConfig>> configFileMap,
                                                FrameServiceEntity serviceEntity, boolean pinned,
                                                String metaPath) {
        if (Objects.isNull(serviceEntity)) {
            serviceEntity = new FrameServiceEntity().setMetaPath(metaPath);
            buildServiceEntity(frameInfo, serviceName, serviceDdl, serviceInfo, serviceInfoMd5, serviceEntity, configFileMap);
            frameServiceService.save(serviceEntity);
        } else if (!pinned) {
            String configMapStr = JSONObject.toJSONString(configFileMap);
            String configFileMapStrMd5 = SecureUtil.md5(configMapStr);
            boolean configChange = !configFileMapStrMd5.equals(serviceEntity.getConfigFileJsonMd5());
            boolean needUpdate = configChange || !Objects.equals(serviceEntity.getServiceJsonMd5(), serviceInfoMd5)
                    || !Objects.equals(serviceEntity.getServiceJson(), serviceDdl)
                    || !Objects.equals(serviceEntity.getMetaPath(), metaPath);
            if (needUpdate) {
                if (configChange) {
                    // update config
                    updateServiceInstanceConfig(frameInfo.getFrameCode(), serviceInfo.getName(), serviceEntity.getId(), serviceInfo.getParameters());
                }
                buildServiceEntity(frameInfo, serviceName, serviceDdl, serviceInfo, serviceInfoMd5, serviceEntity, configFileMap);
                serviceEntity.setMetaPath(metaPath);
                if (!frameServiceService.updateById(serviceEntity)) {
                    throw new BusinessException("服务定义更新失败，已取消保存。");
                }
            }
        } else if (!Objects.equals(serviceEntity.getMetaPath(), metaPath)) {
            serviceEntity.setMetaPath(metaPath);
            frameServiceService.updateById(serviceEntity);
        }

        return serviceEntity;
    }

    private Map<Generators, List<ServiceConfig>> buildConfigFileMap(ServiceInfo serviceInfo, Map<String, ServiceConfig> map) {
        Map<Generators, List<ServiceConfig>> configFileMap = new HashMap<>();
        ConfigWriter configWriter = serviceInfo.getConfigWriter();
        List<Generators> generators = configWriter.getGenerators().stream().filter(g -> {
            if (StringUtils.isNotEmpty(g.getConditionalOnProperty())) {
                return propertyResolver.getProperty(g.getConditionalOnProperty(), boolean.class, false);
            }
            return true;
        }).toList();

        for (Generators generator : generators) {
            List<ServiceConfig> list = new ArrayList<>();
            List<String> includeParams = generator.getIncludeParams();
            for (String includeParam : includeParams) {
                if (map.containsKey(includeParam)) {
                    ServiceConfig serviceConfig = map.get(includeParam);
                    ServiceConfig newConfig = new ServiceConfig();
                    BeanUtils.copyProperties(serviceConfig, newConfig);
                    list.add(newConfig);
                }
            }
            if (configFileMap.containsKey(generator)) {
                configFileMap.get(generator).addAll(list);
            } else {
                configFileMap.put(generator, list);
            }
        }

        return configFileMap;
    }

    private void updateServiceInstanceConfig(String frameCode, String serviceName, Integer frameServiceId, List<ServiceConfig> parameters) {
        // 查询frameCode相同的集群
        List<ClusterInfoEntity> clusters = clusterInfoService.getClusterByFrameCode(frameCode);
        // 查询集群的服务实例
        for (ClusterInfoEntity cluster : clusters) {
            ClusterServiceInstanceEntity serviceInstance = serviceInstanceService.getServiceInstanceByClusterIdAndServiceName(cluster.getId(), serviceName);
            if (serviceInstance == null
                    || (serviceInstance.getFrameServiceId() != null
                            && !Objects.equals(frameServiceId, serviceInstance.getFrameServiceId()))) {
                continue;
            }

            ClusterServiceRoleGroupConfig config = roleGroupService.getRoleGroupConfigByServiceId(serviceInstance.getId());
            Map<String, String> globalVariables = GlobalVariables.getVariables(cluster.getId());
            updateServiceRoleGroupConfig(serviceName, config, parameters, globalVariables);

            Integer roleGroupId = (Integer) CacheUtils.get("UseRoleGroup_" + serviceInstance.getId());
            if (roleGroupId != null) {
                ClusterServiceRoleGroupConfig cacheConfig = roleGroupConfigService.getConfigByRoleGroupId(roleGroupId);
                if (cacheConfig != null && !config.getId().equals(cacheConfig.getId())) {
                    updateServiceRoleGroupConfig(serviceName, cacheConfig, parameters, globalVariables);
                }
            }

            clusterServiceRoleInstanceService.lambdaUpdate()
                    .eq(ClusterServiceRoleInstanceEntity::getServiceId, serviceInstance.getId())
                    .eq(ClusterServiceRoleInstanceEntity::getRoleGroupId, config.getRoleGroupId())
                    .set(ClusterServiceRoleInstanceEntity::getNeedRestart, NeedRestart.YES)
                    .update();
        }
    }

    private void updateServiceRoleGroupConfig(
                                              String serviceName,
                                              ClusterServiceRoleGroupConfig config,
                                              List<ServiceConfig> parameters,
                                              Map<String, String> globalVariables) {
        String configJson = config.getConfigJson();
        List<ServiceConfig> serviceConfigs = JSONArray.parseArray(configJson, ServiceConfig.class);
        ServiceConfigUtils.addAll(serviceConfigs, parameters);
        refreshPlatformManagedConfigValues(serviceName, serviceConfigs, parameters, globalVariables);
        // 更新服务实例的配置
        config.setConfigJson(JSONObject.toJSONString(serviceConfigs));
        roleGroupConfigService.updateById(config);
    }

    static void refreshPlatformManagedConfigValues(
                                                   String serviceName,
                                                   List<ServiceConfig> savedConfigs,
                                                   List<ServiceConfig> metadataConfigs,
                                                   Map<String, String> globalVariables) {
        if (!DsManagedConfig.SERVICE_NAME.equals(serviceName)) {
            return;
        }
        Map<String, ServiceConfig> metadataByName = metadataConfigs.stream()
                .filter(config -> DsManagedConfig.OBJECT_STORAGE_CREDENTIALS.containsKey(config.getName()))
                .collect(Collectors.toMap(ServiceConfig::getName, config -> config));
        savedConfigs.stream()
                .filter(config -> DsManagedConfig.OBJECT_STORAGE_CREDENTIALS.containsKey(config.getName()))
                .forEach(config -> {
                    ServiceConfig metadataConfig = metadataByName.get(config.getName());
                    if (metadataConfig == null) {
                        return;
                    }
                    // 展示元数据始终跟随 DDL；凭据本身只有解析出非空值时才覆盖，
                    // 解析不出来时保留既有值（语义与 ServiceConfigUtils 那条路径共用 DsManagedConfig.resolve）。
                    config.setHidden(metadataConfig.isHidden());
                    config.setConfigurableInWizard(metadataConfig.isConfigurableInWizard());
                    DsManagedConfig.resolve(config.getName(), globalVariables).ifPresent(resolved -> {
                        config.setValue(resolved);
                        config.setDefaultValue(resolved);
                    });
                });
    }

    private void buildServiceEntity(FrameInfoEntity frameInfo, String serviceName, String serviceDdl,
                                    ServiceInfo serviceInfo, String serviceInfoMd5, FrameServiceEntity serviceEntity,
                                    Map<Generators, List<ServiceConfig>> configFileMap) {
        serviceEntity.setServiceName(serviceName);
        serviceEntity.setLabel(serviceInfo.getLabel());
        serviceEntity.setFrameId(frameInfo.getId());
        serviceEntity.setServiceDesc(serviceInfo.getDescription());
        serviceEntity.setServiceVersion(serviceInfo.getVersion());
        serviceEntity.setArch(JSON.toJSONString(serviceInfo.getArch()));
        serviceEntity.setDependencies(StringUtils.join(serviceInfo.getDependencies(), ","));
        serviceEntity.setFrameCode(frameInfo.getFrameCode());
        serviceEntity.setServiceConfig(JSON.toJSONString(serviceInfo.getParameters()));
        serviceEntity.setServiceJson(serviceDdl);
        serviceEntity.setServiceJsonMd5(serviceInfoMd5);
        serviceEntity.setDecompressPackageName(representativeDecompressPackageName(serviceInfo));
        serviceEntity.setConfigFileJson(JSONObject.toJSONString(configFileMap));
        serviceEntity.setConfigFileJsonMd5(SecureUtil.md5(serviceEntity.getConfigFileJson()));
        serviceEntity.setSortNum(serviceInfo.getSortNum());
        serviceEntity.setType(serviceInfo.getType());
    }

    @Override
    public FrameK8sServiceEntity loadServiceK8sDdl(FrameInfoEntity frameInfo, String serviceName, String serviceDdl) {
        K8sServiceInfo serviceInfo = YamlUtils.parseYaml(serviceDdl, K8sServiceInfo.class);

        if (StrUtil.isNotBlank(serviceName)) {
            if (!serviceName.equals(serviceInfo.getName())) {
                throw new BusinessHintException(String.format("服务名称%s与ddl定义的不一致", serviceName));
            }
        } else {
            serviceName = serviceInfo.getName();
        }
        List<String> supportArtifacts = new ArrayList<>();
        if (serviceInfo.getArtifact() != null) {
            if (StrUtil.isNotBlank(serviceInfo.getArtifact().getHelm())) {
                supportArtifacts.add("helm");
            }
            if (StrUtil.isNotBlank(serviceInfo.getArtifact().getYaml())) {
                supportArtifacts.add("yaml");
            }
            // kind=operator：组件的稳态运行身份是被 operator reconcile 的 CR（详见 K8sArtifact 类注释），
            // 允许 helm/yaml 均为空、只靠 operator 描述 GVK 供接管扫描识别（本次范围只做扫描+监控看板，
            // 不涉及 datasophon 自己安装该组件）。
            if (serviceInfo.getArtifact().getOperator() != null) {
                supportArtifacts.add("operator");
            }
        }
        if (supportArtifacts.isEmpty()) {
            throw new BusinessHintException("服务%s的manifest文件不规范，artifact字段，至少支持一种部署方式");
        }

        Set<ConstraintViolation<K8sServiceInfo>> errors = validator.validate(serviceInfo);
        if (!errors.isEmpty()) {
            List<String> errorList = new ArrayList<>();
            errors.forEach(e -> errorList.add(e.getMessage()));
            throw new BusinessHintException(String.format("服务%s的manifest文件不规范，存在错误:\n%s", serviceName, StrUtil.join(";", errorList)));
        }

        FrameK8sServiceEntity entity = frameK8sServiceService.lambdaQuery()
                .eq(FrameK8sServiceEntity::getFrameId, frameInfo.getId())
                .eq(FrameK8sServiceEntity::getServiceName, serviceName)
                .one();
        if (entity == null) {
            entity = new FrameK8sServiceEntity();
            entity.setServiceName(serviceName);
            entity.setFrameId(frameInfo.getId());
        }
        entity.setType(serviceInfo.getType());
        entity.setRuntime(serviceInfo.getRuntime());
        entity.setServiceDesc(serviceInfo.getDescription());
        entity.setDependencies(serviceInfo.getDependencies());
        entity.setArtifact(JSONObject.toJSONString(serviceInfo.getArtifact()));
        entity.setManifestJson(JSONObject.toJSONString(serviceInfo));
        entity.setSupportArtifacts(supportArtifacts);
        entity.setServiceVersion(serviceInfo.getVersion());
        frameK8sServiceService.saveOrUpdate(entity);

        return entity;
    }

    @Override
    public void updateServicePhysicalDdl(Integer serviceId, String serviceDdl) {
        // Observe commit failures here, including cases where the database acknowledgement was lost.
        EditCompletion completion = new EditCompletion();
        try {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                TransactionSynchronizationManager.registerSynchronization(completion);
                editPhysicalDdl(serviceId, serviceDdl);
                completion.verified = true;
            });
        } catch (RuntimeException failure) {
            if (!completion.verified) {
                throw failure;
            }
            log.error("DDL edit serviceId={} Nexus=verified transactionStatus={} failure={}",
                    serviceId, completion.status, failure.getClass().getSimpleName());
            String outcome = switch (completion.status) {
                case TransactionSynchronization.STATUS_COMMITTED -> "数据库已提交，缓存更新异常";
                case TransactionSynchronization.STATUS_ROLLED_BACK -> "数据库已回滚";
                default -> "数据库提交结果未确认";
            };
            throw new BusinessException("服务定义 " + serviceId + " 的 Nexus 内容已更新，" + outcome + "。请核对后刷新元数据，勿重复提交。");
        }
    }

    private static final class EditCompletion implements TransactionSynchronization {
        private boolean verified;
        private int status = STATUS_UNKNOWN;

        @Override
        public void afterCompletion(int status) {
            this.status = status;
        }
    }

    private void editPhysicalDdl(Integer serviceId, String serviceDdl) {
        FrameServiceEntity service = frameServiceService.lockDefinition(serviceId);
        if (frameServiceService.isReferencedByActiveUpgrade(service.getId())) {
            throw new BusinessHintException("服务定义已被活动升级固定，拒绝覆盖。");
        }
        ServiceInfo requestedDefinition = JSONObject.parseObject(serviceDdl, ServiceInfo.class);
        if (requestedDefinition == null || !Objects.equals(service.getServiceVersion(), requestedDefinition.getVersion())) {
            throw new BusinessHintException("编辑服务定义时必须保持版本一致，新版本请通过元数据刷新加载。");
        }
        if (!Objects.equals(service.getServiceName(), requestedDefinition.getName())) {
            throw new BusinessHintException("编辑服务定义时必须保持服务名称一致。");
        }
        FrameInfoEntity frameInfo = frameInfoService.getById(service.getFrameId());
        ServiceDefinitionMutex.withTransactionLock(frameInfo.getFrameCode(), service.getServiceName(), () -> {
            ServiceMetaItem item = new ServiceMetaItem();
            item.setServiceName(service.getServiceName());
            item.setType(MetaStorage.PHYSICAL);
            item.setFramework(frameInfo.getFrameCode());
            item.setVersionPath(service.getMetaPath());
            MetaStorage storage = StorageUtils.getMetaStorage();
            String original = verifyEditSource(storage, item, service);
            loadServicePhysicalDdl(clusterInfoService.list(), frameInfo, service.getServiceName(), serviceDdl, service.getMetaPath());
            saveAndVerifyDdl(storage, item, serviceId, original, serviceDdl);
            return null;
        });
    }

    private String verifyEditSource(MetaStorage storage, ServiceMetaItem item, FrameServiceEntity service) {
        String original;
        try {
            original = storage.readServiceDdlForEdit(item);
        } catch (IOException | RuntimeException e) {
            log.warn("DDL edit serviceId={} Nexus=unreadable failure={}", service.getId(), e.getClass().getSimpleName());
            throw new BusinessException("无法读取 Nexus 原定义，已取消保存。请检查文件、路径与访问权限。");
        }
        // Compare the exact stored snapshot, including changes made outside this Manager.
        if (StringUtils.isBlank(original) || !original.equals(service.getServiceJson())) {
            log.warn("DDL edit serviceId={} Nexus=source-mismatch", service.getId());
            String layout = StringUtils.isEmpty(item.getVersionPath()) ? "平铺" : "";
            throw new BusinessHintException("Nexus " + layout + "DDL 与数据库内容不一致，拒绝覆盖。请核对并刷新元数据。");
        }
        JSONObject ddl = JSON.parseObject(original);
        if (ddl == null || !Objects.equals(service.getServiceName(), ddl.getString("name"))
                || !Objects.equals(service.getServiceVersion(), ddl.getString("version"))) {
            throw new BusinessHintException("Nexus 服务名称或版本与待编辑定义不一致，拒绝覆盖。");
        }
        return original;
    }

    private void saveAndVerifyDdl(MetaStorage storage, ServiceMetaItem item, Integer id, String original, String requested) {
        String writeFailure = null;
        try {
            storage.saveServiceDdl(item, requested);
        } catch (IOException | RuntimeException e) {
            // Never replay an ambiguous PUT or include a server response body in the error.
            writeFailure = e instanceof HttpResponseException http ? "HTTP " + http.getStatusCode() : "未收到成功响应";
            log.warn("DDL edit serviceId={} Nexus={} failure={}", id, writeFailure, e.getClass().getSimpleName());
        }
        String actual;
        try {
            actual = storage.readServiceDdlForEdit(item);
        } catch (IOException | RuntimeException e) {
            log.error("DDL edit serviceId={} Nexus=unknown failure={}", id, e.getClass().getSimpleName());
            throw new BusinessException("无法确认 Nexus 写入结果。请核对远端定义和数据库，勿重复提交。");
        }
        if (writeFailure == null && requested.equals(actual)) {
            return;
        }
        String outcome;
        if (requested.equals(actual)) {
            outcome = "远端已是提交内容";
        } else if (original.equals(actual)) {
            outcome = "远端仍为原内容，请检查仓库覆盖策略与写入权限";
        } else {
            outcome = "远端与提交内容不一致";
        }
        String reason = writeFailure == null ? "回读校验失败" : writeFailure;
        log.error("DDL edit serviceId={} Nexus={} reason={}", id, outcome, reason);
        throw new BusinessException("Nexus 保存未确认（" + reason + "），" + outcome + "。请核对后刷新元数据，勿重复提交。");
    }

    @Override
    public void republishPhysicalCaches(List<ClusterInfoEntity> clusters, FrameInfoEntity frameInfo,
                                        FrameServiceEntity serviceEntity) {
        if (frameInfo == null || serviceEntity == null || StringUtils.isBlank(serviceEntity.getServiceJson())) {
            return;
        }
        ServiceInfo serviceInfo = JSONObject.parseObject(serviceEntity.getServiceJson(), new TypeReference<ServiceInfo>() {
        });
        if (serviceInfo == null) {
            return;
        }
        String serviceName = serviceEntity.getServiceName();
        String frameCode = frameInfo.getFrameCode();
        ServiceDefinitionMutex.lock(frameCode, serviceName);
        try {
            if (!definitionStillPresent(frameInfo, serviceName, serviceEntity.getServiceVersion())) {
                return;
            }
            Map<String, ServiceConfig> parameters = serviceInfo.getParameters() == null
                    ? Map.of()
                    : serviceInfo.getParameters().stream().collect(Collectors.toMap(
                            ServiceConfig::getName, serviceConfig -> serviceConfig, (left, right) -> left));
            Map<Generators, List<ServiceConfig>> configFileMap = buildConfigFileMap(serviceInfo, parameters);
            String representativeDcp = representativeDecompressPackageName(serviceInfo);
            writeLatestCaches(frameCode, serviceName, serviceInfo, representativeDcp, configFileMap);
            applyHomeWrites(planServiceHomeWrites(frameCode, clusters, serviceName, representativeDcp, true));
        } finally {
            ServiceDefinitionMutex.unlock(frameCode, serviceName);
        }
    }

    @Override
    public void clearPhysicalCaches(String frameCode, String serviceName, List<ClusterInfoEntity> clusters) {
        ServiceDefinitionMutex.lock(frameCode, serviceName);
        try {
            String prefix = frameCode + Constants.UNDERLINE + serviceName;
            ServiceInfoMap.remove(prefix);
            ServiceConfigMap.remove(prefix + Constants.CONFIG);
            ServiceConfigFileMap.remove(prefix + Constants.CONFIG_FILE);
            PackageUtils.removeServicePackageName(frameCode, serviceName);
            ServiceRoleMap.removeByService(frameCode, serviceName);
            if (clusters == null || serviceInstanceService == null) {
                return;
            }
            for (ClusterInfoEntity cluster : clusters) {
                if (cluster == null || cluster.getId() == null || !Objects.equals(frameCode, cluster.getClusterFrame())) {
                    continue;
                }
                ClusterServiceInstanceEntity instance = serviceInstanceService
                        .getServiceInstanceByClusterIdAndServiceName(cluster.getId(), serviceName);
                if (instance != null) {
                    continue;
                }
                GlobalVariables.removeValue(cluster.getId(), "ROOT." + serviceName + ".INSTALL_PATH");
                if (HDFS.equals(serviceName)) {
                    GlobalVariables.removeValue(cluster.getId(), HADOOP + "_HOME");
                }
            }
        } finally {
            ServiceDefinitionMutex.unlock(frameCode, serviceName);
        }
    }

    private void publishLatestCaches(FrameInfoEntity frameInfo, String serviceName, ServiceInfo serviceInfo,
                                     String representativeDcp, Map<Generators, List<ServiceConfig>> configFileMap,
                                     List<HomeWrite> homeWrites) {
        String frameCode = frameInfo.getFrameCode();
        ServiceDefinitionMutex.lock(frameCode, serviceName);
        try {
            boolean latest = stillLatest(frameInfo, serviceName, serviceInfo.getVersion());
            if (latest) {
                writeLatestCaches(frameCode, serviceName, serviceInfo, representativeDcp, configFileMap);
                applyHomeWrites(homeWrites);
            } else if (homeWrites != null) {
                applyHomeWrites(homeWrites.stream().filter(HomeWrite::installedBound).toList());
            }
        } finally {
            ServiceDefinitionMutex.unlock(frameCode, serviceName);
        }
    }

    private void writeLatestCaches(String frameCode, String serviceName, ServiceInfo serviceInfo,
                                   String representativeDcp, Map<Generators, List<ServiceConfig>> configFileMap) {
        if (StringUtils.isNotBlank(representativeDcp)) {
            PackageUtils.putServicePackageName(frameCode, serviceName, representativeDcp);
        } else {
            PackageUtils.removeServicePackageName(frameCode, serviceName);
        }
        ServiceRoleMap.removeByService(frameCode, serviceName);
        List<ServiceRoleInfo> roles = serviceInfo.getRoles();
        if (roles != null) {
            for (ServiceRoleInfo role : roles) {
                role.setParentName(serviceName);
                role.setFrameCode(frameCode);
                ServiceRoleMap.put(frameCode + Constants.UNDERLINE + serviceName + Constants.UNDERLINE + role.getName(), role);
            }
        }
        ServiceInfoMap.put(frameCode + Constants.UNDERLINE + serviceName, serviceInfo);
        ServiceConfigMap.put(frameCode + Constants.UNDERLINE + serviceName + Constants.CONFIG,
                serviceInfo.getParameters() == null ? List.of() : serviceInfo.getParameters());
        ServiceConfigFileMap.put(frameCode + Constants.UNDERLINE + serviceName + Constants.CONFIG_FILE, configFileMap);
    }

    private boolean stillLatest(FrameInfoEntity frameInfo, String serviceName, String version) {
        List<FrameServiceEntity> versions = listDefinitions(frameInfo.getFrameCode(), serviceName);
        if (versions.isEmpty() || !containsVersion(versions, frameInfo.getId(), version)) {
            return false;
        }
        String newest = versions.get(0).getServiceVersion();
        for (FrameServiceEntity row : versions) {
            if (FrameServiceMapper.compareVersions(row.getServiceVersion(), newest) > 0) {
                newest = row.getServiceVersion();
            }
        }
        return FrameServiceMapper.compareVersions(version, newest) >= 0;
    }

    private boolean definitionStillPresent(FrameInfoEntity frameInfo, String serviceName, String version) {
        return containsVersion(listDefinitions(frameInfo.getFrameCode(), serviceName), frameInfo.getId(), version);
    }

    private List<FrameServiceEntity> listDefinitions(String frameCode, String serviceName) {
        List<FrameServiceEntity> versions = frameServiceService.lambdaQuery()
                .eq(FrameServiceEntity::getFrameCode, frameCode)
                .eq(FrameServiceEntity::getServiceName, serviceName)
                .list();
        return versions == null ? List.of() : versions;
    }

    private static boolean containsVersion(List<FrameServiceEntity> versions, Integer frameId, String version) {
        return versions.stream().anyMatch(row -> row != null
                && Objects.equals(version, row.getServiceVersion())
                && Objects.equals(frameId, row.getFrameId()));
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

    private record HomeWrite(Integer clusterId, String key, String value, boolean installedBound) {
    }

    @Override
    public String getServicePhysicalDdl(Integer serviceId) {
        FrameServiceEntity service = frameServiceService.getById(serviceId);
        Objects.requireNonNull(service);
        if (StringUtils.isNotBlank(service.getServiceJson())) {
            return service.getServiceJson();
        }
        FrameInfoEntity frameInfo = frameInfoService.getById(service.getFrameId());

        ServiceMetaItem item = new ServiceMetaItem();
        item.setServiceName(service.getServiceName());
        item.setType(MetaStorage.PHYSICAL);
        item.setFramework(frameInfo.getFrameCode());
        item.setVersionPath(service.getMetaPath());
        MetaStorage metaStorage = StorageUtils.getMetaStorage();
        try {
            return metaStorage.getServiceDdL(item);
        } catch (FileNotFoundException e) {
            throw new IllegalArgumentException(String.format("服务%s的定义不存在", service.getServiceName()));
        }
    }

}
