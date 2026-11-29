-- =============================================================================
-- Migration: V10__add_cicd_config_scripts_to_pipelines.sql
-- Description: Store approved Jenkinsfile, Dockerfile, and Docker Compose
--              configurations (detected or AI-generated) on pipelines
-- =============================================================================

ALTER TABLE pipelines
    ADD COLUMN jenkinsfile_path VARCHAR(255) NULL AFTER require_approval,
    ADD COLUMN jenkinsfile_source VARCHAR(32) NULL AFTER jenkinsfile_path,
    ADD COLUMN jenkinsfile_content MEDIUMTEXT NULL AFTER jenkinsfile_source,
    ADD COLUMN dockerfile_source VARCHAR(32) NULL AFTER dockerfile_path,
    ADD COLUMN dockerfile_content MEDIUMTEXT NULL AFTER dockerfile_source,
    ADD COLUMN docker_build_context VARCHAR(255) NULL AFTER dockerfile_content,
    ADD COLUMN compose_path VARCHAR(255) NULL AFTER docker_build_context,
    ADD COLUMN compose_source VARCHAR(32) NULL AFTER compose_path,
    ADD COLUMN compose_content MEDIUMTEXT NULL AFTER compose_source;
