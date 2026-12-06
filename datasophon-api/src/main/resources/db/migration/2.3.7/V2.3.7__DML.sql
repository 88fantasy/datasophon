-- The generic table is authoritative for attempts that were copied from the legacy ledger.
-- Preserve the legacy active marker wherever there is no matching attempt in the new ledger.
UPDATE `t_ddh_ds_upgrade_attempt` legacy
SET `active_service_instance_id` = NULL
WHERE legacy.`active_service_instance_id` IS NOT NULL
  AND EXISTS (
      SELECT 1 FROM `t_ddh_service_upgrade_attempt` generic
      WHERE generic.`upgrade_id` = legacy.`upgrade_id`
        AND generic.`cluster_id` = legacy.`cluster_id`
        AND generic.`service_instance_id` = legacy.`service_instance_id`
        AND generic.`service_name` = legacy.`service_name`
  );
