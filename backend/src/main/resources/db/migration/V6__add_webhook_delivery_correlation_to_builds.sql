-- -----------------------------------------------------------------------------
-- V6: Add explicit webhook-to-build correlation with tenant-safe foreign key and uniqueness constraint
-- -----------------------------------------------------------------------------

-- 1. Ensure webhook_deliveries has a unique key on (id, repository_id) to serve as target for composite tenant-scoped foreign key
ALTER TABLE webhook_deliveries
    ADD UNIQUE KEY uq_webhook_deliveries_id_repo (id, repository_id);

-- 2. Add nullable webhook_delivery_id column to builds
ALTER TABLE builds
    ADD COLUMN webhook_delivery_id BIGINT NULL;

-- 3. Add uniqueness constraint preventing duplicate builds for the same webhook delivery and pipeline
-- In MySQL, NULL values are treated as distinct in unique indexes, preserving manual and non-webhook builds
ALTER TABLE builds
    ADD UNIQUE KEY uq_build_pipeline_webhook_delivery (pipeline_id, webhook_delivery_id);

-- 4. Add tenant-safe foreign key constraint from builds to webhook_deliveries scoped by repository_id
ALTER TABLE builds
    ADD CONSTRAINT fk_builds_webhook_delivery
        FOREIGN KEY (webhook_delivery_id, repository_id)
        REFERENCES webhook_deliveries (id, repository_id)
        ON DELETE CASCADE;

