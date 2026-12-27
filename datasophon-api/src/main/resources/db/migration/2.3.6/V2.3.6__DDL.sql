CREATE TABLE IF NOT EXISTS t_ddh_command_node (
    node_id varchar(64) NOT NULL,
    dag_id varchar(64) NOT NULL,
    service_command_id varchar(128) NOT NULL,
    phase varchar(24) NOT NULL,
    owner_id varchar(36) DEFAULT NULL,
    revision bigint NOT NULL DEFAULT 0,
    required_steps int NOT NULL,
    reason_code varchar(48) DEFAULT NULL,
    evidence_time datetime(3) DEFAULT NULL,
    PRIMARY KEY (node_id),
    UNIQUE KEY uk_command_node_service (service_command_id),
    KEY idx_command_node_dag (dag_id, phase),
    KEY idx_command_node_scan (phase, evidence_time, node_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS t_ddh_command_step (
    node_id varchar(64) NOT NULL,
    host_command_id varchar(128) NOT NULL,
    step_type varchar(32) NOT NULL,
    state varchar(24) NOT NULL,
    role_group_id int DEFAULT NULL,
    config_id int DEFAULT NULL,
    command_id varchar(36) DEFAULT NULL,
    attempt_id varchar(36) DEFAULT NULL,
    payload_digest char(64) DEFAULT NULL,
    evidence_time datetime(3) DEFAULT NULL,
    PRIMARY KEY (node_id, host_command_id, step_type),
    UNIQUE KEY uk_command_step_attempt (attempt_id),
    KEY idx_command_step_host (host_command_id, step_type),
    CONSTRAINT fk_command_step_node FOREIGN KEY (node_id) REFERENCES t_ddh_command_node (node_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
