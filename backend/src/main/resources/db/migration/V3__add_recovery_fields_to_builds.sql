-- -----------------------------------------------------------------------------
-- Migration V3: Add recovery tracking and diagnostic fields to builds table
-- -----------------------------------------------------------------------------

ALTER TABLE builds
    ADD COLUMN recovered_at TIMESTAMP NULL AFTER completed_at,
    ADD COLUMN error_message VARCHAR(1024) NULL AFTER log_storage_uri;

CREATE INDEX idx_builds_status_updated_at ON builds (status, updated_at);

