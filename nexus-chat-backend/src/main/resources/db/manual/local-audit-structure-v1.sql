-- MANUAL MySQL 8 ONLY. Stop ALL writers and back up before applying.
-- Select the approved database explicitly. Not an automatic startup migration.
-- Historical upload identity/owner/usage requires evidence; never fabricate it.
DROP PROCEDURE IF EXISTS _audit_add_column;
DELIMITER $$
CREATE PROCEDURE _audit_add_column(IN t VARCHAR(64), IN c VARCHAR(64), IN ddl TEXT)
BEGIN
 IF NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=t AND COLUMN_NAME=c) THEN
  SET @audit_ddl=ddl; PREPARE audit_stmt FROM @audit_ddl; EXECUTE audit_stmt; DEALLOCATE PREPARE audit_stmt;
 END IF;
END$$
DELIMITER ;
CALL _audit_add_column('messages','client_request_id','ALTER TABLE messages ADD COLUMN client_request_id VARCHAR(128) NULL');
CALL _audit_add_column('messages','client_request_fingerprint','ALTER TABLE messages ADD COLUMN client_request_fingerprint VARCHAR(64) NULL');
CALL _audit_add_column('messages','revision','ALTER TABLE messages ADD COLUMN revision BIGINT NULL');
CALL _audit_add_column('agent_knowledge_document','ingestion_attempt','ALTER TABLE agent_knowledge_document ADD COLUMN ingestion_attempt INT NOT NULL DEFAULT 0');
CALL _audit_add_column('agent_knowledge_document','ingestion_token','ALTER TABLE agent_knowledge_document ADD COLUMN ingestion_token VARCHAR(36) NULL');
CALL _audit_add_column('agent_knowledge_document','ingestion_deadline','ALTER TABLE agent_knowledge_document ADD COLUMN ingestion_deadline DATETIME NULL');
CALL _audit_add_column('agent_knowledge_document','ingestion_retry_at','ALTER TABLE agent_knowledge_document ADD COLUMN ingestion_retry_at DATETIME NULL');
CALL _audit_add_column('file_uploads','file_id','ALTER TABLE file_uploads ADD COLUMN file_id VARCHAR(36) NULL');
CALL _audit_add_column('file_uploads','original_name','ALTER TABLE file_uploads ADD COLUMN original_name VARCHAR(255) NULL');
CALL _audit_add_column('file_uploads','stored_name','ALTER TABLE file_uploads ADD COLUMN stored_name VARCHAR(255) NULL');
CALL _audit_add_column('file_uploads','mime_type','ALTER TABLE file_uploads ADD COLUMN mime_type VARCHAR(100) NULL');
CALL _audit_add_column('file_uploads','md5_hash','ALTER TABLE file_uploads ADD COLUMN md5_hash VARCHAR(32) NULL');
CALL _audit_add_column('file_uploads','thumbnail_path','ALTER TABLE file_uploads ADD COLUMN thumbnail_path VARCHAR(500) NULL');
CALL _audit_add_column('file_uploads','uploader_id','ALTER TABLE file_uploads ADD COLUMN uploader_id BIGINT NULL');
CALL _audit_add_column('file_uploads','expires_at','ALTER TABLE file_uploads ADD COLUMN expires_at DATETIME NULL');
CALL _audit_add_column('public_storage_reservations','resource_key','ALTER TABLE public_storage_reservations ADD COLUMN resource_key VARCHAR(255) NULL');
CALL _audit_add_column('companion_memories','source_session_id','ALTER TABLE companion_memories ADD COLUMN source_session_id BIGINT NULL');
CALL _audit_add_column('companion_memories','source_message_id','ALTER TABLE companion_memories ADD COLUMN source_message_id BIGINT NULL');
CALL _audit_add_column('companion_memories','source_hash','ALTER TABLE companion_memories ADD COLUMN source_hash VARCHAR(64) NULL');
CALL _audit_add_column('companion_memories','deleted','ALTER TABLE companion_memories ADD COLUMN deleted boolean default false NULL');
CALL _audit_add_column('companion_memories','embedding_revision','ALTER TABLE companion_memories ADD COLUMN embedding_revision VARCHAR(64) NULL');
CALL _audit_add_column('companion_memories','embedding_vector','ALTER TABLE companion_memories ADD COLUMN embedding_vector MEDIUMTEXT NULL');
CALL _audit_add_column('companion_memories','version','ALTER TABLE companion_memories ADD COLUMN version bigint default 0 NOT NULL');
CALL _audit_add_column('companion_messages','session_id','ALTER TABLE companion_messages ADD COLUMN session_id BIGINT NULL');
CALL _audit_add_column('companion_messages','state_json','ALTER TABLE companion_messages ADD COLUMN state_json TEXT NULL');
CALL _audit_add_column('companion_messages','client_msg_id','ALTER TABLE companion_messages ADD COLUMN client_msg_id VARCHAR(64) NULL');
CALL _audit_add_column('companion_messages','context_receipt','ALTER TABLE companion_messages ADD COLUMN context_receipt TEXT NULL');
CALL _audit_add_column('companion_messages','memory_processed','ALTER TABLE companion_messages ADD COLUMN memory_processed BOOLEAN NULL');
CALL _audit_add_column('companion_model_bindings','temperature','ALTER TABLE companion_model_bindings ADD COLUMN temperature DOUBLE NULL');
CALL _audit_add_column('companion_model_bindings','persona_lock','ALTER TABLE companion_model_bindings ADD COLUMN persona_lock INT NULL');
CALL _audit_add_column('companion_model_bindings','reasoning_budget','ALTER TABLE companion_model_bindings ADD COLUMN reasoning_budget INT NULL');
CALL _audit_add_column('companion_model_bindings','context_horizon','ALTER TABLE companion_model_bindings ADD COLUMN context_horizon INT NULL');
CALL _audit_add_column('companion_model_bindings','stream_enabled','ALTER TABLE companion_model_bindings ADD COLUMN stream_enabled BOOLEAN NULL');
CALL _audit_add_column('companion_roles','background','ALTER TABLE companion_roles ADD COLUMN background TEXT NULL');
CALL _audit_add_column('companion_roles','greeting','ALTER TABLE companion_roles ADD COLUMN greeting TEXT NULL');
CALL _audit_add_column('companion_roles','model_url','ALTER TABLE companion_roles ADD COLUMN model_url TEXT NULL');
CALL _audit_add_column('companion_roles','model_type','ALTER TABLE companion_roles ADD COLUMN model_type VARCHAR(20) NULL');
CALL _audit_add_column('companion_roles','kind','ALTER TABLE companion_roles ADD COLUMN kind VARCHAR(20) NULL');
CALL _audit_add_column('companion_roles','origin_session_id','ALTER TABLE companion_roles ADD COLUMN origin_session_id BIGINT NULL');
CALL _audit_add_column('companion_status','mood','ALTER TABLE companion_status ADD COLUMN mood VARCHAR(20) NULL');
CALL _audit_add_column('companion_status','motion','ALTER TABLE companion_status ADD COLUMN motion VARCHAR(20) NULL');
CALL _audit_add_column('companion_status','summary_authored','ALTER TABLE companion_status ADD COLUMN summary_authored BOOLEAN NULL');
CALL _audit_add_column('user_security_settings','last_accepted_totp_step','ALTER TABLE user_security_settings ADD COLUMN last_accepted_totp_step BIGINT NULL');
CALL _audit_add_column('agent_long_memory','scope_key','ALTER TABLE agent_long_memory ADD COLUMN scope_key VARCHAR(64) NULL');
CALL _audit_add_column('agent_long_memory','session_generation','ALTER TABLE agent_long_memory ADD COLUMN session_generation BIGINT NULL');
CALL _audit_add_column('agent_long_memory','source_run_id','ALTER TABLE agent_long_memory ADD COLUMN source_run_id VARCHAR(64) NULL');
CALL _audit_add_column('agent_long_memory','source_hash','ALTER TABLE agent_long_memory ADD COLUMN source_hash VARCHAR(64) NULL');
CALL _audit_add_column('agent_long_memory','confirmed','ALTER TABLE agent_long_memory ADD COLUMN confirmed boolean default false NULL');
CALL _audit_add_column('agent_long_memory','embedding_revision','ALTER TABLE agent_long_memory ADD COLUMN embedding_revision VARCHAR(64) NULL');
CALL _audit_add_column('agent_long_memory','embedding_vector','ALTER TABLE agent_long_memory ADD COLUMN embedding_vector MEDIUMTEXT NULL');
CALL _audit_add_column('agent_long_memory','version','ALTER TABLE agent_long_memory ADD COLUMN version bigint default 0 NOT NULL');
CALL _audit_add_column('agent_session','bound_chat_id','ALTER TABLE agent_session ADD COLUMN bound_chat_id BIGINT NULL');
CALL _audit_add_column('agent_session_summary','scope_key','ALTER TABLE agent_session_summary ADD COLUMN scope_key VARCHAR(64) NULL');
CALL _audit_add_column('agent_session_summary','session_generation','ALTER TABLE agent_session_summary ADD COLUMN session_generation BIGINT NULL');
CALL _audit_add_column('agent_knowledge_base','embedding_credential_id','ALTER TABLE agent_knowledge_base ADD COLUMN embedding_credential_id BIGINT NULL');
CALL _audit_add_column('agent_knowledge_base','embedding_dimension','ALTER TABLE agent_knowledge_base ADD COLUMN embedding_dimension INT NULL');
DROP PROCEDURE IF EXISTS _audit_add_column;
CREATE TABLE IF NOT EXISTS message_pipeline_clock (id BIGINT PRIMARY KEY, revision BIGINT NOT NULL) ENGINE=InnoDB;
-- Preserve the existing clock. Seed a missing clock no lower than persisted revisions.
INSERT IGNORE INTO message_pipeline_clock(id,revision) SELECT 1,COALESCE(MAX(revision),0) FROM messages;
UPDATE messages SET revision=0 WHERE revision IS NULL;
DROP PROCEDURE IF EXISTS _audit_add_index;
DELIMITER $$
CREATE PROCEDURE _audit_add_index(IN t VARCHAR(64), IN n VARCHAR(64), IN ddl TEXT)
BEGIN
 IF NOT EXISTS (SELECT 1 FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=t AND INDEX_NAME=n) THEN
  SET @audit_ddl=ddl; PREPARE audit_stmt FROM @audit_ddl; EXECUTE audit_stmt; DEALLOCATE PREPARE audit_stmt;
 END IF;
