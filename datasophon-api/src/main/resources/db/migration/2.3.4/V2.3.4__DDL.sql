-- No backfill: neither installation nor update time proves that a status probe succeeded.
ALTER TABLE t_ddh_cluster_service_role_instance
    ADD COLUMN last_reliable_time DATETIME(3) NULL COMMENT '最近一次明确观测的时间';
ALTER TABLE t_ddh_cluster_service_role_instance
    ADD COLUMN last_probe_status VARCHAR(16) NULL COMMENT 'RUNNING、STOPPED 为有效观测，UNKNOWN 为未知，NULL 为未观测';
ALTER TABLE t_ddh_cluster_service_role_instance
    ADD COLUMN last_probe_reason VARCHAR(64) NULL COMMENT '巡检观测原因码';
ALTER TABLE t_ddh_cluster_service_role_instance
    ADD COLUMN probe_seq BIGINT NULL COMMENT '最近一次发起探测的序号';
ALTER TABLE t_ddh_cluster_service_role_instance
    ADD COLUMN observation_seq BIGINT NULL COMMENT '最近一次采纳观测的序号';
