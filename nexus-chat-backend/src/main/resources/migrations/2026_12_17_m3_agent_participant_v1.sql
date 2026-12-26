-- Nexus M3 expand migration v1. MySQL 8; manual review/application only.
-- Source of truth: this versioned file under resources/migrations/.
-- Do not alter messages.sender_id or any existing global client-message index.
CREATE TABLE IF NOT EXISTS schema_migrations (
    version VARCHAR(64) NOT NULL,
    script_name VARCHAR(128) NOT NULL,
    applied_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (version)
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
    CONSTRAINT fk_chat_agent_participant_chat FOREIGN KEY (chat_id)
        REFERENCES chats(id) ON DELETE CASCADE,
    CONSTRAINT fk_chat_agent_participant_actor FOREIGN KEY (agent_id)
        REFERENCES agent_actors(id) ON DELETE CASCADE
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
    CONSTRAINT fk_m3_author_message FOREIGN KEY (message_id)
        REFERENCES messages(id) ON DELETE CASCADE,
    CONSTRAINT fk_m3_author_invoker FOREIGN KEY (invoking_user_id)
        REFERENCES users(id) ON DELETE RESTRICT,
    CONSTRAINT fk_m3_author_source_message FOREIGN KEY (source_message_id)
        REFERENCES messages(id) ON DELETE SET NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- A stable catalog entry is not a chat membership or a synthetic User.
INSERT IGNORE INTO agent_actors (id, display_name, avatar_url, active)
VALUES ('nexus-assistant', 'Nexus Assistant', NULL, TRUE);

-- Legacy migration scripts have no applied-version ledger. This row records only
-- this M3 contract and must be inserted last, after every DDL above succeeds.
INSERT IGNORE INTO schema_migrations (version, script_name)
VALUES ('m3-agent-participant-v1', '2026_12_17_m3_agent_participant_v1.sql');
