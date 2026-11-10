-- =============================================================================
-- Migration: V1__init_schema.sql
-- Description: Initial schema for Multi-User CI/CD Automation Platform
-- Compatible: MySQL 8+ / InnoDB
-- =============================================================================

-- -----------------------------------------------------------------------------
-- 1. Table: users
-- -----------------------------------------------------------------------------
CREATE TABLE users (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    public_id VARCHAR(36) NOT NULL UNIQUE,
    email VARCHAR(255) NOT NULL UNIQUE,
    username VARCHAR(100) NOT NULL UNIQUE,
    full_name VARCHAR(255) NULL,
    avatar_url VARCHAR(512) NULL,
    role VARCHAR(32) NOT NULL DEFAULT 'ROLE_USER',
    status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
    deleted_at TIMESTAMP NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_users_status (status),
    INDEX idx_users_deleted_at (deleted_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- -----------------------------------------------------------------------------
-- 2. Table: connected_github_accounts
-- -----------------------------------------------------------------------------
CREATE TABLE connected_github_accounts (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL UNIQUE,
    github_user_id VARCHAR(64) NOT NULL UNIQUE,
    github_username VARCHAR(100) NOT NULL,
    access_token_encrypted TEXT NOT NULL,
    refresh_token_encrypted TEXT NULL,
    token_expires_at TIMESTAMP NULL,
    token_scope VARCHAR(512) NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    CONSTRAINT fk_cga_user
        FOREIGN KEY (user_id) REFERENCES users (id)
        ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- -----------------------------------------------------------------------------
-- 3. Table: repositories
-- -----------------------------------------------------------------------------
CREATE TABLE repositories (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    github_repo_id BIGINT NOT NULL,
    owner_name VARCHAR(100) NOT NULL,
    repo_name VARCHAR(100) NOT NULL,
    full_name VARCHAR(200) NOT NULL,
    clone_url VARCHAR(512) NOT NULL,
    default_branch VARCHAR(100) NOT NULL DEFAULT 'main',
    is_private BOOLEAN NOT NULL DEFAULT TRUE,
    webhook_id BIGINT NULL,
    webhook_secret_encrypted VARCHAR(512) NULL,
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uq_repo_user_id (id, user_id),
    UNIQUE KEY uq_user_github_repo (user_id, github_repo_id),
    INDEX idx_repo_user (user_id),
    CONSTRAINT fk_repositories_user
        FOREIGN KEY (user_id) REFERENCES users (id)
        ON DELETE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- -----------------------------------------------------------------------------
-- 4. Table: repository_configurations
-- -----------------------------------------------------------------------------
CREATE TABLE repository_configurations (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    repository_id BIGINT NOT NULL UNIQUE,
    dockerfile_path VARCHAR(255) NOT NULL DEFAULT 'Dockerfile',
    build_context_path VARCHAR(255) NOT NULL DEFAULT '.',
    target_port INT NOT NULL DEFAULT 8080,
    env_variables_encrypted TEXT NULL,
    auto_deploy_branch VARCHAR(100) NOT NULL DEFAULT 'main',
    auto_deploy_enabled BOOLEAN NOT NULL DEFAULT TRUE,
    preview_env_enabled BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    CONSTRAINT fk_repo_config_repo
        FOREIGN KEY (repository_id) REFERENCES repositories (id)
        ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- -----------------------------------------------------------------------------
-- 5. Table: jenkins_jobs
-- -----------------------------------------------------------------------------
CREATE TABLE jenkins_jobs (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    repository_id BIGINT NOT NULL,
    job_type VARCHAR(32) NOT NULL DEFAULT 'DEFAULT',
    job_name VARCHAR(150) NOT NULL UNIQUE,
    job_url VARCHAR(512) NOT NULL,
    jenkinsfile_strategy VARCHAR(32) NOT NULL DEFAULT 'DYNAMIC',
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uq_repo_job_type (repository_id, job_type),
    INDEX idx_jenkins_jobs_repo (repository_id),
    CONSTRAINT fk_jenkins_jobs_repo
        FOREIGN KEY (repository_id) REFERENCES repositories (id)
        ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- -----------------------------------------------------------------------------
-- 6. Table: pipelines
-- -----------------------------------------------------------------------------
CREATE TABLE pipelines (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    repository_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    name VARCHAR(100) NOT NULL,
    trigger_type VARCHAR(32) NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'IDLE',
    last_run_at TIMESTAMP NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uq_pipeline_scope (id, user_id, repository_id),
    INDEX idx_pipelines_repo_user (repository_id, user_id),
    INDEX idx_pipelines_status (status),
    CONSTRAINT fk_pipelines_repo_user
        FOREIGN KEY (repository_id, user_id) REFERENCES repositories (id, user_id)
        ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- -----------------------------------------------------------------------------
-- 7. Table: builds
-- -----------------------------------------------------------------------------
CREATE TABLE builds (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    build_number INT NOT NULL,
    pipeline_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    repository_id BIGINT NOT NULL,
    jenkins_build_number INT NULL,
    commit_hash VARCHAR(40) NOT NULL,
    commit_message TEXT NULL,
    commit_author VARCHAR(100) NULL,
    branch VARCHAR(100) NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    image_tag VARCHAR(255) NULL,
    started_at TIMESTAMP NULL,
    completed_at TIMESTAMP NULL,
    duration_seconds INT NULL,
    log_storage_uri VARCHAR(512) NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uq_build_tenant_repo_scope (id, user_id, repository_id),
    UNIQUE KEY uq_pipeline_build_number (pipeline_id, build_number),
    INDEX idx_builds_pipeline_scope (pipeline_id, user_id, repository_id),
    INDEX idx_builds_status (status),
    CONSTRAINT fk_builds_pipeline_scope
        FOREIGN KEY (pipeline_id, user_id, repository_id) REFERENCES pipelines (id, user_id, repository_id)
        ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- -----------------------------------------------------------------------------
-- 8. Table: build_stages
-- -----------------------------------------------------------------------------
CREATE TABLE build_stages (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    build_id BIGINT NOT NULL,
    stage_name VARCHAR(64) NOT NULL,
    stage_order INT NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    started_at TIMESTAMP NULL,
    completed_at TIMESTAMP NULL,
    duration_seconds INT NULL,
    error_message TEXT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uq_build_stage_order (build_id, stage_order),
    INDEX idx_stages_build (build_id),
    INDEX idx_stages_status (status),
    CONSTRAINT fk_build_stages_build
        FOREIGN KEY (build_id) REFERENCES builds (id)
        ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- -----------------------------------------------------------------------------
-- 9. Table: deployments
-- -----------------------------------------------------------------------------
CREATE TABLE deployments (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    build_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    repository_id BIGINT NOT NULL,
    environment_name VARCHAR(64) NOT NULL,
    container_id VARCHAR(128) NULL,
    container_name VARCHAR(128) NULL,
    preview_subdomain VARCHAR(100) NOT NULL UNIQUE,
    preview_url VARCHAR(255) NOT NULL,
    allocated_port INT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'STARTING',
    health_status VARCHAR(32) NOT NULL DEFAULT 'UNKNOWN',
    last_health_check TIMESTAMP NULL,
    expires_at TIMESTAMP NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_deployments_build_scope (build_id, user_id, repository_id),
    INDEX idx_deployments_status (status),
    INDEX idx_deployments_expires_at (expires_at),
    CONSTRAINT fk_deployments_build_scope
        FOREIGN KEY (build_id, user_id, repository_id) REFERENCES builds (id, user_id, repository_id)
        ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- -----------------------------------------------------------------------------
-- 10. Table: webhook_deliveries
-- -----------------------------------------------------------------------------
CREATE TABLE webhook_deliveries (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    repository_id BIGINT NOT NULL,
    delivery_id VARCHAR(64) NOT NULL UNIQUE,
    event_type VARCHAR(50) NOT NULL,
    sender_username VARCHAR(100) NOT NULL,
    signature_verified BOOLEAN NOT NULL DEFAULT FALSE,
    processing_status VARCHAR(32) NOT NULL DEFAULT 'RECEIVED',
    error_message TEXT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    INDEX idx_webhook_deliveries_repo (repository_id),
    INDEX idx_webhook_deliveries_status (processing_status),
    INDEX idx_webhook_deliveries_created_at (created_at),
    CONSTRAINT fk_webhook_deliveries_repo
        FOREIGN KEY (repository_id) REFERENCES repositories (id)
        ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- -----------------------------------------------------------------------------
-- 11. Table: webhook_payloads
-- -----------------------------------------------------------------------------
CREATE TABLE webhook_payloads (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    webhook_delivery_id BIGINT NOT NULL UNIQUE,
    payload_json JSON NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    INDEX idx_webhook_payloads_created_at (created_at),
    CONSTRAINT fk_webhook_payloads_delivery
        FOREIGN KEY (webhook_delivery_id) REFERENCES webhook_deliveries (id)
        ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- -----------------------------------------------------------------------------
-- 12. Table: audit_logs
-- -----------------------------------------------------------------------------
CREATE TABLE audit_logs (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NULL,
    action VARCHAR(64) NOT NULL,
    entity_type VARCHAR(64) NOT NULL,
    entity_id BIGINT NULL,
    ip_address VARCHAR(45) NULL,
    user_agent VARCHAR(255) NULL,
    details_json JSON NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    INDEX idx_audit_logs_user (user_id),
    INDEX idx_audit_logs_entity (entity_type, entity_id),
    INDEX idx_audit_logs_created_at (created_at),
    CONSTRAINT fk_audit_logs_user
        FOREIGN KEY (user_id) REFERENCES users (id)
        ON DELETE SET NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

