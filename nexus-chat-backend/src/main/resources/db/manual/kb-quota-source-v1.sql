-- Reviewed manual fallback. Local loopback startup prepares/validates kb_source_journal
-- through SourceJournalSchemaInitializer; JPA owns the existing KB entity columns.
-- Non-local targets remain validation-only. This full script is not run by startup.
-- KB source accounting is independent of Python vector storage.
-- Apply after account-quota-hardening-v1.sql, with all writers quiesced for first baseline.
CREATE TABLE IF NOT EXISTS kb_source_journal (
 doc_id VARCHAR(64) PRIMARY KEY,
 kb_id VARCHAR(64) NOT NULL,
 owner_id BIGINT NOT NULL,
 root_alias VARCHAR(32) NOT NULL,
 target_relative VARCHAR(150) NOT NULL,
 reservation_id VARCHAR(36) NULL,
 state VARCHAR(16) NOT NULL,
 created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
 updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
 UNIQUE KEY uk_kb_source_mapping (root_alias,target_relative),
 INDEX idx_kb_source_retry (state,updated_at,doc_id),
 INDEX idx_kb_source_owner (owner_id,kb_id)
) ENGINE=InnoDB;
-- No FK cascade: mapping/lease must survive metadata deletion attempts.
-- root_alias='agent-kb'; target_relative=kb_<hex16>/doc_<hex16>.<allowed extension>.
-- No absolute/configured paths, no TTL release, no mtime activity guesses.
DROP PROCEDURE IF EXISTS _patch_kb_source_lifecycle;
DELIMITER $$
CREATE PROCEDURE _patch_kb_source_lifecycle()
BEGIN
 IF NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='agent_knowledge_base' AND COLUMN_NAME='deleting') THEN
  ALTER TABLE agent_knowledge_base ADD COLUMN deleting BOOLEAN NOT NULL DEFAULT FALSE;
 END IF;
 IF NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='agent_knowledge_base' AND COLUMN_NAME='source_cleanup_status') THEN
  ALTER TABLE agent_knowledge_base ADD COLUMN source_cleanup_status VARCHAR(100) NULL;
 END IF;
 IF NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='agent_knowledge_base' AND COLUMN_NAME='vector_cleanup_status') THEN
  ALTER TABLE agent_knowledge_base ADD COLUMN vector_cleanup_status VARCHAR(100) NULL;
 END IF;
 IF NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='agent_knowledge_document' AND COLUMN_NAME='source_cleanup_status') THEN
  ALTER TABLE agent_knowledge_document ADD COLUMN source_cleanup_status VARCHAR(500) NULL;
 END IF;
 IF NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='agent_knowledge_document' AND COLUMN_NAME='vector_cleanup_status') THEN
  ALTER TABLE agent_knowledge_document ADD COLUMN vector_cleanup_status VARCHAR(100) NULL;
 END IF;
END$$
DELIMITER ;
CALL _patch_kb_source_lifecycle();
DROP PROCEDURE IF EXISTS _patch_kb_source_lifecycle;
