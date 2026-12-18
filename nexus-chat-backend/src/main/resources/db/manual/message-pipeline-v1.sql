-- MANUAL MySQL 8 maintenance migration; NOT auto-executed by Spring/Hibernate.
-- Stop ALL writers, back up messages/the existing clock, and select the approved
-- local database explicitly. Inspect existing column/index types first: this
-- migration only adds absent structures, never guesses how to repair bad shapes.
-- Do NOT run schema_full.sql or the whole-site audit migration to fix this pipeline.
-- Session-local prepared statements leave no stored procedures or temporary tables.
-- Historical client_message_id UNIQUE and all message contents/owners are retained.

SET @nexus_message_ddl = IF(EXISTS(SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='messages' AND COLUMN_NAME='client_request_id'), 'DO 0', 'ALTER TABLE messages ADD COLUMN client_request_id VARCHAR(128) NULL');
PREPARE nexus_message_stmt FROM @nexus_message_ddl;
EXECUTE nexus_message_stmt;
DEALLOCATE PREPARE nexus_message_stmt;
SET @nexus_message_ddl = IF(EXISTS(SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='messages' AND COLUMN_NAME='client_request_fingerprint'), 'DO 0', 'ALTER TABLE messages ADD COLUMN client_request_fingerprint VARCHAR(64) NULL');
PREPARE nexus_message_stmt FROM @nexus_message_ddl;
EXECUTE nexus_message_stmt;
DEALLOCATE PREPARE nexus_message_stmt;
SET @nexus_message_ddl = IF(EXISTS(SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='messages' AND COLUMN_NAME='revision'), 'DO 0', 'ALTER TABLE messages ADD COLUMN revision BIGINT NULL');
PREPARE nexus_message_stmt FROM @nexus_message_ddl;
EXECUTE nexus_message_stmt;
DEALLOCATE PREPARE nexus_message_stmt;

CREATE TABLE IF NOT EXISTS message_pipeline_clock (
    id BIGINT NOT NULL PRIMARY KEY,
    revision BIGINT NOT NULL
) ENGINE=InnoDB;
-- NULL is the historical baseline, not a newly authored message or fake event.
UPDATE messages SET revision = 0 WHERE revision IS NULL;
-- Only seed a MISSING singleton. Never reset a clock after clients saved cursors.
-- If an existing clock is behind persisted revisions, stop and review the target;
-- MessagePipelineSchemaInitializer refuses that inconsistent state at startup.
INSERT IGNORE INTO message_pipeline_clock(id, revision)
SELECT 1, COALESCE(MAX(revision), 0) FROM messages;

SET @nexus_message_ddl = IF(EXISTS(SELECT 1 FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='messages' GROUP BY INDEX_NAME HAVING MAX(NON_UNIQUE)=1 AND GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX SEPARATOR ',')='revision,id'), 'DO 0', 'CREATE INDEX ix_messages_revision ON messages (revision, id)');
PREPARE nexus_message_stmt FROM @nexus_message_ddl;
EXECUTE nexus_message_stmt;
DEALLOCATE PREPARE nexus_message_stmt;
SET @nexus_message_ddl = IF(EXISTS(SELECT 1 FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='messages' GROUP BY INDEX_NAME HAVING MAX(NON_UNIQUE)=1 AND GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX SEPARATOR ',')='sender_id,client_request_id'), 'DO 0', 'CREATE INDEX ix_messages_sender_request ON messages (sender_id, client_request_id)');
PREPARE nexus_message_stmt FROM @nexus_message_ddl;
EXECUTE nexus_message_stmt;
DEALLOCATE PREPARE nexus_message_stmt;
SET @nexus_message_ddl = NULL;
-- Verify columns, ordered indexes, clock id=1/revision>=MAX(messages.revision), and
-- no NULL/negative message revisions. Repeating this migration preserves the clock
-- and protected message/receipt data; MySQL DDL is NOT a group-atomic transaction.
