package com.datasophon.api.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.datasophon.dao.mapper.FrameServiceRoleMapper;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

class FrameServiceRoleParentNameTest {
    @Test
    void parentServiceNameIsUniqueAcrossVersionsButRealServiceAmbiguityStillFails() throws Exception {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:role-parent-" + java.util.UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE t_ddh_frame_info(id INT PRIMARY KEY, frame_code VARCHAR(80))");
            statement.execute("CREATE TABLE t_ddh_frame_service(id INT PRIMARY KEY, frame_id INT, service_name VARCHAR(80))");
            statement.execute("CREATE TABLE t_ddh_frame_service_role(service_id INT, service_role_name VARCHAR(80))");
            statement.execute("INSERT INTO t_ddh_frame_info VALUES(1,'datacluster-physical')");
            statement.execute("INSERT INTO t_ddh_frame_service VALUES(4,1,'DS'),(104,1,'DS')");
            statement.execute("INSERT INTO t_ddh_frame_service_role VALUES(4,'MasterServer'),(104,'MasterServer')");
        }
        Configuration configuration = new Configuration(new Environment("test", new JdbcTransactionFactory(), dataSource));
        try (var mapperXml = getClass().getResourceAsStream("/mapper/FrameServiceRoleMapper.xml")) {
            new XMLMapperBuilder(mapperXml, configuration, "mapper/FrameServiceRoleMapper.xml", configuration.getSqlFragments()).parse();
        }
        SqlSessionFactory factory = new SqlSessionFactoryBuilder().build(configuration);
        try (SqlSession session = factory.openSession()) {
            FrameServiceRoleMapper mapper = session.getMapper(FrameServiceRoleMapper.class);
            assertThat(mapper.getServiceName("datacluster-physical", "MasterServer")).isEqualTo("DS");
        }
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.execute("INSERT INTO t_ddh_frame_service VALUES(204,1,'OTHER')");
            statement.execute("INSERT INTO t_ddh_frame_service_role VALUES(204,'MasterServer')");
        }
        try (SqlSession session = factory.openSession()) {
            FrameServiceRoleMapper mapper = session.getMapper(FrameServiceRoleMapper.class);
            assertThatThrownBy(() -> mapper.getServiceName("datacluster-physical", "MasterServer"))
                    .isInstanceOf(org.apache.ibatis.exceptions.TooManyResultsException.class);
        }
    }
}
