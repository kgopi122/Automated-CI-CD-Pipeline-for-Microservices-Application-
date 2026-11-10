-- -----------------------------------------------------------------------------
-- V5: Add processing lease tracking to webhook_deliveries for crash recovery
-- -----------------------------------------------------------------------------
ALTER TABLE webhook_deliveries
    ADD COLUMN processing_started_at TIMESTAMP NULL,
    ADD INDEX idx_webhook_deliveries_lease (processing_status, processing_started_at);

