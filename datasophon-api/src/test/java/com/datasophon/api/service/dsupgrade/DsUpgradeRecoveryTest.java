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
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.datasophon.api.exceptions.BusinessException;
import com.datasophon.api.master.transport.WorkerCallAdapter;
import com.datasophon.api.service.ClusterInfoService;
import com.datasophon.api.service.ClusterServiceInstanceService;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.service.ClusterServiceRoleInstanceWebuisService;
import com.datasophon.api.service.FrameServiceRoleService;
import com.datasophon.api.service.FrameServiceService;
import com.datasophon.api.service.host.ClusterHostService;
import com.datasophon.common.enums.CommandType;
import com.datasophon.dao.entity.ClusterServiceInstanceEntity;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.entity.DsUpgradeAttemptEntity;
import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.dao.entity.cmd.ClusterServiceCommandEntity;
import com.datasophon.dao.enums.CommandState;
import com.datasophon.dao.enums.RoleType;
import com.datasophon.dao.enums.ServiceState;
import com.datasophon.dao.mapper.ClusterServiceInstanceMapper;
import com.datasophon.dao.mapper.ClusterServiceRoleInstanceMapper;
import com.datasophon.dao.mapper.DsUpgradeAttemptMapper;
import com.datasophon.dao.mapper.FrameServiceMapper;
import com.datasophon.dao.mapper.cmd.ClusterServiceCommandMapper;

import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.alibaba.fastjson2.JSON;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;

class DsUpgradeRecoveryTest {

    private static final int CLUSTER = 5;
    private static final int INSTANCE = 17;
    private static final int SOURCE = 44;
    private static final int TARGET = 21;
    private static final int SOURCE_ROLE = 70;
    private static final int SOURCE_ROLE_GROUP = 80;
    private static final String INSTALL_COMMAND = "install-command";

    @Test
    void cancelsPreparedAttemptAndKeepsTheFirstOperatorsAudit() throws Exception {
        try (Fixture f = new Fixture()) {
            f.mapper.insert(upgrade("upgrade"));

            assertThat(f.service.cancel(CLUSTER, "upgrade", "operator-a").getPhase()).isEqualTo("CANCELLED");
            assertThat(f.store.findActive(INSTANCE)).isNull();
            assertThat(f.service.cancel(CLUSTER, "upgrade", "operator-b").getPhase()).isEqualTo("CANCELLED");
            DsUpgradeAttemptEntity closed = f.store.findByUpgradeId("upgrade");
            var history = JSON.parseArray(closed.getOperationHistoryJson());
            assertThat(history).hasSize(2);
            assertThat(history.getJSONObject(0).getString("operation")).isEqualTo("INSPECT_SCHEMA");
            assertThat(history.getJSONObject(1).getString("operator")).isEqualTo("operator-a");
            assertThat(history.getJSONObject(1).getDate("recordedAt")).isNotNull();
        }
    }

    @Test
    void cancelRejectsAnAttemptWithABoundCommand() throws Exception {
        try (Fixture f = new Fixture()) {
            DsUpgradeAttemptEntity bound = upgrade("bound");
            bound.setCommandId("upgrade-command");
            f.mapper.insert(bound);

            assertThatThrownBy(() -> f.service.cancel(CLUSTER, "bound", "operator"))
                    .isInstanceOf(BusinessException.class).hasMessageContaining("未绑定命令");
            assertThat(f.store.findActive(INSTANCE).getUpgradeId()).isEqualTo("bound");
        }
    }

    @Test
    void closesFailedInstallBeforeDispatchAndAllowsNewAttempt() throws Exception {
        try (Fixture f = new Fixture()) {
            DsUpgradeAttemptEntity failed = install("failed");
            f.mapper.insert(failed);
            f.installCommand(CommandState.FAILED);
            assertThatThrownBy(() -> f.service.closeFailedInstall(CLUSTER, "failed", false, "operator"))
                    .isInstanceOf(BusinessException.class).hasMessageContaining("明确确认");

            var closed = f.service.closeFailedInstall(CLUSTER, "failed", true, "operator");
            assertThat(closed.getPhase()).isEqualTo("CANCELLED");
            assertThat(closed.getLastResult()).isEqualTo("NO_SIDE_EFFECTS_CONFIRMED");
            assertThat(f.store.findActive(INSTANCE)).isNull();
            assertThatThrownBy(() -> f.store.updateReceipts("failed", "{}", "[]", "{}", "INSTALL_TARGET_ROLE", "IN_PROGRESS", ""))
                    .isInstanceOf(BusinessException.class);
            DsUpgradeAttemptEntity retry = install("retry");
            retry.setCommandId("retry-command");
            f.store.createInstallAfterAdmission(retry);
            assertThat(f.store.findActive(INSTANCE).getUpgradeId()).isEqualTo("retry");
        }
    }

