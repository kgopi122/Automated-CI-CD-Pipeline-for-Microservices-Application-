-- -----------------------------------------------------------------------------
-- V7: Harden webhook-to-build referential integrity (RESTRICT deletion)
-- -----------------------------------------------------------------------------

-- Drop unsafe cascading foreign key from builds to webhook_deliveries
ALTER TABLE builds
    DROP FOREIGN KEY fk_builds_webhook_delivery;

-- Recreate foreign key with RESTRICT to prevent deletion of webhook deliveries
-- that are referenced by historical builds, preserving build history integrity.
ALTER TABLE builds
    ADD CONSTRAINT fk_builds_webhook_delivery
        FOREIGN KEY (webhook_delivery_id, repository_id)
        REFERENCES webhook_deliveries (id, repository_id)
        ON DELETE RESTRICT;

