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

package com.datasophon.api.service.upgrade;

import static com.datasophon.api.service.upgrade.UpgradeTestFixtures.masterNode;
import static com.datasophon.api.service.upgrade.UpgradeTestFixtures.serviceRole;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.datasophon.api.dag.repo.SimpleDAGRepository;
import com.datasophon.api.hook.ServiceHookDispatcher;
import com.datasophon.api.load.Application;
import com.datasophon.api.master.DAGExecutor;
import com.datasophon.api.master.InspectionDispatcher;
import com.datasophon.api.master.K8SDAGExecutor;
import com.datasophon.api.master.MasterScheduledService;
import com.datasophon.api.master.recovery.CommandDagRunner;
import com.datasophon.api.master.service.ServiceRoleStatusCheckService;
import com.datasophon.api.master.strategy.ServiceLifecycleStrategy;
import com.datasophon.api.master.strategy.ServiceRoleExecutor;
import com.datasophon.api.service.ClusterServiceRoleInstanceService;
import com.datasophon.api.service.cluster.K8sClusterConfigService;
import com.datasophon.api.service.cmd.ClusterK8sServiceCommandService;
import com.datasophon.api.service.cmd.impl.ClusterK8sServiceCommandServiceImpl;
import com.datasophon.api.service.dag.DAGService;
import com.datasophon.api.service.instance.K8sServiceInstanceService;
import com.datasophon.api.service.k8s.K8sService;
import com.datasophon.api.service.upgrade.impl.ServiceUpgradeAttemptStoreImpl;
import com.datasophon.api.service.upgrade.impl.ServiceUpgradeServiceImpl;
import com.datasophon.api.vo.k8s.K8sDeploymentInfo;
import com.datasophon.common.command.dag.DAGExecCommand;
import com.datasophon.common.enums.CommandType;
import com.datasophon.common.enums.ServiceRoleType;
import com.datasophon.common.model.ServiceNode;
import com.datasophon.common.model.k8s.K8sServiceNode;
import com.datasophon.common.utils.JacksonUtils;
import com.datasophon.dao.entity.ClusterServiceRoleInstanceEntity;
import com.datasophon.dao.entity.cluster.K8sClusterConfig;
import com.datasophon.dao.enums.dag.DagStatus;
import com.datasophon.dao.enums.dag.NodeStatus;
import com.datasophon.dao.mapper.ServiceUpgradeAttemptMapper;
import com.datasophon.dao.mapper.cmd.ClusterK8sServiceCommandMapper;
import com.datasophon.dao.mapper.cmd.ClusterServiceCommandMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.sql.DataSource;

import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import com.baomidou.mybatisplus.core.conditions.Wrapper;

/** Isolated DAGs with a real upgrade checkpoint. No connection to an external Worker or K8s cluster. */
public final class InspectionBusinessLoad implements AutoCloseable {

    private final ApplicationContext previous = Application.getContext();
    private final CountDownLatch progressed = new CountDownLatch(3);
    private final CountDownLatch release = new CountDownLatch(1);
    private final Map<String, String> threads = new ConcurrentHashMap<>();
    private final JdbcTemplate jdbc;
    private final ClusterK8sServiceCommandMapper k8sCommands;
    private final ServiceUpgradeAttemptStoreImpl store;
    private final ServiceRoleExecutor roles = mock(ServiceRoleExecutor.class);
    private final K8sService k8s = mock(K8sService.class);
    private final SimpleDAGRepository physical;
    private final SimpleDAGRepository kubernetes;
    private final SimpleDAGRepository upgrade;

