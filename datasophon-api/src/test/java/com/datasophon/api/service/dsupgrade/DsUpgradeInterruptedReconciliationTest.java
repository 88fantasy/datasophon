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

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.master.transport.DsCommandDispatchContext;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.model.DsCommandIdentity;
import com.datasophon.dao.entity.*;
import com.datasophon.dao.entity.cmd.*;
import com.datasophon.dao.enums.CommandState;
import com.datasophon.dao.enums.ServiceState;
import com.datasophon.dao.mapper.*;
import com.datasophon.dao.mapper.cmd.*;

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

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;

class DsUpgradeInterruptedReconciliationTest {
    @Test
    void closesOnlyPendingRowsPreservesSuccessAndActiveAttemptAndIsIdempotent() throws Exception {
        Fixture f = new Fixture(true);
        f.run(() -> {
            var snapshot = f.store.reconciliationSnapshot(5, "upgrade", "command");
            assertThat(snapshot.beforeDispatch()).isTrue();
            f.store.finishReconciliation(snapshot, "operator", List.of("NO_DISPATCH"), Map.of());
            assertThat(f.store.reconciliationSnapshot(5, "upgrade", "command").alreadyReconciled()).isTrue();
        });
        assertThat(f.commands.selectById("command").getCommandState()).isEqualTo(CommandState.FAILED);
        assertThat(f.hosts.selectById("host-0").getCommandState()).isEqualTo(CommandState.FAILED);
        assertThat(f.hosts.selectById("host-1").getCommandState()).isEqualTo(CommandState.FAILED);
        assertThat(f.hosts.selectById("host-2").getCommandState()).isEqualTo(CommandState.SUCCESS);
        assertThat(f.hosts.selectById("host-3").getCommandState()).isEqualTo(CommandState.CANCEL);
        assertThat(f.hostCommands.selectById("role-2").getCommandState()).isEqualTo(CommandState.SUCCESS);
        assertThat(f.hostCommands.selectById("role-3").getCommandState()).isEqualTo(CommandState.CANCEL);
        assertThat(f.store.findActive(17)).isNotNull();
        assertThat(f.store.findByUpgradeId("upgrade").getOperationHistoryJson()).contains("operator", "RECONCILE_INTERRUPTED");
        f.run(() -> assertThat(f.store.cancelPrepared(5, 17, "upgrade", "operator").getPhase()).isEqualTo("CANCELLED"));
        assertThat(f.store.findActive(17)).isNull();
    }

