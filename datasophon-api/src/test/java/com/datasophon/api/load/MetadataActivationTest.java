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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import com.datasophon.api.controller.v2.FrameMetaV2Controller;
import com.datasophon.api.security.SystemAdminGuard;
import com.datasophon.api.service.ClusterInfoService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.ClusterVariableService;
import com.datasophon.api.service.FrameInfoService;
import com.datasophon.api.service.ddl.DdlMetaService;
import com.datasophon.api.service.ddl.MetadataDiagnostic;
import com.datasophon.api.service.ddl.OfflineServiceMetadata;
import com.datasophon.api.service.ddl.PhysicalDdlValidation;
import com.datasophon.api.service.ddl.impl.DdlMetaServiceImpl;
import com.datasophon.api.service.impl.FrameServiceRoleServiceImpl;
import com.datasophon.api.service.impl.FrameServiceServiceImpl;
import com.datasophon.api.utils.PackageUtils;
import com.datasophon.common.Constants;
import com.datasophon.common.storage.MetaStorage;
import com.datasophon.common.storage.StorageUtils;
import com.datasophon.common.storage.vo.ServiceMetaItem;
import com.datasophon.dao.entity.ClusterInfoEntity;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.FrameInfoEntity;
import com.datasophon.dao.entity.UserInfoEntity;
import com.datasophon.dao.mapper.FrameServiceMapper;
import com.datasophon.dao.mapper.FrameServiceRoleMapper;
import com.datasophon.dao.mapper.ServiceUpgradeAttemptMapper;

import org.apache.ibatis.mapping.Environment;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import com.fasterxml.jackson.databind.ObjectMapper;

import cn.hutool.core.io.FileUtil;
import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;

class MetadataActivationTest {

    static {
        System.setProperty("commonPropertiesLocation", Path.of("../conf/api.properties").toAbsolutePath().toString());
    }

    private static final String DDL = """
            {"name":"A","version":"1","dependencies":[],"arch":{"common":{"decompressPackageName":"example-1"}},
             "roles":[{"name":"Master","roleType":"master"},{"name":"Worker","roleType":"worker"}],
             "parameters":[{"name":"port","type":"number","defaultValue":1234},
                           {"name":"url","type":"input","defaultValue":"${A.Master.__host__}"}],
             "configWriter":{"generators":[{"filename":"app.conf","includeParams":["port"],"templateName":"app.ftl"}]}}
            """;
    private static final String NEW = DDL.replace("\"1\"", "\"2\"").replace("example-1", "example-2")
            .replace("Master", "NewMaster").replace("1234", "5678");
    private static final String FRAME = "activation";
    private static final int CLUSTER = 73018;
    private static final String KEY = FRAME + "_A";

    @TempDir
    Path root;
    private final List<ServiceMetaItem> items = new ArrayList<>();
    private final MetaStorage storage = mock(MetaStorage.class);
    private final ClusterInfoService clusters = mock(ClusterInfoService.class);
    private final ClusterServiceInstanceService instances = mock(ClusterServiceInstanceService.class);
    private final FrameServiceServiceImpl definitions = new FrameServiceServiceImpl();
    private final FrameServiceRoleServiceImpl roles = new FrameServiceRoleServiceImpl();
    private final ValidatorFactory validators = Validation.buildDefaultValidatorFactory();
    private DataSourceTransactionManager transactions;
    private JdbcTemplate jdbc;
    private LoadServiceMeta loader;
    private DdlMetaService ddlService;

