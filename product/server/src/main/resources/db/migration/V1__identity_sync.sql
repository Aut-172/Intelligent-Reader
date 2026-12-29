CREATE SCHEMA identity_sync;

CREATE TABLE identity_sync.account (
    id uuid PRIMARY KEY,
    login_name varchar(120) NOT NULL UNIQUE,
    password_hash varchar(100) NOT NULL,
    sync_epoch bigint NOT NULL DEFAULT 1,
    revision bigint NOT NULL DEFAULT 0
);

CREATE TABLE identity_sync.device_session (
    id uuid PRIMARY KEY,
    account_id uuid NOT NULL REFERENCES identity_sync.account(id),
    device_id uuid NOT NULL,
    access_hash char(64) NOT NULL UNIQUE,
    refresh_hash char(64) NOT NULL UNIQUE,
    previous_refresh_hash char(64),
    access_expires_at timestamptz NOT NULL,
    refresh_expires_at timestamptz NOT NULL,
    revoked boolean NOT NULL DEFAULT false,
    revocation_revision bigint,
    UNIQUE (account_id, device_id)
);

CREATE TABLE identity_sync.sync_state (
    account_id uuid NOT NULL REFERENCES identity_sync.account(id),
    entity_type varchar(32) NOT NULL,
    entity_id uuid NOT NULL,
    revision bigint NOT NULL,
    payload jsonb NOT NULL,
    deleted boolean NOT NULL,
    PRIMARY KEY (account_id, entity_type, entity_id)
);

CREATE TABLE identity_sync.account_change_log (
    account_id uuid NOT NULL REFERENCES identity_sync.account(id),
    revision bigint NOT NULL,
    entity_type varchar(32) NOT NULL,
    entity_id uuid NOT NULL,
    payload jsonb NOT NULL,
    deleted boolean NOT NULL,
    PRIMARY KEY (account_id, revision)
);

CREATE TABLE identity_sync.tombstone (
    account_id uuid NOT NULL,
    entity_type varchar(32) NOT NULL,
    entity_id uuid NOT NULL,
    revision bigint NOT NULL,
    PRIMARY KEY (account_id, entity_type, entity_id),
    FOREIGN KEY (account_id, entity_type, entity_id)
        REFERENCES identity_sync.sync_state(account_id, entity_type, entity_id)
);

CREATE TABLE identity_sync.idempotency_result (
    account_id uuid NOT NULL REFERENCES identity_sync.account(id),
    operation_id uuid NOT NULL,
    fingerprint char(64) NOT NULL,
    result jsonb NOT NULL,
    PRIMARY KEY (account_id, operation_id)
);

CREATE TABLE identity_sync.push_request_result (
    account_id uuid NOT NULL REFERENCES identity_sync.account(id),
    request_key varchar(128) NOT NULL,
    fingerprint char(64) NOT NULL,
    response jsonb NOT NULL,
    PRIMARY KEY (account_id, request_key)
);

CREATE TABLE identity_sync.revocation_request_result (
    account_id uuid NOT NULL REFERENCES identity_sync.account(id),
    request_key varchar(128) NOT NULL,
    target_device_id uuid NOT NULL,
    revision bigint NOT NULL,
    PRIMARY KEY (account_id, request_key)
);
