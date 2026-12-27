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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datasophon.api.service.ClusterInfoService;
import com.datasophon.api.service.ClusterVariableService;
import com.datasophon.api.service.FrameInfoService;
import com.datasophon.api.service.ddl.DdlMetaService;
import com.datasophon.api.service.ddl.PhysicalDdlValidation;
import com.datasophon.api.service.ddl.PhysicalDdlValidation.Candidate;
import com.datasophon.common.storage.MetaStorage;
import com.datasophon.common.storage.StorageUtils;
import com.datasophon.common.storage.vo.ServiceMetaItem;
import com.datasophon.dao.entity.FrameInfoEntity;

import java.util.List;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.MatchAlwaysTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

class LoadServiceMetaReloadTest {

    private final ClusterInfoService clusterInfoService = mock(ClusterInfoService.class);

    private final FrameInfoService frameInfoService = mock(FrameInfoService.class);

    private final DdlMetaService ddlMetaService = mock(DdlMetaService.class);

    private LoadServiceMeta loadServiceMeta;

    @BeforeEach
    void setUp() {
        loadServiceMeta = new LoadServiceMeta(new PhysicalDdlValidation("enforce"));
        ReflectionTestUtils.setField(loadServiceMeta, "clusterInfoService", clusterInfoService);
        ReflectionTestUtils.setField(loadServiceMeta, "variableService", mock(ClusterVariableService.class));
        ReflectionTestUtils.setField(loadServiceMeta, "frameInfoService", frameInfoService);
        ReflectionTestUtils.setField(loadServiceMeta, "ddlMetaService", ddlMetaService);
        when(clusterInfoService.list()).thenReturn(List.of());
    }

    @Test
    void reloadAllMeta_returnsCountsForPhysicalAndK8sServices() throws Exception {
        MetaStorage metaStorage = mock(MetaStorage.class);
        ServiceMetaItem physical = item("BIGDATA", "HDFS");
        ServiceMetaItem k8s = item("BIGDATA", "SPARK");
        FrameInfoEntity frameInfo = new FrameInfoEntity();
        when(metaStorage.listService(MetaStorage.PHYSICAL)).thenReturn(List.of(physical));
        when(metaStorage.listService(MetaStorage.K8S)).thenReturn(List.of(k8s));
        when(metaStorage.getServiceDdL(physical)).thenReturn(ddl("HDFS"));
        when(metaStorage.getServiceDdL(k8s)).thenReturn("k8s ddl");
        when(frameInfoService.saveFrameIfAbsent("BIGDATA")).thenReturn(frameInfo);

        try (MockedStatic<StorageUtils> storageUtils = mockStatic(StorageUtils.class)) {
            storageUtils.when(StorageUtils::getMetaStorage).thenReturn(metaStorage);
            MetaReloadResult result = loadServiceMeta.reloadAllMeta();

            assertThat(result.getPhysicalTotal()).isEqualTo(1);
            assertThat(result.getPhysicalLoaded()).isEqualTo(1);
            assertThat(result.getK8sTotal()).isEqualTo(1);
            assertThat(result.getK8sLoaded()).isEqualTo(1);
            assertThat(result.getErrors()).isEmpty();
            assertThat(result.isMetaStorageAvailable()).isTrue();
        }
    }

    @Test
    void reloadAllMeta_recordsInvalidDdlAndContinuesLoadingOtherServices() throws Exception {
        MetaStorage metaStorage = mock(MetaStorage.class);
        ServiceMetaItem invalid = item("BIGDATA", "INVALID");
        ServiceMetaItem valid = item("BIGDATA", "HDFS");
        when(metaStorage.listService(MetaStorage.PHYSICAL)).thenReturn(List.of(invalid, valid));
        when(metaStorage.listService(MetaStorage.K8S)).thenReturn(List.of());
        when(metaStorage.getServiceDdL(invalid)).thenReturn(ddl("INVALID"));
        when(metaStorage.getServiceDdL(valid)).thenReturn(ddl("HDFS"));
        when(frameInfoService.saveFrameIfAbsent("BIGDATA")).thenReturn(new FrameInfoEntity());
        doThrow(new IllegalArgumentException("invalid ddl"))
                .when(ddlMetaService)
                .loadServicePhysicalDdl(anyList(), any(), argThat(c -> invalid.equals(c.item())));

        try (MockedStatic<StorageUtils> storageUtils = mockStatic(StorageUtils.class)) {
            storageUtils.when(StorageUtils::getMetaStorage).thenReturn(metaStorage);
            MetaReloadResult result = loadServiceMeta.reloadAllMeta();

            assertThat(result.getPhysicalTotal()).isEqualTo(2);
            assertThat(result.getPhysicalLoaded()).isEqualTo(1);
            assertThat(result.getErrors()).singleElement().asString().contains("BIGDATA/INVALID@1.0", "service_ddl.json", "ACTIVATION_FAILED").doesNotContain("invalid ddl");
            verify(ddlMetaService).loadServicePhysicalDdl(anyList(), any(), argThat(c -> valid.equals(c.item()) && ddl("HDFS").equals(c.snapshot())));
        }
    }

