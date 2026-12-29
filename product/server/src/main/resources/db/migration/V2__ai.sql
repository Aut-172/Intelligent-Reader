CREATE SCHEMA IF NOT EXISTS ai_request;

CREATE TABLE ai_request.query_result (
    query_id UUID PRIMARY KEY,
    account_id VARCHAR(255) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    client_request_id VARCHAR(128) NOT NULL,
    request_digest BYTEA NOT NULL,
    status VARCHAR(16) NOT NULL CHECK (status IN ('pending', 'running', 'completed', 'failed', 'cancelled')),
    answer_json JSONB,
    error_class VARCHAR(64),
    result_version INTEGER NOT NULL DEFAULT 1,
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (account_id, idempotency_key),
    CHECK (answer_json IS NULL OR status = 'completed'),
    CHECK (octet_length(request_digest) = 32)
);

CREATE INDEX query_result_expiry_idx ON ai_request.query_result (expires_at);
