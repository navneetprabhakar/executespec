-- Source messages remain recoverable after compaction; explicit history clear still removes them.
CREATE TABLE project_chat_conversation (
    project_id VARCHAR(64) PRIMARY KEY REFERENCES project(id) ON DELETE CASCADE,
    generation UUID NOT NULL,
    revision BIGINT NOT NULL DEFAULT 0 CHECK (revision >= 0)
);

ALTER TABLE project_chat_message ADD COLUMN compacted_by VARCHAR(64);
CREATE INDEX idx_project_chat_visible_history
    ON project_chat_message(project_id, created_at, id) WHERE compacted_by IS NULL;

COMMENT ON COLUMN project_chat_message.compacted_by IS
    'Summary message replacing this row in visible history; original content is retained until explicit clear/project deletion.';
