package com.datasophon.api.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

class CommandReconciliationMigration236Test {
    @Test
    void resumesPartialDdlAndPreservesReadyAndStepEvidenceAcrossRestart() {
        String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(url, "sa", ""));
        try {
            jdbc.execute("CREATE TABLE migration_history (version VARCHAR(128) PRIMARY KEY, execute_user VARCHAR(128), execute_date TIMESTAMP, success TINYINT)");
            jdbc.execute("INSERT INTO migration_history VALUES ('2.3.5','admin',CURRENT_TIMESTAMP,1)");
            DatabaseMigration migration = new DatabaseMigration(jdbc);
            ReflectionTestUtils.setField(migration, "url", url);
            ReflectionTestUtils.setField(migration, "username", "sa");
            ReflectionTestUtils.setField(migration, "password", "");
            migration.migration();
            String insert = "INSERT INTO t_ddh_command_node (node_id,dag_id,service_command_id,phase,required_steps) VALUES ('n','d','s','READY',1)";
            jdbc.update(insert);
            jdbc.execute("DROP TABLE t_ddh_command_step");
            jdbc.update("UPDATE migration_history SET success=0 WHERE version='2.3.6'");
            migration.migration();
            String step = "INSERT INTO t_ddh_command_step (node_id,host_command_id,step_type,state,role_group_id,config_id) VALUES ('n','h','CONFIGURE','SUCCESS',17,42)";
            jdbc.update(step);
            migration.migration();
            assertThat(jdbc.queryForList("SELECT version FROM migration_history WHERE success=1 ORDER BY version", String.class))
                    .containsExactly("2.3.5", "2.3.6");
            assertThat(jdbc.queryForObject("SELECT phase FROM t_ddh_command_node", String.class)).isEqualTo("READY");
            assertThat(jdbc.queryForObject("SELECT config_id FROM t_ddh_command_step WHERE state='SUCCESS' AND role_group_id=17", Integer.class)).isEqualTo(42);
            assertThatThrownBy(() -> jdbc.update(insert)).isInstanceOf(DuplicateKeyException.class);
            assertThatThrownBy(() -> jdbc.update(step)).isInstanceOf(DuplicateKeyException.class);
        } finally {
            jdbc.execute("SHUTDOWN");
        }
    }
}
