-- PoC only: additive startup schema, no production migration guarantee.
CREATE TABLE IF NOT EXISTS cp_task (
    control_task_id text PRIMARY KEY,
    tenant_id text NOT NULL,
    caller_principal_id text NOT NULL,
    submission_key text NOT NULL,
    intent_hash text NOT NULL,
    capability_id text NOT NULL,
    capability_version text NOT NULL,
    input_artifact_ref text NOT NULL,
    resolution_evidence_id text NOT NULL,
    binding_ref text NOT NULL,
    status text NOT NULL CHECK (status IN ('ACCEPTED','RUNNING','COMPLETED')),
    revision bigint NOT NULL CHECK (revision > 0),
    artifact_id text,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (tenant_id, caller_principal_id, submission_key)
);
CREATE TABLE IF NOT EXISTS cp_dispatch (
    control_task_id text PRIMARY KEY REFERENCES cp_task(control_task_id),
    consumed boolean NOT NULL DEFAULT false,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE TABLE IF NOT EXISTS cp_attempt (
    attempt_id text PRIMARY KEY,
    control_task_id text NOT NULL UNIQUE REFERENCES cp_task(control_task_id),
    worker_id text NOT NULL,
    lease_epoch bigint NOT NULL,
    expires_at timestamptz NOT NULL,
    status text NOT NULL CHECK (status IN ('RUNNING','SUCCEEDED'))
);
CREATE TABLE IF NOT EXISTS cp_task_event (
    control_task_id text NOT NULL REFERENCES cp_task(control_task_id),
    task_revision bigint NOT NULL,
    event_type text NOT NULL,
    accepted_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (control_task_id, task_revision)
);
CREATE TABLE IF NOT EXISTS cp_runtime_event (
    attempt_id text NOT NULL REFERENCES cp_attempt(attempt_id),
    event_id text NOT NULL,
    producer_seq bigint NOT NULL,
    lease_epoch bigint NOT NULL,
    result_hash text NOT NULL,
    applied_revision bigint NOT NULL,
    PRIMARY KEY (attempt_id, event_id),
    UNIQUE (attempt_id, producer_seq)
);
CREATE TABLE IF NOT EXISTS cp_artifact (
    artifact_id text PRIMARY KEY,
    control_task_id text NOT NULL UNIQUE REFERENCES cp_task(control_task_id),
    version integer NOT NULL,
    contents text NOT NULL
);
CREATE TABLE IF NOT EXISTS cp_inbox (
    delivery_id text PRIMARY KEY,
    control_task_id text NOT NULL UNIQUE REFERENCES cp_task(control_task_id),
    artifact_id text NOT NULL REFERENCES cp_artifact(artifact_id),
    acknowledged boolean NOT NULL DEFAULT false
);
