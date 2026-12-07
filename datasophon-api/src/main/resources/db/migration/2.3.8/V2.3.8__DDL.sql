ALTER TABLE `t_ddh_service_upgrade_attempt`
    ADD COLUMN `recovery_command_id` varchar(64) DEFAULT NULL AFTER `operator_stop_command_id`;
