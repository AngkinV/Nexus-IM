-- Nexus M3 participant / C2 write-authorization expand v2. MySQL 8.0.16+ ONLY.
-- Sole versioned source: resources/migrations/2026_12_18_m3_agent_participant_v2.sql.
-- SOURCE ONLY: never auto-executed; not applied or verified against a MySQL database in this batch.
-- Prerequisites: separately approved explicit database, stopped ALL writers, verified backup,
-- complete message-pipeline-v1 and m3-agent-participant-v1, old-client compatibility review.
-- Execute statement by statement and STOP at the first error. Never use --force.
-- IMPORTANT: MySQL CREATE/ALTER TABLE implicitly commit. The FILE is NOT one transaction;
-- a later failure does not roll back earlier DDL. The single sender ALTER is atomic DDL
-- on supported MySQL 8, not an authorization/message transaction. Review partial state before resuming.
-- IF NOT EXISTS / nullable checks make a repeat shape-preserving, NOT a repair of incompatible tables.
-- Current Java v1 preflight still requires NOT NULL sender; v2 preflight/Entity/schema_full wiring
-- is deliberately a separate next batch. Do NOT enable AGENT writes after merely running this SQL.

-- Unmet prerequisites deliberately generate unpreparable STOP text; no guessing or silent repair.
SET @nexus_c2_guard = IF(
    DATABASE() IS NOT NULL
    AND (SELECT COUNT(*) FROM schema_migrations
         WHERE version = 'm3-agent-participant-v1'
           AND script_name = '2026_12_17_m3_agent_participant_v1.sql') = 1
    AND NOT EXISTS (SELECT 1 FROM schema_migrations
                    WHERE version = 'm3-agent-participant-v2'
                      AND script_name <> '2026_12_18_m3_agent_participant_v2.sql'),
    'DO 0', 'C2_STOP_EXPLICIT_DATABASE_AND_VALID_V1_VERSION_REQUIRED');
PREPARE nexus_c2_stmt FROM @nexus_c2_guard;
EXECUTE nexus_c2_stmt;
DEALLOCATE PREPARE nexus_c2_stmt;

-- The inspected source contract is signed BIGINT, no default/extra/comment, one single-column
-- sender FK to this database's users(id). Preserve its ACTUAL name and ON UPDATE/DELETE rules.
-- Reject a different shape rather than erase additional column facts or rebuild unknown FKs.
SELECT COUNT(*) INTO @nexus_c2_sender_shape
FROM information_schema.COLUMNS
WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'messages' AND COLUMN_NAME = 'sender_id'
  AND DATA_TYPE = 'bigint' AND LOWER(COLUMN_TYPE) IN ('bigint', 'bigint(20)')
  AND IS_NULLABLE IN ('YES', 'NO') AND COLUMN_DEFAULT IS NULL
  AND EXTRA = '' AND COLUMN_COMMENT = '' AND GENERATION_EXPRESSION = '';

SELECT COUNT(*), MIN(k.CONSTRAINT_NAME), MIN(r.UPDATE_RULE), MIN(r.DELETE_RULE)
INTO @nexus_c2_sender_fk_count, @nexus_c2_sender_fk_name,
     @nexus_c2_sender_update_rule, @nexus_c2_sender_delete_rule
FROM information_schema.KEY_COLUMN_USAGE k
JOIN information_schema.REFERENTIAL_CONSTRAINTS r
  ON r.CONSTRAINT_SCHEMA = k.CONSTRAINT_SCHEMA AND r.CONSTRAINT_NAME = k.CONSTRAINT_NAME
 AND r.TABLE_NAME = k.TABLE_NAME
WHERE k.TABLE_SCHEMA = DATABASE() AND k.TABLE_NAME = 'messages' AND k.COLUMN_NAME = 'sender_id'
  AND k.REFERENCED_TABLE_SCHEMA = DATABASE() AND k.REFERENCED_TABLE_NAME = 'users'
  AND k.REFERENCED_COLUMN_NAME = 'id';

SET @nexus_c2_guard = IF(
    @nexus_c2_sender_shape = 1 AND @nexus_c2_sender_fk_count = 1
    AND (SELECT COUNT(*) FROM information_schema.KEY_COLUMN_USAGE
         WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'messages' AND COLUMN_NAME = 'sender_id'
           AND REFERENCED_TABLE_NAME IS NOT NULL) = 1
    AND (SELECT COUNT(*) FROM information_schema.KEY_COLUMN_USAGE
         WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'messages'
           AND CONSTRAINT_NAME = @nexus_c2_sender_fk_name) = 1
    AND @nexus_c2_sender_update_rule IN ('RESTRICT', 'NO ACTION', 'CASCADE', 'SET NULL')
    AND @nexus_c2_sender_delete_rule IN ('RESTRICT', 'NO ACTION', 'CASCADE', 'SET NULL'),
    'DO 0', 'C2_STOP_REVIEW_SIGNED_BIGINT_AND_ORIGINAL_SINGLE_SENDER_USER_FK');
PREPARE nexus_c2_stmt FROM @nexus_c2_guard;
EXECUTE nexus_c2_stmt;
DEALLOCATE PREPARE nexus_c2_stmt;