    @Test
    void failedInstallWithPossibleSchemaOrNodeChangesRemainsActive() throws Exception {
        try (Fixture f = new Fixture()) {
            DsUpgradeAttemptEntity failed = install("failed");
            failed.setPhase(DsUpgradePhase.INDETERMINATE.name());
            failed.setOperationHistoryJson("[{\"operation\":\"INITIALIZE_SCHEMA\",\"result\":\"IN_PROGRESS\"}]");
            f.mapper.insert(failed);
            f.installCommand(CommandState.FAILED);

            assertThatThrownBy(() -> f.service.closeFailedInstall(CLUSTER, "failed", true, "operator"))
                    .isInstanceOf(BusinessException.class).hasMessageContaining("保留实例占位");
            assertThat(f.store.findActive(INSTANCE).getUpgradeId()).isEqualTo("failed");
        }
    }

    @Test
    void prepareLocksBothDefinitionsInIdOrderAfterLockingTheInstance() throws Exception {
        try (Fixture f = new Fixture()) {
            f.sourceDefinition();
            f.store.createAfterAdmission(upgrade("upgrade"));
            var order = inOrder(f.instances, f.roles, f.frames);
            order.verify(f.instances).selectByIdForUpdate(INSTANCE);
            order.verify(f.roles).selectList(argThat(query -> query.getSqlSegment().endsWith("FOR UPDATE")));
            order.verify(f.frames).selectByIdForUpdate(TARGET);
            order.verify(f.frames).selectByIdForUpdate(SOURCE);
            assertThat(f.store.findActive(INSTANCE).getUpgradeId()).isEqualTo("upgrade");
        }
    }

    @Test
    void prepareRejectsSourceRoleReplacementRebindingOrMoveAfterWorkerPreflight() throws Exception {
        try (Fixture f = new Fixture()) {
            f.sourceDefinition();
            for (ClusterServiceRoleInstanceEntity changed : List.of(
                    sourceRole(SOURCE_ROLE + 1, "old-master", SOURCE_ROLE_GROUP),
                    sourceRole(SOURCE_ROLE, "old-master", SOURCE_ROLE_GROUP + 1),
                    sourceRole(SOURCE_ROLE, "other-master", SOURCE_ROLE_GROUP))) {
                when(f.roles.selectList(any())).thenReturn(List.of(changed));
                assertThatThrownBy(() -> f.store.createAfterAdmission(upgrade("upgrade")))
                        .isInstanceOf(BusinessException.class).hasMessageContaining("源角色快照已变化");
                assertThat(f.store.findActive(INSTANCE)).isNull();
            }
        }
    }

    @Test
    void installRejectsATargetChangedBeforeTheDefinitionWasLocked() throws Exception {
        try (Fixture f = new Fixture()) {
            when(f.frames.selectByIdForUpdate(TARGET)).thenReturn(definition(TARGET, "3.4.3", "other-ddl"));
            assertThatThrownBy(() -> f.store.createInstallAfterAdmission(install("install")))
                    .isInstanceOf(BusinessException.class).hasMessageContaining("固定服务定义已变化");
            assertThat(f.store.findActive(INSTANCE)).isNull();
        }
    }

