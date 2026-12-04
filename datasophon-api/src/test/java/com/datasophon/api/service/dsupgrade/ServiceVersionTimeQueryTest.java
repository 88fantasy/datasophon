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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.datasophon.api.dto.v2.ServiceInstanceResponse;
import com.datasophon.api.service.FrameServiceService;
import com.datasophon.api.service.impl.ClusterServiceInstanceServiceImpl;
import com.datasophon.api.service.upgrade.ServiceUpgradeAttemptStore;
import com.datasophon.dao.entity.FrameServiceEntity;
import com.datasophon.dao.entity.ServiceUpgradeAttemptEntity;
import com.datasophon.dao.entity.cmd.ClusterServiceCommandEntity;
import com.datasophon.dao.mapper.DsUpgradeAttemptMapper;
import com.datasophon.dao.mapper.cmd.ClusterServiceCommandMapper;

import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;

import java.sql.Timestamp;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;

class ServiceVersionTimeQueryTest {
    @Test
    void commandTimesExcludeFailuresUnfinishedOtherCommandsClustersAndInstances() throws Exception {
        var db = database();
        try (var connection = db.getConnection(); var sql = connection.createStatement()) {
            sql.execute("CREATE TABLE t_ddh_cluster_service_command (service_instance_id INT, cluster_id INT, command_type INT, command_state INT, end_time TIMESTAMP)");
            sql.execute("INSERT INTO t_ddh_cluster_service_command VALUES "
                    + "(17,5,1,2,'2026-01-01 10:00:00'),(17,5,1,2,'2026-02-01 10:00:00'),"
                    + "(17,5,7,2,'2026-03-01 10:00:00'),(17,5,1,3,'2026-04-01 10:00:00'),"
                    + "(17,5,7,1,'2026-04-01 10:00:00'),(17,5,7,2,NULL),"
                    + "(17,5,4,2,'2026-04-01 10:00:00'),(17,6,1,2,'2026-04-01 10:00:00'),"
                    + "(18,5,1,2,'2026-04-01 10:00:00'),(NULL,5,1,2,'2026-04-01 10:00:00'),"
                    + "(17,5,7,4,'2026-05-01 10:00:00')");
        }
        try (var session = factory(db).openSession()) {
            var results = session.getMapper(ClusterServiceCommandMapper.class).selectVersionCompletions(5, List.of(17), 1, 7, 2);
            assertThat(results).hasSize(2);
            var install = results.stream().filter(row -> row.getCommandType() == 1).findFirst().orElseThrow();
            var upgrade = results.stream().filter(row -> row.getCommandType() == 7).findFirst().orElseThrow();
            assertThat(install.getServiceInstanceId()).isEqualTo(17);
            assertThat(install.getEndTime()).isEqualTo(Timestamp.valueOf("2026-02-01 10:00:00"));
            assertThat(upgrade.getEndTime()).isEqualTo(Timestamp.valueOf("2026-03-01 10:00:00"));
        }
    }

    @Test
    void dsTimeComesFromAcceptedCurrentTargetRegardlessOfLaterAttempt() throws Exception {
        var db = database();
        try (var connection = db.getConnection(); var sql = connection.createStatement()) {
            sql.execute("CREATE TABLE t_ddh_cluster_service_instance (id INT, cluster_id INT, frame_service_id INT)");
            sql.execute(
                    "CREATE TABLE t_ddh_ds_upgrade_attempt (service_instance_id INT, cluster_id INT, target_frame_service_id INT, operation_kind VARCHAR(20), phase VARCHAR(40), accepted_time TIMESTAMP)");
            sql.execute("INSERT INTO t_ddh_cluster_service_instance VALUES (17,5,21),(18,5,21),(19,6,21)");
            sql.execute("INSERT INTO t_ddh_ds_upgrade_attempt VALUES "
                    + "(17,5,21,'UPGRADE','SUCCEEDED','2026-01-01 10:00:00'),"
                    + "(17,5,21,'UPGRADE','SUCCEEDED','2026-02-01 10:00:00'),"
                    + "(17,5,22,'UPGRADE','SUCCEEDED','2026-03-01 10:00:00'),"
                    + "(17,5,21,'UPGRADE','AWAITING_ACCEPTANCE','2026-03-01 10:00:00'),"
                    + "(17,5,21,'UPGRADE','FAILED','2026-03-01 10:00:00'),"
                    + "(17,5,21,'UPGRADE','ROLLED_BACK','2026-03-01 10:00:00'),"
                    + "(17,5,21,'UPGRADE','SUCCEEDED',NULL),"
                    + "(17,6,21,'UPGRADE','SUCCEEDED','2026-03-01 10:00:00'),"
                    + "(18,5,21,'UPGRADE','SUCCEEDED','2026-03-01 10:00:00'),"
                    + "(19,6,21,'UPGRADE','SUCCEEDED','2026-03-01 10:00:00'),"
                    + "(17,5,21,'INSTALL','SUCCEEDED','2026-03-01 10:00:00')");
        }
        try (var session = factory(db).openSession()) {
            var results = session.getMapper(DsUpgradeAttemptMapper.class).selectAcceptedVersionTimes(5, List.of(17, 19));
            assertThat(results).hasSize(1);
            assertThat(results.getFirst().getServiceInstanceId()).isEqualTo(17);
            assertThat(results.getFirst().getAcceptedTime()).isEqualTo(Timestamp.valueOf("2026-02-01 10:00:00"));
        }
    }

