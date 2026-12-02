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

package com.datasophon.api.service.dsupgrade;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.utils.ServiceConfigUtils;
import com.datasophon.common.model.Generators;
import com.datasophon.common.model.ServiceConfig;
import com.datasophon.dao.entity.*;
import com.datasophon.dao.mapper.*;
import com.datasophon.dao.mapper.cmd.ClusterServiceCommandMapper;

import org.apache.ibatis.mapping.Environment;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

import com.alibaba.fastjson2.JSON;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;

class DsUpgradeAcceptanceConfigurationTest {
    @Test
    void acceptanceAppendsTargetConfigurationsForEveryGroupAndKeepsSourceHistory() throws Exception {
        Fixture f = new Fixture();
        f.accept();
        assertThat(f.version()).isEqualTo(21);
        assertThat(f.store.findByUpgradeId("upgrade").getPhase()).isEqualTo("SUCCEEDED");
        assertThat(f.store.findActive(17)).isNull();
        for (int group : List.of(80, 81)) {
            var history = f.configs.selectList(new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<ClusterServiceRoleGroupConfig>()
                    .eq("role_group_id", group).orderByAsc("config_version"));
            assertThat(history).hasSize(2);
            assertThat(history.get(0).getConfigFileJson()).contains("source.conf");
            var current = history.get(1);
            assertThat(current.getConfigVersion()).isEqualTo(5);
            Map<String, Object> values = new HashMap<>();
            JSON.parseArray(current.getConfigJson(), ServiceConfig.class).forEach(c -> values.put(c.getName(), c.getValue()));
            assertThat(values).containsEntry("database", "live-" + group).containsEntry("enabled", false)
                    .containsEntry("empty", "").containsEntry("apiToken", "token-" + group).containsEntry("added", "${new.default}");
            var files = ServiceConfigUtils.parseConfigFileMap(current.getConfigFileJson());
            assertThat(files.keySet()).singleElement().extracting(Generators::getFilename).isEqualTo("target.conf");
            assertThat(files.values().iterator().next()).extracting(ServiceConfig::getValue)
                    .containsExactly("live-" + group, false, "", "${new.default}");
            assertThat(current.getConfigJsonMd5()).isEqualTo(cn.hutool.crypto.SecureUtil.md5(current.getConfigJson()));
            assertThat(current.getConfigFileJsonMd5()).isEqualTo(cn.hutool.crypto.SecureUtil.md5(current.getConfigFileJson()));
        }
        assertThat(f.configs.selectCount(new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<ClusterServiceRoleGroupConfig>()
                .eq("role_group_id", 99))).isEqualTo(1);
    }

    @Test
    void lateAcceptanceFailureRollsBackConfigAppendsAndVersionSwitch() throws Exception {
        Fixture f = new Fixture();
        doReturn(0).when(f.attempts).update(isNull(), any(com.baomidou.mybatisplus.core.conditions.Wrapper.class));
        assertThatThrownBy(f::accept).isInstanceOf(BusinessException.class);
        assertThat(f.version()).isEqualTo(44);
        assertThat(f.configs.selectCount(null)).isEqualTo(3);
        assertThat(f.store.findActive(17).getPhase()).isEqualTo("AWAITING_ACCEPTANCE");
    }

    @Test
    void missingRoleGroupConfigRejectsAcceptanceWithoutPartialWrites() throws Exception {
        Fixture f = new Fixture();
        f.jdbc.update("delete from t_ddh_cluster_service_role_group_config where role_group_id = ?", 81);
        assertThatThrownBy(f::accept).isInstanceOf(BusinessException.class).hasMessageContaining("配置");
        assertThat(f.version()).isEqualTo(44);
        assertThat(f.configs.selectCount(null)).isEqualTo(2);
        assertThat(f.store.findActive(17)).isNotNull();
    }