    @Test
    void newBindingsPinFenceEnrollmentWhileLegacyBindingsRemainUnenrolled() throws Exception {
        try (Fixture f = new Fixture()) {
            f.mapper.insert(upgrade("upgrade"));
            f.store.bindDeployment("upgrade", TARGET, "3.4.3", "target-ddl", "deployment-command");
            var enrolled = f.store.requireCommandFenceEnrollment("upgrade", "deployment-command");
            assertThat(JSON.parseArray(enrolled.getOperationHistoryJson())).hasSize(2);
            f.store.bindDeployment("upgrade", TARGET, "3.4.3", "target-ddl", "deployment-command");
            assertThat(JSON.parseArray(f.store.findByUpgradeId("upgrade").getOperationHistoryJson())).hasSize(2);
        }
        try (Fixture f = new Fixture()) {
            var legacy = upgrade("legacy");
            legacy.setCommandId("legacy-command");
            f.mapper.insert(legacy);
            f.store.bindDeployment("legacy", TARGET, "3.4.3", "target-ddl", "legacy-command");
            assertThatThrownBy(() -> f.store.requireCommandFenceEnrollment("legacy", "legacy-command"))
                    .hasMessageContaining("历史 DS 命令");
        }
    }

    @Test
    void readinessProofPinsTheExactHostSetAndCannotBeReplayed() throws Exception {
        try (Fixture f = new Fixture()) {
            var attempt = upgrade("upgrade");
            attempt.setNodePlanJson("{\"source\":{},\"target\":{}}");
            f.mapper.insert(attempt);
            f.store.bindDeployment("upgrade", TARGET, "3.4.3", "target-ddl", "deployment-command");
            f.store.withRollbackExecutionLock(INSTANCE, () -> {
                assertThatThrownBy(() -> f.store.pinCommandFenceReady("upgrade", "deployment-command", attempt.getNodePlanJson(), List.of("target")))
                        .hasMessageContaining("节点计划");
                f.store.pinCommandFenceReady("upgrade", "deployment-command", attempt.getNodePlanJson(), List.of("source", "target"));
                assertThatThrownBy(() -> f.store.pinCommandFenceReady("upgrade", "deployment-command", attempt.getNodePlanJson(), List.of("source", "target")))
                        .hasMessageContaining("禁止自动重放");
                return null;
            });
            var saved = f.store.findByUpgradeId("upgrade");
            var history = JSON.parseArray(saved.getOperationHistoryJson());
            assertThat(history).hasSize(3);
            assertThat(history.getJSONObject(2).getList("hosts", String.class)).containsExactly("source", "target");
            assertThat(saved.getNodeStateJson()).isEqualTo("{}");
            assertThat(saved.getPhase()).isEqualTo("PREPARED");
        }
    }

    @Test
    void readinessProofCannotOverwriteHistoryChangedBeforeCompareAndSet() throws Exception {
        try (Fixture f = new Fixture()) {
            var attempt = upgrade("upgrade");
            attempt.setNodePlanJson("{\"host\":{}}");
            f.mapper.insert(attempt);
            f.store.bindDeployment("upgrade", TARGET, "3.4.3", "target-ddl", "deployment-command");
            DsUpgradeAttemptMapper racing = mock(DsUpgradeAttemptMapper.class, org.mockito.AdditionalAnswers.delegatesTo(f.mapper));
            org.mockito.Mockito.doAnswer(call -> {
                var changed = f.store.findByUpgradeId("upgrade");
                var history = JSON.parseArray(changed.getOperationHistoryJson());
                history.add(JSON.parseObject("{\"operation\":\"EXTERNAL_AUDIT\"}"));
                changed.setOperationHistoryJson(history.toJSONString());
                f.mapper.updateById(changed);
                return f.mapper.update(null, call.getArgument(1, com.baomidou.mybatisplus.core.conditions.Wrapper.class));
            }).when(racing).update(org.mockito.ArgumentMatchers.isNull(), any(com.baomidou.mybatisplus.core.conditions.Wrapper.class));
            ReflectionTestUtils.setField(f.store, "baseMapper", racing);
            f.store.withRollbackExecutionLock(INSTANCE, () -> {
                assertThatThrownBy(() -> f.store.pinCommandFenceReady("upgrade", "deployment-command", attempt.getNodePlanJson(), List.of("host")))
                        .hasMessageContaining("证明写入失败");
                return null;
            });
            var saved = f.store.findActive(INSTANCE);
            assertThat(saved.getOperationHistoryJson()).contains("EXTERNAL_AUDIT").doesNotContain("COMMAND_FENCE_V1_READY");
            assertThat(saved.getPhase()).isEqualTo("PREPARED");
        }
    }

