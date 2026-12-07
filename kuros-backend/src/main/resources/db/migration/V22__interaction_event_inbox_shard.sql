ALTER TABLE interaction_event_inbox
    ADD COLUMN shard_id INT NOT NULL DEFAULT 0;

CREATE INDEX idx_interaction_event_inbox_shard_due
    ON interaction_event_inbox (shard_id, status, next_attempt_at, id);
