-- MANUAL ONLY. Review/backup and apply explicitly before deploying the Java fields.
-- Not an automatic migration; no SQL has been executed by this task.
ALTER TABLE agent_knowledge_document
  ADD COLUMN ingestion_attempt INT NOT NULL DEFAULT 0,
  ADD COLUMN ingestion_token VARCHAR(36) NULL,
  ADD COLUMN ingestion_deadline DATETIME NULL,
  ADD COLUMN ingestion_retry_at DATETIME NULL,
  ADD INDEX idx_kb_ingestion_recovery (status, ingestion_deadline, updated_at);
-- Existing PENDING rows are durable work; legacy PROCESSING with NULL deadline can be
-- reclaimed. FAILED is never automatically retried. Retain DELETING and source journals.
-- No synthetic document/chunk counter backfill: existing lifecycle counters remain real.
