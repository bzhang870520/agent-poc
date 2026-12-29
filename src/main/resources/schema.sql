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

-- M2 immutable diamond graph. Candidate nodes reference a Control Task only when ready.
CREATE TABLE IF NOT EXISTS cp_graph (
    graph_id text PRIMARY KEY,
    root_task_id text NOT NULL UNIQUE REFERENCES cp_task(control_task_id),
    graph_revision bigint NOT NULL CHECK (graph_revision = 1)
);
CREATE TABLE IF NOT EXISTS cp_graph_node (
    graph_id text NOT NULL REFERENCES cp_graph(graph_id),
    node_id text NOT NULL,
    capability_id text NOT NULL,
    control_task_id text UNIQUE REFERENCES cp_task(control_task_id),
    PRIMARY KEY (graph_id,node_id)
);
CREATE TABLE IF NOT EXISTS cp_graph_edge (
    graph_id text NOT NULL,
    source_node_id text NOT NULL,
    target_node_id text NOT NULL,
    input_name text NOT NULL,
    PRIMARY KEY (graph_id,target_node_id,input_name),
    FOREIGN KEY (graph_id,source_node_id) REFERENCES cp_graph_node(graph_id,node_id),
    FOREIGN KEY (graph_id,target_node_id) REFERENCES cp_graph_node(graph_id,node_id),
    CHECK (source_node_id <> target_node_id)
);
CREATE TABLE IF NOT EXISTS cp_graph_input (
    graph_id text NOT NULL,
    node_id text NOT NULL,
    input_name text NOT NULL,
    artifact_id text NOT NULL REFERENCES cp_artifact(artifact_id),
    artifact_version integer NOT NULL,
    PRIMARY KEY (graph_id,node_id,input_name),
    FOREIGN KEY (graph_id,node_id) REFERENCES cp_graph_node(graph_id,node_id)
);
CREATE TABLE IF NOT EXISTS cp_a2a_interaction (
    control_task_id text PRIMARY KEY REFERENCES cp_task(control_task_id),
    tenant_id text NOT NULL,
    remote_agent_id text NOT NULL,
    endpoint text NOT NULL,
    skill_id text NOT NULL,
    capability_version text NOT NULL,
    card_digest text NOT NULL,
    message_id text NOT NULL,
    remote_task_id text,
    remote_context_id text,
    response_kind text NOT NULL CHECK (response_kind IN ('TASK','MESSAGE')),
    CHECK ((response_kind = 'TASK') = (remote_task_id IS NOT NULL)),
    UNIQUE (tenant_id,remote_agent_id,endpoint,remote_task_id)
);

-- M3 prototype additive evolution; these ALTERs are not production migration scripts.
ALTER TABLE cp_task DROP CONSTRAINT IF EXISTS cp_task_status_check;
ALTER TABLE cp_task ADD CONSTRAINT cp_task_status_check
  CHECK (status IN ('ACCEPTED','RUNNING','WAITING_APPROVAL','RECONCILING','FAILED','COMPLETED','CANCELED'));
ALTER TABLE cp_attempt DROP CONSTRAINT IF EXISTS cp_attempt_control_task_id_key;
ALTER TABLE cp_attempt DROP CONSTRAINT IF EXISTS cp_attempt_status_check;
ALTER TABLE cp_attempt ADD CONSTRAINT cp_attempt_status_check CHECK (status IN ('RUNNING','SUCCEEDED','EXPIRED','FAILED','CANCELED'));
CREATE UNIQUE INDEX IF NOT EXISTS cp_attempt_task_epoch ON cp_attempt(control_task_id,lease_epoch);
CREATE UNIQUE INDEX IF NOT EXISTS cp_attempt_one_running ON cp_attempt(control_task_id) WHERE status='RUNNING';