    @BeforeEach
    void setup() throws Exception {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        transactions = new DataSourceTransactionManager(db);
        jdbc = new JdbcTemplate(db);
        jdbc.execute("""
                create table t_ddh_frame_service(id int auto_increment primary key, frame_id int, service_name varchar,
                  label varchar, service_version varchar, meta_path varchar, service_desc varchar, arch varchar,
                  dependencies varchar, service_json varchar, service_json_md5 varchar, service_config varchar,
                  frame_code varchar, config_file_json varchar, config_file_json_md5 varchar, decompress_package_name varchar,
                  sort_num int, type varchar, unique(frame_id, service_name, service_version))
                """);
        jdbc.execute("""
                create table t_ddh_frame_service_role(id int auto_increment primary key, service_id int not null,
                  service_role_name varchar check(service_role_name <> 'FailOnWrite'), service_role_type int,
                  cardinality varchar, service_role_json varchar, service_role_json_md5 varchar, frame_code varchar,
                  log_file varchar, sort_num int, unique(service_id, service_role_name))
                """);
        jdbc.execute("""
                create table t_ddh_service_upgrade_attempt(id bigint primary key, active_service_instance_id int,
                  source_frame_service_id int, target_frame_service_id int)
                """);
        var config = new MybatisConfiguration();
        config.setEnvironment(new Environment("activation", new SpringManagedTransactionFactory(), db));
        GlobalConfigUtils.getGlobalConfig(config).getDbConfig().setIdType(IdType.AUTO);
        config.addMapper(FrameServiceMapper.class);
        config.addMapper(FrameServiceRoleMapper.class);
        config.addMapper(ServiceUpgradeAttemptMapper.class);
        var session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config));
        setField(definitions, "baseMapper", session.getMapper(FrameServiceMapper.class));
        setField(definitions, "serviceUpgradeAttemptMapper", session.getMapper(ServiceUpgradeAttemptMapper.class));
        setField(roles, "baseMapper", session.getMapper(FrameServiceRoleMapper.class));
        when(storage.listService(MetaStorage.PHYSICAL)).thenReturn(items);
        when(storage.getServiceDdL(any())).thenAnswer(inv -> Files.readString(directory(inv.getArgument(0)).resolve("service_ddl.json")));
        when(storage.getResourceAsString(any(), anyString(), eq(true))).thenAnswer(inv -> {
            var file = directory(inv.getArgument(0)).resolve(inv.getArgument(1, String.class));
            if (!Files.exists(file)) {
                throw new FileNotFoundException();
            }
            return Files.readString(file);
        });
        loader = loader("enforce");
    }

    private LoadServiceMeta loader(String mode) {
        var validation = new PhysicalDdlValidation(mode);
        var service = new DdlMetaServiceImpl(validation);
        setField(service, "frameServiceService", definitions);
        setField(service, "roleService", roles);
        setField(service, "validator", validators.getValidator());
        setField(service, "propertyResolver", new MockEnvironment());
        setField(service, "serviceInstanceService", instances);
        setField(service, "clusterInfoService", clusters);
        var ddl = new ProxyFactory(service);
        var interceptor = new TransactionInterceptor(transactions, new AnnotationTransactionAttributeSource());
        ddl.addAdvice(interceptor);
        var frame = new FrameInfoEntity();
        frame.setId(1);
        frame.setFrameCode(FRAME);
        var frames = mock(FrameInfoService.class);
        when(frames.saveFrameIfAbsent(FRAME)).thenReturn(frame);
        setField(service, "frameInfoService", frames);
        setField(service, "transactionManager", transactions);
        var reload = new LoadServiceMeta(validation) {
            @Override
            MetaStorage openMetaStorage() {
                return storage;
            }
        };
        setField(reload, "clusterInfoService", clusters);
        setField(reload, "variableService", mock(ClusterVariableService.class));
        setField(reload, "frameInfoService", frames);
        setField(reload, "frameServiceService", definitions);
        ddlService = (DdlMetaService) ddl.getProxy();
        setField(reload, "ddlMetaService", ddlService);
        var proxy = new ProxyFactory(reload);
        proxy.setProxyTargetClass(true);
        proxy.addAdvice(interceptor);
        return (LoadServiceMeta) proxy.getProxy();
    }

    @AfterEach
    void cleanup() {
        validators.close();
        jdbc.execute("shutdown");
        for (var service : items.stream().map(ServiceMetaItem::getServiceName).distinct().toList()) {
            ServiceInfoMap.remove(FRAME + "_" + service);
            ServiceRoleMap.removeByService(FRAME, service);
            ServiceConfigMap.remove(FRAME + "_" + service + Constants.CONFIG);
            ServiceConfigFileMap.remove(FRAME + "_" + service + Constants.CONFIG_FILE);
            PackageUtils.removeServicePackageName(FRAME, service);
        }
        GlobalVariables.put(CLUSTER, Map.of());
    }

    private Path directory(ServiceMetaItem item) {
        return root.resolve(item.getServiceName()).resolve(item.getVersionPath());
    }

    private ServiceMetaItem add(String service, String path) {
        var item = new ServiceMetaItem();
        item.setFramework(FRAME);
        item.setType(MetaStorage.PHYSICAL);
        item.setServiceName(service);
        item.setVersionPath(path);
        items.add(item);
        return item;
    }

    private ServiceMetaItem write(String name, String path, String ddl) throws IOException {
        var item = add(name, path);
        var dir = directory(item);
        Files.createDirectories(dir.resolve("templates"));
        Files.writeString(dir.resolve("service_ddl.json"), ddl);
        Files.writeString(dir.resolve("templates/app.ftl"), "port=${port}");
        return item;
    }

    private MetaReloadResult refreshCluster() {
        var cluster = new ClusterInfoEntity();
        cluster.setId(CLUSTER);
        cluster.setClusterFrame(FRAME);
        when(clusters.list()).thenReturn(List.of(cluster));
        try (var app = mockStatic(Application.class)) {
            app.when(() -> Application.getProperty("spring.datasource.url")).thenReturn("jdbc:mysql://localhost:3306/meta");
            app.when(() -> Application.getProperty("server.port", "8080")).thenReturn("8080");
            return loader.reloadAllMeta();
        }
    }

    @ParameterizedTest
    @CsvSource({"missing,MISSING_TEMPLATE", "changed,SNAPSHOT_CHANGED", "deleted,SNAPSHOT_DELETED",
            "template,TEMPLATE_CHANGED", "write,ROLE_WRITE_FAILED"})
    void failedActivationPreservesCommittedDefinitionAndAllCaches(String fault, String rule) throws Exception {
        write("A", "1", DDL);
        assertThat(refreshCluster().getCreated()).containsExactly(FRAME + "/A@1");
        var old = jdbc.queryForList("select * from t_ddh_frame_service");
        var oldRoles = jdbc.queryForList("select * from t_ddh_frame_service_role order by id");
        assertThat(oldRoles).hasSize(2);
        var info = ServiceInfoMap.get(KEY);
        var role = ServiceRoleMap.get(KEY + "_Master");
        var config = ServiceConfigMap.get(KEY + Constants.CONFIG);
        var files = ServiceConfigFileMap.get(KEY + Constants.CONFIG_FILE);
        var variables = GlobalVariables.getVariables(CLUSTER);
        assertThat(info.getVersion()).isEqualTo("1");
        assertThat(role.getName()).isEqualTo("Master");
        assertThat(config.getFirst().getDefaultValue()).isEqualTo(1234);
        assertThat(files).hasSize(1);
        assertThat(variables.get("${ROOT.A.INSTALL_PATH}")).endsWith("/example-1");

        items.clear();
        var item = write("A", "versions/2", fault.equals("write") ? NEW.replace("Worker", "FailOnWrite") : NEW);
        switch (fault) {
            case "missing" -> Files.delete(directory(item).resolve("templates/app.ftl"));
            case "changed" -> doReturn(NEW, NEW + " ").when(storage).getServiceDdL(item);
            case "deleted" -> doReturn(NEW).doThrow(new FileNotFoundException()).when(storage).getServiceDdL(item);
            case "template" -> doReturn("original", "changed").when(storage).getResourceAsString(item, "templates/app.ftl", true);
        }
        var result = refreshCluster();
        assertThat(result.getPhysicalLoaded()).isZero();
        assertThat(result.getCreated()).isEmpty();
        assertThat(result.getUpdated()).isEmpty();
        assertThat(result.getErrors()).singleElement().asString().contains("activation/A@2", "A/versions/2/service_ddl.json", rule);
        assertThat(result.getDiagnostics()).filteredOn(MetadataDiagnostic::blocking).singleElement().satisfies(d -> {
            assertThat(d.framework()).isEqualTo(FRAME);
            assertThat(d.service()).isEqualTo("A");
            assertThat(d.version()).isEqualTo("2");
            assertThat(d.file()).isEqualTo("A/versions/2/service_ddl.json");
            assertThat(d.field()).isNotBlank();
            assertThat(d.reason()).isNotBlank();
            assertThat(d.rule()).isEqualTo(rule);
        });
        assertThat(jdbc.queryForList("select * from t_ddh_frame_service")).isEqualTo(old);
        assertThat(jdbc.queryForList("select * from t_ddh_frame_service_role order by id")).isEqualTo(oldRoles);
        assertThat(ServiceInfoMap.get(KEY)).isSameAs(info);
        assertThat(ServiceRoleMap.get(KEY + "_Master")).isSameAs(role);
        assertThat(ServiceRoleMap.get(KEY + "_NewMaster")).isNull();
        assertThat(ServiceConfigMap.get(KEY + Constants.CONFIG)).isSameAs(config);
        assertThat(ServiceConfigFileMap.get(KEY + Constants.CONFIG_FILE)).isSameAs(files);
        assertThat(GlobalVariables.getVariables(CLUSTER)).isEqualTo(variables);
    }

    @Test
    void rollbackInTheMiddleOfAnOverwriteDoesNotAbortTheNextService() throws Exception {
        var item = write("A", "1", DDL);
        assertThat(loader.reloadAllMeta().getPhysicalLoaded()).isOne();
        var old = jdbc.queryForList("select * from t_ddh_frame_service");
        var oldRoles = jdbc.queryForList("select * from t_ddh_frame_service_role order by id");
        Files.writeString(directory(item).resolve("service_ddl.json"),
                DDL.replace("example-1", "updated").replace("Worker", "FailOnWrite").replace("master", "client"));
        write("B", "1", DDL.replace("\"A\"", "\"B\"").replace("A.Master", "B.Master"));
        var result = loader.reloadAllMeta();
        assertThat(result.getCreated()).containsExactly(FRAME + "/B@1");
        assertThat(result.getErrors()).singleElement().asString().contains("ROLE_WRITE_FAILED");
        assertThat(jdbc.queryForList("select * from t_ddh_frame_service where service_name='A'")).isEqualTo(old);
        assertThat(jdbc.queryForList("select * from t_ddh_frame_service_role where service_id=1 order by id")).isEqualTo(oldRoles);
        assertThat(ServiceInfoMap.get(KEY).getArch().get("common").getDecompressPackageName()).isEqualTo("example-1");
        assertThat(ServiceInfoMap.get(FRAME + "_B").getVersion()).isEqualTo("1");
    }

    @Test
    void conflictThenRepairPreservesInstanceAndRepeatedParallelRefreshIsIdempotent() throws Exception {
        write("A", "", DDL);
        assertThat(refreshCluster().getPhysicalLoaded()).isOne();
        var oldId = jdbc.queryForObject("select id from t_ddh_frame_service", Integer.class);
        var bound = new ClusterServiceInstanceEntity();
        bound.setFrameServiceId(oldId);
        when(instances.getServiceInstanceByClusterIdAndServiceName(CLUSTER, "A")).thenReturn(bound);
        var duplicate = write("A", "1", DDL);
        var second = write("A", "2", NEW.replace("5678", "\"bad\""));
        var invalid = refreshCluster();
        assertThat(invalid.getPhysicalLoaded()).isZero();
        assertThat(invalid.getDiagnostics()).extracting(MetadataDiagnostic::rule)
                .containsExactlyInAnyOrder("DUPLICATE_SERVICE_VERSION", "DUPLICATE_SERVICE_VERSION", "PARAMETER_VALUE");
        assertThat(jdbc.queryForList("select service_version from t_ddh_frame_service", String.class)).containsExactly("1");
        items.remove(duplicate);
        Files.writeString(directory(second).resolve("service_ddl.json"), NEW);
        var repaired = refreshCluster();
        assertThat(repaired.getCreated()).containsExactly(FRAME + "/A@2");
        assertThat(repaired.getErrors()).isEmpty();
        assertThat(ServiceInfoMap.get(KEY).getVersion()).isEqualTo("2");
        assertThat(GlobalVariables.getValue(CLUSTER, "ROOT.A.INSTALL_PATH")).endsWith("/example-1");
        assertThat(bound.getFrameServiceId()).isEqualTo(oldId);

        when(clusters.list()).thenReturn(List.of());
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(loader::reloadAllMeta);
            var other = pool.submit(loader::reloadAllMeta);
            for (var future : List.of(first, other)) {
                var result = future.get(10, java.util.concurrent.TimeUnit.SECONDS);
                assertThat(result.getPhysicalLoaded()).isEqualTo(2);
                assertThat(result.getCreated()).isEmpty();
                assertThat(result.getUpdated()).isEmpty();
                assertThat(result.getErrors()).isEmpty();
            }
        }
        assertThat(jdbc.queryForList("select service_version from t_ddh_frame_service order by service_version", String.class))
                .containsExactly("1", "2");
        assertThat(jdbc.queryForObject("select service_json from t_ddh_frame_service where id=?", String.class, oldId)).isEqualTo(DDL);
        assertThat(jdbc.queryForList("select count(*) from t_ddh_frame_service_role group by service_id", Integer.class))
                .containsExactly(2, 2);
    }

    @Test
    void allPackagedDefinitionsMatchOfflineFindingsAndActivate() throws Exception {
        root = Path.of("../package/raw/meta/datacluster-physical");
        var offline = OfflineServiceMetadata.scan(root, FRAME);
        assertThat(offline).hasSize(21);
        for (var entry : offline) {
            var parts = entry.file().split("/");
            add(parts[0], parts.length == 3 ? parts[1] : "");
        }
        var result = loader.reloadAllMeta();
        assertThat(result.getErrors()).isEmpty();
        assertThat(result.getPhysicalLoaded()).isEqualTo(offline.size());
        assertThat(jdbc.queryForObject("select count(*) from t_ddh_frame_service", Integer.class)).isEqualTo(offline.size());
        assertThat(result.getDiagnostics()).filteredOn(d -> d.severity().equals("WARNING")).hasSize(8);
        assertThat(result.getDiagnostics()).filteredOn(d -> d.severity().equals("UNVERIFIED")).hasSize(19);
        compare(offline, result);
    }

    private void compare(List<OfflineServiceMetadata.Entry> offline, MetaReloadResult result) {
        for (var entry : offline) {
            assertThat(result.getDiagnostics()).filteredOn(d -> d.file().equals(entry.file()))
                    .map(d -> new OfflineServiceMetadata.Finding(d.severity(), d.rule(), d.field()))
                    .as(entry.file()).containsExactlyElementsOf(entry.findings());
        }
    }

    @Test
    void onlineAndOfflineRejectTheSameDefinitionsAndReportModeOnlyDowngradesNewRules() throws Exception {
        write("A", "", DDL.replace("app.ftl", "missing.ftl").replace("number", "badType").replace("A.Master", "A.Unknown"));
        write("B", "", dependent("B", "C"));
        write("C", "", dependent("C", "B"));
        write("D", "", dependent("D", "B").replace("D.Master", "B.Unknown"));
        var result = loader.reloadAllMeta();
        assertThat(result.getPhysicalLoaded()).isZero();
        assertThat(result.getDiagnostics()).extracting(MetadataDiagnostic::rule)
                .containsExactlyInAnyOrder("MISSING_TEMPLATE", "PARAMETER_TYPE", "UNKNOWN_ROLE", "DEPENDENCY_CYCLE", "DEPENDENCY_CYCLE", "UNKNOWN_ROLE");
        compare(OfflineServiceMetadata.scan(root, FRAME), result);
        var report = loader("report").reloadAllMeta();
        assertThat(report.getPhysicalLoaded()).isEqualTo(4);
        assertThat(report.getDiagnostics()).hasSize(6).noneMatch(MetadataDiagnostic::blocking);
        assertThat(report.getErrors()).isEmpty();
        compare(OfflineServiceMetadata.scan(root, FRAME), report);
        assertThat(jdbc.queryForObject("select count(*) from t_ddh_frame_service_role", Integer.class)).isEqualTo(8);
    }

    private static String dependent(String name, String dependency) {
        return DDL.replace("\"A\"", "\"" + name + "\"").replace("A.Master", name + ".Master")
                .replace("\"dependencies\":[]", "\"dependencies\":[\"" + dependency + "\"]");
    }

    @Test
    void reportModeStillRejectsMandatoryRulesAndNeverLeaksInputIntoTheControllerResponse() throws Exception {
        loader = loader("report");
        var pinned = write("A", "1", DDL);
        assertThat(loader.reloadAllMeta().getPhysicalLoaded()).isOne();
        jdbc.update("insert into t_ddh_service_upgrade_attempt values(1, 1, 1, null)");
        Files.writeString(directory(pinned).resolve("service_ddl.json"), DDL + " ");
        write("A", "2", NEW.replace("\"arch\"", "\"other\""));
        write("A", "3", NEW.replace("\"2\"", "\"31\""));
        write("A", "4", NEW.replace("\"2\"", "\"4\"").replace("\"dependencies\"", "\"unused\""));
        write("A", "5", NEW.replace("\"2\"", "\"5\"").replace("\"arch\"", "\"upgradePolicy\":{\"migrationTimeoutSeconds\":59},\"arch\""));
        write("A", "6", "{\"password\":\"unsafe-value\",");
        write("A", "7", "   ");
        write("A", "8", NEW.replace("\"A\"", "\"wrong\""));
        var changed = write("A", "9", NEW);
        String version9 = NEW.replace("\"2\"", "\"9\"");
        doReturn(version9, version9 + " ").when(storage).getServiceDdL(changed);
        write("A", "", NEW.replace("\"2\"", "\"10\""));
        write("A", "10", NEW.replace("\"2\"", "\"10\""));
        doThrow(new IllegalStateException("unsafe-value")).when(storage).getServiceDdL(add("A", "11"));
        doThrow(new FileNotFoundException("unsafe-value")).when(storage).getServiceDdL(add("A", "12"));
        var user = new UserInfoEntity();
        user.setId(1);
        var request = new MockHttpServletRequest();
        request.setAttribute(Constants.SESSION_USER, user);
        var response = new FrameMetaV2Controller(loader, new SystemAdminGuard(request)).refresh();
        var result = response.getData();
        assertThat(result.getPhysicalLoaded()).isZero();
        assertThat(result.getDiagnostics()).filteredOn(MetadataDiagnostic::blocking)
                .extracting(MetadataDiagnostic::rule).containsExactlyInAnyOrder("PINNED", "REQUIRED", "VERSION_DIRECTORY", "BEAN_VALIDATION",
                        "MIGRATION_TIMEOUT", "INVALID_JSON", "EMPTY_DDL", "SERVICE_DIRECTORY", "SNAPSHOT_CHANGED",
                        "DUPLICATE_SERVICE_VERSION", "DUPLICATE_SERVICE_VERSION", "DDL_READ_FAILED", "DDL_MISSING");
        assertThat(new ObjectMapper().writeValueAsString(response)).contains("\"diagnostics\"", "\"errors\"", "A/6/service_ddl.json",
                "\"field\"", "\"reason\"", "\"rule\"", "\"version\"", "\"service\"", "\"framework\"").doesNotContain("unsafe-value");
        assertThat(jdbc.queryForList("select service_json from t_ddh_frame_service", String.class)).containsExactly(DDL);
    }

    @ParameterizedTest
    @ValueSource(strings = {"enforce", "report"})
    void templateReadFailureAndEmptyFileAreNotMissingOrOptional(String mode) throws Exception {
        var broken = write("A", "1", DDL);
        doThrow(new IOException("unsafe-value")).when(storage).getResourceAsString(broken, "templates/app.ftl", true);
        var empty = write("A", "2", NEW);
        doReturn(null).when(storage).getResourceAsString(empty, "templates/app.ftl", true);
        var result = loader(mode).reloadAllMeta();
        assertThat(result.getPhysicalLoaded()).isZero();
        assertThat(result.getDiagnostics()).extracting(MetadataDiagnostic::rule).containsExactly("TEMPLATE_READ_FAILED", "EMPTY_TEMPLATE");
        assertThat(result.getErrors()).hasSize(2).noneMatch(e -> e.contains("unsafe-value"));
    }

    @Test
    void listFailureDoesNotExposeTransportResponse() {
        when(storage.listService(MetaStorage.PHYSICAL)).thenThrow(new IllegalStateException("unsafe-response"));
        var result = loader.reloadAllMeta();
        assertThat(result.isMetaStorageAvailable()).isFalse();
        assertThat(result.getErrors()).singleElement().asString().contains("DDL_LIST_FAILED").doesNotContain("unsafe-response");
        assertThat(result.getDiagnostics()).singleElement().extracting(MetadataDiagnostic::blocking).isEqualTo(true);
    }

    @Test
    void ambiguousOrNonStandardJsonIsRejectedWithoutLosingOtherCandidates() throws Exception {
        write("A", "1", DDL.replace("\"version\":", "\"version\":\"0\",\"version\":"));
        write("A", "2", NEW.replace("\"name\"", "'name'"));
        write("A", "3", NEW.replace("\"2\"", "\"3\""));
        var result = loader("report").reloadAllMeta();
        assertThat(result.getDiagnostics()).extracting(MetadataDiagnostic::rule).containsExactly("INVALID_JSON", "INVALID_JSON");
        assertThat(result.getCreated()).containsExactly(FRAME + "/A@3");
    }

    @Test
    void inlineAndStagedImportsUseTheirOwnTemplateSource() throws Exception {
        var validation = new PhysicalDdlValidation("enforce");
        var item = write("A", "1", DDL);
        var inline = validation.supplied(item, DDL, () -> storage);
        assertThat(inline.diagnostics()).isEmpty();
        item.setVersionPath("2");
        assertThat(inline.item().getVersionPath()).isEqualTo("1");
        var shared = Files.createDirectories(root.resolve("template"));
        var staged = Map.of("A", DDL);
        assertThat(validation.local(FRAME, staged, root, shared).getFirst().diagnostics())
                .extracting(MetadataDiagnostic::rule).containsExactly("MISSING_TEMPLATE");
        Files.writeString(shared.resolve("app.ftl"), "shared");
        assertThat(validation.local(FRAME, staged, root, shared).getFirst().diagnostics()).isEmpty();
        assertThat(validation.local(FRAME, Map.of("A", dependent("A", "B"), "B", dependent("B", "A")), root, shared))
                .allSatisfy(c -> assertThat(c.diagnostics()).extracting(MetadataDiagnostic::rule).containsExactly("DEPENDENCY_CYCLE"));
    }

    @Test
    void frameworkBootstrapDoesNotCommitHalfWrittenPackages() throws Exception {
        write("A", "", DDL.replace("Worker", "FailOnWrite"));
        write("B", "", dependent("B", "A"));
        try (var files = mockStatic(FileUtil.class); var stores = mockStatic(StorageUtils.class)) {
            files.when(() -> FileUtil.file(Constants.FRAMEWORK_TPL)).thenReturn(root.toFile());
            stores.when(StorageUtils::getMetaStorage).thenReturn(storage);
            ddlService.initFramework(FRAME);
        }
        assertThat(jdbc.queryForList("select service_name from t_ddh_frame_service", String.class)).containsExactly("B");
        assertThat(jdbc.queryForList("select service_role_name from t_ddh_frame_service_role", String.class))
                .containsExactlyInAnyOrder("Master", "Worker");
        assertThat(ServiceInfoMap.get(KEY)).isNull();
        assertThat(ServiceInfoMap.get(FRAME + "_B").getVersion()).isEqualTo("1");
    }

    @Test
    void directReloadCommitsIndependentlyAndStillValidatesTheSuppliedSnapshot() throws Exception {
        var item = write("A", "1", DDL);
        var frame = new FrameInfoEntity();
        frame.setId(1);
        frame.setFrameCode(FRAME);
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            ddlService.reloadServicePhysicalDdl(List.of(), frame, item, DDL, storage);
            status.setRollbackOnly();
        });
        assertThat(jdbc.queryForList("select service_json from t_ddh_frame_service", String.class)).containsExactly(DDL);
        assertThat(ServiceInfoMap.get(KEY).getVersion()).isEqualTo("1");
        Files.delete(directory(item).resolve("templates/app.ftl"));
        assertThatThrownBy(() -> ddlService.reloadServicePhysicalDdl(List.of(), frame, item, DDL, storage))
                .isInstanceOf(MetadataDiagnostic.Rejected.class).hasMessageContaining("MISSING_TEMPLATE");
        try (var stores = mockStatic(StorageUtils.class)) {
            stores.when(StorageUtils::getMetaStorage).thenReturn(storage);
            assertThatThrownBy(() -> ddlService.loadServicePhysicalDdl(List.of(), frame, "A", DDL, "1"))
                    .isInstanceOf(MetadataDiagnostic.Rejected.class).hasMessageContaining("MISSING_TEMPLATE");
        }
    }
}
