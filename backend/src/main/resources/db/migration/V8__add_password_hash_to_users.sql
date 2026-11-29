-- =============================================================================
-- Migration: V8__add_password_hash_to_users.sql
-- Description: Add password_hash column to users table for persistent authentication
-- =============================================================================

ALTER TABLE users
    ADD COLUMN password_hash VARCHAR(255) NULL AFTER avatar_url;
