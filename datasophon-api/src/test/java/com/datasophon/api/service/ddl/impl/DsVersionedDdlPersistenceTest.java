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

package com.datasophon.api.service.ddl.impl;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.exceptions.BusinessHintException;
import com.datasophon.api.load.GlobalVariables;
import com.datasophon.api.load.LoadServiceMeta;
import com.datasophon.api.load.ServiceConfigFileMap;
import com.datasophon.api.load.ServiceConfigMap;
import com.datasophon.api.load.ServiceDefinitionMutex;
import com.datasophon.api.load.ServiceInfoMap;
import com.datasophon.api.load.ServiceRoleMap;
import com.datasophon.api.service.*;
import com.datasophon.api.service.ddl.OfflineServiceMetadata;
import com.datasophon.api.service.ddl.PhysicalDdlValidation;
import com.datasophon.api.service.impl.ClusterServiceInstanceServiceImpl;
import com.datasophon.api.service.impl.FrameServiceServiceImpl;
import com.datasophon.api.service.upgrade.impl.ServiceUpgradeAdmissionServiceImpl;
import com.datasophon.api.utils.PackageUtils;
import com.datasophon.api.utils.ServiceConfigUtils;
import com.datasophon.common.Constants;
import com.datasophon.common.model.ServiceConfig;
import com.datasophon.common.model.ServiceInfo;
import com.datasophon.common.model.uni.NexusUri;
import com.datasophon.common.storage.MetaStorage;
import com.datasophon.common.storage.PackageStorage;
import com.datasophon.common.storage.StorageUtils;
import com.datasophon.common.storage.impl.NexusMetaStorage;
import com.datasophon.common.storage.vo.ServiceMetaItem;
import com.datasophon.common.utils.JacksonUtils;
import com.datasophon.common.utils.Md5Utils;
import com.datasophon.common.utils.nexus.NexusFacade;
import com.datasophon.common.utils.nexus.client.RawRepoClient;
import com.datasophon.dao.entity.*;
import com.datasophon.dao.mapper.ClusterInfoMapper;
import com.datasophon.dao.mapper.FrameInfoMapper;
import com.datasophon.dao.mapper.FrameServiceMapper;
import com.datasophon.dao.mapper.ServiceUpgradeAttemptMapper;

import org.apache.ibatis.builder.MapperBuilderAssistant;

import java.io.FileNotFoundException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.env.PropertyResolver;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.core.toolkit.support.SFunction;
import com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper;
import com.baomidou.mybatisplus.extension.conditions.update.LambdaUpdateChainWrapper;
import com.sun.net.httpserver.HttpServer;

import jakarta.validation.Validator;

class DsVersionedDdlPersistenceTest {
    static {
        System.setProperty("commonPropertiesLocation", Path.of("..", "conf", "api.properties").toAbsolutePath().toString());
    }
    private final Map<Integer, FrameServiceEntity> services = new LinkedHashMap<>();
    private final Map<String, FrameServiceRoleEntity> roles = new LinkedHashMap<>();
    private final FrameServiceMapper mapper = mock(FrameServiceMapper.class, CALLS_REAL_METHODS);
    private final ServiceUpgradeAttemptMapper attempts = mock(ServiceUpgradeAttemptMapper.class);
    private final FrameServiceRoleService roleService = mock(FrameServiceRoleService.class);
    private final ClusterServiceInstanceService instances = mock(ClusterServiceInstanceService.class);
    private final ClusterInfoService clusters = mock(ClusterInfoService.class);
    private final PhysicalDdlValidation validation = new PhysicalDdlValidation("enforce");
    private final MetaStorage inlineStorage = mock(MetaStorage.class);
    private final DdlMetaServiceImpl loader = new DdlMetaServiceImpl(validation) {
        @Override
        MetaStorage openMetaStorage() {
            return inlineStorage;
        }
    };
    private FrameServiceServiceImpl service;
    private FrameInfoEntity frame;
    private String targetDdl;