CREATE TABLE IF NOT EXISTS cp_permission_epoch (
    tenant_id text PRIMARY KEY,
    permission_epoch bigint NOT NULL CHECK(permission_epoch > 0)
);
INSERT INTO cp_permission_epoch VALUES ('tenant-01',1) ON CONFLICT DO NOTHING;
CREATE TABLE IF NOT EXISTS cp_delegation (
    delegation_id text PRIMARY KEY,
    tenant_id text NOT NULL REFERENCES cp_permission_epoch(tenant_id),
    issuer_id text NOT NULL,
    delegate_id text NOT NULL,
    parent_id text REFERENCES cp_delegation(delegation_id),
    target_ref text NOT NULL,
    action_type text NOT NULL,
    valid_until timestamptz NOT NULL,
    can_redelegate boolean NOT NULL,
    revoked boolean NOT NULL DEFAULT false,
    CHECK (issuer_id<>delegate_id)
);
CREATE TABLE IF NOT EXISTS cp_governed_action (
    action_id text PRIMARY KEY,
    task_id text NOT NULL UNIQUE REFERENCES cp_task(control_task_id),
    delegation_id text NOT NULL REFERENCES cp_delegation(delegation_id),
    represented_subject text NOT NULL,
    target_ref text NOT NULL,
    expected_version bigint NOT NULL CHECK(expected_version>0),
    payload text NOT NULL,
    payload_hash text NOT NULL,
    status text NOT NULL CHECK(status IN ('WAITING_APPROVAL','AUTHORIZED','DISPATCHED','OUTCOME_UNKNOWN','CONFIRMED','REJECTED')),
    dispatched_attempt_id text REFERENCES cp_attempt(attempt_id)
);
CREATE TABLE IF NOT EXISTS cp_approval (
    approval_id text PRIMARY KEY,
    action_id text NOT NULL UNIQUE REFERENCES cp_governed_action(action_id),
    decision_owner_id text NOT NULL,
    decision text NOT NULL CHECK(decision IN ('PENDING','APPROVED','DENIED')),
    approver_id text,
    payload_hash text NOT NULL,
    policy_version text NOT NULL,
    permission_epoch bigint,
    expires_at timestamptz NOT NULL,
    decided_at timestamptz
);
CREATE TABLE IF NOT EXISTS cp_governance_audit (
    audit_id text PRIMARY KEY,
    tenant_id text NOT NULL,
    actor_id text NOT NULL,
    subject_ref text NOT NULL,
    event_type text NOT NULL,
    permission_epoch bigint NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
-- Synthetic target and its own idempotency ledger. Target transaction commits independently
-- from control-plane acknowledgement. This is a fixture in the SAME PostgreSQL instance.
CREATE TABLE IF NOT EXISTS fixture_target (
    target_ref text PRIMARY KEY,
    version bigint NOT NULL CHECK(version>0),
    contents text NOT NULL
);
INSERT INTO fixture_target VALUES ('fixture-record',1,'initial') ON CONFLICT DO NOTHING;
CREATE TABLE IF NOT EXISTS fixture_target_receipt (
    action_id text PRIMARY KEY REFERENCES cp_governed_action(action_id),
    receipt_id text NOT NULL UNIQUE,
    target_ref text NOT NULL REFERENCES fixture_target(target_ref),
    payload_hash text NOT NULL,
    before_version bigint NOT NULL,
    after_version bigint NOT NULL,
    applied_attempt_id text NOT NULL REFERENCES cp_attempt(attempt_id),
    applied_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

-- M4 immutable planner proposals; planning never creates a dispatch.
CREATE TABLE IF NOT EXISTS cp_planning_catalog (
    action_id text PRIMARY KEY,
    enabled boolean NOT NULL,
    revision bigint NOT NULL CHECK(revision > 0)
);
INSERT INTO cp_planning_catalog VALUES
    ('prepare',true,1),('analyze',true,1),('analyze-local',true,1),('validate',true,1),('combine',true,1)
    ON CONFLICT DO NOTHING;
CREATE TABLE IF NOT EXISTS cp_plan_proposal (
    plan_id text PRIMARY KEY,
    tenant_id text NOT NULL,
    caller_id text NOT NULL,
    input_artifact_ref text NOT NULL,
    goal_id text NOT NULL,
    catalog_digest text NOT NULL,
    evidence_json text NOT NULL,
    snapshot_json text NOT NULL,
    proposal_json text NOT NULL
);
CREATE TABLE IF NOT EXISTS cp_graph_plan (
    graph_id text PRIMARY KEY REFERENCES cp_graph(graph_id),
    plan_id text NOT NULL UNIQUE REFERENCES cp_plan_proposal(plan_id),
    terminal_node_id text NOT NULL,
    submission_key text NOT NULL
);
CREATE TABLE IF NOT EXISTS cp_plan_node (
    graph_id text NOT NULL,
    node_id text NOT NULL,
    action_id text NOT NULL REFERENCES cp_planning_catalog(action_id),
    action_version text NOT NULL,
    catalog_revision bigint NOT NULL CHECK(catalog_revision>0),
    PRIMARY KEY(graph_id,node_id),
    FOREIGN KEY(graph_id,node_id) REFERENCES cp_graph_node(graph_id,node_id)
);

-- M5 provider and observational metrics are proposal provenance, never execution authority.
ALTER TABLE cp_plan_proposal ADD COLUMN IF NOT EXISTS planner_kind text NOT NULL DEFAULT 'BOUNDED_GOAP';
ALTER TABLE cp_plan_proposal ADD COLUMN IF NOT EXISTS planner_metrics_json text;

-- M6 quiescent, versioned replan in the same Root; never delete historical nodes or edges.
ALTER TABLE cp_graph DROP CONSTRAINT IF EXISTS cp_graph_graph_revision_check;
ALTER TABLE cp_graph ADD CONSTRAINT cp_graph_graph_revision_check CHECK(graph_revision>0);
ALTER TABLE cp_graph_node ADD COLUMN IF NOT EXISTS introduced_revision bigint NOT NULL DEFAULT 1;
ALTER TABLE cp_graph_node ADD COLUMN IF NOT EXISTS retired_revision bigint;
CREATE TABLE IF NOT EXISTS cp_graph_revision_history (
    graph_id text NOT NULL REFERENCES cp_graph(graph_id),
    graph_revision bigint NOT NULL CHECK(graph_revision>0),
    plan_id text NOT NULL UNIQUE REFERENCES cp_plan_proposal(plan_id),
    terminal_node_id text NOT NULL,
    patch_key text,
    prior_revision bigint,
    applied_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY(graph_id,graph_revision),
    UNIQUE(graph_id,patch_key),
    CHECK ((graph_revision=1 AND prior_revision IS NULL AND patch_key IS NULL)
        OR (graph_revision>1 AND prior_revision=graph_revision-1 AND patch_key IS NOT NULL))
);
-- Backfill initial immutable plan links if re-opening a previous PoC database.
INSERT INTO cp_graph_revision_history(graph_id,graph_revision,plan_id,terminal_node_id)
 SELECT graph_id,1,plan_id,terminal_node_id FROM cp_graph_plan ON CONFLICT DO NOTHING;
-- A replan proposal has explicit graph scope and expected revision; cannot become a new root.
CREATE TABLE IF NOT EXISTS cp_graph_replan_proposal (
    plan_id text PRIMARY KEY REFERENCES cp_plan_proposal(plan_id),
    graph_id text NOT NULL REFERENCES cp_graph(graph_id),
    expected_graph_revision bigint NOT NULL CHECK(expected_graph_revision>0)
);
ALTER TABLE cp_graph_node DROP CONSTRAINT IF EXISTS cp_graph_node_revision_interval;
ALTER TABLE cp_graph_node ADD CONSTRAINT cp_graph_node_revision_interval
 CHECK (introduced_revision>0 AND (retired_revision IS NULL OR retired_revision>introduced_revision));
ALTER TABLE cp_graph_revision_history DROP CONSTRAINT IF EXISTS cp_graph_history_terminal_fk;
ALTER TABLE cp_graph_revision_history ADD CONSTRAINT cp_graph_history_terminal_fk FOREIGN KEY(graph_id,terminal_node_id)
 REFERENCES cp_graph_node(graph_id,node_id) DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE cp_graph_revision_history DROP CONSTRAINT IF EXISTS cp_graph_history_prior_fk;
ALTER TABLE cp_graph_revision_history ADD CONSTRAINT cp_graph_history_prior_fk FOREIGN KEY(graph_id,prior_revision)
 REFERENCES cp_graph_revision_history(graph_id,graph_revision);
ALTER TABLE cp_graph_replan_proposal DROP CONSTRAINT IF EXISTS cp_replan_revision_fk;
ALTER TABLE cp_graph_replan_proposal ADD CONSTRAINT cp_replan_revision_fk FOREIGN KEY(graph_id,expected_graph_revision)
 REFERENCES cp_graph_revision_history(graph_id,graph_revision);

-- In-flight pre-M7 attempts lack a durable send record: fail closed on upgrade.
ALTER TABLE cp_attempt ADD COLUMN IF NOT EXISTS a2a_journal_enabled boolean NOT NULL DEFAULT false;
ALTER TABLE cp_attempt ALTER COLUMN a2a_journal_enabled SET DEFAULT true;

-- M7: independent durable outbound interaction. UNKNOWN means a send permit was committed,
-- not that the remote peer received the message. No automatic replay of this permit.
CREATE TABLE IF NOT EXISTS cp_a2a_dispatch (
    control_task_id text PRIMARY KEY REFERENCES cp_task(control_task_id),
    tenant_id text NOT NULL,
    peer_id text NOT NULL,
    endpoint text NOT NULL,
    skill_id text NOT NULL,
    capability_version text NOT NULL,
    card_digest text NOT NULL,
    message_id text NOT NULL UNIQUE,
    payload_json text NOT NULL,
    state text NOT NULL CHECK(state IN ('UNKNOWN','KNOWN','COMPLETED','BLOCKED')),
    revision bigint NOT NULL CHECK(revision>0),
    remote_task_id text,
    context_id text,
    remote_state text,
    response_kind text CHECK(response_kind IN ('TASK','MESSAGE')),
    result text,
    CHECK ((state='COMPLETED')=(result IS NOT NULL)),
    CHECK (state<>'KNOWN' OR remote_task_id IS NOT NULL),
    UNIQUE(tenant_id,peer_id,endpoint,remote_task_id)
);
CREATE TABLE IF NOT EXISTS cp_a2a_observation (
    control_task_id text NOT NULL REFERENCES cp_a2a_dispatch(control_task_id),
    revision bigint NOT NULL,
    attempt_id text NOT NULL REFERENCES cp_attempt(attempt_id),
    source text NOT NULL CHECK(source IN ('PERMIT','SEND','GET')),
    digest text NOT NULL,
    observed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY(control_task_id,revision)
);

-- M8 durable inbound Agent Message Gateway. A2A IDs are a protocol projection, not Task or Session IDs.
CREATE TABLE IF NOT EXISTS cp_agent_message (
    tenant_id text NOT NULL,
    caller_id text NOT NULL,
    message_id text NOT NULL,
    intent_digest text NOT NULL,
    message_text text NOT NULL,
    skill_id text NOT NULL CHECK(skill_id IN ('validate-artifact','analyze-and-validate')),
    a2a_task_id text NOT NULL UNIQUE,
    a2a_context_id text NOT NULL UNIQUE,
    control_task_id text NOT NULL UNIQUE REFERENCES cp_task(control_task_id),
    accepted_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY(tenant_id,caller_id,message_id)
);

-- M9: registered Worker identity/connection generations, independent of business principals.
CREATE TABLE IF NOT EXISTS cp_worker_slot (
    tenant_id text NOT NULL,
    worker_id text NOT NULL,
    current_registration_id text,
    PRIMARY KEY(tenant_id,worker_id)
);
CREATE TABLE IF NOT EXISTS cp_worker_registration (
    registration_id text PRIMARY KEY,
    tenant_id text NOT NULL,
    worker_id text NOT NULL,
    generation bigint NOT NULL CHECK(generation>0),
    instance_key text NOT NULL,
    runtime_kind text NOT NULL CHECK(runtime_kind IN ('IN_PROCESS_TOOL','JAVA_SUBPROCESS')),
    runtime_version text NOT NULL,
    heartbeat_seq bigint NOT NULL DEFAULT 0 CHECK(heartbeat_seq>=0),
    expires_at timestamptz NOT NULL,
    UNIQUE(tenant_id,worker_id,generation),
    UNIQUE(tenant_id,worker_id,instance_key),
    FOREIGN KEY(tenant_id,worker_id) REFERENCES cp_worker_slot(tenant_id,worker_id)
);
-- The current head must be a registration of the same authenticated worker slot.
CREATE UNIQUE INDEX IF NOT EXISTS cp_worker_registration_scope ON cp_worker_registration(tenant_id,worker_id,registration_id);
ALTER TABLE cp_worker_slot DROP CONSTRAINT IF EXISTS cp_worker_current_registration_fk;
ALTER TABLE cp_worker_slot ADD CONSTRAINT cp_worker_current_registration_fk FOREIGN KEY(tenant_id,worker_id,current_registration_id)
 REFERENCES cp_worker_registration(tenant_id,worker_id,registration_id);
-- A Workspace is a scoped logical reference, not a per-Session filesystem copy.
CREATE TABLE IF NOT EXISTS cp_workspace (
    workspace_id text PRIMARY KEY,
    tenant_id text NOT NULL,
    owner_principal_id text NOT NULL,
    seed_artifact_ref text NOT NULL,
    access_mode text NOT NULL CHECK(access_mode='READ_ONLY'),
    UNIQUE(tenant_id,owner_principal_id,seed_artifact_ref)
);
CREATE TABLE IF NOT EXISTS cp_runtime_session (
    session_id text PRIMARY KEY,
    control_task_id text NOT NULL UNIQUE REFERENCES cp_task(control_task_id),
    workspace_id text NOT NULL REFERENCES cp_workspace(workspace_id),
    context_format text NOT NULL CHECK(context_format='fixture-input-v1')
);
CREATE TABLE IF NOT EXISTS cp_worker_execution_binding (
    binding_id text PRIMARY KEY,
    attempt_id text NOT NULL UNIQUE REFERENCES cp_attempt(attempt_id),
    registration_id text NOT NULL REFERENCES cp_worker_registration(registration_id),
    session_id text NOT NULL REFERENCES cp_runtime_session(session_id),
    claim_key text NOT NULL,
    previous_attempt_id text UNIQUE REFERENCES cp_attempt(attempt_id),
    runtime_profile text NOT NULL CHECK(runtime_profile='read-only-validation@1'),
    runtime_kind text NOT NULL,
    runtime_version text NOT NULL,
    recovery_mode text NOT NULL CHECK(recovery_mode IN ('FRESH','REBUILD_FROM_IMMUTABLE_INPUT')),
    heartbeat_seq bigint NOT NULL DEFAULT 0 CHECK(heartbeat_seq>=0),
    UNIQUE(registration_id,claim_key)
);
CREATE INDEX IF NOT EXISTS cp_worker_binding_registration ON cp_worker_execution_binding(registration_id);

-- M10: extend supported runtime/profile enumerations, preserve M9 rows. Recovery check includes M12 because schema.sql is rerun on every restart.
ALTER TABLE cp_worker_registration DROP CONSTRAINT IF EXISTS cp_worker_registration_runtime_kind_check;
ALTER TABLE cp_worker_registration ADD CONSTRAINT cp_worker_registration_runtime_kind_check
 CHECK(runtime_kind IN ('IN_PROCESS_TOOL','JAVA_SUBPROCESS','AGENTSCOPE_HARNESS','A2A_OUTBOUND'));
ALTER TABLE cp_worker_execution_binding DROP CONSTRAINT IF EXISTS cp_worker_execution_binding_runtime_profile_check;
ALTER TABLE cp_worker_execution_binding ADD CONSTRAINT cp_worker_execution_binding_runtime_profile_check
 CHECK(runtime_profile IN ('read-only-validation@1','graph-local@1','graph-a2a@1'));
ALTER TABLE cp_worker_execution_binding DROP CONSTRAINT IF EXISTS cp_worker_execution_binding_recovery_mode_check;
ALTER TABLE cp_worker_execution_binding ADD CONSTRAINT cp_worker_execution_binding_recovery_mode_check
 CHECK(recovery_mode IN ('FRESH','REBUILD_FROM_IMMUTABLE_INPUT','REMOTE_OBSERVE_ONLY','RESUME_COMPATIBLE_CHECKPOINT'));

-- M11: DSH is another approved local graph Runtime, not a new business capability.
ALTER TABLE cp_worker_registration DROP CONSTRAINT IF EXISTS cp_worker_registration_runtime_kind_check;
ALTER TABLE cp_worker_registration ADD CONSTRAINT cp_worker_registration_runtime_kind_check
 CHECK(runtime_kind IN ('IN_PROCESS_TOOL','JAVA_SUBPROCESS','AGENTSCOPE_HARNESS','A2A_OUTBOUND','DSH_HARNESS'));

-- M12: one immutable completed-turn native checkpoint per attempt; opaque bytes are fixture-only.
ALTER TABLE cp_workspace ADD COLUMN IF NOT EXISTS revision bigint NOT NULL DEFAULT 1 CHECK(revision>0);
ALTER TABLE cp_worker_execution_binding ADD COLUMN IF NOT EXISTS workspace_revision bigint NOT NULL DEFAULT 1 CHECK(workspace_revision>0);
CREATE TABLE IF NOT EXISTS cp_session_checkpoint (
    checkpoint_id text PRIMARY KEY,
    attempt_id text NOT NULL UNIQUE REFERENCES cp_attempt(attempt_id),
    session_id text NOT NULL REFERENCES cp_runtime_session(session_id),
    control_task_id text NOT NULL REFERENCES cp_task(control_task_id),
    workspace_id text NOT NULL REFERENCES cp_workspace(workspace_id),
    workspace_revision bigint NOT NULL CHECK(workspace_revision>0),
    lease_epoch bigint NOT NULL CHECK(lease_epoch>0),
    runtime_kind text NOT NULL,
    runtime_version text NOT NULL,
    format text NOT NULL,
    input_digest text NOT NULL,
    content_digest text NOT NULL,
    content bytea NOT NULL CHECK(octet_length(content) BETWEEN 1 AND 65536)
);
ALTER TABLE cp_worker_execution_binding ADD COLUMN IF NOT EXISTS resume_checkpoint_id text REFERENCES cp_session_checkpoint(checkpoint_id);

ALTER TABLE cp_worker_execution_binding DROP CONSTRAINT IF EXISTS cp_worker_execution_binding_checkpoint_mode_check;
ALTER TABLE cp_worker_execution_binding ADD CONSTRAINT cp_worker_execution_binding_checkpoint_mode_check
 CHECK((recovery_mode='RESUME_COMPATIBLE_CHECKPOINT') = (resume_checkpoint_id IS NOT NULL));

-- M13: workspace-local immutable file versions and explicitly scoped private staging.
-- cp_artifact remains the Task result, not a workspace file version.
CREATE TABLE IF NOT EXISTS cp_workspace_write_grant (
    grant_id text PRIMARY KEY,
    workspace_id text NOT NULL REFERENCES cp_workspace(workspace_id),
    session_id text NOT NULL REFERENCES cp_runtime_session(session_id),
    control_task_id text NOT NULL REFERENCES cp_task(control_task_id),
    attempt_id text NOT NULL UNIQUE REFERENCES cp_attempt(attempt_id),
    lease_epoch bigint NOT NULL CHECK(lease_epoch>0),
    base_revision bigint NOT NULL CHECK(base_revision>0),
    path text NOT NULL CHECK(path ~ '^outputs/[A-Za-z0-9_-]{1,64}[.]txt$')
);
CREATE TABLE IF NOT EXISTS cp_workspace_stage (
    grant_id text PRIMARY KEY REFERENCES cp_workspace_write_grant(grant_id),
    content_digest text NOT NULL CHECK(content_digest ~ '^[0-9a-f]{64}$'),
    content bytea NOT NULL CHECK(octet_length(content) BETWEEN 1 AND 16384)
);
CREATE TABLE IF NOT EXISTS cp_workspace_artifact (
    artifact_id text PRIMARY KEY,
    workspace_id text NOT NULL REFERENCES cp_workspace(workspace_id),
    path text NOT NULL,
    revision bigint NOT NULL CHECK(revision>0),
    content_digest text NOT NULL CHECK(content_digest ~ '^[0-9a-f]{64}$'),
    content bytea NOT NULL CHECK(octet_length(content) BETWEEN 1 AND 16384),
    source_attempt_id text REFERENCES cp_attempt(attempt_id),
    grant_id text UNIQUE REFERENCES cp_workspace_write_grant(grant_id),
    UNIQUE(workspace_id,path,revision),
    UNIQUE(workspace_id,revision),
    CHECK((revision=1 AND path='inputs/seed.txt' AND grant_id IS NULL AND source_attempt_id IS NULL)
       OR (revision>1 AND path ~ '^outputs/[A-Za-z0-9_-]{1,64}[.]txt$' AND grant_id IS NOT NULL AND source_attempt_id IS NOT NULL))
);
-- Upgrade existing M9-M12 fixture workspaces idempotently.
INSERT INTO cp_workspace_artifact(artifact_id,workspace_id,path,revision,content_digest,content)
SELECT workspace_id||':seed',workspace_id,'inputs/seed.txt',1,
       encode(sha256(convert_to(seed_artifact_ref,'UTF8')),'hex'),convert_to(seed_artifact_ref,'UTF8')
FROM cp_workspace ON CONFLICT(workspace_id,path,revision) DO NOTHING;

-- M14: explicit one-hop, revision- and path-scoped Workspace delegation.
CREATE TABLE IF NOT EXISTS cp_workspace_delegation (
    delegation_id text PRIMARY KEY,
    workspace_id text NOT NULL REFERENCES cp_workspace(workspace_id),
    tenant_id text NOT NULL,
    owner_principal_id text NOT NULL,
    delegate_principal_id text NOT NULL CHECK(delegate_principal_id<>owner_principal_id),
    grant_key text NOT NULL,
    snapshot_revision bigint NOT NULL CHECK(snapshot_revision>0),
    read_path text NOT NULL CHECK(read_path='inputs/seed.txt' OR read_path ~ '^outputs/[A-Za-z0-9_-]{1,64}[.]txt$'),
    write_path text CHECK(write_path ~ '^outputs/[A-Za-z0-9_-]{1,64}[.]txt$'),
    ttl_seconds integer NOT NULL CHECK(ttl_seconds BETWEEN 1 AND 600),
    expires_at timestamptz NOT NULL,
    revoked_at timestamptz,
    UNIQUE(workspace_id,grant_key)
);
CREATE TABLE IF NOT EXISTS cp_workspace_task_delegation (
    control_task_id text PRIMARY KEY REFERENCES cp_task(control_task_id),
    delegation_id text NOT NULL REFERENCES cp_workspace_delegation(delegation_id)
);

-- M15: immutable owner-requested terminal disposition receipt. This is not an external undo receipt.
CREATE TABLE IF NOT EXISTS cp_task_termination (
    control_task_id text PRIMARY KEY REFERENCES cp_task(control_task_id),
    operation_key text NOT NULL,
    expected_revision bigint NOT NULL CHECK(expected_revision>0),
    terminal_revision bigint NOT NULL CHECK(terminal_revision=expected_revision+1),
    terminal_status text NOT NULL CHECK(terminal_status IN ('CANCELED','FAILED')),
    reason text NOT NULL CHECK(reason IN ('REQUESTED','WORKSPACE_AUTHORITY_LOST','LEASE_EXPIRED')),
    fenced_attempts integer NOT NULL CHECK(fenced_attempts>=0),
    canceled_children integer NOT NULL CHECK(canceled_children>=0),
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

-- M16: durable observations, not Task transitions; immutable tombstone for safely discarded stage bytes.
CREATE TABLE IF NOT EXISTS cp_lifecycle_finding (
    control_task_id text PRIMARY KEY REFERENCES cp_task(control_task_id),
    attempt_id text REFERENCES cp_attempt(attempt_id),
    lease_epoch bigint,
    task_revision bigint NOT NULL CHECK(task_revision>0),
    classification text NOT NULL CHECK(classification IN ('WORKSPACE_AUTHORITY_LOST','LOCAL_RECOVERY_CANDIDATE',
      'REMOTE_OBSERVE_CANDIDATE','REMOTE_RECONCILIATION_REQUIRED','GOVERNED_RECONCILIATION_REQUIRED',
      'GOVERNED_RECOVERY_REVIEW','LEGACY_RECOVERY_REVIEW')),
    state text NOT NULL CHECK(state IN ('ACTIVE','RESOLVED')),
    first_observed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    last_checked_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    resolved_at timestamptz
);
-- Existing bytes receive the migration-time timestamp, conservatively restarting their grace period.
ALTER TABLE cp_workspace_stage ADD COLUMN IF NOT EXISTS created_at timestamptz NOT NULL DEFAULT clock_timestamp();
CREATE TABLE IF NOT EXISTS cp_workspace_stage_gc (
    grant_id text PRIMARY KEY REFERENCES cp_workspace_write_grant(grant_id),
    content_digest text NOT NULL,
    byte_length integer NOT NULL CHECK(byte_length>0),
    stage_created_at timestamptz NOT NULL,
    terminal_at timestamptz NOT NULL,
    reclaimed_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

-- M20 domain project graph: separate business state and role assignments, existing Task remains execution truth.
CREATE TABLE IF NOT EXISTS cp_project (
    project_id text PRIMARY KEY,
    tenant_id text NOT NULL,
    manager_id text NOT NULL,
    submission_key text NOT NULL,
    goal text NOT NULL CHECK(goal='REGISTRY_DISABLE_GUARD'),
    graph_revision bigint NOT NULL CHECK(graph_revision BETWEEN 1 AND 3),
    status text NOT NULL CHECK(status IN ('IN_PROGRESS','READY_FOR_REVIEW','BLOCKED','COMPLETED')),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE(tenant_id,manager_id,submission_key)
);
CREATE TABLE IF NOT EXISTS cp_project_assignment (
    project_id text NOT NULL REFERENCES cp_project(project_id),
    role text NOT NULL CHECK(role IN ('PROJECT_MANAGER','PRODUCT','ARCHITECT','DEVELOPER','QA')),
    assignment_id text NOT NULL UNIQUE,
    principal_id text NOT NULL,
    PRIMARY KEY(project_id,role),
    UNIQUE(project_id,principal_id)
);
CREATE TABLE IF NOT EXISTS cp_project_work_item (
    project_id text NOT NULL REFERENCES cp_project(project_id),
    node_id text NOT NULL,
    role text NOT NULL,
    kind text NOT NULL CHECK(kind IN ('REQUIREMENTS','DESIGN','IMPLEMENTATION','TEST')),
    introduced_revision bigint NOT NULL CHECK(introduced_revision BETWEEN 1 AND 3),
    task_id text UNIQUE REFERENCES cp_task(control_task_id),
    draft_variant text,
    deliverable_json text,
    deliverable_digest text CHECK(deliverable_digest ~ '^[0-9a-f]{64}$'),
    published_artifact_id text UNIQUE REFERENCES cp_artifact(artifact_id),
    published_at timestamptz,
    PRIMARY KEY(project_id,node_id),
    FOREIGN KEY(project_id,role) REFERENCES cp_project_assignment(project_id,role),
    CHECK((task_id IS NULL AND draft_variant IS NULL AND deliverable_json IS NULL AND deliverable_digest IS NULL)
       OR (task_id IS NOT NULL AND draft_variant IS NOT NULL AND deliverable_json IS NOT NULL AND deliverable_digest IS NOT NULL)),
    CHECK((published_at IS NULL)=(published_artifact_id IS NULL)),
    CHECK(published_artifact_id IS NULL OR task_id IS NOT NULL)
);
CREATE TABLE IF NOT EXISTS cp_project_edge (
    project_id text NOT NULL,
    source_node_id text NOT NULL,
    target_node_id text NOT NULL,
    PRIMARY KEY(project_id,source_node_id,target_node_id),
    FOREIGN KEY(project_id,source_node_id) REFERENCES cp_project_work_item(project_id,node_id),
    FOREIGN KEY(project_id,target_node_id) REFERENCES cp_project_work_item(project_id,node_id),
    CHECK(source_node_id<>target_node_id)
);
CREATE TABLE IF NOT EXISTS cp_project_revision (
    project_id text NOT NULL REFERENCES cp_project(project_id),
    graph_revision bigint NOT NULL CHECK(graph_revision BETWEEN 1 AND 3),
    reason text NOT NULL CHECK(reason IN ('INITIAL_GOAL','QA_DEFECT')),
    source_node_id text,
    source_digest text,
    planner_kind text NOT NULL,
    proposal_json text NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY(project_id,graph_revision),
    FOREIGN KEY(project_id,source_node_id) REFERENCES cp_project_work_item(project_id,node_id),
    CHECK((graph_revision=1 AND source_node_id IS NULL AND source_digest IS NULL)
       OR (graph_revision>1 AND source_node_id IS NOT NULL AND source_digest IS NOT NULL))
);
CREATE TABLE IF NOT EXISTS cp_project_event (
    project_id text NOT NULL REFERENCES cp_project(project_id),
    event_seq bigint NOT NULL CHECK(event_seq>0),
    actor_id text NOT NULL,
    event_type text NOT NULL CHECK(event_type IN ('PROJECT_CREATED','ROLE_ACCEPTED','DELIVERABLE_PUBLISHED','GRAPH_REVISED','REVIEW_READY','BLOCKED','PROJECT_CLOSED')),
    node_id text,
    graph_revision bigint NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY(project_id,event_seq),
    FOREIGN KEY(project_id,node_id) REFERENCES cp_project_work_item(project_id,node_id)
);
CREATE TABLE IF NOT EXISTS cp_project_closure (
    project_id text PRIMARY KEY REFERENCES cp_project(project_id),
    operation_key text NOT NULL,
    graph_revision bigint NOT NULL,
    test_node_id text NOT NULL,
    test_digest text NOT NULL CHECK(test_digest ~ '^[0-9a-f]{64}$'),
    manager_id text NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY(project_id,test_node_id) REFERENCES cp_project_work_item(project_id,node_id)
);
