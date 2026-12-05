-- Manual, unapplied MySQL schema contract. No runtime schema initialization or real DB execution authorized.
CREATE TABLE IF NOT EXISTS public_storage_ledger (
 id INT PRIMARY KEY, occupied_bytes BIGINT NOT NULL
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS public_day_ledger (
 user_id BIGINT NOT NULL, usage_day DATE NOT NULL,
 upload_bytes BIGINT NOT NULL DEFAULT 0, model_calls BIGINT NOT NULL DEFAULT 0,
 PRIMARY KEY (user_id,usage_day)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS public_storage_reservations (
 reservation_id VARCHAR(36) PRIMARY KEY, user_id BIGINT NOT NULL,
 reserved_bytes BIGINT NOT NULL, state VARCHAR(16) NOT NULL,
 resource_key VARCHAR(255) NULL,
 INDEX idx_public_reservation_resource (resource_key,state),
 created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS recovery_attempt_ledger (
 email VARCHAR(100) NOT NULL, purpose VARCHAR(16) NOT NULL,
 window_id BIGINT NOT NULL, attempts INT NOT NULL DEFAULT 0,
 PRIMARY KEY (email,purpose,window_id)
) ENGINE=InnoDB;
-- Existing installations need the column too; CREATE IF NOT EXISTS does not upgrade tables.
SET @quota_resource_ddl = IF(
 EXISTS (SELECT 1 FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
         AND TABLE_NAME='public_storage_reservations' AND COLUMN_NAME='resource_key'),
 'SELECT 1', 'ALTER TABLE public_storage_reservations ADD COLUMN resource_key VARCHAR(255) NULL');
PREPARE quota_resource_stmt FROM @quota_resource_ddl;
EXECUTE quota_resource_stmt;
DEALLOCATE PREPARE quota_resource_stmt;
SET @quota_index_ddl = IF(
 EXISTS (SELECT 1 FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE()
         AND TABLE_NAME='public_storage_reservations' AND INDEX_NAME='idx_public_reservation_resource'),
 'SELECT 1', 'CREATE INDEX idx_public_reservation_resource ON public_storage_reservations(resource_key,state)');
PREPARE quota_index_stmt FROM @quota_index_ddl;
EXECUTE quota_index_stmt;
DEALLOCATE PREPARE quota_index_stmt;
-- Do not preseed occupied_bytes=0: the admission service seeds the measured preexisting baseline.
-- UserAssetService: manual, unapplied owner aggregate and durable logical mapping.
-- Quiesce ALL quota writers for first global baseline initialization, as above.
-- Owner adoption is separately funded; never subtract an old deployment baseline.
CREATE TABLE IF NOT EXISTS user_asset_owner_ledger (
 owner_id BIGINT PRIMARY KEY,
 charged_bytes BIGINT NOT NULL DEFAULT 0,
 quota_initialized BOOLEAN NOT NULL DEFAULT FALSE
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS user_asset_journal (
 operation_id VARCHAR(36) PRIMARY KEY,
 owner_id BIGINT NOT NULL,
 root_alias VARCHAR(32) NOT NULL,
 target_relative VARCHAR(100) NOT NULL,
 temp_relative VARCHAR(100) NOT NULL,
 state VARCHAR(16) NOT NULL,
 created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
 INDEX idx_user_asset_owner_target (owner_id,target_relative),
 INDEX idx_user_asset_owner_state (owner_id,state)
) ENGINE=InnoDB;
-- root_alias is always 'user-assets'; owner_id selects the numeric owner subdirectory.
-- The fixed manifest is library.json; temp_relative maps that operation's replacement.
-- No configured/absolute machine path is stored. No TTL reclamation or mtime inference.
-- KB source journal and existing KB cleanup columns: apply kb-quota-source-v1.sql separately.
-- Local quota-off KB still needs that lifecycle schema, but never queries these public quota tables.
-- Keep public knowledge-base-writable disabled; this schema is not an environment enablement.
-- Keep journal rows (including verified delete mappings) for idempotent deletion retries.