CREATE TABLE IF NOT EXISTS message_write_authorizations (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    action VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    state VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    actor_type VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    -- Must match the v1 agent_actors PK collation for its FK. Java also checks exact actor spelling.
    actor_id VARCHAR(64) NOT NULL,
    invoking_user_id BIGINT NOT NULL,
    target_chat_id BIGINT NOT NULL,
    payload_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    trigger_type VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    agent_session_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    run_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    source_message_id BIGINT NULL,
    reply_to_message_id BIGINT NULL,
    created_at DATETIME(6) NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    consumed_client_msg_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    consumed_message_id BIGINT NULL,
    consumed_at DATETIME(6) NULL,
    PRIMARY KEY (id),
    -- Typed actor is one logical key part: actor + human invoker + canonical client ID.
    -- Target/payload/source/reply are immutable bindings, NOT alternate namespaces for this key.
    UNIQUE KEY uq_mwa_request (actor_type, actor_id, invoking_user_id, consumed_client_msg_id),
    UNIQUE KEY uq_mwa_message (consumed_message_id),
    KEY ix_mwa_target (target_chat_id, actor_id, invoking_user_id),
    KEY ix_mwa_expiry (state, expires_at),
    CONSTRAINT fk_mwa_actor FOREIGN KEY (actor_id) REFERENCES agent_actors(id) ON DELETE CASCADE,
    CONSTRAINT fk_mwa_invoker FOREIGN KEY (invoking_user_id) REFERENCES users(id) ON DELETE CASCADE,
    CONSTRAINT fk_mwa_target FOREIGN KEY (target_chat_id) REFERENCES chats(id) ON DELETE CASCADE,
    CONSTRAINT fk_mwa_source FOREIGN KEY (source_message_id) REFERENCES messages(id) ON DELETE CASCADE,
    CONSTRAINT fk_mwa_reply FOREIGN KEY (reply_to_message_id) REFERENCES messages(id) ON DELETE CASCADE,
    CONSTRAINT fk_mwa_message FOREIGN KEY (consumed_message_id) REFERENCES messages(id) ON DELETE CASCADE,
    -- No FK to chat_members / chat_agent_participants: retained grants do not block participant removal.
    -- Never SET NULL an immutable source/reply/binding; physical parent deletion invalidates the grant.
    CONSTRAINT ck_mwa_action CHECK (action = 'AGENT_REPLY_PUBLISH'),
    CONSTRAINT ck_mwa_actor CHECK (actor_type = 'AGENT'),
    CONSTRAINT ck_mwa_state CHECK (state IN ('DRAFT', 'CONSUMED', 'REVOKED')),
    CONSTRAINT ck_mwa_source CHECK (trigger_type = 'AGENT_CONFIRMED_REPLY'
        AND ((agent_session_id IS NULL AND run_id IS NULL)
             OR (agent_session_id IS NOT NULL AND run_id IS NOT NULL))),
    CONSTRAINT ck_mwa_lifetime CHECK (expires_at > created_at),
    CONSTRAINT ck_mwa_binding CHECK (
        (state = 'CONSUMED' AND consumed_client_msg_id IS NOT NULL AND consumed_message_id IS NOT NULL
         AND consumed_at IS NOT NULL AND consumed_at >= created_at AND consumed_at < expires_at)
        OR (state IN ('DRAFT', 'REVOKED') AND consumed_client_msg_id IS NULL
            AND consumed_message_id IS NULL AND consumed_at IS NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- A single ALTER keeps the original FK name/rules and all old USER IDs/contents/indexes.
-- Drop/re-add is WITHIN that ALTER, not a committed interval with an absent FK; checks stay enabled.
-- No UPDATE/backfill of sender, no fake user/invoker sender, no FK/index/sequence/revision deletion.
SET @nexus_c2_sender_ddl = IF(
    (SELECT IS_NULLABLE FROM information_schema.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'messages' AND COLUMN_NAME = 'sender_id') = 'YES',
    'DO 0',
    CONCAT('ALTER TABLE `messages` DROP FOREIGN KEY `', REPLACE(@nexus_c2_sender_fk_name, '`', '``'),
           '`, MODIFY COLUMN `sender_id` BIGINT NULL, ADD CONSTRAINT `',
           REPLACE(@nexus_c2_sender_fk_name, '`', '``'),
           '` FOREIGN KEY (`sender_id`) REFERENCES `users` (`id`) ON UPDATE ',
           @nexus_c2_sender_update_rule, ' ON DELETE ', @nexus_c2_sender_delete_rule));
PREPARE nexus_c2_stmt FROM @nexus_c2_sender_ddl;
EXECUTE nexus_c2_stmt;
DEALLOCATE PREPARE nexus_c2_stmt;

-- Before version registration, independently verify the exact table/checks/unique keys/FKs,
-- sender nullable plus original sender FK name/rules, old USER row counts/content and all pipeline
-- indexes/clock. CREATE IF NOT EXISTS never proves an already-existing table has the right shape.
-- No migration runner/preflight has been added here; this row is NOT proof of runtime readiness.
INSERT IGNORE INTO schema_migrations (version, script_name)
VALUES ('m3-agent-participant-v2', '2026_12_18_m3_agent_participant_v2.sql');

SET @nexus_c2_guard = NULL;
SET @nexus_c2_sender_shape = NULL;
SET @nexus_c2_sender_fk_count = NULL;
SET @nexus_c2_sender_fk_name = NULL;
SET @nexus_c2_sender_update_rule = NULL;
SET @nexus_c2_sender_delete_rule = NULL;
SET @nexus_c2_sender_ddl = NULL;
