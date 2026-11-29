-- =============================================================================
-- Migration: V9__add_pipeline_config_and_deployment_approval.sql
-- Description: Add technology detection, build/docker config to pipelines,
--              and explicit approval tracking to deployments
-- =============================================================================

ALTER TABLE pipelines
    ADD COLUMN branch VARCHAR(100) NOT NULL DEFAULT 'main' AFTER name,
    ADD COLUMN detected_technology VARCHAR(64) NULL AFTER branch,
    ADD COLUMN install_command VARCHAR(512) NULL AFTER detected_technology,
    ADD COLUMN build_command VARCHAR(512) NULL AFTER install_command,
    ADD COLUMN test_command VARCHAR(512) NULL AFTER build_command,
    ADD COLUMN dockerfile_path VARCHAR(255) NOT NULL DEFAULT 'Dockerfile' AFTER test_command,
    ADD COLUMN docker_image_name VARCHAR(255) NULL AFTER dockerfile_path,
    ADD COLUMN docker_image_tag VARCHAR(100) NULL DEFAULT 'latest' AFTER docker_image_name,
    ADD COLUMN env_variables_encrypted TEXT NULL AFTER docker_image_tag,
    ADD COLUMN auto_deploy_enabled TINYINT(1) NOT NULL DEFAULT 0 AFTER env_variables_encrypted,
    ADD COLUMN require_approval TINYINT(1) NOT NULL DEFAULT 1 AFTER auto_deploy_enabled;

ALTER TABLE deployments
    ADD COLUMN approval_status VARCHAR(32) NOT NULL DEFAULT 'PENDING' AFTER health_status,
    ADD COLUMN approved_by BIGINT NULL AFTER approval_status,
    ADD COLUMN approved_at TIMESTAMP NULL AFTER approved_by,
    ADD COLUMN approval_comment VARCHAR(512) NULL AFTER approved_at,
    ADD COLUMN image_tag VARCHAR(255) NULL AFTER approval_comment,
    ADD COLUMN image_published TINYINT(1) NOT NULL DEFAULT 0 AFTER image_tag;

