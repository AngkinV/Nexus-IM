-- M3 v3: explicit server-owned session -> typed AGENT -> owned model-channel binding.
-- SOURCE ONLY / UNAPPLIED. No binding rows, users, models, grants or messages are seeded.
-- Independently approve the target DB, stop ALL writers, back up, and verify v1/v2 + Agent tables first.
-- MySQL 8.0.16+ only; DDL implicitly commits. This file is NOT one rollbackable transaction.
-- Execute statement-by-statement, stop at the first error, never --force. IF NOT EXISTS does not repair a table.
-- Binding creation/rebinding needs a separately authorized server flow; its monotonically increasing
-- binding_version must change with actor/model/target. No runtime inference or default Agent ID is allowed.

DROP PROCEDURE IF EXISTS _m3_v3_prerequisites;
DELIMITER $$
CREATE PROCEDURE _m3_v3_prerequisites()
BEGIN
    IF DATABASE() IS NULL
       OR (SELECT COUNT(*) FROM schema_migrations WHERE version='m3-agent-participant-v1'
           AND script_name='2026_12_17_m3_agent_participant_v1.sql') <> 1
       OR (SELECT COUNT(*) FROM schema_migrations WHERE version='m3-agent-participant-v2'
           AND script_name='2026_12_18_m3_agent_participant_v2.sql') <> 1 THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='M3 v3 requires approved v1/v2 and an explicit database';
    END IF;
    IF (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
        AND TABLE_NAME='agent_session' AND COLUMN_NAME='session_id' AND COLUMN_TYPE='varchar(64)'
        AND IS_NULLABLE='NO' AND COLLATION_NAME='utf8mb4_unicode_ci') <> 1
       OR (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
           AND TABLE_NAME='agent_session' AND COLUMN_NAME IN ('user_id','bound_chat_id')
           AND DATA_TYPE='bigint' AND LOWER(COLUMN_TYPE) IN ('bigint','bigint(20)')) <> 2
       OR (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
           AND TABLE_NAME='model_credentials' AND COLUMN_NAME IN ('id','user_id')
           AND DATA_TYPE='bigint' AND IS_NULLABLE='NO' AND LOWER(COLUMN_TYPE) IN ('bigint','bigint(20)')) <> 2
       OR (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
           AND TABLE_NAME='agent_run' AND COLUMN_NAME IN ('id','user_id','session_id','run_id','status','finished_at','payload_json')) <> 7
       OR (SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE()
           AND TABLE_NAME='agent_run' AND TABLE_TYPE='BASE TABLE' AND ENGINE='InnoDB') <> 1 THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='M3 v3 requires the actual owned session/model/run schema; no automatic repair';
    END IF;
END$$
DELIMITER ;
CALL _m3_v3_prerequisites();
DROP PROCEDURE IF EXISTS _m3_v3_prerequisites;

CREATE TABLE IF NOT EXISTS agent_session_actor_bindings (
    session_id VARCHAR(64) NOT NULL,
    owner_user_id BIGINT NOT NULL,
    target_chat_id BIGINT NOT NULL,
    agent_id VARCHAR(64) NOT NULL,
    provider_id BIGINT NOT NULL,
    model_name VARCHAR(120) NOT NULL,
    binding_version BIGINT NOT NULL,
    created_at DATETIME(6) NOT NULL,
    PRIMARY KEY (session_id),
    KEY ix_asab_owner (owner_user_id, session_id),
    KEY ix_asab_actor (agent_id, target_chat_id),
    KEY ix_asab_provider (provider_id),
    KEY ix_asab_target (target_chat_id),
    CONSTRAINT fk_asab_session FOREIGN KEY (session_id) REFERENCES agent_session(session_id) ON DELETE CASCADE,
    CONSTRAINT fk_asab_owner FOREIGN KEY (owner_user_id) REFERENCES users(id) ON DELETE CASCADE,
    CONSTRAINT fk_asab_target FOREIGN KEY (target_chat_id) REFERENCES chats(id) ON DELETE CASCADE,
    CONSTRAINT fk_asab_actor FOREIGN KEY (agent_id) REFERENCES agent_actors(id) ON DELETE CASCADE,
    CONSTRAINT fk_asab_provider FOREIGN KEY (provider_id) REFERENCES model_credentials(id) ON DELETE CASCADE,
    CONSTRAINT ck_asab_ids CHECK (owner_user_id > 0 AND target_chat_id > 0 AND provider_id > 0),
    CONSTRAINT ck_asab_version CHECK (binding_version > 0),
    CONSTRAINT ck_asab_model CHECK (model_name <> '')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
-- No FK to human membership/participant: current removal is never blocked by retained binding rows.
-- Java must recheck exact session owner/bound chat, model owner/purpose/name, catalog and current participant.

DROP PROCEDURE IF EXISTS _m3_v3_shape;
DELIMITER $$
CREATE PROCEDURE _m3_v3_shape()
BEGIN
    IF (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
        AND TABLE_NAME='agent_session_actor_bindings') <> 8
       OR (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
           AND TABLE_NAME='agent_session_actor_bindings' AND IS_NULLABLE='NO' AND COLUMN_DEFAULT IS NULL
           AND EXTRA='' AND GENERATION_EXPRESSION=''
           AND ((COLUMN_NAME IN ('owner_user_id','target_chat_id','provider_id','binding_version')
                 AND LOWER(COLUMN_TYPE) IN ('bigint','bigint(20)'))
                OR (COLUMN_NAME IN ('session_id','agent_id') AND COLUMN_TYPE='varchar(64)' AND COLLATION_NAME='utf8mb4_unicode_ci')
                OR (COLUMN_NAME='model_name' AND COLUMN_TYPE='varchar(120)' AND COLLATION_NAME='utf8mb4_unicode_ci')
                OR (COLUMN_NAME='created_at' AND COLUMN_TYPE='datetime(6)' AND DATETIME_PRECISION=6))) <> 8
       OR (SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE()
           AND TABLE_NAME='agent_session_actor_bindings' AND TABLE_TYPE='BASE TABLE' AND ENGINE='InnoDB') <> 1
       OR (SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS WHERE TABLE_SCHEMA=DATABASE()
           AND TABLE_NAME='agent_session_actor_bindings' AND CONSTRAINT_TYPE='FOREIGN KEY'
           AND CONSTRAINT_NAME IN ('fk_asab_session','fk_asab_owner','fk_asab_target','fk_asab_actor','fk_asab_provider')) <> 5
       OR (SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS WHERE TABLE_SCHEMA=DATABASE()
           AND TABLE_NAME='agent_session_actor_bindings' AND CONSTRAINT_TYPE='CHECK' AND ENFORCED='YES'
           AND CONSTRAINT_NAME IN ('ck_asab_ids','ck_asab_version','ck_asab_model')) <> 3 THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='M3 v3 binding shape mismatch; stop and independently review, never repair on retry';
    END IF;
END$$
DELIMITER ;
CALL _m3_v3_shape();
DROP PROCEDURE IF EXISTS _m3_v3_shape;
-- Registration is not runtime evidence. The Java read-only preflight additionally checks exact
-- index order/fullness/visibility, FK targets/rules and every enforced CHECK clause before enabling.
INSERT INTO schema_migrations(version, script_name)
SELECT 'm3-agent-participant-v3', '2026_12_18_m3_agent_participant_v3.sql'
WHERE NOT EXISTS (SELECT 1 FROM schema_migrations WHERE version='m3-agent-participant-v3');
-- A retained wrong script_name is not overwritten; the read-only preflight rejects it.
