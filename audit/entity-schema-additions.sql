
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
