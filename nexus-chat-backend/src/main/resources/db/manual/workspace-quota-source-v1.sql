-- Reviewed manual fallback. Local loopback startup prepares/validates these tables
-- through SourceJournalSchemaInitializer before journal consumers. Non-local targets
-- are validation-only: apply the reviewed migration with writers quiesced.
-- Quiesce all quota writers for first shared baseline adoption.
-- Workspace storage is existing SQL BLOB + JSON, not a new filesystem store.
CREATE TABLE IF NOT EXISTS workspace_quota_ledger (
 owner_id BIGINT NOT NULL, session_id VARCHAR(64) NOT NULL,
 charged_bytes BIGINT NOT NULL DEFAULT 0,
 quota_initialized BOOLEAN NOT NULL DEFAULT FALSE,
 PRIMARY KEY(owner_id,session_id)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS workspace_source_journal (
 operation_id VARCHAR(36) PRIMARY KEY,
 owner_id BIGINT NOT NULL, session_id VARCHAR(64) NOT NULL,
 attachment_id VARCHAR(64) NOT NULL,
 root_alias VARCHAR(32) NOT NULL, target_relative VARCHAR(130) NOT NULL,
 state VARCHAR(16) NOT NULL,
 retry_attempts INT NOT NULL DEFAULT 0,
 retry_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
 created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
 INDEX idx_workspace_pending(state,created_at,operation_id),
 INDEX idx_workspace_target(owner_id,session_id,attachment_id)
) ENGINE=InnoDB;
-- root_alias='workspace-sql'; target_relative=session/attachment is a logical
-- key in agent_workspace + agent_workspace_upload, never a local machine path.
-- 'metadata' and 'workspace' identify whole-workspace mutations/deletion.
-- No FK to deletable workspace: mappings survive deletion and permit retries.
-- Keep verified rows. No expiry-based release. Quota-off still needs journal tables.
