ALTER TABLE deployments
    ADD COLUMN pipeline_id BIGINT NULL AFTER repository_id,
    ADD COLUMN docker_image_name VARCHAR(255) NULL AFTER image_tag,
    ADD COLUMN container_port INT NULL AFTER allocated_port,
    ADD COLUMN deployment_mode VARCHAR(32) NOT NULL DEFAULT 'CONTAINER' AFTER environment_name,
    ADD COLUMN restart_policy VARCHAR(32) NOT NULL DEFAULT 'unless-stopped' AFTER deployment_mode,
    ADD COLUMN health_check_path VARCHAR(255) NULL AFTER health_status,
    ADD COLUMN env_variables_encrypted TEXT NULL AFTER approval_comment,
    ADD COLUMN error_message TEXT NULL AFTER health_check_path,
    ADD COLUMN log_storage_uri VARCHAR(512) NULL AFTER error_message,
    ADD COLUMN started_at TIMESTAMP NULL AFTER last_health_check,
    ADD COLUMN stopped_at TIMESTAMP NULL AFTER started_at,
    ADD INDEX idx_deployments_pipeline_id (pipeline_id),
    ADD INDEX idx_deployments_container_id (container_id);
