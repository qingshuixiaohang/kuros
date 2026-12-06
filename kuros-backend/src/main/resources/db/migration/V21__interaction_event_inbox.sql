CREATE TABLE interaction_event_inbox (
    id BIGINT NOT NULL AUTO_INCREMENT,
    operation_id VARCHAR(36) NOT NULL,
    post_id VARCHAR(36) NOT NULL,
    user_id VARCHAR(36) NOT NULL,
    operation_type VARCHAR(16) NOT NULL,
    occurred_at BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL,
    attempts INT NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMP(3) NOT NULL,
    received_at TIMESTAMP(3) NOT NULL,
    applied_at TIMESTAMP(3) NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_interaction_event_inbox_operation UNIQUE (operation_id)
);
CREATE INDEX idx_interaction_event_inbox_due ON interaction_event_inbox (status, next_attempt_at, id);
CREATE INDEX idx_interaction_event_inbox_post ON interaction_event_inbox (post_id, status, id);
CREATE INDEX idx_interaction_event_inbox_retention ON interaction_event_inbox (status, applied_at);
