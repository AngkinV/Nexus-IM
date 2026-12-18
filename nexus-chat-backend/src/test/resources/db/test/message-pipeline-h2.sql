-- H2-only fixture for AvatarAndChannelFlowTest. Not a production migration.
-- Hibernate's import_files runs after create-drop has created the JPA messages table.
-- Keep each statement on one line for Hibernate's default SQL import extractor.
-- The production startup gate remains read-only and is exercised without mocks.
CREATE TABLE IF NOT EXISTS message_pipeline_clock (id BIGINT NOT NULL PRIMARY KEY, revision BIGINT NOT NULL);
INSERT INTO message_pipeline_clock (id, revision) SELECT 1, COALESCE((SELECT MAX(revision) FROM messages), 0) WHERE NOT EXISTS (SELECT 1 FROM message_pipeline_clock WHERE id = 1);
CREATE INDEX IF NOT EXISTS ix_messages_revision ON messages (revision, id);
CREATE INDEX IF NOT EXISTS ix_messages_sender_request ON messages (sender_id, client_request_id);