    @Test
    void restartWithConfigReadsTheAcceptedTargetSnapshot() throws Exception {
        Fixture f = new Fixture();
        f.accept();
        var configService = mock(com.datasophon.api.service.ClusterServiceRoleGroupConfigService.class);
        when(configService.getConfigByRoleGroupId(80)).thenReturn(f.configs.selectOne(
                new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<ClusterServiceRoleGroupConfig>()
                        .eq("role_group_id", 80).orderByDesc("config_version").last("LIMIT 1")));
        var roles = mock(com.datasophon.api.service.ClusterServiceRoleInstanceService.class);
        var installed = new ClusterServiceRoleInstanceEntity();
        installed.setRoleGroupId(80);
        when(roles.getOneServiceRole("MasterServer", "host", 5)).thenReturn(installed);
        var executor = new com.datasophon.api.master.strategy.ServiceRoleExecutor(
                mock(com.datasophon.api.service.cmd.ClusterServiceCommandHostCommandService.class), roles, configService);
        var role = new com.datasophon.common.model.ServiceRoleInfo();
        role.setName("MasterServer");
        role.setHostname("host");
        role.setClusterId(5);
        role.setParentName("DS");
        role.setCommandType(com.datasophon.common.enums.CommandType.RESTART_WITH_CONFIG);
        com.datasophon.api.load.GlobalVariables.put(5, Map.of("${conf}", "resolved-conf", "${new.default}", "resolved-default"));
        try {
            executor.prepareRoleInfo(role);
            assertThat(role.getConfigFileMap().keySet()).singleElement()
                    .extracting(Generators::getFilename, Generators::getOutputDirectory).containsExactly("target.conf", "resolved-conf");
            assertThat(role.getConfigFileMap().values().iterator().next()).extracting(ServiceConfig::getValue)
                    .containsExactly("live-80", false, "", "resolved-default");
        } finally {
            com.datasophon.api.load.GlobalVariables.put(5, Map.of());
        }
    }

