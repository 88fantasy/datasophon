ALTER TABLE `t_ddh_ds_upgrade_attempt`
    ADD COLUMN `backup_recoverability_confirmed` tinyint(1) NOT NULL DEFAULT 0 AFTER `backup_reference`,
    ADD COLUMN `backup_confirmed_by` varchar(128) DEFAULT NULL AFTER `backup_recoverability_confirmed`,
    ADD COLUMN `backup_confirmed_time` datetime(3) DEFAULT NULL AFTER `backup_confirmed_by`,
    ADD COLUMN `node_plan_json` longtext AFTER `node_state_json`;