    public InspectionBusinessLoad() throws Exception {
        var db = UpgradeStoreFixtures.database("inspection");
        jdbc = new JdbcTemplate(db);
        String ddl = Files.readString(Path.of("src/main/resources/db/migration/2.3.3/V2.3.3__DDL.sql"));
        jdbc.execute(ddl.substring(0, ddl.indexOf(';')));
        jdbc.execute("""
                CREATE TABLE t_ddh_cluster_service_command (
                  command_id varchar(64) PRIMARY KEY, service_instance_id int, command_type int, command_state int,
                  command_name varchar(64), service_name varchar(64), cluster_id int, command_progress int,
                  create_by varchar(64), create_time datetime, end_time datetime)
                """);
        jdbc.update("INSERT INTO t_ddh_cluster_service_command (command_id,service_instance_id,command_type,command_state) VALUES ('upgrade',29,?,1)",
                CommandType.UPGRADE_SERVICE.getValue());
        jdbc.update("""
                INSERT INTO t_ddh_service_upgrade_attempt (
                  upgrade_id,command_id,cluster_id,service_instance_id,active_service_instance_id,service_name,
                  upgrade_mode,operation_kind,target_frame_service_id,target_program_version,target_ddl_md5,
                  target_package_sha256,target_install_dir,stable_link,prepared_by,prepared_time,phase,create_time,update_time)
                VALUES ('upgrade-29','upgrade',5,29,29,'ZOOKEEPER','STATELESS_DIRECT','UPGRADE',6,'3.9','ddl','package',
                  'zk-3.9','zk','operator',CURRENT_TIMESTAMP,'PREPARED',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
                """);
        jdbc.execute("""
                CREATE TABLE t_ddh_cluster_k8s_service_command (
                  command_id varchar(64) PRIMARY KEY, command_progress int, command_state int, end_time datetime)
                """);
        jdbc.update("INSERT INTO t_ddh_cluster_k8s_service_command VALUES ('scale',0,1,NULL)");
        var session = new SqlSessionTemplate(UpgradeStoreFixtures.sessionFactory(db, true,
                ServiceUpgradeAttemptMapper.class, ClusterServiceCommandMapper.class, ClusterK8sServiceCommandMapper.class));
        k8sCommands = session.getMapper(ClusterK8sServiceCommandMapper.class);
        var lockSource = mock(DataSource.class);
        var held = new AtomicBoolean();
        when(lockSource.getConnection()).thenAnswer(call -> UpgradeStoreFixtures.lockConnection(held));
        store = new ServiceUpgradeAttemptStoreImpl(null, session.getMapper(ClusterServiceCommandMapper.class), null, null, lockSource);
        ReflectionTestUtils.setField(store, "baseMapper", session.getMapper(ServiceUpgradeAttemptMapper.class));

        var role = serviceRole("ZkServer", "healthy", ServiceRoleType.MASTER);
        physical = repository(masterNode("ZOOKEEPER", CommandType.INSTALL_SERVICE, "install", role));
        role.setServiceInstanceId(29);
        upgrade = repository(masterNode("ZOOKEEPER", CommandType.UPGRADE_SERVICE, "upgrade", role));
        var node = new K8sServiceNode();
        node.setCommandType(CommandType.STOP_SERVICE);
        node.setCommandId("scale");
        node.setClusterId(5);
        node.setServiceName("echo");
        node.setNamespace("isolated");
        node.setServiceInstanceId(12);
        kubernetes = repository(node);
    }

    private static SimpleDAGRepository repository(Object node) {
        return new SimpleDAGRepository(List.of(JacksonUtils.write(node)), List.of());
    }

    public void register(AnnotationConfigApplicationContext context) {
        var config = new K8sClusterConfig();
        var configs = mock(K8sClusterConfigService.class);
        when(configs.getByClusterId(5)).thenReturn(config);
        var deployments = List.of(mock(K8sDeploymentInfo.class));
        when(k8s.listDeployments(eq(config), any())).thenReturn(deployments);
        doAnswer(call -> {
            signal("k8s");
            return null;
        }).when(k8s).scaleDeployments(config, deployments, 0);
        context.registerBean(Application.class);
        context.registerBean(K8sClusterConfigService.class, () -> configs);
        context.registerBean(ClusterK8sServiceCommandMapper.class, () -> k8sCommands);
        context.registerBean(ClusterK8sServiceCommandServiceImpl.class);
        context.registerBean(K8sService.class, () -> k8s);
        context.registerBean(K8sServiceInstanceService.class, () -> mock(K8sServiceInstanceService.class));
        context.registerBean(K8SDAGExecutor.class, () -> new K8SDAGExecutor(mock(DAGService.class, delegatesTo(kubernetes)), context.getBean(ClusterK8sServiceCommandService.class)));

        doAnswer(call -> {
            ServiceNode node = call.getArgument(0);
            assertThat(node.getMasterRoles().getFirst().getHostname()).isEqualTo("healthy");
            signal("physical");
            return null;
        }).when(roles).execute(any(ServiceNode.class));
        context.registerBean("install", DAGExecutor.class, () -> executor(physical, List.of()));
        context.registerBean("upgrade", DAGExecutor.class, () -> executor(upgrade, List.of(checkpoint())));
    }

    private DAGExecutor executor(SimpleDAGRepository repository, List<ServiceLifecycleStrategy> strategies) {
        return new DAGExecutor(mock(DAGService.class, delegatesTo(repository)), null, null, null,
                mock(ServiceHookDispatcher.class), strategies, roles, store, mock(CommandDagRunner.class));
    }

