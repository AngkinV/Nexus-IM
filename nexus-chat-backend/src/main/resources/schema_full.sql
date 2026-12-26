-- ============================================================
-- Nexus Chat 一键完整建表脚本（含 IM + Profile + Companion + Agent + RAG）
-- ============================================================
-- 用法：由用户显式选定已批准的库后手工执行；审计库名必须以 nexus_audit_ 开头。
-- 本文件不是启动器、不是自动迁移，也没有在本任务执行过。
-- 旧库须停全部 writer/备份/逐项审查；条件 ADD 不验证既有列类型。
-- MySQL DDL 非事务：历史 file_id 缺失/重复将拒绝继续，已完成的 ADD 不会自动回滚。
-- 不使用 --force，不生成旧 file_id/owner/usage，不自动清理冲突行。
--
-- 特性：
--   * 全部 CREATE TABLE 都用 IF NOT EXISTS——已存在的表不会被覆盖
--   * 所有 ALTER 都通过 information_schema 判断后执行——重复跑安全
--   * 不 DROP 任何表/列，旧数据不会丢
--
-- 涵盖：
--   1. IM 核心：users / contacts / chats / messages …
--   2. 个人资料：user_security_settings / user_sessions / login_history …
--   3. 陪伴系统：companion_roles / companion_growths …
--   4. 模型凭证：model_credentials（含 BYOK 多 Provider 字段）
--   5. Agent 记忆：agent_long_memory / agent_memory_audit / agent_session_summary / agent_session
--   6. RAG（本次新增）：agent_memory_embedding / agent_knowledge_base / agent_knowledge_document
--      + agent_session.linked_kb_id 列
-- ============================================================

-- 数据库必须由用户预先独立配置并显式选择；本文件不建库。
-- audit profile 无 createDatabaseIfNotExist，Hibernate 只 validate，不 update。
-- 原日常 profile 行为不因这份审计交付而改变。

