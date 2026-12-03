-- Before migrating, review any rows returned by:
-- SELECT frame_id, service_name, service_version, COUNT(*)
-- FROM t_ddh_frame_service
-- GROUP BY frame_id, service_name, service_version HAVING COUNT(*) > 1;
-- Resolve duplicates with reference checks before retrying. Never delete them automatically.
ALTER TABLE t_ddh_frame_service
    ADD UNIQUE KEY uk_frame_service_version (frame_id, service_name, service_version);

ALTER TABLE t_ddh_frame_service
    ADD COLUMN meta_path varchar(255) NOT NULL DEFAULT '' COMMENT '元数据相对版本路径，空串表示平铺根目录';