    private static ServiceConfig config(String name, Object value) {
        ServiceConfig c = new ServiceConfig();
        c.setName(name);
        c.setType("input");
        c.setValue(value);
        return c;
    }
    private static Generators generator(String filename) {
        Generators g = new Generators();
        g.setFilename(filename);
        g.setOutputDirectory("${conf}");
        return g;
    }
    private static class Fixture {
        final JdbcTemplate jdbc;
        final ClusterServiceRoleGroupConfigMapper configs;
        final DsUpgradeAttemptMapper attempts;
        final DsUpgradeAttemptStore store;
        Fixture() throws Exception {
            JdbcDataSource db = new JdbcDataSource();
            db.setURL("jdbc:h2:mem:accept-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
            jdbc = new JdbcTemplate(db);
            jdbc.execute(Files.readString(Path.of("src/main/resources/db/migration/2.3.3/V2.3.3__DDL.sql")));
            String alter = Files.readString(Path.of("src/main/resources/db/migration/2.3.4/V2.3.4__DDL.sql"));
            for (String column : alter.substring(alter.indexOf("ADD COLUMN")).split(",\\s*\\n")) {
                jdbc.execute("ALTER TABLE t_ddh_ds_upgrade_attempt " + column);
            }
            jdbc.execute("create table accepted_instance(id int primary key, version_id int)");
            jdbc.update("insert into accepted_instance values (17, 44)");
            jdbc.execute(
                    "create table t_ddh_cluster_service_role_group_config(id int auto_increment primary key, role_group_id int, config_json clob, config_json_md5 varchar(64), config_file_json clob, config_file_json_md5 varchar(64), config_version int, cluster_id int, service_name varchar(32), create_time timestamp, update_time timestamp)");
            MybatisConfiguration configuration = new MybatisConfiguration();
            configuration.setEnvironment(new Environment("acceptance", new SpringManagedTransactionFactory(), db));
            configuration.addMapper(DsUpgradeAttemptMapper.class);
            configuration.addMapper(ClusterServiceRoleGroupConfigMapper.class);
            configuration.addMapper(ClusterServiceInstanceRoleGroupMapper.class);
            configuration.addMapper(ClusterServiceInstanceMapper.class);
            SqlSessionTemplate session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(configuration));
            configs = session.getMapper(ClusterServiceRoleGroupConfigMapper.class);
            attempts = mock(DsUpgradeAttemptMapper.class, org.mockito.AdditionalAnswers.delegatesTo(session.getMapper(DsUpgradeAttemptMapper.class)));
            ClusterServiceInstanceMapper instances = mock(ClusterServiceInstanceMapper.class);
            ClusterServiceInstanceEntity instance = new ClusterServiceInstanceEntity();
            instance.setId(17);
            instance.setClusterId(5);
            instance.setFrameServiceId(44);
            instance.setServiceName("DS");
            when(instances.selectByIdForUpdate(17)).thenReturn(instance);
            when(instances.update(isNull(), any(com.baomidou.mybatisplus.core.conditions.Wrapper.class)))
                    .thenAnswer(call -> jdbc.update("update accepted_instance set version_id = 21 where id = 17 and version_id = 44"));
            ClusterServiceCommandMapper commands = mock(ClusterServiceCommandMapper.class);
            when(commands.selectCount(any())).thenReturn(0L);
            FrameServiceMapper frames = mock(FrameServiceMapper.class);
            List<ServiceConfig> targetValues = List.of(config("database", "default-db"), config("enabled", true), config("empty", "default-empty"), config("added", null));
            targetValues.get(3).setDefaultValue("${new.default}");
            FrameServiceEntity target = new FrameServiceEntity().setId(21).setServiceName("DS").setServiceVersion("3.4.3").setServiceJsonMd5("target-ddl")
                    .setServiceConfig(JSON.toJSONString(targetValues)).setConfigFileJson(ServiceConfigUtils.serializeConfigFileMap(Map.of(generator("target.conf"), targetValues)));
            when(frames.selectByIdForUpdate(21)).thenReturn(target);
            when(frames.selectByIdForUpdate(44)).thenReturn(new FrameServiceEntity().setId(44).setServiceName("DS").setServiceVersion("3.4.1").setServiceJsonMd5("source-ddl"));
            ClusterServiceInstanceRoleGroupMapper groups = mock(ClusterServiceInstanceRoleGroupMapper.class);
            List<ClusterServiceInstanceRoleGroup> groupList = new ArrayList<>();
            for (int id : List.of(80, 81, 99)) {
                ClusterServiceInstanceRoleGroup group = new ClusterServiceInstanceRoleGroup();
                group.setId(id);
                group.setClusterId(5);
                group.setServiceInstanceId(id == 99 ? 999 : 17);
                group.setServiceName("DS");
                if (id != 99) {
                    groupList.add(group);
                }
                ClusterServiceRoleGroupConfig saved = new ClusterServiceRoleGroupConfig();
                saved.setRoleGroupId(id);
                saved.setClusterId(5);
                saved.setServiceName("DS");
                saved.setConfigVersion(4);
                saved.setConfigJson(JSON.toJSONString(List.of(config("database", "live-" + id), config("enabled", false), config("empty", ""), config("apiToken", "token-" + id))));
                saved.setConfigFileJson(ServiceConfigUtils.serializeConfigFileMap(Map.of(generator("source.conf"), List.of(config("database", "live-" + id)))));
                configs.insert(saved);
            }
            when(groups.selectList(any())).thenReturn(groupList);
            DataSource locks = mock(DataSource.class);
            when(locks.getConnection()).thenAnswer(call -> DsUpgradeRollbackLockTest.lockConnection(new AtomicBoolean(), false));
            DsUpgradeAttemptStore raw = new DsUpgradeAttemptStore(instances, commands, mock(ClusterServiceRoleInstanceMapper.class), frames, locks);
            ReflectionTestUtils.setField(raw, "baseMapper", attempts);
            ReflectionTestUtils.setField(raw, "roleGroupMapper", groups);
            ReflectionTestUtils.setField(raw, "roleGroupConfigMapper", configs);
            ProxyFactory proxy = new ProxyFactory(raw);
            proxy.setProxyTargetClass(true);
            proxy.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(db), new AnnotationTransactionAttributeSource()));
            store = (DsUpgradeAttemptStore) proxy.getProxy();
            DsUpgradeAttemptEntity attempt = new DsUpgradeAttemptEntity();
            attempt.setUpgradeId("upgrade");
            attempt.setClusterId(5);
            attempt.setServiceInstanceId(17);
            attempt.setActiveServiceInstanceId(17);
            attempt.setServiceName("DS");
            attempt.setOperationKind("UPGRADE");
            attempt.setSourceFrameServiceId(44);
            attempt.setSourceDdlMd5("source-ddl");
            attempt.setSourceProgramVersion("3.4.1");
            attempt.setTargetFrameServiceId(21);
            attempt.setTargetDdlMd5("target-ddl");
            attempt.setTargetProgramVersion("3.4.3");
            attempt.setTargetPackageSha256("a".repeat(64));
            attempt.setObservedSchemaVersion("3.4.3");
            attempt.setTargetInstallDir("ds-3.4.3");
            attempt.setStableLink("ds");
            attempt.setPhase("AWAITING_ACCEPTANCE");
            attempt.setPreparedBy("operator");
            attempt.setPreparedTime(new Date());
            attempt.setCreateTime(new Date());
            attempt.setUpdateTime(new Date());
            attempts.insert(attempt);
        }
        void accept() {
            store.withRollbackExecutionLock(17, () -> {
                store.finalizeAcceptance("upgrade", "operator", new Date());
                return null;
            });
        }
        int version() {
            return jdbc.queryForObject("select version_id from accepted_instance where id=17", Integer.class);
        }
    }
}