CREATE TABLE IF NOT EXISTS schema_migrations (
    version VARCHAR(64) NOT NULL,
    script_name VARCHAR(128) NOT NULL,
    applied_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (version)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;


-- ================================================================
-- 1. IM 核心
-- ================================================================

CREATE TABLE IF NOT EXISTS users (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    username VARCHAR(50) UNIQUE NOT NULL,
    email VARCHAR(100) UNIQUE NOT NULL,
    phone VARCHAR(20),
    password_hash VARCHAR(255) NOT NULL,
    nickname VARCHAR(100) NOT NULL,
    avatar_url MEDIUMTEXT,
    bio VARCHAR(150) DEFAULT NULL,
    is_online BOOLEAN DEFAULT FALSE,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    last_seen TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_username (username),
    INDEX idx_email (email),
    INDEX idx_is_online (is_online),
    FULLTEXT INDEX idx_search (username, nickname, email)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS user_privacy_settings (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    user_id BIGINT NOT NULL UNIQUE,
    show_online_status BOOLEAN DEFAULT TRUE,
    show_last_seen BOOLEAN DEFAULT TRUE,
    show_email BOOLEAN DEFAULT FALSE,
    show_phone BOOLEAN DEFAULT FALSE,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- Account-scoped interface preferences (see migrations/2026_11_21_user_preferences.sql)
CREATE TABLE IF NOT EXISTS user_preferences (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    hour_cycle VARCHAR(2) DEFAULT '24',
    glass_intensity INT DEFAULT 100,
    sound_enabled BOOLEAN DEFAULT TRUE,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE,
    UNIQUE KEY unique_user_preference (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS contacts (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    contact_user_id BIGINT NOT NULL,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE,
    FOREIGN KEY (contact_user_id) REFERENCES users(id) ON DELETE CASCADE,
    UNIQUE KEY unique_contact (user_id, contact_user_id),
    INDEX idx_user_id (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS blocked_users (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    blocked_user_id BIGINT NOT NULL,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE,
    FOREIGN KEY (blocked_user_id) REFERENCES users(id) ON DELETE CASCADE,
    UNIQUE KEY unique_block (user_id, blocked_user_id),
    INDEX idx_blocked_owner (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS chats (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    type ENUM('direct', 'group') NOT NULL,
    name VARCHAR(100),
    description VARCHAR(200) DEFAULT NULL,
    avatar_url MEDIUMTEXT,
    is_private BOOLEAN DEFAULT FALSE,
    created_by BIGINT NOT NULL,
    member_count INT DEFAULT 1,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    last_message_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    FOREIGN KEY (created_by) REFERENCES users(id) ON DELETE CASCADE,
    INDEX idx_type (type),
    INDEX idx_last_message_at (last_message_at),
    INDEX idx_is_private (is_private)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS chat_members (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    chat_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    role ENUM('owner', 'admin', 'member') DEFAULT 'member',
    is_admin BOOLEAN DEFAULT FALSE,
    joined_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    unread_count INT DEFAULT 0,
    FOREIGN KEY (chat_id) REFERENCES chats(id) ON DELETE CASCADE,
    FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE,
    UNIQUE KEY unique_chat_member (chat_id, user_id),
    INDEX idx_chat_id (chat_id),
    INDEX idx_user_id (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS messages (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    chat_id BIGINT NOT NULL,
    -- Fresh v2 storage only. Existing databases must use the reviewed versioned v2 migration.
    -- Nullable storage never authorizes AGENT or relaxes the USER submission identity contract.
    sender_id BIGINT NULL,
    content TEXT,
    message_type ENUM('text', 'image', 'file', 'emoji', 'video', 'audio') NOT NULL DEFAULT 'text',
    file_url TEXT,
    sequence_number BIGINT DEFAULT NULL,
    client_request_id VARCHAR(128) NULL,
    client_request_fingerprint VARCHAR(64) NULL,
    revision BIGINT NULL,
    client_message_id VARCHAR(36) DEFAULT NULL,
    reply_to_message_id BIGINT DEFAULT NULL,
    is_edited BOOLEAN DEFAULT FALSE,
    edited_at TIMESTAMP NULL,
    is_recalled BOOLEAN DEFAULT FALSE,
    recalled_at TIMESTAMP NULL,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (chat_id) REFERENCES chats(id) ON DELETE CASCADE,
    FOREIGN KEY (sender_id) REFERENCES users(id) ON DELETE CASCADE,
    INDEX idx_chat_id_created_at (chat_id, created_at),
    INDEX idx_messages_reply_to (reply_to_message_id),
    INDEX idx_sender_id (sender_id),
    UNIQUE INDEX idx_messages_client_msg_id (client_message_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_actors (
    id VARCHAR(64) NOT NULL,
    display_name VARCHAR(100) NOT NULL,
    avatar_url VARCHAR(500) NULL,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS chat_agent_participants (
    chat_id BIGINT NOT NULL,
    agent_id VARCHAR(64) NOT NULL,
    joined_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (chat_id, agent_id),
    KEY ix_chat_agent_participants_agent (agent_id, chat_id),
    FOREIGN KEY (chat_id) REFERENCES chats(id) ON DELETE CASCADE,
    FOREIGN KEY (agent_id) REFERENCES agent_actors(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS message_author_metadata (
    message_id BIGINT NOT NULL,
    author_type VARCHAR(16) NOT NULL,
    author_id VARCHAR(64) NOT NULL,
    invoking_user_id BIGINT NOT NULL,
    trigger_type VARCHAR(32) NOT NULL,
    agent_session_id VARCHAR(64) NULL,
    run_id VARCHAR(64) NULL,
    source_message_id BIGINT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (message_id),
    KEY ix_m3_author_identity (author_type, author_id, message_id),
    KEY ix_m3_author_invoker (invoking_user_id, message_id),
    FOREIGN KEY (message_id) REFERENCES messages(id) ON DELETE CASCADE,
    FOREIGN KEY (invoking_user_id) REFERENCES users(id) ON DELETE RESTRICT,
    FOREIGN KEY (source_message_id) REFERENCES messages(id) ON DELETE SET NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- Fresh-install mirror of migrations/2026_12_18_m3_agent_participant_v2.sql (MySQL 8.0.16+).
-- This is not an old-database sender migration or an automatic DDL/Agent enablement path.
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

INSERT IGNORE INTO agent_actors (id, display_name, avatar_url, active)
VALUES ('nexus-assistant', 'Nexus Assistant', NULL, TRUE);

CREATE TABLE IF NOT EXISTS message_read_status (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    message_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    is_read BOOLEAN DEFAULT FALSE,
    read_at TIMESTAMP NULL,
    FOREIGN KEY (message_id) REFERENCES messages(id) ON DELETE CASCADE,
    FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE,
    UNIQUE KEY unique_read_status (message_id, user_id),
    INDEX idx_message_id (message_id),
    INDEX idx_user_id_is_read (user_id, is_read)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS message_reactions (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    message_id BIGINT NOT NULL,
    chat_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    emoji VARCHAR(32) NOT NULL,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (message_id) REFERENCES messages(id) ON DELETE CASCADE,
    FOREIGN KEY (chat_id) REFERENCES chats(id) ON DELETE CASCADE,
    FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE,
    UNIQUE KEY uk_message_reaction_user_emoji (message_id, user_id, emoji),
    INDEX idx_message_reactions_message (message_id),
    INDEX idx_message_reactions_chat (chat_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS message_delivery_status (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    message_id BIGINT NOT NULL,
    chat_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    state ENUM('pending', 'delivered') NOT NULL DEFAULT 'pending',
    delivered_at TIMESTAMP NULL,
    FOREIGN KEY (message_id) REFERENCES messages(id) ON DELETE CASCADE,
    FOREIGN KEY (chat_id) REFERENCES chats(id) ON DELETE CASCADE,
    FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE,
    UNIQUE KEY uk_message_delivery_user (message_id, user_id),
    INDEX idx_message_delivery_message (message_id),
    INDEX idx_message_delivery_user_state (user_id, state)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS message_edit_history (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    message_id BIGINT NOT NULL,
    chat_id BIGINT NOT NULL,
    editor_user_id BIGINT NOT NULL,
    previous_content TEXT,
    new_content TEXT,
    edited_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (message_id) REFERENCES messages(id) ON DELETE CASCADE,
    FOREIGN KEY (chat_id) REFERENCES chats(id) ON DELETE CASCADE,
    FOREIGN KEY (editor_user_id) REFERENCES users(id) ON DELETE CASCADE,
    INDEX idx_message_edit_history_message (message_id),
    INDEX idx_message_edit_history_chat (chat_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS file_uploads (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    file_id VARCHAR(36) NOT NULL UNIQUE,
    original_name VARCHAR(255) NULL,
    stored_name VARCHAR(255) NULL,
    mime_type VARCHAR(100) NULL,
    md5_hash VARCHAR(32) NULL,
    thumbnail_path VARCHAR(500) NULL,
    uploader_id BIGINT NULL,
    expires_at DATETIME NULL,
    message_id BIGINT,
    filename VARCHAR(255) NOT NULL,
    file_size BIGINT NOT NULL,
    file_path TEXT NOT NULL,
    chunk_count INT DEFAULT 1,
    upload_complete BOOLEAN DEFAULT FALSE,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (message_id) REFERENCES messages(id) ON DELETE CASCADE,
    INDEX idx_message_id (message_id),
    INDEX idx_upload_complete (upload_complete)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;


-- ================================================================
-- 2. 个人资料相关
-- ================================================================

-- users.profile_background：原 schema.sql 的 ALTER MODIFY 在新库会因列不存在直接失败。
-- 这里改成"不存在则 ADD，存在则确保为 MEDIUMTEXT"。
DROP PROCEDURE IF EXISTS _ensure_users_profile_background;
DELIMITER $$
CREATE PROCEDURE _ensure_users_profile_background()
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.COLUMNS
        WHERE TABLE_SCHEMA = DATABASE()
          AND TABLE_NAME   = 'users'
          AND COLUMN_NAME  = 'profile_background'
    ) THEN
        ALTER TABLE users
            ADD COLUMN profile_background MEDIUMTEXT NULL DEFAULT NULL
            COMMENT '个人资料背景：CSS gradient 或图片 URL';
    ELSE
        ALTER TABLE users MODIFY COLUMN profile_background MEDIUMTEXT;
    END IF;
END$$
DELIMITER ;
CALL _ensure_users_profile_background();
DROP PROCEDURE IF EXISTS _ensure_users_profile_background;


CREATE TABLE IF NOT EXISTS user_social_links (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    platform VARCHAR(50) NOT NULL,
    url VARCHAR(500) NOT NULL,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE,
    UNIQUE KEY unique_user_platform (user_id, platform),
    INDEX idx_user_id (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS user_security_settings (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    user_id BIGINT NOT NULL UNIQUE,
    two_factor_enabled BOOLEAN DEFAULT FALSE,
    two_factor_secret VARCHAR(255) DEFAULT NULL,
    backup_codes TEXT DEFAULT NULL,
    password_changed_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    password_strength INT DEFAULT NULL,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS user_sessions (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    session_token VARCHAR(255) NOT NULL UNIQUE,
    device_name VARCHAR(100) DEFAULT NULL,
    device_type ENUM('desktop', 'mobile', 'tablet', 'unknown') DEFAULT 'unknown',
    browser VARCHAR(100) DEFAULT NULL,
    ip_address VARCHAR(45) DEFAULT NULL,
    location VARCHAR(200) DEFAULT NULL,
    is_current BOOLEAN DEFAULT FALSE,
    last_active TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    expires_at TIMESTAMP NULL,
    FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE,
    INDEX idx_user_id (user_id),
    INDEX idx_session_token (session_token),
    INDEX idx_expires_at (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS login_history (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    success BOOLEAN DEFAULT TRUE,
    ip_address VARCHAR(45) DEFAULT NULL,
    location VARCHAR(200) DEFAULT NULL,
    device VARCHAR(200) DEFAULT NULL,
    browser VARCHAR(100) DEFAULT NULL,
    failure_reason VARCHAR(255) DEFAULT NULL,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE,
    INDEX idx_user_id (user_id),
    INDEX idx_created_at (created_at),
    INDEX idx_success (success)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS user_activities (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    activity_type ENUM('message', 'contact', 'group', 'login', 'profile_update') NOT NULL,
    description TEXT DEFAULT NULL,
    related_id BIGINT DEFAULT NULL,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE,
    INDEX idx_user_id (user_id),
    INDEX idx_activity_type (activity_type),
    INDEX idx_created_at (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS contact_requests (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    from_user_id BIGINT NOT NULL,
    to_user_id BIGINT NOT NULL,
    message VARCHAR(200) DEFAULT NULL,
    status ENUM('PENDING', 'ACCEPTED', 'REJECTED') NOT NULL DEFAULT 'PENDING',
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    FOREIGN KEY (from_user_id) REFERENCES users(id) ON DELETE CASCADE,
    FOREIGN KEY (to_user_id) REFERENCES users(id) ON DELETE CASCADE,
    UNIQUE KEY unique_request (from_user_id, to_user_id),
    INDEX idx_from_user_id (from_user_id),
    INDEX idx_to_user_id (to_user_id),
    INDEX idx_status (status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- user_privacy_settings.friend_request_mode：原 schema.sql 注释要求手动执行
DROP PROCEDURE IF EXISTS _ensure_friend_request_mode;
DELIMITER $$
CREATE PROCEDURE _ensure_friend_request_mode()
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.COLUMNS
        WHERE TABLE_SCHEMA = DATABASE()
          AND TABLE_NAME   = 'user_privacy_settings'
          AND COLUMN_NAME  = 'friend_request_mode'
    ) THEN
        ALTER TABLE user_privacy_settings
            ADD COLUMN friend_request_mode ENUM('DIRECT', 'VERIFY') DEFAULT 'DIRECT';
    END IF;
END$$
DELIMITER ;
CALL _ensure_friend_request_mode();
DROP PROCEDURE IF EXISTS _ensure_friend_request_mode;

CREATE TABLE IF NOT EXISTS email_verification_codes (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    email VARCHAR(100) NOT NULL,
    code VARCHAR(6) NOT NULL,
    type ENUM('REGISTER', 'RESET_PASSWORD', 'CHANGE_EMAIL') DEFAULT 'REGISTER',
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    expires_at TIMESTAMP NOT NULL,
    used BOOLEAN DEFAULT FALSE,
    INDEX idx_email (email),
    INDEX idx_email_code (email, code),
    INDEX idx_expires_at (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 性能索引（MySQL 不支持 CREATE INDEX IF NOT EXISTS，用存储过程做幂等）
DROP PROCEDURE IF EXISTS _ensure_index;
DELIMITER $$
CREATE PROCEDURE _ensure_index(IN p_table VARCHAR(64), IN p_index VARCHAR(64), IN p_ddl TEXT)
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.STATISTICS
        WHERE TABLE_SCHEMA = DATABASE()
          AND TABLE_NAME   = p_table
          AND INDEX_NAME   = p_index
    ) THEN
        SET @sql = p_ddl;
        PREPARE stmt FROM @sql;
        EXECUTE stmt;
        DEALLOCATE PREPARE stmt;
    END IF;
END$$
DELIMITER ;
CALL _ensure_index('contacts',         'idx_contacts_contact_user',
                   'CREATE INDEX idx_contacts_contact_user ON contacts(contact_user_id)');
CALL _ensure_index('contact_requests', 'idx_contact_requests_to_status',
                   'CREATE INDEX idx_contact_requests_to_status ON contact_requests(to_user_id, status)');
DROP PROCEDURE IF EXISTS _ensure_index;


-- ================================================================
-- 3. 陪伴系统（Companion）
-- ================================================================

CREATE TABLE IF NOT EXISTS companion_roles (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    name VARCHAR(50) NOT NULL,
    traits TEXT,
    tone TEXT,
    baseline_mood VARCHAR(50),
    avatar_url TEXT,
    is_active BOOLEAN DEFAULT TRUE,
    conversation_hidden BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_companion_roles_user_id (user_id),
    FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS companion_growths (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    role_id BIGINT NOT NULL,
    intimacy INT DEFAULT 0,
    trust INT DEFAULT 0,
    stability INT DEFAULT 80,
    co_growth INT DEFAULT 0,
    updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_companion_growth (user_id, role_id),
    INDEX idx_companion_growth_user (user_id),
    FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE,
    FOREIGN KEY (role_id) REFERENCES companion_roles(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS companion_memories (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    role_id BIGINT NOT NULL,
    memory_type ENUM('short_term','mid','long_term') DEFAULT 'mid',
    content TEXT,
    confirmed BOOLEAN DEFAULT FALSE,
    shared BOOLEAN DEFAULT FALSE,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    INDEX idx_companion_memories_user (user_id),
    INDEX idx_companion_memories_role (role_id),
    FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE,
    FOREIGN KEY (role_id) REFERENCES companion_roles(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS companion_conversations (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    role_id BIGINT NOT NULL,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    last_message_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_companion_conversation (user_id, role_id),
    INDEX idx_companion_conversation_user (user_id),
    FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE,
    FOREIGN KEY (role_id) REFERENCES companion_roles(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS companion_messages (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    conversation_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    role_id BIGINT NOT NULL,
    sender_type ENUM('user','role','system') NOT NULL,
    content TEXT,
    is_fallback BOOLEAN DEFAULT FALSE,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    INDEX idx_companion_messages_conversation (conversation_id),
    INDEX idx_companion_messages_user (user_id),
    FOREIGN KEY (conversation_id) REFERENCES companion_conversations(id) ON DELETE CASCADE,
    FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE,
    FOREIGN KEY (role_id) REFERENCES companion_roles(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS companion_model_bindings (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    role_id BIGINT NOT NULL,
    provider VARCHAR(50) DEFAULT 'openai-compatible',
    model_name VARCHAR(100),
    endpoint VARCHAR(500),
    enabled BOOLEAN DEFAULT TRUE,
    UNIQUE KEY uk_companion_binding (user_id, role_id),
    INDEX idx_companion_binding_user (user_id),
    FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE,
    FOREIGN KEY (role_id) REFERENCES companion_roles(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS companion_status (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    role_id BIGINT NOT NULL,
    status_type ENUM('reading','listening','walking','thinking','resting','chatting','writing','organizing') DEFAULT 'resting',
    summary TEXT,
    gesture VARCHAR(20) NULL,
    updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_companion_status (user_id, role_id),
    INDEX idx_companion_status_user (user_id),
    FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE,
    FOREIGN KEY (role_id) REFERENCES companion_roles(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;


-- ================================================================
-- 4. 模型凭证（BYOK 多 Provider）
-- ================================================================

CREATE TABLE IF NOT EXISTS model_credentials (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    user_id BIGINT NOT NULL,
    provider VARCHAR(50) NOT NULL,
    purpose VARCHAR(20) NOT NULL DEFAULT 'chat',
    display_name VARCHAR(80) DEFAULT NULL,
    vendor VARCHAR(40) DEFAULT NULL,
    api_format VARCHAR(30) DEFAULT NULL,
    base_url VARCHAR(255) DEFAULT NULL,
    default_model VARCHAR(120) DEFAULT NULL,
    api_key_encrypted TEXT,
    is_default TINYINT(1) NOT NULL DEFAULT 0,
    status ENUM('ok','invalid','unknown') DEFAULT 'unknown',
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_model_credential_purpose (user_id, provider, purpose),
    INDEX idx_model_credential_user (user_id),
    INDEX idx_model_credential_user_default (user_id, is_default),
    INDEX idx_mc_user_purpose_default (user_id, purpose, is_default),
    FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 老库可能是没加新列的旧 model_credentials；下面 4 列任一缺失就补上
DROP PROCEDURE IF EXISTS _patch_model_credentials_columns;
DELIMITER $$
CREATE PROCEDURE _patch_model_credentials_columns()
BEGIN
    IF NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS
                   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'model_credentials'
                     AND COLUMN_NAME = 'display_name') THEN
        ALTER TABLE model_credentials
            ADD COLUMN display_name VARCHAR(80) DEFAULT NULL AFTER provider;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS
                   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'model_credentials'
                     AND COLUMN_NAME = 'base_url') THEN
        ALTER TABLE model_credentials
            ADD COLUMN base_url VARCHAR(255) DEFAULT NULL AFTER display_name;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS
                   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'model_credentials'
                     AND COLUMN_NAME = 'default_model') THEN
        ALTER TABLE model_credentials
            ADD COLUMN default_model VARCHAR(120) DEFAULT NULL AFTER base_url;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS
                   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'model_credentials'
                     AND COLUMN_NAME = 'is_default') THEN
        ALTER TABLE model_credentials
            ADD COLUMN is_default TINYINT(1) NOT NULL DEFAULT 0 AFTER api_key_encrypted;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS
                   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'model_credentials'
                     AND COLUMN_NAME = 'vendor') THEN
        ALTER TABLE model_credentials
            ADD COLUMN vendor VARCHAR(40) DEFAULT NULL AFTER display_name;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS
                   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'model_credentials'
                     AND COLUMN_NAME = 'api_format') THEN
        ALTER TABLE model_credentials
            ADD COLUMN api_format VARCHAR(30) DEFAULT NULL AFTER vendor;
    END IF;
END$$
DELIMITER ;
CALL _patch_model_credentials_columns();
DROP PROCEDURE IF EXISTS _patch_model_credentials_columns;


-- ================================================================
-- 5. Agent 记忆基表
-- ================================================================

CREATE TABLE IF NOT EXISTS agent_long_memory (
    id                 BIGINT PRIMARY KEY AUTO_INCREMENT,
    user_id            BIGINT       NOT NULL,
    memory_type        VARCHAR(32)  NOT NULL COMMENT 'PREFERENCE / FACT / HABIT / CONSTRAINT',
    content            TEXT         NOT NULL COMMENT 'masked memory text',
    confidence         DECIMAL(4,3) NOT NULL COMMENT '0.000 ~ 1.000',
    source_session_id  VARCHAR(64)  NOT NULL,
    source_trace_id    VARCHAR(64)  NOT NULL,
    is_active          TINYINT(1)   NOT NULL DEFAULT 1,
    created_at         DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at         DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_user_type_active (user_id, memory_type, is_active),
    INDEX idx_user_updated (user_id, updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_memory_audit (
    id             BIGINT PRIMARY KEY AUTO_INCREMENT,
    memory_id      BIGINT      NOT NULL,
    action         VARCHAR(32) NOT NULL COMMENT 'CREATE / UPDATE / DISABLE / DELETE',
    operator_type  VARCHAR(16) NOT NULL COMMENT 'SYSTEM / USER / ADMIN',
    operator_id    BIGINT      NULL,
    reason         VARCHAR(255) NULL,
    created_at     DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    INDEX idx_memory_action (memory_id, action)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS agent_session_summary (
    id                  BIGINT PRIMARY KEY AUTO_INCREMENT,
    user_id             BIGINT      NOT NULL,
    session_id          VARCHAR(64) NOT NULL,
    summary_version     INT         NOT NULL,
    covered_from_msg_id BIGINT      NOT NULL,
    covered_to_msg_id   BIGINT      NOT NULL,
    summary_text        TEXT        NOT NULL,
    created_at          DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_session_version (session_id, summary_version),
    INDEX idx_user_session (user_id, session_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;


-- Keep the owner/request mapping after deletion so a late retry cannot recreate a session.
CREATE TABLE IF NOT EXISTS agent_session_creation_ledger (
    owner_user_id BIGINT NOT NULL,
    creation_request_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    snapshot_hash CHAR(64) NOT NULL,
    session_id VARCHAR(64) NULL,
    PRIMARY KEY (owner_user_id, creation_request_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS agent_session (
    id          BIGINT PRIMARY KEY AUTO_INCREMENT,
    user_id     BIGINT       NOT NULL,
    session_id  VARCHAR(64)  NOT NULL,
    title       VARCHAR(100) DEFAULT NULL,
    created_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_agent_session_sid (session_id),
    parent_session_id VARCHAR(64) NULL,
    origin_run_id VARCHAR(64) NULL,
    INDEX idx_agent_session_owner_parent (user_id, parent_session_id),
    INDEX idx_agent_session_user_updated (user_id, updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- Fresh mirror of migrations/2026_12_18_m3_agent_participant_v3.sql. No binding rows are seeded.
-- Existing AgentSession/AgentRun JPA entities stay unchanged; this explicit relation is a JDBC entity.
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


-- ================================================================
-- 6. RAG（Module A 元信息镜像 + Module B 知识库）
-- ================================================================

-- Module A：会话历史向量元信息（向量数据在 ChromaDB；这里供 Java 侧审计/重建用）
CREATE TABLE IF NOT EXISTS agent_memory_embedding (
    id              BIGINT PRIMARY KEY AUTO_INCREMENT,
    user_id         BIGINT       NOT NULL,
    session_id      VARCHAR(64)  NOT NULL,
    chunk_id        VARCHAR(64)  NOT NULL COMMENT 'mem_xxxxxxxx, also the ChromaDB document id',
    user_text       TEXT         NOT NULL,
    assistant_text  TEXT         NOT NULL,
    summary         VARCHAR(500) NULL    COMMENT 'optional one-line summary for UI display',
    trace_id        VARCHAR(64)  NULL    COMMENT 'request trace id that produced this chunk',
    created_at      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_chunk (chunk_id),
    INDEX idx_user_session (user_id, session_id),
    INDEX idx_user_created (user_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- Module B：知识库
CREATE TABLE IF NOT EXISTS agent_knowledge_base (
    id              BIGINT PRIMARY KEY AUTO_INCREMENT,
    user_id         BIGINT       NOT NULL,
    kb_id           VARCHAR(64)  NOT NULL COMMENT 'kb_xxxxxxxx, public identifier',
    name            VARCHAR(120) NOT NULL,
    description     VARCHAR(500) NULL,
    embedding_model VARCHAR(80)  NOT NULL DEFAULT 'text-embedding-3-small',
    chunk_size      INT          NOT NULL DEFAULT 512,
    chunk_overlap   INT          NOT NULL DEFAULT 64,
    document_count  INT          NOT NULL DEFAULT 0,
    chunk_count     INT          NOT NULL DEFAULT 0,
    created_at      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_kb_id (kb_id),
    INDEX idx_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- Module B：知识库文档（ingestion 状态机）
--   PENDING    → 行已建，待处理
--   PROCESSING → loader/splitter/embedding 进行中
--   READY      → 切片已入 Chroma，可检索
--   FAILED     → ingestion 失败，看 error_message
CREATE TABLE IF NOT EXISTS agent_knowledge_document (
    id              BIGINT PRIMARY KEY AUTO_INCREMENT,
    kb_id           VARCHAR(64)  NOT NULL,
    doc_id          VARCHAR(64)  NOT NULL COMMENT 'doc_xxxxxxxx, public identifier',
    file_name       VARCHAR(255) NOT NULL,
    file_path       VARCHAR(500) NOT NULL COMMENT 'shared FileUploadController path',
    file_size       BIGINT       NOT NULL,
    file_type       VARCHAR(20)  NOT NULL COMMENT 'pdf / md / txt / docx',
    chunk_count     INT          NOT NULL DEFAULT 0,
    status          VARCHAR(20)  NOT NULL DEFAULT 'PENDING',
    error_message   VARCHAR(500) NULL,
    created_at      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at      DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_doc_id (doc_id),
    INDEX idx_kb (kb_id),
    INDEX idx_status (status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- agent_session.linked_kb_id：把会话关联到某个知识库
DROP PROCEDURE IF EXISTS _add_linked_kb_id_if_missing;
DELIMITER $$
CREATE PROCEDURE _add_linked_kb_id_if_missing()
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.COLUMNS
        WHERE TABLE_SCHEMA = DATABASE()
          AND TABLE_NAME   = 'agent_session'
          AND COLUMN_NAME  = 'linked_kb_id'
    ) THEN
        ALTER TABLE agent_session
            ADD COLUMN linked_kb_id VARCHAR(64) NULL DEFAULT NULL
            COMMENT 'optional knowledge base bound to this session (Module B)';
    END IF;
END$$
DELIMITER ;
CALL _add_linked_kb_id_if_missing();
DROP PROCEDURE IF EXISTS _add_linked_kb_id_if_missing;


-- Durable public quota contract; never seed storage at zero over existing files.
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

-- KB source lifecycle (manual schema; not applied by this change).
CREATE TABLE IF NOT EXISTS kb_source_journal (
 doc_id VARCHAR(64) PRIMARY KEY, kb_id VARCHAR(64) NOT NULL, owner_id BIGINT NOT NULL,
 root_alias VARCHAR(32) NOT NULL, target_relative VARCHAR(150) NOT NULL,
 reservation_id VARCHAR(36) NULL, state VARCHAR(16) NOT NULL,
 created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
 updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
 UNIQUE KEY uk_kb_source_mapping (root_alias,target_relative),
 INDEX idx_kb_source_retry (state,updated_at,doc_id),
 INDEX idx_kb_source_owner (owner_id,kb_id)
) ENGINE=InnoDB;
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


-- Workspace entity and element-collection storage; no synthetic owners or bytes.
CREATE TABLE IF NOT EXISTS agent_workspace (
 id BIGINT PRIMARY KEY AUTO_INCREMENT, user_id BIGINT NOT NULL,
 session_id VARCHAR(64) NOT NULL, revision BIGINT NULL,
 next_source_number BIGINT NOT NULL DEFAULT 1,
 attachments_json LONGTEXT NOT NULL, tasks_json LONGTEXT NOT NULL,
 UNIQUE KEY uk_agent_workspace_owner_session(user_id,session_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS agent_workspace_upload (
 workspace_id BIGINT NOT NULL, attachment_id VARCHAR(64) NOT NULL,
 file_bytes MEDIUMBLOB NOT NULL,
 PRIMARY KEY(workspace_id,attachment_id),
 FOREIGN KEY(workspace_id) REFERENCES agent_workspace(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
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

-- Manual / unapplied. Quiesce all quota writers for first shared baseline adoption.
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


-- Additional actual entity tables, fresh structures only; no data adoption or grants.
CREATE TABLE IF NOT EXISTS app_versions (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,
 version_name VARCHAR(32) NOT NULL,
 version_code INT NOT NULL,
 download_url VARCHAR(512) NOT NULL,
 update_log TEXT NULL,
 file_size BIGINT NULL,
 force_update BOOLEAN NOT NULL,
 is_active BOOLEAN NOT NULL,
 created_at DATETIME(6) NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS comment_likes (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,
 comment_id BIGINT NOT NULL,
 user_id BIGINT NOT NULL,
 created_at DATETIME(6) NULL,
 UNIQUE KEY (comment_id,user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS companion_skills (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,
 user_id BIGINT NOT NULL,
 name VARCHAR(80) NOT NULL,
 description TEXT NOT NULL,
 latest_revision INT NOT NULL,
 deleted BOOLEAN NOT NULL,
 version BIGINT NULL,
 created_at DATETIME(6) NULL,
 updated_at DATETIME(6) NULL,
 INDEX idx_skills_owner (user_id,deleted)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS companion_skill_bindings (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,
 user_id BIGINT NOT NULL,
 role_id BIGINT NOT NULL,
 skill_id BIGINT NOT NULL,
 revision INT NOT NULL,
 enabled BOOLEAN NOT NULL,
 replace_identity BOOLEAN NOT NULL,
 version BIGINT NULL,
 updated_at DATETIME(6) NULL,
 UNIQUE KEY uq_role_skill (user_id,role_id,skill_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS companion_skill_versions (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,
 user_id BIGINT NOT NULL,
 skill_id BIGINT NOT NULL,
 revision INT NOT NULL,
 hash VARCHAR(64) NOT NULL,
 package_json MEDIUMTEXT NOT NULL,
 name VARCHAR(80) NOT NULL,
 description TEXT NOT NULL,
 type VARCHAR(20) NOT NULL,
 package_version VARCHAR(40) NOT NULL,
 status VARCHAR(20) NOT NULL,
 source_artifact_id VARCHAR(100) NULL,
 created_at DATETIME(6) NULL,
 published_at DATETIME(6) NULL,
 UNIQUE KEY uq_skill_revision (skill_id,revision)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS invite_codes (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,
 code_hash VARCHAR(64) NOT NULL UNIQUE,
 max_uses INT NOT NULL,
 used_count INT NOT NULL,
 expires_at DATETIME(6) NULL,
 revoked BOOLEAN NOT NULL,
 note VARCHAR(200) NULL,
 created_at DATETIME(6) NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS posts (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,
 author_id BIGINT NOT NULL,
 title VARCHAR(200) NOT NULL,
 content TEXT NOT NULL,
 images TEXT NULL,
 upvote_count INT NULL,
 downvote_count INT NULL,
 comment_count INT NULL,
 share_count INT NULL,
 view_count INT NULL,
 is_pinned BOOLEAN NULL,
 is_deleted BOOLEAN NULL,
 created_at DATETIME(6) NULL,
 updated_at DATETIME(6) NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS post_bookmarks (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,
 post_id BIGINT NOT NULL,
 user_id BIGINT NOT NULL,
 created_at DATETIME(6) NULL,
 UNIQUE KEY (post_id,user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS post_comments (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,
 post_id BIGINT NOT NULL,
 author_id BIGINT NOT NULL,
 parent_id BIGINT NULL,
 content TEXT NOT NULL,
 like_count INT NULL,
 is_deleted BOOLEAN NULL,
 created_at DATETIME(6) NULL,
 updated_at DATETIME(6) NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS post_votes (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,
 post_id BIGINT NOT NULL,
 user_id BIGINT NOT NULL,
 vote_type INT NOT NULL,
 created_at DATETIME(6) NULL,
 UNIQUE KEY (post_id,user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS tavern_sessions (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,
 user_id BIGINT NOT NULL,
 role_id BIGINT NOT NULL,
 scene_key VARCHAR(50) NULL,
 status VARCHAR(20) NOT NULL,
 started_at DATETIME(6) NULL,
 closed_at DATETIME(6) NULL,
 closing_line TEXT NULL,
 summary TEXT NULL,
 skill_snapshot MEDIUMTEXT NULL,
 rolling_summary TEXT NULL,
 summary_through_id BIGINT NULL,
 summary_reset_through_id BIGINT NULL,
 version bigint default 0 NOT NULL,
 INDEX idx_tavern_session_user_role (user_id,role_id),
 INDEX idx_tavern_session_status (status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS user_follows (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,
 follower_id BIGINT NOT NULL,
 following_id BIGINT NOT NULL,
 created_at DATETIME(6) NULL,
 UNIQUE KEY (follower_id,following_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS agent_run (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,
 user_id BIGINT NOT NULL,
 session_id VARCHAR(64) NOT NULL,
 run_id VARCHAR(64) NOT NULL,
 status VARCHAR(24) NOT NULL,
 started_at TIMESTAMP(6) NOT NULL,
 finished_at TIMESTAMP(6) NULL,
 updated_at TIMESTAMP(6) NOT NULL,
 memory_processed BOOLEAN NULL,
 memory_suppressed BOOLEAN NULL,
 payload_json LONGTEXT NOT NULL,
 UNIQUE KEY uk_agent_run_id (run_id),
 INDEX idx_agent_run_history (user_id,session_id,started_at,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS agent_scope_binding (
 session_id VARCHAR(255) PRIMARY KEY,
 actor_user_id BIGINT NULL,
 binding_version BIGINT NOT NULL,
 session_generation BIGINT NOT NULL DEFAULT 1,
 tombstone BOOLEAN NOT NULL DEFAULT FALSE,
 selection_json LONGTEXT NOT NULL,
 row_version BIGINT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS agent_scope_grant (
 grant_id VARCHAR(255) PRIMARY KEY,
 session_id VARCHAR(255) NULL,
 run_id VARCHAR(255) NULL,
 actor_user_id BIGINT NULL,
 active BOOLEAN NOT NULL DEFAULT FALSE,
 scope_json LONGTEXT NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS agent_mcp_servers (
 server_id VARCHAR(36) PRIMARY KEY,
 owner_user_id BIGINT NOT NULL,
 config_version BIGINT NOT NULL,
 authorization_version BIGINT NOT NULL,
 row_version BIGINT NOT NULL,
 deleted BOOLEAN NOT NULL,
 config_json LONGTEXT NOT NULL,
 credential_ciphertext LONGTEXT NULL,
 catalog_json LONGTEXT NULL,
 catalog_version VARCHAR(64) NULL,
 status_json LONGTEXT NULL,
 registration_state VARCHAR(16) NOT NULL,
 created_at TIMESTAMP(6) NOT NULL,
 updated_at TIMESTAMP(6) NOT NULL,
 INDEX idx_mcp_owner (owner_user_id,deleted,created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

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

-- Legacy migration files were not recorded before M3. Fresh installations register the
-- equivalent v1/v2 contracts only AFTER the full structure and unchanged pipeline clock are present.
-- This does not assert that either versioned file was run or that the target passed preflight.
-- IF NOT EXISTS on an old database is NOT an upgrade: use the reviewed versioned migrations,
-- never this full-site script to relax sender/FKs or manufacture a v2 stamp.
INSERT IGNORE INTO schema_migrations (version, script_name)
VALUES ('m3-agent-participant-v1', '2026_12_17_m3_agent_participant_v1.sql');
-- In particular, a retained NOT NULL sender must never acquire a v2 stamp from this mirror.
-- These presence guards are NOT a substitute for exact type/index/FK/CHECK/operator verification.
INSERT IGNORE INTO schema_migrations (version, script_name)
SELECT 'm3-agent-participant-v2', '2026_12_18_m3_agent_participant_v2.sql'
WHERE EXISTS (SELECT 1 FROM information_schema.COLUMNS
              WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='messages' AND COLUMN_NAME='sender_id'
                AND DATA_TYPE='bigint' AND IS_NULLABLE='YES' AND LOWER(COLUMN_TYPE) IN ('bigint','bigint(20)'))
  AND EXISTS (SELECT 1 FROM information_schema.TABLES
              WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='message_write_authorizations' AND ENGINE='InnoDB')
  AND (SELECT COUNT(*) FROM information_schema.COLUMNS
       WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='message_write_authorizations')=18
  AND (SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS
       WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='message_write_authorizations'
         AND CONSTRAINT_TYPE='CHECK' AND ENFORCED='YES')=6
  AND (SELECT COUNT(DISTINCT INDEX_NAME) FROM information_schema.STATISTICS
       WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='message_write_authorizations'
         AND INDEX_NAME IN ('PRIMARY','uq_mwa_request','uq_mwa_message','ix_mwa_target','ix_mwa_expiry'))=5;

-- Fresh v3 mirror only; an old/partial database is not upgraded or given inferred bindings.
-- Presence guards do not replace exact read-only preflight and independently approved operator checks.
INSERT IGNORE INTO schema_migrations(version, script_name)
SELECT 'm3-agent-participant-v3', '2026_12_18_m3_agent_participant_v3.sql'
WHERE EXISTS (SELECT 1 FROM schema_migrations WHERE version='m3-agent-participant-v2'
              AND script_name='2026_12_18_m3_agent_participant_v2.sql')
  AND EXISTS (SELECT 1 FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE()
              AND TABLE_NAME='agent_session_actor_bindings' AND TABLE_TYPE='BASE TABLE' AND ENGINE='InnoDB')
  AND (SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE()
       AND TABLE_NAME='agent_session_actor_bindings')=8
  AND (SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS WHERE TABLE_SCHEMA=DATABASE()
       AND TABLE_NAME='agent_session_actor_bindings' AND CONSTRAINT_TYPE='CHECK' AND ENFORCED='YES')=3
  AND (SELECT COUNT(*) FROM information_schema.TABLE_CONSTRAINTS WHERE TABLE_SCHEMA=DATABASE()
       AND TABLE_NAME='agent_session_actor_bindings' AND CONSTRAINT_TYPE='FOREIGN KEY')=5
  AND (SELECT COUNT(DISTINCT INDEX_NAME) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE()
       AND TABLE_NAME='agent_session_actor_bindings'
       AND INDEX_NAME IN ('PRIMARY','ix_asab_owner','ix_asab_actor','ix_asab_provider','ix_asab_target'))=5;

-- ============================================================
-- 完成。建议执行后跑一遍：
--   SHOW TABLES;
--   SHOW COLUMNS FROM agent_session LIKE 'linked_kb_id';
--   SHOW COLUMNS FROM model_credentials LIKE 'is_default';
-- 上面三个都应有结果。
-- ============================================================
