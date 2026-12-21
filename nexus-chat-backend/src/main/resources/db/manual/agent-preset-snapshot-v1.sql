-- NEW-03 manual additive migration, MySQL 8 only. SOURCE ONLY; never run at startup.
-- Obtain a separate DB window, stop writers, back up, and select the approved database.
-- Deploy both columns BEFORE starting Java with the new AgentSession mapping.
-- Existing preset snapshots stay NULL. Never backfill them from current mutable roles.
-- scope_contract_version is a nullable lifecycle fact, NOT a permission or a legacy flag.
-- Only an existing same-owner binding can initialize V1; no dates/missing rows are guessed.
-- New sessions persist V1 together with their binding. V1 without a binding must fail closed.
-- An independent source worktree is not database isolation or migration authorization.
-- companion_roles.version must already be the real NOT NULL BIGINT @Version column;
-- this migration neither invents role versions nor changes roles, grants, usage or balances.

DROP PROCEDURE IF EXISTS _new03_agent_preset_snapshot_v1;
DELIMITER $$
CREATE PROCEDURE _new03_agent_preset_snapshot_v1()
BEGIN
    IF DATABASE() IS NULL THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Select the approved database explicitly';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.TABLES
        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'agent_session'
    ) THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Existing agent_session table is required';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.COLUMNS
        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'companion_roles'
          AND COLUMN_NAME = 'version' AND DATA_TYPE = 'bigint' AND IS_NULLABLE = 'NO'
    ) THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Verify the existing real companion role version schema first';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.COLUMNS
        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'agent_session'
          AND COLUMN_NAME = 'preset_snapshot_json'
    ) THEN
        ALTER TABLE agent_session ADD COLUMN preset_snapshot_json TEXT CHARACTER SET utf8mb4 NULL;
    ELSEIF NOT EXISTS (
        SELECT 1 FROM information_schema.COLUMNS
        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'agent_session'
          AND COLUMN_NAME = 'preset_snapshot_json' AND DATA_TYPE = 'text' AND COLUMN_TYPE = 'text'
          AND IS_NULLABLE = 'YES' AND COLUMN_DEFAULT IS NULL AND EXTRA = '' AND CHARACTER_SET_NAME = 'utf8mb4'
    ) THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Incompatible preset snapshot column; manual review required';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.COLUMNS
        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'agent_session'
          AND COLUMN_NAME = 'scope_contract_version'
    ) THEN
        ALTER TABLE agent_session ADD COLUMN scope_contract_version INT NULL DEFAULT NULL;
    ELSEIF NOT EXISTS (
        SELECT 1 FROM information_schema.COLUMNS
        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'agent_session'
          AND COLUMN_NAME = 'scope_contract_version' AND DATA_TYPE = 'int' AND COLUMN_TYPE IN ('int', 'int(11)')
          AND IS_NULLABLE = 'YES' AND COLUMN_DEFAULT IS NULL AND EXTRA = '' AND CHARACTER_SET_NAME IS NULL
    ) THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Incompatible scope contract column; manual review required';
    END IF;
    IF EXISTS (
        SELECT 1 FROM information_schema.TABLES
        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'agent_scope_binding'
    ) THEN
        -- Entered-protocol fact only, including tombstoned bindings; never change a grant/content.
        -- Preserve legacy MySQL ON UPDATE timestamps: a protocol marker is not a user edit.
        UPDATE agent_session s INNER JOIN agent_scope_binding b
            ON b.session_id = s.session_id AND b.actor_user_id = s.user_id
        SET s.scope_contract_version = 1, s.updated_at = s.updated_at
        WHERE s.scope_contract_version IS NULL;
    END IF;
END$$
DELIMITER ;
CALL _new03_agent_preset_snapshot_v1();
DROP PROCEDURE IF EXISTS _new03_agent_preset_snapshot_v1;

-- Schema-only receipt. This is not proof of runtime, historical-row or model acceptance.
SELECT TABLE_NAME, COLUMN_NAME, DATA_TYPE, COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT, EXTRA, CHARACTER_SET_NAME
FROM information_schema.COLUMNS
WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'agent_session'
  AND COLUMN_NAME IN ('preset_snapshot_json', 'scope_contract_version');