    // Run the production lock, command claim and first phase transition. Stop before remote side effects.
    private ServiceLifecycleStrategy checkpoint() {
        var admission = mock(ServiceUpgradeAdmissionService.class);
        when(admission.findByCommandId("upgrade")).thenAnswer(call -> store.findByCommandId("upgrade"));
        var upgrades = new ServiceUpgradeServiceImpl(store, admission, null, null, null);
        return new ServiceLifecycleStrategy() {
            @Override
            public boolean supports(ServiceNode node) {
                return node.getCommandType() == CommandType.UPGRADE_SERVICE;
            }

            @Override
            public void execute(ServiceNode node) {
                upgrades.executeWithInstanceLock(29, node.getCommandId(), node.getCommandType(), () -> {
                    var attempt = upgrades.beginDeployment(node.getCommandId());
                    upgrades.advance(attempt.getUpgradeId(), ServiceUpgradePhase.PREPARED,
                            ServiceUpgradePhase.STOPPING_OLD_ROLES, "STOP_OLD_ROLES");
                    signal("upgrade");
                });
            }
        };
    }

    private void signal(String path) {
        threads.put(path, Thread.currentThread().getName());
        progressed.countDown();
        try {
            if (!release.await(15, SECONDS)) {
                throw new AssertionError("business tasks did not overlap");
            }
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    public void run(AnnotationConfigApplicationContext context) throws Exception {
        try {
            context.getBean("install", DAGExecutor.class).execDAG(command("install"));
            context.getBean(K8SDAGExecutor.class).execK8SDAG(command("scale"));
            context.getBean("upgrade", DAGExecutor.class).execDAG(command("upgrade"));
            assertThat(progressed.await(10, SECONDS)).as("business paths %s", threads).isTrue();
            assertThat(threads.values()).doesNotHaveDuplicates().allMatch(name -> name.startsWith("master-async-"));
            assertThat(jdbc.queryForObject("SELECT command_progress FROM t_ddh_cluster_k8s_service_command", Integer.class)).isEqualTo(10);
            var before = store.findActive(29);
            assertThat(before.getPhase()).isEqualTo("STOPPING_OLD_ROLES");
            assertThat(before.getLockVersion()).isOne();
            assertThat(before.getLastOperation()).isEqualTo("STOP_OLD_ROLES");
            var active = new ClusterServiceRoleInstanceEntity();
            active.setHostname("upgrading");
            active.setServiceId(29);
            var other = new ClusterServiceRoleInstanceEntity();
            other.setHostname("full");
            other.setServiceId(30);
            var instances = mock(ClusterServiceRoleInstanceService.class);
            when(instances.list(any(Wrapper.class))).thenReturn(List.of(active, other));
            var checks = mock(ServiceRoleStatusCheckService.class);
            var dispatcher = context.getBean(InspectionDispatcher.class);
            long rejected = dispatcher.counts().rejected();
            new MasterScheduledService(null, null, instances, checks, dispatcher, null, store).checkServiceRoles();
            assertThat(dispatcher.counts().rejected() - rejected).isOne();
            verifyNoInteractions(checks);
            assertThat(store.findActive(29)).isEqualTo(before);
            assertThat(jdbc.queryForObject("SELECT command_state FROM t_ddh_cluster_service_command WHERE command_id='upgrade'", Integer.class))
                    .isOne();
        } finally {
            release.countDown();
        }
        await().untilAsserted(() -> {
            for (var repository : List.of(physical, kubernetes, upgrade)) {
                assertThat(repository.getDagById("1").getStatus()).isEqualTo(DagStatus.SUCCESS);
                assertThat(repository.getNodeById("0").getStatus()).isEqualTo(NodeStatus.SUCCESS);
            }
        });
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM t_ddh_cluster_k8s_service_command
                WHERE command_id='scale' AND command_state=2 AND command_progress=100 AND end_time IS NOT NULL
                """, Integer.class)).isOne();
        verify(roles).execute(any(ServiceNode.class));
        verify(k8s).scaleDeployments(any(), any(), eq(0));
        assertThat(store.findActive(29).getLockVersion()).isOne();
    }

    public void verifyBusinessRejection(AnnotationConfigApplicationContext context) {
        context.getBean("masterExecutor", ThreadPoolTaskExecutor.class).shutdown();
        assertThatThrownBy(() -> context.getBean("install", DAGExecutor.class).execDAG(command("install"))).isInstanceOf(TaskRejectedException.class);
        assertThatThrownBy(() -> context.getBean(K8SDAGExecutor.class).execK8SDAG(command("scale"))).isInstanceOf(TaskRejectedException.class);
        assertThatThrownBy(() -> context.getBean("upgrade", DAGExecutor.class).execDAG(command("upgrade"))).isInstanceOf(TaskRejectedException.class);
        assertThat(store.findActive(29).getLockVersion()).isOne();
    }

    private static DAGExecCommand command(String id) {
        var command = new DAGExecCommand();
        command.setDagId(id);
        return command;
    }

    @Override
    public void close() {
        ReflectionTestUtils.setField(Application.class, "context", previous);
        jdbc.execute("SHUTDOWN");
    }
}