    @Test
    void reloadAllMeta_returnsSkippedResultWhenMetaStorageIsUnavailable() {
        try (MockedStatic<StorageUtils> storageUtils = mockStatic(StorageUtils.class)) {
            storageUtils.when(StorageUtils::getMetaStorage)
                    .thenThrow(new IllegalStateException("no enabled storage"));
            MetaReloadResult result = loadServiceMeta.reloadAllMeta();

            assertThat(result.isMetaStorageAvailable()).isFalse();
            assertThat(result.getPhysicalTotal()).isZero();
            assertThat(result.getK8sTotal()).isZero();
            assertThat(result.getErrors()).isEmpty();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void invalidDdlRollsBackOnlyItsOwnTransactionAndDoesNotAbortStartup(boolean startup) throws Exception {
        JdbcDataSource db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:meta-reload-" + java.util.UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        JdbcTemplate jdbc = new JdbcTemplate(db);
        jdbc.execute("create table loaded_meta(name varchar(64) primary key)");
        var transactions = new DataSourceTransactionManager(db);
        DdlMetaService target = mock(DdlMetaService.class);
        doAnswer(call -> {
            String name = call.getArgument(2, Candidate.class).item().getServiceName();
            jdbc.update("insert into loaded_meta(name) values (?)", name);
            if ("INVALID".equals(name)) {
                throw new IllegalArgumentException("invalid ddl");
            }
            return null;
        }).when(target).loadServicePhysicalDdl(anyList(), any(), any(Candidate.class));
        ProxyFactory ddlProxy = new ProxyFactory(target);
        ddlProxy.addAdvice(new TransactionInterceptor(transactions, new MatchAlwaysTransactionAttributeSource()));
        ReflectionTestUtils.setField(loadServiceMeta, "ddlMetaService", ddlProxy.getProxy());
        ProxyFactory loaderProxy = new ProxyFactory(loadServiceMeta);
        loaderProxy.setProxyTargetClass(true);
        loaderProxy.addAdvice(new TransactionInterceptor(transactions, new AnnotationTransactionAttributeSource()));
        LoadServiceMeta loader = (LoadServiceMeta) loaderProxy.getProxy();
        MetaStorage storage = mock(MetaStorage.class);
        ServiceMetaItem invalid = item("BIGDATA", "INVALID");
        ServiceMetaItem valid = item("BIGDATA", "HDFS");
        when(storage.listService(MetaStorage.PHYSICAL)).thenReturn(List.of(invalid, valid));
        when(storage.listService(MetaStorage.K8S)).thenReturn(List.of());
        when(storage.getServiceDdL(invalid)).thenReturn(ddl("INVALID"));
        when(storage.getServiceDdL(valid)).thenReturn(ddl("HDFS"));
        when(frameInfoService.saveFrameIfAbsent("BIGDATA")).thenReturn(new FrameInfoEntity());
        try (MockedStatic<StorageUtils> mocked = mockStatic(StorageUtils.class)) {
            mocked.when(StorageUtils::getMetaStorage).thenReturn(storage);
            if (startup) {
                loader.run(mock(org.springframework.boot.ApplicationArguments.class));
            } else {
                MetaReloadResult result = loader.reloadAllMeta();
                assertThat(result.getPhysicalLoaded()).isEqualTo(1);
                assertThat(result.getErrors()).singleElement().asString().contains("BIGDATA/INVALID@1.0", "service_ddl.json", "ACTIVATION_FAILED").doesNotContain("invalid ddl");
            }
        }
        assertThat(jdbc.queryForList("select name from loaded_meta", String.class)).containsExactly("HDFS");
    }

    @ParameterizedTest
    @ValueSource(strings = {"schemaUpgrade", "upgradePolicy"})
    void migrationTimeoutRejectsOnlyInvalidVersions(String policy) throws Exception {
        MetaStorage storage = mock(MetaStorage.class);
        var items = new java.util.ArrayList<ServiceMetaItem>();
        for (String value : List.of("0", "59", "60", "86400", "86401", "60.5", "4294967356", "absent")) {
            ServiceMetaItem definition = item("BIGDATA", "DS");
            definition.setVersionPath("1." + items.size());
            items.add(definition);
            String field = value.equals("absent") ? "" : "\"migrationTimeoutSeconds\":" + value;
            String base = ddl("DS").replace("1.0", definition.getVersionPath());
            when(storage.getServiceDdL(definition)).thenReturn(base.replaceFirst("\\{", "{\"" + policy + "\":{" + field + "},"));
        }
        when(storage.listService(MetaStorage.PHYSICAL)).thenReturn(items);
        when(frameInfoService.saveFrameIfAbsent("BIGDATA")).thenReturn(new FrameInfoEntity());
        try (var mocked = mockStatic(StorageUtils.class)) {
            mocked.when(StorageUtils::getMetaStorage).thenReturn(storage);
            var result = loadServiceMeta.reloadAllMeta();
            assertThat(result.getPhysicalLoaded()).isEqualTo(3);
            assertThat(result.getErrors()).hasSize(5).allMatch(message -> message.contains("migrationTimeoutSeconds"));
            for (var path : List.of("1.2", "1.3", "1.7")) {
                verify(ddlMetaService).loadServicePhysicalDdl(anyList(), any(), argThat(c -> path.equals(c.item().getVersionPath())));
            }
            org.mockito.Mockito.verifyNoMoreInteractions(ddlMetaService);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void duplicateVersionNeverReachesPersistenceWhileOtherVersionsStillLoad(boolean invalidTimeout) throws Exception {
        MetaStorage storage = mock(MetaStorage.class);
        ServiceMetaItem flat = item("BIGDATA", "HDFS");
        ServiceMetaItem duplicate = item("BIGDATA", "HDFS");
        duplicate.setVersionPath("1.0");
        ServiceMetaItem newer = item("BIGDATA", "HDFS");
        newer.setVersionPath("1.1");
        String newerDdl = ddl("HDFS").replace("1.0", "1.1");
        when(storage.listService(MetaStorage.PHYSICAL)).thenReturn(List.of(flat, duplicate, newer));
        when(storage.getServiceDdL(flat)).thenReturn(ddl("HDFS"));
        // An invalid policy in one copy cannot make the other copy authoritative.
        when(storage.getServiceDdL(duplicate)).thenReturn(invalidTimeout ? """
                {"name":"HDFS","version":"1.0","upgradePolicy":{"migrationTimeoutSeconds":0}}
                """ : ddl("HDFS"));
        when(storage.getServiceDdL(newer)).thenReturn(newerDdl);
        when(frameInfoService.saveFrameIfAbsent("BIGDATA")).thenReturn(new FrameInfoEntity());

        try (MockedStatic<StorageUtils> mocked = mockStatic(StorageUtils.class)) {
            mocked.when(StorageUtils::getMetaStorage).thenReturn(storage);
            MetaReloadResult result = loadServiceMeta.reloadAllMeta();
            assertThat(result.getPhysicalTotal()).isEqualTo(3);
            assertThat(result.getPhysicalLoaded()).isEqualTo(1);
            assertThat(result.getErrors()).singleElement().asString().contains("HDFS@1.0", "[., 1.0]");
            assertThat(result.getDiagnostics()).filteredOn(d -> d.rule().equals("DUPLICATE_SERVICE_VERSION"))
                    .extracting(d -> d.file()).containsExactly("HDFS/service_ddl.json", "HDFS/1.0/service_ddl.json");
            verify(ddlMetaService).loadServicePhysicalDdl(anyList(), any(), argThat(c -> newer.equals(c.item()) && newerDdl.equals(c.snapshot())));
            org.mockito.Mockito.verifyNoMoreInteractions(ddlMetaService);
        }
    }

    static String ddl(String name) {
        return """
                {"name":"%s","version":"1.0","dependencies":[],"parameters":[],
                 "roles":[{"name":"Server","roleType":"master"}],"arch":{"common":{"decompressPackageName":"server"}},
                 "configWriter":{"generators":[]}}
                """.formatted(name);
    }

    private ServiceMetaItem item(String framework, String serviceName) {
        ServiceMetaItem item = new ServiceMetaItem();
        item.setFramework(framework);
        item.setServiceName(serviceName);
        return item;
    }
}