    @Test
    void lateDagReceiptAndTerminalTransitionCannotOverwriteReconciliation() throws Exception {
        Fixture f = new Fixture(true);
        f.run(() -> f.store.finishReconciliation(f.store.reconciliationSnapshot(5, "upgrade", "command"), "operator", List.of(), Map.of()));
        f.run(() -> DsCommandDispatchContext.run(new DsCommandIdentity(5, 17, "upgrade", "command"), () -> {
            assertThatThrownBy(() -> f.store.updateReceipts("upgrade", "{}", "[]", "{}", "LATE", "SUCCESS", ""))
                    .isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> f.store.transition("upgrade", DsUpgradePhase.PREPARED, DsUpgradePhase.SUCCEEDED, "LATE", "SUCCESS", ""))
                    .isInstanceOf(BusinessException.class);
        }));
        assertThat(f.store.findActive(17).getOperationHistoryJson()).contains("RECONCILE_INTERRUPTED");
        assertThat(f.store.findActive(17).getPhase()).isEqualTo("PREPARED");
        assertThatThrownBy(() -> f.store.requireCommandFenceEnrollment("upgrade", "command")).hasMessageContaining("禁止旧执行者");
    }

    @Test
    void transactionRollsBackAttemptAndAllCommandTablesIfLastChildUpdateFails() throws Exception {
        Fixture f = new Fixture(true);
        ClusterServiceCommandHostCommandMapper failing = mock(ClusterServiceCommandHostCommandMapper.class,
                org.mockito.AdditionalAnswers.delegatesTo(f.hostCommands));
        doThrow(new IllegalStateException("child update failed")).when(failing).update(isNull(), any(com.baomidou.mybatisplus.core.conditions.Wrapper.class));
        ReflectionTestUtils.setField(f.raw, "hostCommandMapper", failing);
        f.run(() -> assertThatThrownBy(() -> f.store.finishReconciliation(f.store.reconciliationSnapshot(5, "upgrade", "command"),
                "operator", List.of(), Map.of())).hasMessage("child update failed"));
        assertThat(f.commands.selectById("command").getCommandState()).isEqualTo(CommandState.RUNNING);
        assertThat(f.hosts.selectById("host-0").getCommandState()).isEqualTo(CommandState.WAIT);
        assertThat(f.store.findActive(17).getOperationHistoryJson()).doesNotContain("RECONCILE_INTERRUPTED");
    }

    @Test
    void staleEvidenceAndLegacyCommandCannotBeClosed() throws Exception {
        Fixture f = new Fixture(true);
        f.run(() -> {
            var snapshot = f.store.reconciliationSnapshot(5, "upgrade", "command");
            f.jdbc.update("update t_ddh_ds_upgrade_attempt set operation_history_json = ? where upgrade_id = ?", "[]", "upgrade");
            assertThatThrownBy(() -> f.store.finishReconciliation(snapshot, "operator", List.of(), Map.of())).hasMessageContaining("证据已改变");
            assertThatThrownBy(() -> f.store.reconciliationSnapshot(5, "upgrade", "command")).hasMessageContaining("历史 DS 命令");
        });
        assertThat(f.commands.selectById("command").getCommandState()).isEqualTo(CommandState.RUNNING);
    }

    @Test
    void dispatchedCommandRequiresExactReadyHostSetAndRetainsAttemptAfterClosure() throws Exception {
        Fixture f = new Fixture(false);
        f.run(() -> {
            var snapshot = f.store.reconciliationSnapshot(5, "upgrade", "command");
            assertThat(snapshot.beforeDispatch()).isFalse();
            assertThat(snapshot.hosts()).containsExactly("host");
            f.store.finishReconciliation(snapshot, "operator", List.of("QUIESCENT"), Map.of());
        });
        assertThat(f.store.findActive(17).getPhase()).isEqualTo("INDETERMINATE");
        assertThat(f.commands.selectById("command").getCommandState()).isEqualTo(CommandState.FAILED);
    }

    @Test
    void nonemptyInstallPreflightCanBeReconciledAndClosedWithoutAnyServiceSideEffects() throws Exception {
        Fixture f = new Fixture(true);
        f.jdbc.update("update t_ddh_ds_upgrade_attempt set operation_kind = ? where upgrade_id = ?", "INSTALL", "upgrade");
        f.jdbc.update("update t_ddh_cluster_service_command set command_type = ? where command_id = ?", CommandType.INSTALL_SERVICE.getValue(), "command");
        var installHistory = com.alibaba.fastjson2.JSON.parseArray(f.store.findByUpgradeId("upgrade").getOperationHistoryJson());
        installHistory.remove(0); // INSTALL has no source-schema inspection.
        f.jdbc.update("update t_ddh_ds_upgrade_attempt set operation_history_json = ? where upgrade_id = ?", installHistory.toJSONString(), "upgrade");
        f.run(() -> {
            f.store.recordInstallPreflight("upgrade", "command", "host", com.datasophon.grpc.api.DsUpgradeReply.newBuilder()
                    .setResult(com.datasophon.grpc.api.DsUpgradeResult.REJECTED).build());
            var snapshot = f.store.reconciliationSnapshot(5, "upgrade", "command");
            assertThat(snapshot.beforeDispatch()).isTrue();
            f.store.finishReconciliation(snapshot, "operator", List.of(), Map.of());
            assertThat(f.store.closeFailedInstall(5, 17, "upgrade", "operator").getPhase()).isEqualTo("CANCELLED");
        });
        assertThat(f.store.findActive(17)).isNull();
    }

    @Test
    void fixedPlanChangeAndUninspectedChildHostAbortAtomicClosure() throws Exception {
        Fixture f = new Fixture(false);
        f.run(() -> {
            var snapshot = f.store.reconciliationSnapshot(5, "upgrade", "command");
            f.jdbc.update("update t_ddh_cluster_service_command_host set hostname = ? where command_host_id = ?", "unknown", "host-0");
            assertThatThrownBy(() -> f.store.finishReconciliation(snapshot, "operator", List.of(), Map.of())).hasMessageContaining("已核对范围");
            f.jdbc.update("update t_ddh_cluster_service_command_host set hostname = ? where command_host_id = ?", "host", "host-0");
            f.jdbc.update("update t_ddh_ds_upgrade_attempt set node_plan_json = ? where upgrade_id = ?", "{}", "upgrade");
            assertThatThrownBy(() -> f.store.finishReconciliation(snapshot, "operator", List.of(), Map.of())).hasMessageContaining("证据已改变");
        });
        assertThat(f.commands.selectById("command").getCommandState()).isEqualTo(CommandState.RUNNING);
    }

    private static final class Fixture {
        final JdbcTemplate jdbc;
        final DsUpgradeAttemptMapper attempts;
        final ClusterServiceCommandMapper commands;
        final ClusterServiceCommandHostMapper hosts;
        final ClusterServiceCommandHostCommandMapper hostCommands;
        final DsUpgradeAttemptStore raw;
        final DsUpgradeAttemptStore store;
        Fixture(boolean beforeDispatch) throws Exception {
            JdbcDataSource db = new JdbcDataSource();
            db.setURL("jdbc:h2:mem:reconcile-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
            jdbc = new JdbcTemplate(db);
            jdbc.execute(Files.readString(Path.of("src/main/resources/db/migration/2.3.3/V2.3.3__DDL.sql")));
            String alter = Files.readString(Path.of("src/main/resources/db/migration/2.3.4/V2.3.4__DDL.sql"));
            for (String column : alter.substring(alter.indexOf("ADD COLUMN")).split(",\\s*\\n")) {
                jdbc.execute("ALTER TABLE t_ddh_ds_upgrade_attempt " + column);
            }
            jdbc.execute(
                    "create table t_ddh_cluster_service_command(command_id varchar(64) primary key, create_by varchar(64), create_time timestamp, command_name varchar(128), command_state int, command_progress int, cluster_id int, service_name varchar(64), command_type int, end_time timestamp, service_instance_id int)");
            jdbc.execute(
                    "create table t_ddh_cluster_service_command_host(command_host_id varchar(64) primary key, hostname varchar(64), command_state int, command_progress int, command_id varchar(64), create_time timestamp)");
            jdbc.execute(
                    "create table t_ddh_cluster_service_command_host_command(host_command_id varchar(64) primary key, command_name varchar(128), command_state int, command_progress int, command_host_id varchar(64), command_id varchar(64), hostname varchar(64), service_role_name varchar(64), service_role_type int, result_msg varchar(256), create_time timestamp, command_type int, sort int)");
            MybatisConfiguration config = new MybatisConfiguration();
            config.setEnvironment(new Environment("reconcile", new SpringManagedTransactionFactory(), db));
            for (Class<?> mapper : List.of(DsUpgradeAttemptMapper.class, ClusterServiceCommandMapper.class, ClusterServiceCommandHostMapper.class, ClusterServiceCommandHostCommandMapper.class)) {
                config.addMapper(mapper);
            }
            SqlSessionTemplate session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config));
            attempts = session.getMapper(DsUpgradeAttemptMapper.class);
            commands = session.getMapper(ClusterServiceCommandMapper.class);
            hosts = session.getMapper(ClusterServiceCommandHostMapper.class);
            hostCommands = session.getMapper(ClusterServiceCommandHostCommandMapper.class);
            var instances = mock(ClusterServiceInstanceMapper.class);
            var instance = new ClusterServiceInstanceEntity();
            instance.setId(17);
            instance.setClusterId(5);
            instance.setServiceName("DS");
            instance.setServiceState(ServiceState.WAIT_INSTALL);
            when(instances.selectByIdForUpdate(17)).thenReturn(instance);
            DataSource locks = mock(DataSource.class);
            AtomicBoolean held = new AtomicBoolean();
            when(locks.getConnection()).thenAnswer(call -> DsUpgradeRollbackLockTest.lockConnection(held, false));
            raw = new DsUpgradeAttemptStore(instances, commands, mock(ClusterServiceRoleInstanceMapper.class), mock(FrameServiceMapper.class), locks);
            ReflectionTestUtils.setField(raw, "baseMapper", attempts);
            ReflectionTestUtils.setField(raw, "commandHostMapper", hosts);
            ReflectionTestUtils.setField(raw, "hostCommandMapper", hostCommands);
            ProxyFactory proxy = new ProxyFactory(raw);
            proxy.setProxyTargetClass(true);
            proxy.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(db), new AnnotationTransactionAttributeSource()));
            store = (DsUpgradeAttemptStore) proxy.getProxy();
            DsUpgradeAttemptEntity a = new DsUpgradeAttemptEntity();
            a.setUpgradeId("upgrade");
            a.setClusterId(5);
            a.setServiceInstanceId(17);
            a.setActiveServiceInstanceId(17);
            a.setServiceName("DS");
            a.setOperationKind("UPGRADE");
            a.setTargetFrameServiceId(21);
            a.setTargetProgramVersion("3.4.3");
            a.setTargetDdlMd5("target-ddl");
            a.setTargetPackageSha256("a".repeat(64));
            a.setTargetInstallDir("ds-3.4.3");
            a.setStableLink("ds");
            a.setPreparedBy("operator");
            a.setPreparedTime(new Date());
            a.setCreateTime(new Date());
            a.setUpdateTime(new Date());
            a.setPhase("PREPARED");
            a.setNodeStateJson("{}");
            a.setOperationHistoryJson("[{\"operation\":\"INSPECT_SCHEMA\"}]");
            a.setNodePlanJson("{\"host\":{}}");
            attempts.insert(a);
            store.bindDeployment("upgrade", 21, "3.4.3", "target-ddl", "command");
            if (!beforeDispatch) {
                run(() -> store.pinCommandFenceReady("upgrade", "command", a.getNodePlanJson(), List.of("host")));
                jdbc.update("update t_ddh_ds_upgrade_attempt set phase = ?, node_state_json = ? where upgrade_id = ?", "MIGRATING_SCHEMA",
                        "{\"host\":{\"_service\":{\"MIGRATE_SCHEMA\":\"IN_PROGRESS\"}}}", "upgrade");
            }
            ClusterServiceCommandEntity command = new ClusterServiceCommandEntity();
            command.setCommandId("command");
            command.setClusterId(5);
            command.setServiceInstanceId(17);
            command.setServiceName("DS");
            command.setCommandType(CommandType.UPGRADE_SERVICE.getValue());
            command.setCommandState(CommandState.RUNNING);
            commands.insert(command);
            int i = 0;
            for (CommandState state : List.of(CommandState.WAIT, CommandState.RUNNING, CommandState.SUCCESS, CommandState.CANCEL)) {
                var host = new ClusterServiceCommandHostEntity();
                host.setCommandHostId("host-" + i);
                host.setCommandId("command");
                host.setHostname("host");
                host.setCommandState(state);
                hosts.insert(host);
                var role = new ClusterServiceCommandHostCommandEntity();
                role.setHostCommandId("role-" + i);
                role.setCommandId("command");
                role.setCommandHostId("host-" + i);
                role.setHostname("host");
                role.setCommandState(state);
                hostCommands.insert(role);
                i++;
            }
        }
        void run(Runnable action) {
            store.withRollbackExecutionLock(17, () -> {
                action.run();
                return null;
            });
        }
    }
}
