-- MySQL 8, manual maintenance migration. Stop ALL writers first; back up first.
-- Inspect information_schema.columns before executing: skip ADD COLUMN statements
-- for columns already supplied by Hibernate. This script is NOT auto-executed.
-- Historical client_message_id UNIQUE is intentionally retained.
ALTER TABLE messages ADD COLUMN client_request_id VARCHAR(128) NULL;
ALTER TABLE messages ADD COLUMN client_request_fingerprint VARCHAR(64) NULL;
ALTER TABLE messages ADD COLUMN revision BIGINT NULL;
CREATE TABLE IF NOT EXISTS message_pipeline_clock (
    id BIGINT PRIMARY KEY,
    revision BIGINT NOT NULL
) ENGINE=InnoDB;
INSERT IGNORE INTO message_pipeline_clock(id, revision) VALUES (1, 0);
-- Baseline all historical rows before revision-based clients are enabled.
UPDATE messages SET revision = 0 WHERE revision IS NULL;
CREATE INDEX ix_messages_revision ON messages (revision, id);
CREATE INDEX ix_messages_sender_request ON messages (sender_id, client_request_id);
-- Do not rewrite old client_message_id: old DTOs fall back to this external ID.
-- New IDs are sender-scoped UUID internal storage keys and external request IDs.
-- Never reset the clock after clients have stored a cursor.
