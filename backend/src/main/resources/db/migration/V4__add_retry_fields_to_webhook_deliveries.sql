-- -----------------------------------------------------------------------------
-- V4: Add retry and reconciliation tracking fields to webhook_deliveries
-- -----------------------------------------------------------------------------
ALTER TABLE webhook_deliveries
    ADD COLUMN attempt_count INT NOT NULL DEFAULT 1,
    ADD COLUMN max_attempts INT NOT NULL DEFAULT 3,
    ADD COLUMN last_attempted_at TIMESTAMP NULL,
    ADD COLUMN next_retry_at TIMESTAMP NULL,
    ADD INDEX idx_webhook_deliveries_retry (processing_status, next_retry_at);