    @Test
    void nonDsLedgerUsesAcceptedTimeAndIgnoresUpgradeCommandsWhileOpenOrRolledBack() {
        var frames = mock(FrameServiceService.class);
        var attempts = mock(ServiceUpgradeAttemptStore.class);
        var commands = mock(ClusterServiceCommandMapper.class);
        var service = new ClusterServiceInstanceServiceImpl();
        ReflectionTestUtils.setField(service, "frameServiceService", frames);
        ReflectionTestUtils.setField(service, "serviceUpgradeAttempts", attempts);
        ReflectionTestUtils.setField(service, "commandMapper", commands);
        var awaiting = response(31, "OTELCOLLECTOR", 40);
        var rolledBack = response(32, "OTELCOLLECTOR", 40);
        var accepted = response(33, "OTELCOLLECTOR", 40);
        var historical = response(34, "KAFKA", 8);
        when(frames.listByIds(List.of(40, 8))).thenReturn(List.of(
                new FrameServiceEntity().setId(40).setServiceVersion("0.157.0"),
                new FrameServiceEntity().setId(8).setServiceVersion("3.4.0")));
        when(commands.selectVersionCompletions(5, List.of(31, 32, 33, 34), 1, 7, 2)).thenReturn(List.of(
                completion(31, 1, 1000), completion(31, 7, 9000),
                completion(32, 7, 8000),
                completion(33, 1, 2000), completion(33, 7, 9500),
                completion(34, 7, 4000)));
        when(attempts.findCurrentSummaries(5, List.of(31, 32, 33, 34))).thenReturn(Map.of(
                31, attempt(31, "AWAITING_ACCEPTANCE"),
                32, attempt(32, "ROLLED_BACK"),
                33, attempt(33, "SUCCEEDED")));
        var acceptedRow = attempt(33, "SUCCEEDED");
        acceptedRow.setAcceptedTime(new Date(5000));
        when(attempts.findAcceptedVersionTimes(5, List.of(31, 32, 33, 34))).thenReturn(Map.of(33, acceptedRow));

        ReflectionTestUtils.invokeMethod(service, "enrichVersionDetails", 5,
                List.of(awaiting, rolledBack, accepted, historical));

        assertThat(awaiting.getVersionTime()).isEqualTo(new Date(1000));
        assertThat(awaiting.getVersionTimeType()).isEqualTo("INSTALL");
        assertThat(rolledBack.getVersionTime()).isNull();
        assertThat(rolledBack.getVersionTimeType()).isNull();
        assertThat(accepted.getVersionTime()).isEqualTo(new Date(5000));
        assertThat(accepted.getVersionTimeType()).isEqualTo("UPGRADE");
        assertThat(historical.getVersionTime()).isEqualTo(new Date(4000));
        assertThat(historical.getVersionTimeType()).isEqualTo("UPGRADE");
    }

    private static ServiceInstanceResponse response(int id, String serviceName, int frameServiceId) {
        var response = new ServiceInstanceResponse();
        response.setId(id);
        response.setClusterId(5);
        response.setServiceName(serviceName);
        response.setFrameServiceId(frameServiceId);
        return response;
    }

    private static ServiceUpgradeAttemptEntity attempt(int instanceId, String phase) {
        var attempt = new ServiceUpgradeAttemptEntity();
        attempt.setServiceInstanceId(instanceId);
        attempt.setPhase(phase);
        attempt.setOperationKind("UPGRADE");
        return attempt;
    }

    private static ClusterServiceCommandEntity completion(int instanceId, int type, long time) {
        var command = new ClusterServiceCommandEntity();
        command.setServiceInstanceId(instanceId);
        command.setCommandType(type);
        command.setEndTime(new Date(time));
        return command;
    }

    private static JdbcDataSource database() {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:version-time-" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        return db;
    }

    private static org.apache.ibatis.session.SqlSessionFactory factory(JdbcDataSource db) {
        var config = new MybatisConfiguration();
        config.setEnvironment(new Environment("test", new JdbcTransactionFactory(), db));
        config.addMapper(DsUpgradeAttemptMapper.class);
        config.addMapper(ClusterServiceCommandMapper.class);
        return new MybatisSqlSessionFactoryBuilder().build(config);
    }
}