END$$
DELIMITER ;
CALL _audit_add_index('messages','ix_messages_revision','CREATE INDEX ix_messages_revision ON messages(revision,id)');
CALL _audit_add_index('messages','ix_messages_sender_request','CREATE INDEX ix_messages_sender_request ON messages(sender_id,client_request_id)');
CALL _audit_add_index('agent_knowledge_document','idx_kb_ingestion_recovery','CREATE INDEX idx_kb_ingestion_recovery ON agent_knowledge_document(status,ingestion_deadline,updated_at)');
CALL _audit_add_index('public_storage_reservations','idx_public_reservation_resource','CREATE INDEX idx_public_reservation_resource ON public_storage_reservations(resource_key,state)');
CALL _audit_add_index('companion_memories','uk_companion_memory_source','CREATE UNIQUE INDEX uk_companion_memory_source ON companion_memories(user_id,role_id,source_hash)');
CALL _audit_add_index('agent_long_memory','uk_agent_memory_source','CREATE UNIQUE INDEX uk_agent_memory_source ON agent_long_memory(user_id,scope_key,source_hash)');
CALL _audit_add_index('companion_memories','idx_companion_memory_owner_role','CREATE INDEX idx_companion_memory_owner_role ON companion_memories(user_id,role_id)');
CALL _audit_add_index('companion_messages','idx_companion_messages_session','CREATE INDEX idx_companion_messages_session ON companion_messages(session_id)');
CALL _audit_add_index('companion_messages','idx_companion_messages_retry','CREATE INDEX idx_companion_messages_retry ON companion_messages(user_id,role_id,client_msg_id)');
CALL _audit_add_index('agent_long_memory','ix_memory_scope','CREATE INDEX ix_memory_scope ON agent_long_memory(user_id,scope_key,session_generation)');
CALL _audit_add_index('agent_scope_grant','ix_scope_run','CREATE INDEX ix_scope_run ON agent_scope_grant(session_id,run_id)');
CALL _audit_add_index('agent_scope_grant','ix_scope_actor','CREATE INDEX ix_scope_actor ON agent_scope_grant(actor_user_id,session_id)');
DROP PROCEDURE IF EXISTS _audit_add_index;
-- Fail closed on legacy file_id without identity evidence. Earlier additive DDL is
-- not transactional in MySQL; a failure here requires operator review, not restart.
DROP PROCEDURE IF EXISTS _audit_upload_identity;
DELIMITER $$
CREATE PROCEDURE _audit_upload_identity()
BEGIN
 IF EXISTS (SELECT 1 FROM file_uploads WHERE file_id IS NULL OR TRIM(file_id)='') OR EXISTS (SELECT file_id FROM file_uploads GROUP BY file_id HAVING COUNT(*)>1) THEN
  SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Historical file_id mapping required; no fabricated identity allowed';
 END IF;
 IF NOT EXISTS (SELECT 1 FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='file_uploads' AND COLUMN_NAME='file_id' AND NON_UNIQUE=0 AND SEQ_IN_INDEX=1 AND INDEX_NAME IN (SELECT INDEX_NAME FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='file_uploads' GROUP BY INDEX_NAME HAVING COUNT(*)=1)) THEN
  ALTER TABLE file_uploads ADD UNIQUE KEY uk_file_uploads_file_id(file_id);
 END IF;
 ALTER TABLE file_uploads MODIFY COLUMN file_id VARCHAR(36) NOT NULL;
END$$
DELIMITER ;
CALL _audit_upload_identity();
DROP PROCEDURE IF EXISTS _audit_upload_identity;
-- Never infer uploader_id from an unrelated owner, and never seed quota usage.
