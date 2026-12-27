CREATE TABLE IF NOT EXISTS `t_ddh_logical_command` (
    `command_id` varchar(36) NOT NULL,
    `host_command_id` varchar(128) DEFAULT NULL,
    `upgrade_id` varchar(128) DEFAULT NULL,
    `owner_command_id` varchar(128) DEFAULT NULL,
    `cluster_id` int NOT NULL,
    `service_instance_id` int NOT NULL,
    `service_name` varchar(128) NOT NULL,
    `service_role_name` varchar(128) NOT NULL,
    `hostname` varchar(255) NOT NULL,
    `operation_type` varchar(32) NOT NULL,
    `payload_digest` char(64) NOT NULL,
    `latest_attempt_id` varchar(36) NOT NULL,
    `status` varchar(24) NOT NULL,
    `create_time` datetime(3) NOT NULL,
    `update_time` datetime(3) NOT NULL,
    PRIMARY KEY (`command_id`),
    UNIQUE KEY `uk_command_host_operation` (`host_command_id`, `operation_type`),
    KEY `idx_command_target` (`cluster_id`, `service_instance_id`, `service_role_name`, `hostname`),
    KEY `idx_command_owner` (`upgrade_id`, `owner_command_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `t_ddh_command_attempt` (
    `attempt_id` varchar(36) NOT NULL,
    `command_id` varchar(36) NOT NULL,
    `status` varchar(24) NOT NULL,
    `create_time` datetime(3) NOT NULL,
    `update_time` datetime(3) NOT NULL,
    PRIMARY KEY (`attempt_id`),
    KEY `idx_attempt_command` (`command_id`, `create_time`),
    KEY `idx_attempt_status` (`status`, `update_time`),
    CONSTRAINT `fk_attempt_command` FOREIGN KEY (`command_id`) REFERENCES `t_ddh_logical_command` (`command_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
