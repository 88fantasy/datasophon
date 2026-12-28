CREATE TABLE t_ddh_dag_definition_entity (id VARCHAR(64) PRIMARY KEY,cluster_id INT,status VARCHAR(50),started_time TIMESTAMP,completed_time TIMESTAMP);
CREATE TABLE t_ddh_node_definition_entity (id VARCHAR(64) PRIMARY KEY,dag_id VARCHAR(64),status VARCHAR(50),started_time TIMESTAMP,completed_time TIMESTAMP,node_config TEXT);
CREATE TABLE t_ddh_edge_definition_entity (dag_id VARCHAR(64),from_node_id VARCHAR(64),to_node_id VARCHAR(64));
CREATE TABLE t_ddh_cluster_service_command (command_id VARCHAR(128) PRIMARY KEY,cluster_id INT,service_instance_id INT,service_name VARCHAR(128),command_state INT,command_type INT);
CREATE TABLE t_ddh_cluster_service_command_host_command (host_command_id VARCHAR(128) PRIMARY KEY,command_id VARCHAR(128),service_role_name VARCHAR(128),hostname VARCHAR(255),command_state INT,command_type INT);
CREATE TABLE t_ddh_cluster_service_command_host (command_id VARCHAR(128),command_state INT);
CREATE TABLE t_ddh_cluster_service_instance (id INT PRIMARY KEY,cluster_id INT,service_name VARCHAR(128));
CREATE TABLE t_ddh_frame_service (frame_id INT,service_name VARCHAR(64),service_version VARCHAR(32));
