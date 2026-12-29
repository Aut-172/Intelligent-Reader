CREATE SCHEMA task_audit;

CREATE TABLE task_audit.task (
    id uuid PRIMARY KEY,
    kind text NOT NULL CHECK (kind IN ('PURGE_AUDIT')),
    dedupe_key text NOT NULL UNIQUE,
    purge_before timestamptz NOT NULL,
    status text NOT NULL DEFAULT 'QUEUED' CHECK (status IN ('QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED')),
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts BETWEEN 0 AND 3),
    run_after timestamptz NOT NULL DEFAULT clock_timestamp(),
    lease_token uuid,
    lease_until timestamptz,
    failure_code text,
    CHECK ((status = 'RUNNING' AND lease_token IS NOT NULL AND lease_until IS NOT NULL)
        OR (status <> 'RUNNING' AND lease_token IS NULL AND lease_until IS NULL))
);

CREATE INDEX task_runnable ON task_audit.task (run_after, id) WHERE status IN ('QUEUED', 'RUNNING');

CREATE TABLE task_audit.audit_event (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    action text NOT NULL CHECK (action IN ('TASK_SUCCEEDED', 'TASK_FAILED')),
    resource_id uuid NOT NULL,
    occurred_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

CREATE INDEX audit_expiration ON task_audit.audit_event (occurred_at);