    @Test
    void physicalDefinitionReadReturnsTheSelectedDsVersion() {
        FrameServiceEntity oldVersion = new FrameServiceEntity().setId(81).setServiceName("DS")
                .setServiceVersion("3.4.1").setServiceJson("{\"name\":\"DS\",\"version\":\"3.4.1\"}");
        when(mapper.selectById(81)).thenReturn(oldVersion);
        org.junit.jupiter.api.Assertions.assertEquals(oldVersion.getServiceJson(), loader.getServicePhysicalDdl(81));
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setup() throws Exception {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "test"), FrameServiceEntity.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "test"), ServiceUpgradeAttemptEntity.class);
        service = new FrameServiceServiceImpl() {
            @Override
            public Class<FrameServiceEntity> getEntityClass() {
                return FrameServiceEntity.class;
            }
        };
        ReflectionTestUtils.setField(service, "baseMapper", mapper);
        ReflectionTestUtils.setField(service, "serviceUpgradeAttemptMapper", attempts);
        ReflectionTestUtils.setField(service, "clusterServiceInstanceService", instances);
        ReflectionTestUtils.setField(service, "frameServiceRoleService", roleService);
        when(mapper.selectList(any(Wrapper.class))).thenAnswer(inv -> {
            Wrapper<FrameServiceEntity> query = inv.getArgument(0);
            String sql = query.getSqlSegment();
            Map<String, Object> params = ((com.baomidou.mybatisplus.core.conditions.AbstractWrapper<?, ?, ?>) query).getParamNameValuePairs();
            return services.values().stream()
                    .filter(e -> !sql.contains("service_name")
                            || params.values().stream().anyMatch(v -> v != null && e.getServiceName().equalsIgnoreCase(String.valueOf(v))))
                    .filter(e -> !sql.contains("service_version") || params.containsValue(e.getServiceVersion()))
                    .toList();
        });
        when(mapper.selectById(any(java.io.Serializable.class))).thenAnswer(inv -> services.get(inv.getArgument(0)));
        doAnswer(inv -> services.get(inv.getArgument(0))).when(mapper).selectByIdForUpdate(any(java.io.Serializable.class));
        when(mapper.insert(any(FrameServiceEntity.class))).thenAnswer(inv -> {
            FrameServiceEntity e = inv.getArgument(0);
            e.setId(100 + services.size());
            services.put(e.getId(), e);
            return 1;
        });
        when(mapper.updateById(any(FrameServiceEntity.class))).thenAnswer(inv -> {
            FrameServiceEntity e = inv.getArgument(0);
            services.put(e.getId(), e);
            return 1;
        });
        when(roleService.getServiceRoleByServiceIdAndServiceRoleName(anyInt(), anyString()))
                .thenAnswer(inv -> roles.get(inv.getArgument(0) + ":" + inv.getArgument(1)));
        when(roleService.saveOrUpdate(any(FrameServiceRoleEntity.class))).thenAnswer(inv -> {
            FrameServiceRoleEntity e = inv.getArgument(0);
            roles.put(e.getServiceId() + ":" + e.getServiceRoleName(), e);
            return true;
        });
        Validator validator = mock(Validator.class);
        when(validator.validate(any())).thenReturn(Set.of());
        PropertyResolver properties = mock(PropertyResolver.class);
        when(properties.getProperty(anyString(), eq(boolean.class), eq(false))).thenReturn(false);
        ReflectionTestUtils.setField(loader, "frameServiceService", service);
        ReflectionTestUtils.setField(loader, "roleService", roleService);
        ReflectionTestUtils.setField(loader, "validator", validator);
        ReflectionTestUtils.setField(loader, "transactionManager", metadataTransaction().getTransactionManager());
        ReflectionTestUtils.setField(loader, "propertyResolver", properties);
        ReflectionTestUtils.setField(loader, "clusterInfoService", clusters);
        ReflectionTestUtils.setField(loader, "serviceInstanceService", instances);
        when(clusters.getClusterByFrameCode(anyString())).thenReturn(List.of());
        frame = new FrameInfoEntity();
        frame.setId(1);
        frame.setFrameCode("datacluster-physical");
        Path root = Path.of("..").toAbsolutePath().normalize();
        targetDdl = Files.readString(root.resolve("package/raw/meta/datacluster-physical/DS/3.4.3/service_ddl.json"));
        stubTemplates(inlineStorage);
    }

    private void stubTemplates(MetaStorage storage) throws Exception {
        when(storage.getResourceAsString(any(), startsWith("templates/"), eq(true))).thenReturn("test template");
    }

    @Test
    void reloadCannotRecreateDefinitionAfterConcurrentRemovalAndStorageCleanup() throws Exception {
        var target = loader.loadServicePhysicalDdl(List.of(), frame, "DS", targetDdl, "3.4.3");
        stubDefinitionDeletion(target.getId());
        doAnswer(inv -> services.remove(target.getId()) == null ? 0 : 1).when(mapper).deleteById(target.getId());
        var item = dsItem();
        var storage = mock(MetaStorage.class);
        stubTemplates(storage);
        var remote = new AtomicReference<>(targetDdl);
        when(storage.listService(MetaStorage.PHYSICAL)).thenReturn(List.of(item));
        when(storage.getServiceDdL(item)).thenAnswer(inv -> {
            String content = remote.get();
            if (content == null) {
                throw new java.io.FileNotFoundException("removed DS/3.4.3");
            }
            return content;
        });
        doAnswer(inv -> {
            remote.set(null);
            return null;
        }).when(storage).removeMetaByPath(frame.getFrameCode(), "DS", "3.4.3");

        var scanned = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var frames = mock(FrameInfoService.class);
        when(frames.saveFrameIfAbsent(frame.getFrameCode())).thenAnswer(inv -> {
            scanned.countDown();
            assertTrue(resume.await(5, TimeUnit.SECONDS));
            return frame;
        });
        var reload = new LoadServiceMeta(validation);
        ReflectionTestUtils.setField(reload, "clusterInfoService", clusters);
        ReflectionTestUtils.setField(reload, "frameInfoService", frames);
        ReflectionTestUtils.setField(reload, "ddlMetaService", loader);
        try (var pool = Executors.newSingleThreadExecutor(); var local = mockStatic(StorageUtils.class)) {
            local.when(StorageUtils::getMetaStorage).thenReturn(storage);
            local.when(StorageUtils::getPackageStorage).thenReturn(mock(PackageStorage.class));
            var future = pool.submit(() -> {
                try (var background = mockStatic(StorageUtils.class)) {
                    background.when(StorageUtils::getMetaStorage).thenReturn(storage);
                    return reload.reloadAllMeta();
                }
            });
            try {
                assertTrue(scanned.await(5, TimeUnit.SECONDS));
                verify(storage).getServiceDdL(item);
                assertTrue(service.removeById(target.getId()));
                assertNull(remote.get());
                assertTrue(services.isEmpty());
            } finally {
                resume.countDown();
            }
            var result = future.get(5, TimeUnit.SECONDS);
            assertEquals(0, result.getPhysicalLoaded(), "stale reload recreated DS/3.4.3");
            assertTrue(services.isEmpty());
            assertTrue(result.getCreated().isEmpty());
            assertEquals(1, result.getErrors().size());
            assertTrue(result.getErrors().getFirst().contains(frame.getFrameCode() + "/DS@3.4.3"));
            assertTrue(result.getErrors().getFirst().contains("刷新期间服务定义已删除，请重新刷新。"));
        }
    }

    private void stubFrameLookup() {
        var frames = mock(FrameInfoService.class);
        when(frames.getById(frame.getId())).thenReturn(frame);
        ReflectionTestUtils.setField(loader, "frameInfoService", frames);
    }

    private ServiceMetaItem dsItem() {
        return dsItem("3.4.3");
    }

    private ServiceMetaItem dsItem(String versionPath) {
        var item = new ServiceMetaItem();
        item.setType(MetaStorage.PHYSICAL);
        item.setFramework(frame.getFrameCode());
        item.setServiceName("DS");
        item.setVersionPath(versionPath);
        return item;
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void changedSnapshotRollsBackAndReleasesTheServiceLock(boolean sameVersion) throws Exception {
        var item = dsItem();
        var storage = mock(MetaStorage.class);
        stubTemplates(storage);
        when(storage.getServiceDdL(item)).thenReturn(sameVersion ? targetDdl + " " : targetDdl.replace("3.4.3", "3.4.4"));
        var tx = metadataTransaction();
        var failure = assertThrows(BusinessHintException.class, () -> tx.execute(status -> loader.reloadServicePhysicalDdl(List.of(), frame, item, targetDdl, storage)));
        assertTrue(failure.getMessage().contains("服务定义已变更"));
        verify(mapper, never()).insert(any(FrameServiceEntity.class));
        verifyNoInteractions(roleService);
        var contender = Thread.ofVirtual().start(this::acquireServiceLock);
        contender.join(5000);
        assertFalse(contender.isAlive(), "rollback did not release the service lock");
    }

    @ParameterizedTest
    @ValueSource(strings = {"remove", "reload", "edit"})
    void definitionWritesHoldTheServiceLockThroughAfterCommit(String operation) throws Exception {
        var item = dsItem();
        var storage = mock(MetaStorage.class);
        stubTemplates(storage);
        when(storage.getServiceDdL(item)).thenReturn(targetDdl);
        var target = loader.loadServicePhysicalDdl(List.of(), frame, "DS", targetDdl, item.getVersionPath());
        stubDefinitionDeletion(target.getId());
        var contender = Thread.ofVirtual().unstarted(this::acquireServiceLock);
        try (var local = mockStatic(StorageUtils.class)) {
            local.when(StorageUtils::getMetaStorage).thenReturn(storage);
            local.when(StorageUtils::getPackageStorage).thenReturn(mock(PackageStorage.class));
            var transaction = metadataTransaction();
            if (operation.equals("edit")) {
                stubFrameLookup();
                ReflectionTestUtils.setField(loader, "transactionManager", transaction.getTransactionManager());
                when(storage.readServiceDdlForEdit(item)).thenReturn(targetDdl, targetDdl + " ");
            }
            transaction.executeWithoutResult(status -> {
                // Registered first so the contender must wait even before the cleanup callback starts.
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        contender.start();
                        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                        while (contender.isAlive() && contender.getState() != Thread.State.WAITING && System.nanoTime() < deadline) {
                            Thread.onSpinWait();
                        }
                        assertEquals(Thread.State.WAITING, contender.getState());
                    }
                });
                switch (operation) {
                    case "remove" -> assertTrue(service.removeById(target.getId()));
                    case "edit" -> loader.updateServicePhysicalDdl(target.getId(), targetDdl + " ");
                    default -> assertEquals(target.getId(), loader.reloadServicePhysicalDdl(List.of(), frame, item, targetDdl, storage).getId());
                }
            });
            contender.join(5000);
            assertFalse(contender.isAlive(), "commit did not release the service lock");
            if (operation.equals("remove")) {
                verify(storage).removeMetaByPath(frame.getFrameCode(), "DS", "3.4.3");
            } else if (operation.equals("edit")) {
                verify(storage).saveServiceDdl(item, targetDdl + " ");
            }
        }
    }

    private TransactionTemplate metadataTransaction() {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:ddl-" + UUID.randomUUID());
        return new TransactionTemplate(new DataSourceTransactionManager(db));
    }

    private void acquireServiceLock() {
        ServiceDefinitionMutex.lock(frame.getFrameCode(), "DS");
        ServiceDefinitionMutex.unlock(frame.getFrameCode(), "DS");
    }

    @Test
    void loadsEveryBundledDefinitionWithItsOriginalParametersAndRoles() throws Exception {
        Path root = Path.of("../package/raw/meta/datacluster-physical");
        var entries = OfflineServiceMetadata.scan(root, frame.getFrameCode());
        assertTrue(entries.size() >= 21);
        for (var entry : entries) {
            assertFalse(entry.findings().stream().anyMatch(f -> "ERROR".equals(f.severity())), entry.file());
            Path path = root.resolve(entry.file());
            String raw = Files.readString(path);
            var ddl = JacksonUtils.getInstance().readTree(raw);
            String versionPath = path.getParent().getParent().equals(root) ? "" : entry.version();
            var saved = loader.loadServicePhysicalDdl(List.of(), frame, entry.service(), raw, versionPath);
            assertEquals(raw, saved.getServiceJson());
            assertEquals(ddl.get("version").asText(), saved.getServiceVersion());
            var parameters = JacksonUtils.getInstance().readTree(saved.getServiceConfig());
            assertEquals(ddl.get("parameters").size(), parameters.size(), entry.file());
            for (int i = 0; i < parameters.size(); i++) {
                var input = ddl.get("parameters").get(i);
                assertEquals(input.get("name"), parameters.get(i).get("name"), entry.file());
                assertEquals(input.get("defaultValue"), parameters.get(i).get("defaultValue"), entry.file());
            }
            var files = ServiceConfigUtils.parseConfigFileMap(saved.getConfigFileJson());
            for (var generator : ddl.at("/configWriter/generators")) {
                if (!generator.hasNonNull("conditionalOnProperty")) {
                    assertTrue(files.keySet().stream().anyMatch(g -> g.getFilename().equals(generator.get("filename").asText())), entry.file());
                }
            }
            for (var role : ddl.get("roles")) {
                var row = roles.get(saved.getId() + ":" + role.get("name").asText());
                assertNotNull(row, entry.file());
                var stored = JacksonUtils.getInstance().readTree(row.getServiceRoleJson());
                assertEquals(role.get("name"), stored.get("name"));
                assertEquals(entry.service(), stored.get("parentName").asText());
                assertEquals(role.get("roleType").asText().toLowerCase(Locale.ROOT), stored.get("roleType").asText());
                assertFalse(stored.has("packageName") || stored.has("decompressPackageName"));
            }
        }
    }

    @Test
    void collectorReloadPersistsFlatSourceAndVersionedTarget() throws Exception {
        var reload = new LoadServiceMeta(validation);
        var frames = mock(FrameInfoService.class);
        when(frames.saveFrameIfAbsent(frame.getFrameCode())).thenReturn(frame);
        ReflectionTestUtils.setField(reload, "clusterInfoService", clusters);
        ReflectionTestUtils.setField(reload, "variableService", mock(ClusterVariableService.class));
        ReflectionTestUtils.setField(reload, "frameInfoService", frames);
        ReflectionTestUtils.setField(reload, "ddlMetaService", loader);
        var storage = mock(MetaStorage.class);
        stubTemplates(storage);
        var items = new ArrayList<ServiceMetaItem>();
        Path root = Path.of("../package/raw/meta/datacluster-physical/OTELCOLLECTOR");
        try (var paths = Files.walk(root, 2)) {
            for (Path ddl : paths.filter(path -> path.endsWith("service_ddl.json")).sorted().toList()) {
                var item = new ServiceMetaItem();
                item.setFramework(frame.getFrameCode());
                item.setServiceName("OTELCOLLECTOR");
                if (!ddl.getParent().equals(root)) {
                    item.setVersionPath(ddl.getParent().getFileName().toString());
                }
                items.add(item);
                when(storage.getServiceDdL(item)).thenReturn(Files.readString(ddl));
            }
        }
        when(storage.listService(MetaStorage.PHYSICAL)).thenReturn(items);
        try (var mocked = mockStatic(StorageUtils.class)) {
            mocked.when(StorageUtils::getMetaStorage).thenReturn(storage);
            var result = reload.reloadAllMeta();
            assertEquals(List.of(), result.getErrors());
            assertEquals(2, result.getPhysicalLoaded());
        }
        assertEquals(2, services.size());
        var paths = new HashMap<String, String>();
        services.values().forEach(row -> paths.put(row.getServiceVersion(), row.getMetaPath()));
        assertEquals(Map.of("0.156.0", "", "0.157.0", "0.157.0"), paths);
    }

    @Test
    void newVersionPreservesEverySourceFieldAndRoleAndReloadsIdempotently() {
        String sourceDdl = targetDdl.replace("3.4.3", "3.4.1");
        FrameServiceEntity source = loader.loadServicePhysicalDdl(List.of(), frame, "DS", sourceDdl);
        String sourceSnapshot = JacksonUtils.write(source);
        Map<String, String> roleSnapshots = new LinkedHashMap<>();
        roles.forEach((k, v) -> roleSnapshots.put(k, JacksonUtils.write(v)));
        FrameServiceEntity target = loader.loadServicePhysicalDdl(List.of(), frame, "DS", targetDdl);
        assertNotEquals(source.getId(), target.getId());
        assertEquals(sourceSnapshot, JacksonUtils.write(services.get(source.getId())));
        roleSnapshots.forEach((k, snapshot) -> assertEquals(snapshot, JacksonUtils.write(roles.get(k))));
        assertEquals("3.4.3", target.getServiceVersion());
        int count = roles.size();
        assertEquals(target.getId(), loader.loadServicePhysicalDdl(List.of(), frame, "DS", targetDdl).getId());
        assertEquals(2, services.size());
        assertEquals(count, roles.size());
        verifyNoInteractions(instances);
    }

    @Test
    void sameTargetVersionConfigChangeDoesNotRewriteOlderInstanceConfig() {
        FrameServiceEntity source = loader.loadServicePhysicalDdl(List.of(), frame, "DS", targetDdl.replace("3.4.3", "3.4.1"));
        FrameServiceEntity target = loader.loadServicePhysicalDdl(List.of(), frame, "DS", targetDdl);
        ClusterInfoEntity cluster = new ClusterInfoEntity();
        cluster.setId(1);
        cluster.setClusterFrame(frame.getFrameCode());
        ClusterServiceInstanceEntity instance = new ClusterServiceInstanceEntity();
        instance.setId(29);
        instance.setServiceName("DS");
        instance.setFrameServiceId(source.getId());
        when(clusters.getClusterByFrameCode(frame.getFrameCode())).thenReturn(List.of(cluster));
        when(instances.getServiceInstanceByClusterIdAndServiceName(1, "DS")).thenReturn(instance);
        String changed = targetDdl.replace("${ROOT.Rustfs.access_key}", "changed-default");
        assertEquals(target.getId(), loader.loadServicePhysicalDdl(List.of(), frame, "DS", changed).getId());
        assertEquals(source.getId(), instance.getFrameServiceId());
        assertEquals("3.4.1", source.getServiceVersion());
    }

    @Test
    void loadingTargetKeepsExistingInstanceHomeBoundToItsSourceDefinition() {
        FrameServiceEntity source = loader.loadServicePhysicalDdl(List.of(), frame, "DS", targetDdl.replace("3.4.3", "3.4.1"));
        ClusterInfoEntity cluster = new ClusterInfoEntity();
        cluster.setId(1);
        cluster.setClusterFrame(frame.getFrameCode());
        ClusterServiceInstanceEntity instance = new ClusterServiceInstanceEntity();
        instance.setId(29);
        instance.setServiceName("DS");
        instance.setFrameServiceId(source.getId());
        when(instances.getServiceInstanceByClusterIdAndServiceName(1, "DS")).thenReturn(instance);
        loader.loadServicePhysicalDdl(List.of(cluster), frame, "DS", targetDdl);
        assertTrue(com.datasophon.api.load.GlobalVariables.getValue(1, "ROOT.DS.INSTALL_PATH").endsWith("apache-dolphinscheduler-3.4.1-bin"));
        assertEquals(source.getId(), instance.getFrameServiceId());
    }

    @Test
    void anyPhysicalServiceLoadsMultipleVersionsWithoutOverwritingAndPreservesBoundInstance() {
        String apisixV1Ddl = targetDdl.replace("\"DS\"", "\"APISIX\"")
                .replace("apache-dolphinscheduler-3.4.3-bin", "apisix-3.8.0")
                .replace("3.4.3", "3.8.0");
        String apisixV2Ddl = targetDdl.replace("\"DS\"", "\"APISIX\"")
                .replace("apache-dolphinscheduler-3.4.3-bin", "apisix-3.11.0")
                .replace("3.4.3", "3.11.0");
        FrameServiceEntity dsV1 = loader.loadServicePhysicalDdl(List.of(), frame, "DS", targetDdl.replace("3.4.3", "3.4.1"));
        FrameServiceEntity apisixV1 = loader.loadServicePhysicalDdl(List.of(), frame, "APISIX", apisixV1Ddl);

        ClusterInfoEntity cluster = new ClusterInfoEntity();
        cluster.setId(1);
        cluster.setClusterFrame(frame.getFrameCode());
        ClusterServiceInstanceEntity apisixInstance = new ClusterServiceInstanceEntity();
        apisixInstance.setId(35);
        apisixInstance.setServiceName("APISIX");
        apisixInstance.setFrameServiceId(apisixV1.getId());
        when(clusters.getClusterByFrameCode(frame.getFrameCode())).thenReturn(List.of(cluster));
        when(instances.getServiceInstanceByClusterIdAndServiceName(1, "APISIX")).thenReturn(apisixInstance);

        FrameServiceEntity apisixV2 = loader.loadServicePhysicalDdl(List.of(cluster), frame, "APISIX", apisixV2Ddl);
        FrameServiceEntity dsV2 = loader.loadServicePhysicalDdl(List.of(cluster), frame, "DS", targetDdl);

        assertNotEquals(apisixV1.getId(), apisixV2.getId());
        assertNotEquals(dsV1.getId(), dsV2.getId());
        assertEquals(4, services.size());
        assertEquals("3.8.0", services.get(apisixV1.getId()).getServiceVersion());
        assertEquals("3.11.0", services.get(apisixV2.getId()).getServiceVersion());
        assertEquals(apisixV1.getId(), apisixInstance.getFrameServiceId());
        assertTrue(com.datasophon.api.load.GlobalVariables.getValue(1, "ROOT.APISIX.INSTALL_PATH").endsWith("apisix-3.8.0"));
    }

    @Test
    void deletingVersionedDefinitionProtectsSharedPackagesAndSiblingMeta() throws Exception {
        String ddlV1 = targetDdl.replace("\"DS\"", "\"APISIX\"").replace("3.4.3", "3.8.0");
        String ddlV2 = targetDdl.replace("\"DS\"", "\"APISIX\"").replace("3.4.3", "3.11.0")
                .replace("apache-dolphinscheduler-3.4.3-bin.tar.gz", "apisix-3.11.0.tar.gz")
                .replace("apache-dolphinscheduler-3.4.3-bin", "apisix-3.11.0");
        FrameServiceEntity v1 = loader.loadServicePhysicalDdl(List.of(), frame, "APISIX", ddlV1);
        FrameServiceEntity v2 = loader.loadServicePhysicalDdl(List.of(), frame, "APISIX", ddlV2, "3.11.0");
        // 让另外一个服务也引用 v2 的主包，验证跨定义共享包保护
        FrameServiceEntity sibling = new FrameServiceEntity()
                .setId(999)
                .setFrameCode(frame.getFrameCode())
                .setServiceName("GATEWAY_MIRROR")
                .setServiceVersion("1.0.0")
                .setArch("{\"common\":{\"packageName\":\"apisix-3.11.0.tar.gz\",\"decompressPackageName\":\"apisix-3.11.0\"}}");
        services.put(sibling.getId(), sibling);

        stubDeletionFromServiceMap(v2.getId());

        MetaStorage metaStorage = mock(MetaStorage.class);
        when(metaStorage.getServiceDdL(any())).thenReturn(ddlV2);
        PackageStorage packageStorage = mock(PackageStorage.class);
        try (var storageUtils = mockStatic(StorageUtils.class)) {
            storageUtils.when(StorageUtils::getMetaStorage).thenReturn(metaStorage);
            storageUtils.when(StorageUtils::getPackageStorage).thenReturn(packageStorage);

            assertTrue(service.removeById(v2.getId()));

            // 同服务还有 v1，仅删版本路径，不删整个 APISIX 目录
            verify(metaStorage).removeMetaByPath(frame.getFrameCode(), "APISIX", "3.11.0");
            verify(metaStorage, never()).removePhysicalMeta(frame.getFrameCode(), "APISIX");
            // apisix-3.11.0.tar.gz 仍被 sibling 引用，不得删除
            verify(packageStorage, never()).deletePackage("apisix-3.11.0.tar.gz");
        }
        assertNotNull(services.get(v1.getId()));
    }

    @ParameterizedTest
    @CsvSource({
            "success, new, new, ok",
            "http403, old, old, 仍为原内容",
            "http404, old, old, 仍为原内容",
            "http409, old, old, 仍为原内容",
            "http500, old, old, 仍为原内容",
            "disconnect, old, old, 仍为原内容",
            "lostAck, old, new, 已是提交内容",
            "wrongContent, old, other, 内容不一致",
            "readFailed, old, new, 无法确认",
            "commitRejected, old, new, 数据库已回滚",
            "commitUnknown, new, new, 数据库提交结果未确认",
            "cacheFailed, new, new, 缓存更新异常"
    })
    void physicalEditVerifiesOnePutAndReportsPartialFailure(String scenario, String expectedDb,
                                                            String expectedRemote, String hint) throws Exception {
        stubFrameLookup();
        var initial = loader.loadServicePhysicalDdl(List.of(), frame, "DS", targetDdl, "3.4.3");
        String edited = targetDdl.replace("调度组件", "edited-definition-probe");
        assertNotEquals(targetDdl, edited);
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:edit-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        var jdbc = new JdbcTemplate(db);
        jdbc.execute("create table ddl_probe (id int primary key, content clob)");
        jdbc.update("insert into ddl_probe values (?, ?)", initial.getId(), targetDdl);
        doAnswer(inv -> {
            FrameServiceEntity row = inv.getArgument(0);
            return jdbc.update("update ddl_probe set content=? where id=?", row.getServiceJson(), row.getId());
        }).when(mapper).updateById(any(FrameServiceEntity.class));
        var manager = new DataSourceTransactionManager(db) {
            @Override
            protected void doCommit(DefaultTransactionStatus status) {
                if (scenario.equals("commitRejected")) {
                    throw new TransactionSystemException("injected commit rejection");
                }
                super.doCommit(status);
                if (scenario.equals("cacheFailed")) {
                    doThrow(new IllegalStateException("cache read failed")).when(mapper).selectList(any(Wrapper.class));
                }
                if (scenario.equals("commitUnknown")) {
                    throw new TransactionSystemException("injected lost commit acknowledgement");
                }
            }
        };
        manager.setRollbackOnCommitFailure(scenario.equals("commitRejected"));
        var remote = new AtomicReference<>(targetDdl);
        var readUnavailable = new java.util.concurrent.atomic.AtomicBoolean();
        var trace = new CopyOnWriteArrayList<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String path = "/repository/raw/meta/" + frame.getFrameCode() + "/DS/3.4.3/service_ddl.json";
        server.createContext("/", exchange -> {
            try (exchange) {
                String method = exchange.getRequestMethod();
                trace.add(method + " " + exchange.getRequestURI());
                String content = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String reply = "untrusted-response";
                int status = 500;
                if ("GET".equals(method) && !readUnavailable.get()) {
                    reply = remote.get();
                    status = 200;
                } else if ("PUT".equals(method)) {
                    if (scenario.equals("disconnect")) {
                        return;
                    }
                    if (scenario.startsWith("http")) {
                        status = Integer.parseInt(scenario.substring(4));
                    } else {
                        remote.set(scenario.equals("wrongContent") ? "other" : content);
                        if (scenario.equals("lostAck")) {
                            return;
                        }
                        readUnavailable.set(scenario.equals("readFailed"));
                        exchange.sendResponseHeaders(204, -1);
                        return;
                    }
                }
                byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try (var local = mockStatic(StorageUtils.class); var facade = mockStatic(NexusFacade.class)) {
            var uri = new NexusUri();
            uri.setUri("http://127.0.0.1:" + server.getAddress().getPort());
            facade.when(NexusFacade::getNexusUri).thenReturn(uri);
            var raw = new RawRepoClient("raw");
            facade.when(NexusFacade::getRawRepoClient).thenReturn(raw);
            facade.when(NexusFacade::getCommonClient).thenReturn(raw);
            var storage = new NexusMetaStorage();
            local.when(StorageUtils::getMetaStorage).thenReturn(storage);
            ReflectionTestUtils.setField(loader, "transactionManager", manager);
            org.junit.jupiter.api.function.Executable save = () -> loader.updateServicePhysicalDdl(initial.getId(), edited);
            if ("ok".equals(hint)) {
                assertDoesNotThrow(save);
            } else {
                var error = assertThrows(BusinessException.class, save);
                assertTrue(error.getMessage().contains(hint), error::getMessage);
                assertFalse(error.getMessage().contains("untrusted-response"));
                if (scenario.startsWith("http")) {
                    assertTrue(error.getMessage().contains("HTTP " + scenario.substring(4)));
                }
            }
            assertEquals(List.of("GET " + path, "GET " + path.replace("service_ddl.json", "templates/dolphinscheduler_env.ftl"),
                    "PUT " + path, "GET " + path), trace);
            verify(mapper).updateById(any(FrameServiceEntity.class));
            String cached = ServiceInfoMap.get(frame.getFrameCode() + "_DS").getDescription();
            assertEquals("ok".equals(hint) ? "edited-definition-probe" : "调度组件", cached);
            String query = "select content from ddl_probe where id=?";
            String stored = jdbc.queryForObject(query, String.class, initial.getId());
            assertEquals(expectedDb.equals("new") ? edited : targetDdl, stored);
            assertEquals(switch (expectedRemote) {
                case "new" -> edited;
                case "old" -> targetDdl;
                default -> "other";
            }, remote.get());
            if (expectedRemote.equals("new") && expectedDb.equals("old")) {
                // Simulate a fresh read of the rolled-back row, then run the regular reload transaction.
                initial.setServiceJson(stored);
                initial.setServiceJsonMd5(Md5Utils.md5Hex(stored));
                var reload = new TransactionTemplate(new DataSourceTransactionManager(db));
                Runnable refresh = () -> reload.executeWithoutResult(status -> loader.reloadServicePhysicalDdl(List.of(), frame, dsItem(), remote.get(), storage));
                if (readUnavailable.get()) {
                    assertTrue(assertThrows(BusinessHintException.class, refresh::run).getMessage().contains("TEMPLATE_READ_FAILED"));
                    assertEquals(targetDdl, jdbc.queryForObject(query, String.class, initial.getId()));
                    readUnavailable.set(false);
                }
                refresh.run();
                assertEquals(edited, jdbc.queryForObject(query, String.class, initial.getId()));
                assertEquals("GET " + path, trace.getLast());
            }
        } finally {
            server.stop(0);
            jdbc.execute("shutdown");
        }
    }

    @Test
    void refreshRestoresMissingDdlSnapshotBeforeEditingEvenWithUnchangedDigest() throws Exception {
        var initial = loader.loadServicePhysicalDdl(List.of(), frame, "DS", targetDdl, "3.4.3");
        initial.setServiceJson(null);
        stubFrameLookup();
        var storage = mock(MetaStorage.class);
        stubTemplates(storage);
        when(storage.getServiceDdL(dsItem())).thenReturn(targetDdl);
        when(storage.readServiceDdlForEdit(dsItem())).thenReturn(targetDdl);
        try (var local = mockStatic(StorageUtils.class)) {
            local.when(StorageUtils::getMetaStorage).thenReturn(storage);
            assertThrows(BusinessHintException.class, () -> loader.updateServicePhysicalDdl(initial.getId(), targetDdl));
            verify(storage, never()).saveServiceDdl(any(), any());
            loader.reloadServicePhysicalDdl(List.of(), frame, dsItem(), targetDdl, storage);
            verify(mapper).updateById(any(FrameServiceEntity.class));
            assertEquals(targetDdl, initial.getServiceJson());
            loader.updateServicePhysicalDdl(initial.getId(), targetDdl);
            verify(storage).saveServiceDdl(dsItem(), targetDdl);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "wrongVersion", "drift", "unavailable"})
    void editRefusesToOverwriteChangedOrUnavailableRemote(String scenario) throws Exception {
        stubFrameLookup();
        var initial = loader.loadServicePhysicalDdl(List.of(), frame, "DS", targetDdl, "3.4.3");
        var storage = mock(MetaStorage.class);
        stubTemplates(storage);
        when(storage.readServiceDdlForEdit(dsItem())).thenAnswer(inv -> switch (scenario) {
            case "missing" -> throw new java.io.FileNotFoundException();
            case "wrongVersion" -> targetDdl.replace("3.4.3", "3.4.4");
            case "drift" -> targetDdl + " ";
            default -> throw new IllegalStateException("untrusted-response");
        });
        try (var local = mockStatic(StorageUtils.class)) {
            local.when(StorageUtils::getMetaStorage).thenReturn(storage);
            RuntimeException error = assertThrows(RuntimeException.class, () -> loader.updateServicePhysicalDdl(initial.getId(), targetDdl + "\n"));
            assertTrue(error.getMessage().contains("Nexus"));
            assertFalse(error.getMessage().contains("untrusted-response"));
            verify(storage, never()).saveServiceDdl(any(), any());
            verify(mapper, never()).updateById(any(FrameServiceEntity.class));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rejectedDatabaseWriteMustNotUpload(boolean roleWrite) throws Exception {
        stubFrameLookup();
        var initial = loader.loadServicePhysicalDdl(List.of(), frame, "DS", targetDdl, "3.4.3");
        if (roleWrite) {
            doReturn(false).when(roleService).saveOrUpdate(any(FrameServiceRoleEntity.class));
        } else {
            doReturn(0).when(mapper).updateById(any(FrameServiceEntity.class));
        }
        var storage = mock(MetaStorage.class);
        stubTemplates(storage);
        when(storage.readServiceDdlForEdit(dsItem())).thenReturn(targetDdl);
        try (var local = mockStatic(StorageUtils.class)) {
            local.when(StorageUtils::getMetaStorage).thenReturn(storage);
            assertThrows(BusinessException.class, () -> loader.updateServicePhysicalDdl(initial.getId(), targetDdl + " "));
            verify(storage, never()).saveServiceDdl(any(), any());
            var contender = Thread.ofVirtual().start(this::acquireServiceLock);
            contender.join(5000);
            assertFalse(contender.isAlive(), "failed edit kept the service lock");
        }
    }

    @Test
    void editingAndReadingDefinitionsUsePersistedFlatAndVersionPaths() throws Exception {
        stubFrameLookup();
        when(clusters.list()).thenReturn(List.of());
        String oldDdl = targetDdl.replace("3.4.3", "3.4.1");
        FrameServiceEntity older = loader.loadServicePhysicalDdl(List.of(), frame, "DS", oldDdl);
        FrameServiceEntity newer = loader.loadServicePhysicalDdl(List.of(), frame, "DS", targetDdl, "3.4.3");
        MetaStorage storage = mock(MetaStorage.class);
        stubTemplates(storage);
        var oldItem = dsItem("");
        var newItem = dsItem();
        try (var storageUtils = mockStatic(StorageUtils.class)) {
            storageUtils.when(StorageUtils::getMetaStorage).thenReturn(storage);
            when(storage.readServiceDdlForEdit(oldItem)).thenReturn(oldDdl);
            when(storage.readServiceDdlForEdit(newItem)).thenReturn(targetDdl);
            loader.updateServicePhysicalDdl(older.getId(), oldDdl);
            loader.updateServicePhysicalDdl(newer.getId(), targetDdl);
            verify(storage).saveServiceDdl(oldItem, oldDdl);
            verify(storage).saveServiceDdl(newItem, targetDdl);
            older.setServiceJson(null);
            newer.setServiceJson(null);
            when(storage.getServiceDdL(oldItem)).thenReturn(oldDdl);
            when(storage.getServiceDdL(newItem)).thenReturn(targetDdl);
            assertEquals(oldDdl, loader.getServicePhysicalDdl(older.getId()));
            assertEquals(targetDdl, loader.getServicePhysicalDdl(newer.getId()));

            stubDefinitionDeletion(older.getId());
            doAnswer(inv -> 1).when(mapper).deleteById(eq(older.getId()));
            assertTrue(service.removeById(older.getId()));
            verify(storage).removeFlatPhysicalDdl(frame.getFrameCode(), "DS");
            verify(storage, never()).removeMetaByPath(frame.getFrameCode(), "DS", "3.4.3");
        }
    }

    @Test
    void deletingStaleFlatDefinitionKeepsFlatDdlOwnedByNewerVersion() throws Exception {
        // 历史上平铺 DDL 被原地改版本号：两行都是空 metaPath，平铺文件里存的是新版本
        String oldDdl = targetDdl.replace("3.4.3", "3.4.1");
        FrameServiceEntity older = loader.loadServicePhysicalDdl(List.of(), frame, "DS", oldDdl);
        loader.loadServicePhysicalDdl(List.of(), frame, "DS", targetDdl);
        stubDeletionFromServiceMap(older.getId());

        MetaStorage metaStorage = mock(MetaStorage.class);
        when(metaStorage.getServiceDdL(any())).thenReturn(targetDdl);
        try (var storageUtils = mockStatic(StorageUtils.class)) {
            storageUtils.when(StorageUtils::getMetaStorage).thenReturn(metaStorage);
            storageUtils.when(StorageUtils::getPackageStorage).thenReturn(mock(PackageStorage.class));

            assertTrue(service.removeById(older.getId()));

            verify(metaStorage, never()).removeFlatPhysicalDdl(anyString(), anyString());
            verify(metaStorage, never()).removeMetaByPath(anyString(), anyString(), any());
        }
    }

    @Test
    void activeAttemptKeepsSourceAndTargetDefinitionsAndTheirRolesUnchanged() {
        String sourceDdl = targetDdl.replace("3.4.3", "3.4.1");
        FrameServiceEntity source = loader.loadServicePhysicalDdl(List.of(), frame, "DS", sourceDdl);
        FrameServiceEntity target = loader.loadServicePhysicalDdl(List.of(), frame, "DS", targetDdl);
        pinActiveUpgrade(source, target);
        Map<Integer, String> digests = Map.of(source.getId(), source.getServiceJsonMd5(), target.getId(), target.getServiceJsonMd5());
        clearInvocations(mapper, roleService, attempts);

        assertThrows(BusinessHintException.class,
                () -> loader.loadServicePhysicalDdl(List.of(), frame, "DS", sourceDdl + "\n "));
        assertThrows(BusinessHintException.class,
                () -> loader.loadServicePhysicalDdl(List.of(), frame, "DS", targetDdl + "\n "));
        assertEquals(target.getId(), loader.loadServicePhysicalDdl(List.of(), frame, "DS", targetDdl).getId());
        assertThrows(BusinessHintException.class,
                () -> loader.loadServicePhysicalDdl(List.of(), frame, "ds", sourceDdl.replace("\"DS\"", "\"ds\"")));

        var lockOrder = inOrder(mapper, attempts);
        lockOrder.verify(mapper).selectByIdForUpdate(source.getId());
        lockOrder.verify(attempts).selectList(any());
        lockOrder.verify(mapper, times(2)).selectByIdForUpdate(target.getId());
        assertEquals(digests.get(source.getId()), source.getServiceJsonMd5());
        assertEquals(digests.get(target.getId()), target.getServiceJsonMd5());
        verify(mapper, never()).updateById(any(FrameServiceEntity.class));
        verifyNoInteractions(roleService);
    }

    @Test
    void activeSourceAndTargetCannotBeDeletedAndTargetCannotBeEdited() {
        FrameServiceEntity source = loader.loadServicePhysicalDdl(List.of(), frame, "DS", targetDdl.replace("3.4.3", "3.4.1"));
        FrameServiceEntity target = loader.loadServicePhysicalDdl(List.of(), frame, "DS", targetDdl);
        pinActiveUpgrade(source, target);
        stubDefinitionDeletion(source.getId());
        stubDefinitionDeletion(target.getId());
        clearInvocations(mapper, roleService);

        assertThrows(BusinessHintException.class, () -> service.removeById(source.getId()));
        assertThrows(BusinessHintException.class, () -> service.removeById(target.getId()));
        assertThrows(BusinessHintException.class, () -> loader.updateServicePhysicalDdl(target.getId(), targetDdl));

        verify(mapper, never()).deleteById(any(java.io.Serializable.class));
        verifyNoInteractions(roleService);
    }

    @Test
    void directEditCannotWriteAnotherDsVersionThroughTheSelectedDefinitionId() {
        FrameServiceEntity source = loader.loadServicePhysicalDdl(List.of(), frame, "DS", targetDdl.replace("3.4.3", "3.4.1"));
        clearInvocations(mapper, roleService);

        BusinessHintException error = assertThrows(BusinessHintException.class,
                () -> loader.updateServicePhysicalDdl(source.getId(), targetDdl));

        assertTrue(error.getMessage().contains("保持版本一致"));
        assertEquals(1, services.size());
        verify(mapper, never()).insert(any(FrameServiceEntity.class));
        verify(mapper, never()).updateById(any(FrameServiceEntity.class));
        verifyNoInteractions(roleService);
    }

    @Test
    void deletingDefinitionDefersNexusCleanupUntilCommit() throws FileNotFoundException {
        FrameServiceEntity target = loader.loadServicePhysicalDdl(List.of(), frame, "DS", targetDdl);
        var roleRemoval = stubDefinitionDeletion(target.getId());
        MetaStorage metaStorage = mock(MetaStorage.class);
        when(metaStorage.getServiceDdL(any())).thenReturn(targetDdl);
        PackageStorage packageStorage = mock(PackageStorage.class);

        TransactionSynchronizationManager.initSynchronization();
        try (var storageUtils = mockStatic(StorageUtils.class)) {
            storageUtils.when(StorageUtils::getMetaStorage).thenReturn(metaStorage);
            storageUtils.when(StorageUtils::getPackageStorage).thenReturn(packageStorage);

            assertTrue(service.removeById(target.getId()));
            verify(roleRemoval).remove();
            // 事务未提交前不得触碰不可回滚的外部存储
            verifyNoInteractions(metaStorage, packageStorage);

            TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);
            verify(metaStorage).removeMetaByPath(frame.getFrameCode(), "DS", "");
            verify(packageStorage).deletePackage("apache-dolphinscheduler-3.4.3-bin.tar.gz");
        } finally {
            completeCommittedTransaction();
        }
    }

    @Test
    void deletingLastFlatDefinitionChecksRemoteVersionBeforeRemovingItsPath() throws FileNotFoundException {
        var target = loader.loadServicePhysicalDdl(List.of(), frame, "DS", targetDdl);
        stubDefinitionDeletion(target.getId());
        var flat = dsItem("");
        var metaStorage = mock(MetaStorage.class);
        when(metaStorage.getServiceDdL(flat)).thenReturn(targetDdl);
        try (var storageUtils = mockStatic(StorageUtils.class)) {
            storageUtils.when(StorageUtils::getMetaStorage).thenReturn(metaStorage);
            storageUtils.when(StorageUtils::getPackageStorage).thenReturn(mock(PackageStorage.class));

            assertTrue(service.removeById(target.getId()));

            var order = inOrder(metaStorage);
            order.verify(metaStorage).getServiceDdL(flat);
            order.verify(metaStorage).removeMetaByPath(frame.getFrameCode(), "DS", "");
            verifyNoMoreInteractions(metaStorage);
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"{\"version\":\"3.4.4\"}", "", "invalid JSON", "{}"})
    void deletingLastFlatDefinitionKeepsChangedOrUnverifiableDdl(String remoteDdl) throws FileNotFoundException {
        var target = loader.loadServicePhysicalDdl(List.of(), frame, "DS", targetDdl);
        stubDefinitionDeletion(target.getId());
        var metaStorage = mock(MetaStorage.class);
        if (remoteDdl == null) {
            when(metaStorage.getServiceDdL(any())).thenThrow(new FileNotFoundException());
        } else {
            when(metaStorage.getServiceDdL(any())).thenReturn(remoteDdl);
        }
        try (var storageUtils = mockStatic(StorageUtils.class)) {
            storageUtils.when(StorageUtils::getMetaStorage).thenReturn(metaStorage);
            storageUtils.when(StorageUtils::getPackageStorage).thenReturn(mock(PackageStorage.class));

            assertTrue(service.removeById(target.getId()));

            verify(metaStorage, never()).removeMetaByPath(any(), any(), any());
            verify(metaStorage, never()).removeFlatPhysicalDdl(any(), any());
            verify(metaStorage).getServiceDdL(any());
        }
    }

    @Test
    void deletingLastFlatDefinitionSkipsCleanupIfSameVersionReloadedBeforeCommit() {
        var target = loader.loadServicePhysicalDdl(List.of(), frame, "DS", targetDdl);
        stubDefinitionDeletion(target.getId());
        var metaStorage = mock(MetaStorage.class);
        try (var storageUtils = mockStatic(StorageUtils.class)) {
            storageUtils.when(StorageUtils::getMetaStorage).thenReturn(metaStorage);
            storageUtils.when(StorageUtils::getPackageStorage).thenReturn(mock(PackageStorage.class));

            metadataTransaction().executeWithoutResult(status -> {
                assertTrue(service.removeById(target.getId()));
                services.remove(target.getId());
                var reloaded = new FrameServiceEntity().setId(9988).setFrameId(frame.getId())
                        .setFrameCode(frame.getFrameCode()).setServiceName("DS").setServiceVersion("3.4.3").setMetaPath("");
                services.put(reloaded.getId(), reloaded);
            });

            verifyNoInteractions(metaStorage);
        }
    }

    @Test
    void releaseVersionOutranksPrereleaseAtEveryCompareSite() throws Exception {
        assertTrue(FrameServiceMapper.compareVersions("1.2.0", "1.2.0-rc1") > 0);
        assertTrue(FrameServiceMapper.compareVersions("1.0.99999999999999999999", "1.0.100000000000000000000") < 0);

        FrameServiceEntity prerelease = new FrameServiceEntity().setId(1).setFrameCode("frm").setServiceName("CMP")
                .setServiceVersion("1.2.0-rc1");
        FrameServiceEntity release = new FrameServiceEntity().setId(2).setFrameCode("frm").setServiceName("CMP")
                .setServiceVersion("1.2.0");
        services.put(prerelease.getId(), prerelease);
        services.put(release.getId(), release);
        assertEquals("1.2.0", service.getNewestDefByName("frm", "CMP").getServiceVersion());

        assertTrue(invokeCompare("1.2.0", "1.2.0-rc1", ClusterServiceInstanceServiceImpl.class) > 0);
        assertTrue(invokeCompare("1.0.99999999999999999999", "1.0.100000000000000000000",
                ClusterServiceInstanceServiceImpl.class) < 0);
        assertTrue(invokeCompare("1.2.0", "1.2.0-rc1", ServiceUpgradeAdmissionServiceImpl.class) > 0);
        assertEquals(0, invokeCompare(null, null, ServiceUpgradeAdmissionServiceImpl.class));
    }

    @ParameterizedTest
    @CsvSource({"9, cache-frame, true", "8, rollback-frame, false"})
    void transactionPublishesStaticCachesOnlyOnCommit(int id, String frameCode, boolean commit) {
        FrameInfoEntity isolated = new FrameInfoEntity();
        isolated.setId(id);
        isolated.setFrameCode(frameCode);
        String infoKey = frameCode + "_DS";
        TransactionSynchronizationManager.initSynchronization();
        try {
            loader.loadServicePhysicalDdl(List.of(), isolated, "DS", targetDdl);
            assertNull(ServiceInfoMap.get(infoKey));
            assertNull(PackageUtils.getServiceDcPackageName(frameCode, "DS"));

            if (commit) {
                TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);
                completeCommittedTransaction();
                ServiceInfo cached = ServiceInfoMap.get(infoKey);
                assertNotNull(cached);
                assertEquals("3.4.3", cached.getVersion());
                assertNotNull(PackageUtils.getServiceDcPackageName(frameCode, "DS"));
            } else {
                TransactionSynchronizationManager.getSynchronizations().forEach(sync -> sync.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
                TransactionSynchronizationManager.clearSynchronization();
                assertNull(ServiceInfoMap.get(infoKey));
                assertNull(PackageUtils.getServiceDcPackageName(frameCode, "DS"));
            }
        } finally {
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.clearSynchronization();
            }
            clearDsCaches(frameCode);
        }
    }

    private static void completeCommittedTransaction() {
        try {
            TransactionSynchronizationManager.getSynchronizations().forEach(sync -> sync.afterCompletion(TransactionSynchronization.STATUS_COMMITTED));
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    private static void clearDsCaches(String frameCode) {
        String infoKey = frameCode + "_DS";
        ServiceInfoMap.remove(infoKey);
        ServiceRoleMap.removeByService(frameCode, "DS");
        ServiceConfigMap.remove(infoKey + "_config");
        ServiceConfigFileMap.remove(infoKey + "_config_file");
        PackageUtils.removeServicePackageName(frameCode, "DS");
    }

    @Test
    void deletingHigherVersionRefillsCachesFromTheRemainingDefinition() throws Exception {
        FrameServiceEntity older = loader.loadServicePhysicalDdl(List.of(), frame, "DS", targetDdl.replace("3.4.3", "3.4.1"));
        FrameServiceEntity newer = loader.loadServicePhysicalDdl(List.of(), frame, "DS", targetDdl);
        String infoKey = frame.getFrameCode() + "_DS";
        assertEquals("3.4.3", ServiceInfoMap.get(infoKey).getVersion());
        ServiceRoleMap.put(frame.getFrameCode() + "_DS_ObsoleteRole", new com.datasophon.common.model.ServiceRoleInfo());
        String clusterConfigKey = "sandbox_DS_config";
        ServiceConfigMap.put(clusterConfigKey, List.of(new ServiceConfig()));

        ClusterInfoEntity cluster = new ClusterInfoEntity();
        cluster.setId(71);
        cluster.setClusterFrame(frame.getFrameCode());
        ClusterInfoMapper clusterInfos = mock(ClusterInfoMapper.class);
        when(clusterInfos.selectList(any())).thenReturn(List.of(cluster));
        FrameInfoMapper frames = mock(FrameInfoMapper.class);
        when(frames.getFrameInfoByFrameCode(frame.getFrameCode())).thenReturn(frame);
        ReflectionTestUtils.setField(service, "clusterInfoMapper", clusterInfos);
        ReflectionTestUtils.setField(service, "frameInfoMapper", frames);
        ReflectionTestUtils.setField(service, "ddlMetaService", loader);
        ClusterServiceInstanceEntity installed = new ClusterServiceInstanceEntity();
        installed.setFrameServiceId(older.getId());
        installed.setServiceName("DS");
        when(instances.getServiceInstanceByClusterIdAndServiceName(71, "DS")).thenReturn(installed);
        GlobalVariables.putValue(71, "ROOT.DS.INSTALL_PATH", Constants.INSTALL_PATH + "/stale-higher");
        stubDefinitionDeletion(newer.getId());

        TransactionSynchronizationManager.initSynchronization();
        try (var storageUtils = mockStatic(StorageUtils.class)) {
            MetaStorage metaStorage = mock(MetaStorage.class);
            PackageStorage packageStorage = mock(PackageStorage.class);
            doReturn("{\"name\":\"DS\",\"version\":\"3.4.1\"}").when(metaStorage).getServiceDdL(any());
            storageUtils.when(StorageUtils::getMetaStorage).thenReturn(metaStorage);
            storageUtils.when(StorageUtils::getPackageStorage).thenReturn(packageStorage);
            assertTrue(service.removeById(newer.getId()));
            assertEquals("3.4.3", ServiceInfoMap.get(infoKey).getVersion());

            TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);

            assertEquals("3.4.1", ServiceInfoMap.get(infoKey).getVersion());
            assertNull(ServiceRoleMap.get(frame.getFrameCode() + "_DS_ObsoleteRole"));
            assertNotNull(ServiceRoleMap.get(frame.getFrameCode() + "_DS_MasterServer"));
            assertEquals(Constants.INSTALL_PATH + "/" + older.getDecompressPackageName(),
                    GlobalVariables.getValue(71, "ROOT.DS.INSTALL_PATH"));
            assertNotNull(ServiceConfigMap.get(clusterConfigKey));
            verify(metaStorage, never()).removeMetaByPath(anyString(), anyString(), any());
            verify(metaStorage, never()).removeFlatPhysicalDdl(anyString(), anyString());
        } finally {
            completeCommittedTransaction();
            GlobalVariables.removeValue(71, "ROOT.DS.INSTALL_PATH");
            ServiceConfigMap.remove(clusterConfigKey);
            clearDsCaches(frame.getFrameCode());
        }
    }

    @Test
    void deletingTheLastDefinitionRemovesOnlyItsOwnCacheKeys() {
        FrameServiceEntity only = loader.loadServicePhysicalDdl(List.of(), frame, "DS", targetDdl);
        String infoKey = frame.getFrameCode() + "_DS";
        String clusterConfigKey = "sandbox_DS_config";
        ServiceConfigMap.put(clusterConfigKey, List.of(new ServiceConfig()));
        ClusterInfoEntity cluster = new ClusterInfoEntity();
        cluster.setId(72);
        cluster.setClusterFrame(frame.getFrameCode());
        ClusterInfoMapper clusterInfos = mock(ClusterInfoMapper.class);
        when(clusterInfos.selectList(any())).thenReturn(List.of(cluster));
        ReflectionTestUtils.setField(service, "clusterInfoMapper", clusterInfos);
        ReflectionTestUtils.setField(service, "ddlMetaService", loader);
        GlobalVariables.putValue(72, "ROOT.DS.INSTALL_PATH", Constants.INSTALL_PATH + "/left-behind");
        stubDefinitionDeletion(only.getId());

        TransactionSynchronizationManager.initSynchronization();
        try (var storageUtils = mockStatic(StorageUtils.class)) {
            storageUtils.when(StorageUtils::getMetaStorage).thenReturn(mock(MetaStorage.class));
            storageUtils.when(StorageUtils::getPackageStorage).thenReturn(mock(PackageStorage.class));
            assertTrue(service.removeById(only.getId()));
            TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);
        } finally {
            completeCommittedTransaction();
        }

        assertNull(ServiceInfoMap.get(infoKey));
        assertNull(PackageUtils.getServiceDcPackageName(frame.getFrameCode(), "DS"));
        assertNull(ServiceConfigMap.get(infoKey + "_config"));
        assertNotNull(ServiceConfigMap.get(clusterConfigKey));
        assertNull(GlobalVariables.getValue(72, "ROOT.DS.INSTALL_PATH"));
        ServiceConfigMap.remove(clusterConfigKey);
        GlobalVariables.removeValue(72, "ROOT.DS.INSTALL_PATH");
    }

    @Test
    void editingEmptyMetaPathRejectsAFlatFileOfAnotherVersion() throws Exception {
        loader.loadServicePhysicalDdl(List.of(), frame, "DS", targetDdl.replace("3.4.3", "3.4.1"));
        FrameServiceEntity current = loader.loadServicePhysicalDdl(List.of(), frame, "DS", targetDdl);
        stubFrameLookup();
        MetaStorage metaStorage = mock(MetaStorage.class);
        when(metaStorage.readServiceDdlForEdit(any())).thenReturn("{\"name\":\"DS\",\"version\":\"3.4.1\"}");

        try (var storageUtils = mockStatic(StorageUtils.class)) {
            storageUtils.when(StorageUtils::getMetaStorage).thenReturn(metaStorage);
            BusinessHintException error = assertThrows(BusinessHintException.class,
                    () -> loader.updateServicePhysicalDdl(current.getId(), targetDdl));
            assertTrue(error.getMessage().contains("平铺"));
            verify(metaStorage, never()).saveServiceDdl(any(), anyString());
        }
    }

    @Test
    void removingVersionedDefinitionSkipsNexusDeleteWhenConcurrentlyReloadedOrRemoteVersionChanged() throws Exception {
        FrameServiceEntity v343 = loader.loadServicePhysicalDdl(List.of(), frame, "DS", targetDdl, "3.4.3");
        stubDeletionFromServiceMap(v343.getId());

        // Case 1: remote metaPath already holds another version -> skip Nexus deletion
        MetaStorage metaStorage = mock(MetaStorage.class);
        when(metaStorage.getServiceDdL(any())).thenReturn(targetDdl.replace("3.4.3", "3.4.4"));
        PackageStorage packageStorage = mock(PackageStorage.class);
        try (var storageUtils = mockStatic(StorageUtils.class)) {
            storageUtils.when(StorageUtils::getMetaStorage).thenReturn(metaStorage);
            storageUtils.when(StorageUtils::getPackageStorage).thenReturn(packageStorage);
            assertTrue(service.removeById(v343.getId()));
            verify(metaStorage, never()).removeMetaByPath(anyString(), anyString(), any());
        }

        // Case 2: concurrently reloaded same version/path before afterCommit -> skip Nexus deletion
        FrameServiceEntity v343Again = loader.loadServicePhysicalDdl(List.of(), frame, "DS", targetDdl, "3.4.3");
        stubDeletionFromServiceMap(v343Again.getId());
        MetaStorage metaStorageReload = mock(MetaStorage.class);
        when(metaStorageReload.getServiceDdL(any())).thenReturn(targetDdl);
        TransactionSynchronizationManager.initSynchronization();
        try (var storageUtils = mockStatic(StorageUtils.class)) {
            storageUtils.when(StorageUtils::getMetaStorage).thenReturn(metaStorageReload);
            storageUtils.when(StorageUtils::getPackageStorage).thenReturn(packageStorage);
            assertTrue(service.removeById(v343Again.getId()));
            // Simulate concurrent reload inserting a new row for the same version & metaPath before afterCommit
            FrameServiceEntity reloaded = new FrameServiceEntity()
                    .setId(9988)
                    .setFrameId(frame.getId())
                    .setFrameCode(frame.getFrameCode())
                    .setServiceName("DS")
                    .setServiceVersion("3.4.3")
                    .setMetaPath("3.4.3");
            services.put(reloaded.getId(), reloaded);

            TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);
            verify(metaStorageReload, never()).removeMetaByPath(anyString(), anyString(), any());
        } finally {
            completeCommittedTransaction();
        }
    }

    @Test
    void staleAfterCommitDoesNotOverwriteUninstalledGlobalVariables() {
        ClusterInfoEntity cluster = new ClusterInfoEntity();
        cluster.setId(79);
        cluster.setClusterFrame(frame.getFrameCode());
        TransactionSynchronizationManager.initSynchronization();
        try {
            loader.loadServicePhysicalDdl(List.of(cluster), frame, "DS", targetDdl.replace("3.4.3", "3.4.1"), "3.4.1");
            List<TransactionSynchronization> staleSyncs = List.copyOf(TransactionSynchronizationManager.getSynchronizations());
            TransactionSynchronizationManager.clearSynchronization();

            // Higher version commits first and publishes 3.4.3 path
            loader.loadServicePhysicalDdl(List.of(cluster), frame, "DS", targetDdl, "3.4.3");
            String newestPath = GlobalVariables.getValue(79, "ROOT.DS.INSTALL_PATH");
            assertTrue(newestPath != null && newestPath.contains("3.4.3"));

            // Delayed afterCommit of older 3.4.1 must not downgrade GlobalVariables for uninstalled cluster
            staleSyncs.forEach(TransactionSynchronization::afterCommit);
            staleSyncs.forEach(sync -> sync.afterCompletion(TransactionSynchronization.STATUS_COMMITTED));
            assertEquals(newestPath, GlobalVariables.getValue(79, "ROOT.DS.INSTALL_PATH"));
        } finally {
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.clearSynchronization();
            }
            GlobalVariables.removeValue(79, "ROOT.DS.INSTALL_PATH");
            clearDsCaches(frame.getFrameCode());
        }
    }

    @Test
    void basicFrameServiceListDeduplicatesMultiVersionOtelCollector() {
        ClusterInfoEntity cluster = new ClusterInfoEntity();
        cluster.setId(80);
        cluster.setClusterFrame(frame.getFrameCode());
        ClusterInfoMapper clusterInfos = mock(ClusterInfoMapper.class);
        when(clusterInfos.selectById(80)).thenReturn(cluster);
        FrameInfoMapper frameInfos = mock(FrameInfoMapper.class);
        when(frameInfos.getFrameInfoByFrameCode(frame.getFrameCode())).thenReturn(frame);
        ReflectionTestUtils.setField(service, "clusterInfoMapper", clusterInfos);
        ReflectionTestUtils.setField(service, "frameInfoMapper", frameInfos);
        ReflectionTestUtils.setField(service, "serviceInstanceService", instances);
        when(instances.getServiceInstanceByClusterId(80)).thenReturn(List.of());

        FrameServiceEntity v156 = new FrameServiceEntity()
                .setId(501)
                .setFrameId(frame.getId())
                .setFrameCode(frame.getFrameCode())
                .setServiceName("OTELCOLLECTOR")
                .setServiceVersion("0.156.0");
        FrameServiceEntity v157 = new FrameServiceEntity()
                .setId(502)
                .setFrameId(frame.getId())
                .setFrameCode(frame.getFrameCode())
                .setServiceName("OTELCOLLECTOR")
                .setServiceVersion("0.157.0");
        services.put(v156.getId(), v156);
        services.put(v157.getId(), v157);
        when(mapper.selectList(any())).thenReturn(List.of(v156, v157));

        List<FrameServiceEntity> basic = service.getBasicFrameServiceList(80);
        assertEquals(1, basic.size());
        assertEquals("0.157.0", basic.get(0).getServiceVersion());
        assertEquals(2, basic.get(0).getAvailableVersions().size());
    }

    private void stubDeletionFromServiceMap(Integer id) {
        stubDefinitionDeletion(id);
        doAnswer(inv -> {
            services.remove(inv.getArgument(0));
            return 1;
        }).when(mapper).deleteById(eq(id));
    }

    @SuppressWarnings("unchecked")
    private LambdaUpdateChainWrapper<FrameServiceRoleEntity> stubDefinitionDeletion(Integer id) {
        LambdaQueryChainWrapper<ClusterServiceInstanceEntity> instanceReferences = mock(LambdaQueryChainWrapper.class);
        when(instances.lambdaQuery()).thenReturn(instanceReferences);
        when(instanceReferences.eq(any(SFunction.class), eq(id))).thenReturn(instanceReferences);
        LambdaUpdateChainWrapper<FrameServiceRoleEntity> roleRemoval = mock(LambdaUpdateChainWrapper.class);
        when(roleService.lambdaUpdate()).thenReturn(roleRemoval);
        when(roleRemoval.eq(any(SFunction.class), eq(id))).thenReturn(roleRemoval);
        doReturn(1).when(mapper).deleteById(eq(id));
        return roleRemoval;
    }

    private static int invokeCompare(String left, String right, Class<?> owner) throws Exception {
        Method method = owner.getDeclaredMethod("compareVersionsSafe", String.class, String.class);
        method.setAccessible(true);
        return (int) method.invoke(null, left, right);
    }

    @SuppressWarnings("unchecked")
    private void pinActiveUpgrade(FrameServiceEntity source, FrameServiceEntity target) {
        var attempt = new ServiceUpgradeAttemptEntity();
        attempt.setActiveServiceInstanceId(17);
        attempt.setSourceFrameServiceId(source.getId());
        attempt.setTargetFrameServiceId(target.getId());
        when(attempts.selectList(any(Wrapper.class))).thenAnswer(inv -> {
            var query = (com.baomidou.mybatisplus.core.conditions.AbstractWrapper<?, ?, ?>) inv.getArgument(0);
            String where = query.getSqlSegment();
            assertTrue(where.contains("active_service_instance_id IS NOT NULL"));
            assertTrue(where.contains("source_frame_service_id"));
            assertTrue(where.contains("target_frame_service_id"));
            assertTrue(where.endsWith("LIMIT 1 FOR UPDATE"));
            Collection<Object> values = query.getParamNameValuePairs().values();
            return values.contains(source.getId()) || values.contains(target.getId()) ? List.of(attempt) : List.of();
        });
    }
}
