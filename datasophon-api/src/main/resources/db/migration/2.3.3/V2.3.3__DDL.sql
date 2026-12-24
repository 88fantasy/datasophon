CREATE TABLE IF NOT EXISTS `t_ddh_service_upgrade_attempt` (
    `id` bigint NOT NULL AUTO_INCREMENT,
    `upgrade_id` varchar(64) NOT NULL,
    `cluster_id` int NOT NULL,
    `service_instance_id` int NOT NULL,
    `active_service_instance_id` int DEFAULT NULL,
    `service_name` varchar(64) NOT NULL,
    `upgrade_mode` varchar(32) NOT NULL,
    `operation_kind` varchar(16) NOT NULL,
    `command_id` varchar(64) DEFAULT NULL,
    `operator_stop_command_id` varchar(64) DEFAULT NULL,
    `recovery_command_id` varchar(64) DEFAULT NULL,
    `source_frame_service_id` int DEFAULT NULL,
    `source_ddl_md5` varchar(64) DEFAULT NULL,
    `target_frame_service_id` int NOT NULL,
    `source_program_version` varchar(32) DEFAULT NULL,
    `source_schema_version` varchar(32) DEFAULT NULL,
    `observed_schema_version` varchar(32) DEFAULT NULL,
    `target_program_version` varchar(32) NOT NULL,
    `target_ddl_md5` varchar(64) NOT NULL,
    `target_package_sha256` char(64) NOT NULL,
    `current_install_dir` varchar(255) DEFAULT NULL,
    `target_install_dir` varchar(255) NOT NULL,
    `stable_link` varchar(64) NOT NULL,
    `schema_fingerprint` varchar(512) DEFAULT NULL,
    `backup_reference` varchar(512) DEFAULT NULL,
    `backup_recoverability_confirmed` tinyint(1) NOT NULL DEFAULT 0,
    `backup_confirmed_by` varchar(128) DEFAULT NULL,
    `backup_confirmed_time` datetime(3) DEFAULT NULL,
    `drain_confirmed` tinyint(1) NOT NULL DEFAULT 0,
    `prepared_by` varchar(128) NOT NULL,
    `prepared_time` datetime(3) NOT NULL,
    `rollback_stop_confirmed_by` varchar(128) DEFAULT NULL,
    `rollback_stop_confirmed_time` datetime(3) DEFAULT NULL,
    `backup_restore_confirmed_by` varchar(128) DEFAULT NULL,
    `backup_restore_confirmed_time` datetime(3) DEFAULT NULL,
    `accepted_by` varchar(128) DEFAULT NULL,
    `accepted_time` datetime(3) DEFAULT NULL,
    `cancelled_by` varchar(128) DEFAULT NULL,
    `cancelled_time` datetime(3) DEFAULT NULL,
    `reconciled_by` varchar(128) DEFAULT NULL,
    `reconciled_time` datetime(3) DEFAULT NULL,
    `phase` varchar(64) NOT NULL,
    `lock_version` int NOT NULL DEFAULT 0,
    `last_operation` varchar(64) DEFAULT NULL,
    `last_result` varchar(64) DEFAULT NULL,
    `last_error` text,
    `last_receipt_json` longtext,
    `role_snapshot_json` longtext,
    `node_state_json` longtext,
    `node_plan_json` longtext,
    `merged_config_json` longtext,
    `operation_history_json` longtext,
    `create_time` datetime(3) NOT NULL,
    `update_time` datetime(3) NOT NULL,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_srv_upgrade_attempt_id` (`upgrade_id`),
    UNIQUE KEY `uk_srv_upgrade_active_instance` (`active_service_instance_id`),
    KEY `idx_srv_upgrade_instance` (`service_instance_id`, `create_time`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Generic physical service upgrade attempts and recovery checkpoints';

-- Before migrating, review any rows returned by:
-- SELECT frame_id, service_name, service_version, COUNT(*)
-- FROM t_ddh_frame_service
-- GROUP BY frame_id, service_name, service_version HAVING COUNT(*) > 1;
-- Resolve duplicates with reference checks before retrying. Never delete them automatically.
ALTER TABLE `t_ddh_frame_service`
    ADD UNIQUE KEY `uk_frame_service_version` (`frame_id`, `service_name`, `service_version`);

ALTER TABLE `t_ddh_frame_service`
    ADD COLUMN `meta_path` varchar(255) NOT NULL DEFAULT '' COMMENT '元数据相对版本路径，空串表示平铺根目录';

CREATE INDEX `idx_srv_upgrade_command` ON `t_ddh_service_upgrade_attempt` (`command_id`);
CREATE INDEX `idx_srv_upgrade_operator_stop` ON `t_ddh_service_upgrade_attempt` (`operator_stop_command_id`);