    @Test
    void installFenceMetadataAloneDoesNotPreventNoSideEffectsClosure() throws Exception {
        try (Fixture f = new Fixture()) {
            var attempt = install("install");
            f.store.createInstallAfterAdmission(attempt);
            assertThat(f.store.requireCommandFenceEnrollment("install", INSTALL_COMMAND)).isNotNull();
            f.installCommand(CommandState.FAILED);
            assertThat(f.service.closeFailedInstall(CLUSTER, "install", true, "operator").getPhase()).isEqualTo("CANCELLED");
            assertThat(f.store.findActive(INSTANCE)).isNull();
        }
    }

    @Test
    void operatorStopReservationPinsItsOwnCommandEnrollment() throws Exception {
        try (Fixture f = new Fixture()) {
            var attempt = upgrade("upgrade");
            attempt.setPhase("AWAITING_ACCEPTANCE");
            attempt.setCommandId("old-command");
            f.mapper.insert(attempt);
            f.store.reserveOperatorStop("upgrade", INSTANCE, "stop-command");
            assertThat(f.store.requireCommandFenceEnrollment("upgrade", "stop-command").getOperatorStopCommandId()).isEqualTo("stop-command");
            assertThatThrownBy(() -> f.store.requireCommandFenceEnrollment("upgrade", "old-command")).hasMessageContaining("历史 DS 命令");
        }
    }

    private static DsUpgradeAttemptEntity upgrade(String id) {
        DsUpgradeAttemptEntity attempt = attempt(id, "UPGRADE", DsUpgradePhase.PREPARED);
        attempt.setSourceFrameServiceId(SOURCE);
        attempt.setSourceProgramVersion("3.4.1");
        attempt.setSourceDdlMd5("source-ddl");
        attempt.setRoleSnapshotJson("""
                {"source":[{"roleName":"MasterServer","hostname":"old-master","roleType":"MASTER",\
                "roleInstanceId":%d,"roleGroupId":%d}],"target":[]}
                """.formatted(SOURCE_ROLE, SOURCE_ROLE_GROUP));
        attempt.setOperationHistoryJson("[{\"operation\":\"INSPECT_SCHEMA\",\"result\":\"SCHEMA_VERSION_READ\"}]");
        attempt.setLastOperation("INSPECT_SCHEMA");
        return attempt;
    }

    private static DsUpgradeAttemptEntity install(String id) {
        DsUpgradeAttemptEntity attempt = attempt(id, "INSTALL", DsUpgradePhase.FAILED);
        attempt.setCommandId(INSTALL_COMMAND);
        return attempt;
    }

    private static DsUpgradeAttemptEntity attempt(String id, String kind, DsUpgradePhase phase) {
        Date now = new Date();
        DsUpgradeAttemptEntity attempt = new DsUpgradeAttemptEntity();
        attempt.setUpgradeId(id);
        attempt.setClusterId(CLUSTER);
        attempt.setServiceInstanceId(INSTANCE);
        attempt.setActiveServiceInstanceId(INSTANCE);
        attempt.setServiceName("DS");
        attempt.setOperationKind(kind);
        attempt.setTargetFrameServiceId(TARGET);
        attempt.setTargetDdlMd5("target-ddl");
        attempt.setTargetProgramVersion("3.4.3");
        attempt.setTargetPackageSha256("a".repeat(64));
        attempt.setTargetInstallDir("ds-3.4.3");
        attempt.setStableLink("ds");
        attempt.setDrainConfirmed(false);
        attempt.setPreparedBy("admin");
        attempt.setPreparedTime(now);
        attempt.setCreateTime(now);
        attempt.setUpdateTime(now);
        attempt.setPhase(phase.name());
        attempt.setNodeStateJson("{}");
        attempt.setOperationHistoryJson("[]");
        return attempt;
    }

    private static FrameServiceEntity definition(int id, String version, String md5) {
        return new FrameServiceEntity().setId(id).setServiceName("DS").setServiceVersion(version).setServiceJsonMd5(md5);
    }

    private static ClusterServiceRoleInstanceEntity sourceRole(int id, String hostname, int groupId) {
        ClusterServiceRoleInstanceEntity role = new ClusterServiceRoleInstanceEntity();
        role.setId(id);
        role.setClusterId(CLUSTER);
        role.setServiceId(INSTANCE);
        role.setServiceRoleName("MasterServer");
        role.setHostname(hostname);
        role.setRoleType(RoleType.MASTER);
        role.setRoleGroupId(groupId);
        return role;
    }

