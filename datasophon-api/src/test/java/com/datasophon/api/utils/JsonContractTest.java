package com.datasophon.api.utils;

import static org.junit.jupiter.api.Assertions.*;

import com.datasophon.api.enums.Status;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.enums.ServiceRoleType;
import com.datasophon.common.model.Generators;
import com.datasophon.common.model.PromMetricInfo;
import com.datasophon.common.model.ServiceConfig;
import com.datasophon.common.model.ServiceRoleInfo;
import com.datasophon.common.model.ServiceUpgradePolicy;
import com.datasophon.common.model.uni.DorisDatasource;
import com.datasophon.common.model.uni.EngineInfo;
import com.datasophon.common.model.uni.HiveDatasource;
import com.datasophon.common.model.uni.KafkaDatasource;
import com.datasophon.common.model.uni.MysqlDatasource;
import com.datasophon.common.model.uni.PaimonDatasource;
import com.datasophon.common.utils.JacksonUtils;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Date;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/** Output captured before migration. Field order matters for persisted configuration digests. */
class JsonContractTest {

    @Test
    void roleKeepsDerivedNamesAndEnumValuesButOmitsArchitectureGetters() {
        var role = new ServiceRoleInfo();
        role.setName("Agent");
        role.setParentName("Service");
        role.setRoleType(ServiceRoleType.MASTER);
        role.setSlave(true);
        role.setCommandType(CommandType.START_SERVICE);
        String json = JacksonUtils.write(role);
        assertEquals("""
                {"commandType":"START","name":"Agent","parentName":"Service","roleType":"master","serviceName":"Service","serviceRoleName":"Agent","slave":true}""", json);
        assertEquals(role, JacksonUtils.read(json, ServiceRoleInfo.class));
    }

    @Test
    void keepsAliasesAndStatusShape() {
        var metric = JacksonUtils.read("{\"__name__\":\"cpu\",\"extra\":1}", PromMetricInfo.class);
        assertEquals("cpu", metric.getName());
        assertEquals("{\"__name__\":\"cpu\"}", JacksonUtils.write(metric));
        var policy = JacksonUtils.read("{\"minimumSourceVersion\":\"1.0\"}", ServiceUpgradePolicy.class);
        assertEquals("1.0", policy.getMinSourceVersion());
        assertEquals("""
                {"minSourceVersion":"1.0","mode":"STATELESS_DIRECT","requiresAcceptance":false,"requiresBackup":false}""", JacksonUtils.write(policy));
        assertEquals("{\"code\":200,\"msg\":\"成功\"}", JacksonUtils.write(Status.SUCCESS.toJson()));
    }

    @Test
    void keepsUnquotedGeneratorKeysReadableAndWritesOrderedEntries() {
        var generator = new Generators();
        generator.setFilename("a.conf");
        generator.setOutputDirectory("conf");
        var config = new ServiceConfig();
        config.setName("key");
        config.setType("input");
        config.setValue("hello");
        var files = Map.of(generator, List.of(config));
        String key = """
                {"filename":"a.conf","outputDirectory":"conf"}""";
        String values =
                """
                        [{"configWithHA":false,"configWithKerberos":false,"configWithRack":false,"configurableInWizard":false,"enabled":true,"hidden":false,"name":"key","port":false,"required":false,"type":"input","value":"hello"}]""";
        String template = "{" + key + ":" + values + "}";
        String entries = "[{\"generator\":" + key + ",\"configs\":" + values + "}]";
        assertEquals(template, ServiceConfigUtils.serializeFrameConfigFileMap(files));
        assertEquals(entries, ServiceConfigUtils.serializeConfigFileMap(files));
        assertEquals(files, ServiceConfigUtils.parseConfigFileMap(template));
        assertEquals(files, ServiceConfigUtils.parseConfigFileMap(entries));
        var role = new ServiceRoleInfo();
        role.setConfigFileMap(files);
        var restored = JacksonUtils.read(JacksonUtils.write(role), ServiceRoleInfo.class);
        assertEquals(files, restored.getConfigFileMap());
        assertEquals("conf", restored.getConfigFileMap().keySet().iterator().next().getOutputDirectory());
    }

    @Test
    void preservesPrecisionAndDateBoundary() throws Exception {
        var json = JacksonUtils.readMap("""
                {"big":123456789012345678901234567890,"decimal":1.234567890123456789,"long":9007199254740993,"nil":null}""");
        assertEquals(new BigInteger("123456789012345678901234567890"), json.get("big"));
        assertEquals(new BigDecimal("1.234567890123456789"), json.get("decimal"));
        assertEquals(9007199254740993L, json.get("long"));
        assertTrue(json.containsKey("nil"));
        assertEquals("""
                {"big":123456789012345678901234567890,"decimal":1.234567890123456789,"long":9007199254740993}""", JacksonUtils.write(json));
        assertEquals("[100000.0,1.0E-7,1.2300,1234.567890123456789]", JacksonUtils.write(
                JacksonUtils.readList("[1E+5,1e-7,1.2300,1.234567890123456789e3]", Object.class)));
        var mapper = JacksonUtils.getInstance();
        assertEquals("\"1970-01-02\"", mapper.writeValueAsString(new Date(16 * 3600_000L)));
        assertEquals(new Date(16 * 3600_000L), mapper.readValue("\"1970-01-02\"", Date.class));
        assertEquals("100000", mapper.writeValueAsString(new BigDecimal("1E+5")));
    }

    @Test
    void preservesAllDatasourceOptionsAndSchedulerFieldCase() {
        var engine = new EngineInfo();
        engine.setUSchedulerAddress("address");
        engine.setUSchedulerUserName("sample");
        engine.setUSchedulerUserPassword("sample");
        String datasource = """
                {"host":"host","isKerberos":1,"other":{"enabled":true,"data":[{"foo":17}]}}""";
        String input = datasource.replace("\"data\":", "\"missing\":null,\"data\":");
        engine.setDorisDatasource(JacksonUtils.read(input, DorisDatasource.class));
        engine.setHiveDatasource(JacksonUtils.read(input, HiveDatasource.class));
        engine.setKafkaDatasource(JacksonUtils.read(input, KafkaDatasource.class));
        engine.setMysqlDatasource(JacksonUtils.read(input, MysqlDatasource.class));
        engine.setPaimonDatasource(JacksonUtils.read(input, PaimonDatasource.class));
        assertEquals(List.of(Map.of("foo", 17)), engine.getMysqlDatasource().getOther().get("data"));
        assertEquals("""
                {"USchedulerAddress":"address","USchedulerUserName":"sample","USchedulerUserPassword":"sample",\
                "dorisDatasource":%1$s,"hiveDatasource":%1$s,"kafkaDatasource":%1$s,"mysqlDatasource":%1$s,"paimonDatasource":%1$s}"""
                .formatted(datasource), JacksonUtils.write(engine));
    }
}
