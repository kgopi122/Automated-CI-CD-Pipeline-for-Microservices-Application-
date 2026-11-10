-- -----------------------------------------------------------------------------
-- Flyway Migration V2: Add Jenkins queue fields to builds table
-- -----------------------------------------------------------------------------

ALTER TABLE builds
    ADD COLUMN jenkins_queue_id BIGINT NULL AFTER jenkins_build_number,
    ADD COLUMN jenkins_queue_url VARCHAR(512) NULL AFTER jenkins_queue_id,
    ADD INDEX idx_builds_jenkins_queue_id (jenkins_queue_id);