    private static class Fixture implements AutoCloseable {

        private final SqlSession session;
        private final DsUpgradeAttemptMapper mapper;
        private final ClusterServiceInstanceMapper instances = mock(ClusterServiceInstanceMapper.class);
        private final FrameServiceMapper frames = mock(FrameServiceMapper.class);
        private final ClusterServiceCommandMapper commands = mock(ClusterServiceCommandMapper.class);
        private final ClusterServiceRoleInstanceMapper roles = mock(ClusterServiceRoleInstanceMapper.class);
        private final ClusterServiceInstanceEntity instance = new ClusterServiceInstanceEntity();
        private final DsUpgradeAttemptStore store;
        private final DsUpgradeService service;

        private Fixture() throws Exception {
            JdbcDataSource db = new JdbcDataSource();
            db.setURL("jdbc:h2:mem:ds-recovery-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
            try (var connection = db.getConnection(); var statement = connection.createStatement()) {
                Path migrations = Path.of("src/main/resources/db/migration");
                statement.execute(Files.readString(migrations.resolve("2.3.3/V2.3.3__DDL.sql")));
                String alter = Files.readString(migrations.resolve("2.3.4/V2.3.4__DDL.sql"));
                for (String column : alter.substring(alter.indexOf("ADD COLUMN")).split(",\\s*\\n")) {
                    statement.execute("ALTER TABLE t_ddh_ds_upgrade_attempt " + column);
                }
            }
            MybatisConfiguration configuration = new MybatisConfiguration();
            configuration.setEnvironment(new Environment("recovery", new JdbcTransactionFactory(), db));
            configuration.addMapper(DsUpgradeAttemptMapper.class);
            configuration.addMapper(ClusterServiceRoleInstanceMapper.class);
            session = new MybatisSqlSessionFactoryBuilder().build(configuration).openSession(true);
            mapper = session.getMapper(DsUpgradeAttemptMapper.class);

            instance.setId(INSTANCE);
            instance.setServiceName("DS");
            instance.setClusterId(CLUSTER);
            instance.setServiceState(ServiceState.WAIT_INSTALL);
            when(instances.selectByIdForUpdate(INSTANCE)).thenReturn(instance);
            when(frames.selectByIdForUpdate(TARGET)).thenReturn(definition(TARGET, "3.4.3", "target-ddl"));
            when(commands.selectCount(any())).thenReturn(0L);
            DataSource lockSource = mock(DataSource.class);
            AtomicBoolean locked = new AtomicBoolean();
            when(lockSource.getConnection()).thenAnswer(call -> DsUpgradeRollbackLockTest.lockConnection(locked, false));
            when(roles.selectCount(any())).thenReturn(0L);
            when(roles.selectList(any())).thenReturn(List.of(sourceRole(SOURCE_ROLE, "old-master", SOURCE_ROLE_GROUP)));
            store = new DsUpgradeAttemptStore(instances, commands, roles, frames, lockSource);
            ReflectionTestUtils.setField(store, "baseMapper", mapper);
            service = new DsUpgradeService(store, mock(ClusterServiceInstanceService.class),
                    mock(ClusterServiceRoleInstanceService.class), mock(ClusterInfoService.class),
                    mock(FrameServiceService.class), mock(FrameServiceRoleService.class), mock(ClusterHostService.class),
                    mock(WorkerCallAdapter.class), mock(ClusterServiceRoleInstanceWebuisService.class));
        }

        private void sourceDefinition() {
            instance.setFrameServiceId(SOURCE);
            when(frames.selectByIdForUpdate(SOURCE)).thenReturn(definition(SOURCE, "3.4.1", "source-ddl"));
        }

        private void installCommand(CommandState state) {
            ClusterServiceCommandEntity command = new ClusterServiceCommandEntity();
            command.setCommandId(INSTALL_COMMAND);
            command.setClusterId(CLUSTER);
            command.setServiceInstanceId(INSTANCE);
            command.setServiceName("DS");
            command.setCommandType(CommandType.INSTALL_SERVICE.getValue());
            command.setCommandState(state);
            when(commands.selectById(INSTALL_COMMAND)).thenReturn(command);
        }

        @Override
        public void close() {
            session.close();
        }
    }
}
