-- Task Automation Platform — initial schema (PostgreSQL 16)
-- The relational database is the authoritative source of all persistent workflow state.

CREATE EXTENSION IF NOT EXISTS pgcrypto;

-- ---------------------------------------------------------------------------
-- Identity and tenancy
-- ---------------------------------------------------------------------------
CREATE TABLE users (
    id             UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    email          VARCHAR(320) NOT NULL,
    password_hash  VARCHAR(100) NOT NULL,
    display_name   VARCHAR(120) NOT NULL,
    platform_role  VARCHAR(20)  NOT NULL DEFAULT 'USER' CHECK (platform_role IN ('USER', 'ADMIN')),
    enabled        BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at     TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX ux_users_email ON users (lower(email));

CREATE TABLE workspaces (
    id                      UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    name                    VARCHAR(120) NOT NULL,
    personal                BOOLEAN      NOT NULL DEFAULT FALSE,
    owner_id                UUID         NOT NULL REFERENCES users (id),
    monthly_execution_limit INTEGER      NOT NULL DEFAULT 1000 CHECK (monthly_execution_limit >= 0),
    created_at              TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE workspace_members (
    workspace_id UUID        NOT NULL REFERENCES workspaces (id) ON DELETE CASCADE,
    user_id      UUID        NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    role         VARCHAR(20) NOT NULL CHECK (role IN ('OWNER', 'ADMIN', 'EDITOR', 'VIEWER')),
    joined_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (workspace_id, user_id)
);
CREATE INDEX ix_workspace_members_user ON workspace_members (user_id);

-- Developer API keys. Only a SHA-256 hash of the key is stored.
CREATE TABLE api_credentials (
    id           UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id      UUID         NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    workspace_id UUID         NOT NULL REFERENCES workspaces (id) ON DELETE CASCADE,
    name         VARCHAR(120) NOT NULL,
    key_prefix   VARCHAR(12)  NOT NULL,
    key_hash     CHAR(64)     NOT NULL UNIQUE,
    last_used_at TIMESTAMPTZ,
    revoked      BOOLEAN      NOT NULL DEFAULT FALSE,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now()
);

-- ---------------------------------------------------------------------------
-- Workflows and immutable versions
-- ---------------------------------------------------------------------------
CREATE TABLE workflows (
    id                 UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    workspace_id       UUID         NOT NULL REFERENCES workspaces (id) ON DELETE CASCADE,
    name               VARCHAR(160) NOT NULL,
    description        TEXT,
    status             VARCHAR(20)  NOT NULL DEFAULT 'DISABLED'
                       CHECK (status IN ('ENABLED', 'DISABLED', 'SUSPENDED')),
    current_version_id UUID,
    created_by         UUID         NOT NULL REFERENCES users (id),
    lock_version       BIGINT       NOT NULL DEFAULT 0,   -- optimistic locking
    deleted_at         TIMESTAMPTZ,
    created_at         TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at         TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX ix_workflows_workspace ON workflows (workspace_id) WHERE deleted_at IS NULL;

-- Every edit creates a new row. Executions pin a version, so edits never
-- change a run that is already in progress.
CREATE TABLE workflow_versions (
    id          UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    workflow_id UUID        NOT NULL REFERENCES workflows (id) ON DELETE CASCADE,
    version     INTEGER     NOT NULL CHECK (version > 0),
    definition  JSONB       NOT NULL,
    created_by  UUID        NOT NULL REFERENCES users (id),
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (workflow_id, version)
);
ALTER TABLE workflows
    ADD CONSTRAINT fk_workflows_current_version
    FOREIGN KEY (current_version_id) REFERENCES workflow_versions (id) DEFERRABLE INITIALLY DEFERRED;

-- Indexable projection of the trigger in the current version.
CREATE TABLE workflow_triggers (
    workflow_id           UUID PRIMARY KEY REFERENCES workflows (id) ON DELETE CASCADE,
    trigger_type          VARCHAR(20)  NOT NULL CHECK (trigger_type IN ('WEBHOOK', 'SCHEDULE', 'MANUAL')),
    webhook_token         VARCHAR(64)  UNIQUE,
    webhook_auth_mode     VARCHAR(20)  NOT NULL DEFAULT 'HMAC' CHECK (webhook_auth_mode IN ('HMAC', 'TOKEN_ONLY')),
    webhook_secret_enc    TEXT,        -- AES-GCM encrypted signing secret
    updated_at            TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE schedules (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    workflow_id     UUID        NOT NULL UNIQUE REFERENCES workflows (id) ON DELETE CASCADE,
    kind            VARCHAR(20) NOT NULL CHECK (kind IN ('ONCE', 'INTERVAL', 'CRON')),
    cron_expression VARCHAR(120),
    interval_seconds INTEGER    CHECK (interval_seconds IS NULL OR interval_seconds >= 60),
    run_at          TIMESTAMPTZ,
    time_zone       VARCHAR(64) NOT NULL DEFAULT 'UTC',
    misfire_policy  VARCHAR(20) NOT NULL DEFAULT 'FIRE_ONCE' CHECK (misfire_policy IN ('FIRE_ONCE', 'SKIP')),
    next_run_at     TIMESTAMPTZ,
    last_run_at     TIMESTAMPTZ,
    active          BOOLEAN     NOT NULL DEFAULT FALSE,
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX ix_schedules_due ON schedules (next_run_at) WHERE active;

-- ---------------------------------------------------------------------------
-- Integrations (credentials are encrypted at rest)
-- ---------------------------------------------------------------------------
CREATE TABLE integration_connections (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    workspace_id    UUID         NOT NULL REFERENCES workspaces (id) ON DELETE CASCADE,
    name            VARCHAR(120) NOT NULL,
    kind            VARCHAR(30)  NOT NULL CHECK (kind IN ('HTTP_BEARER', 'HTTP_BASIC', 'HTTP_HEADER', 'SMTP')),
    base_url        VARCHAR(2048),
    secret_enc      TEXT         NOT NULL,
    created_by      UUID         NOT NULL REFERENCES users (id),
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    UNIQUE (workspace_id, name)
);

-- ---------------------------------------------------------------------------
-- Executions
-- ---------------------------------------------------------------------------
CREATE TABLE workflow_executions (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    workspace_id        UUID         NOT NULL REFERENCES workspaces (id) ON DELETE CASCADE,
    workflow_id         UUID         NOT NULL REFERENCES workflows (id) ON DELETE CASCADE,
    workflow_version_id UUID         NOT NULL REFERENCES workflow_versions (id),
    trigger_type        VARCHAR(20)  NOT NULL,
    trigger_event_id    VARCHAR(200) NOT NULL,
    trigger_payload     JSONB        NOT NULL DEFAULT '{}'::jsonb,
    status              VARCHAR(20)  NOT NULL
                        CHECK (status IN ('PENDING', 'RUNNING', 'WAITING', 'COMPLETED', 'FAILED', 'CANCELLED')),
    condition_result    BOOLEAN,
    error_message       TEXT,
    lock_version        BIGINT       NOT NULL DEFAULT 0,
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT now(),
    started_at          TIMESTAMPTZ,
    finished_at         TIMESTAMPTZ,
    -- Idempotency: the same trigger event can never create two runs.
    CONSTRAINT ux_execution_trigger_event UNIQUE (workflow_id, trigger_event_id)
);
CREATE INDEX ix_executions_workspace_created ON workflow_executions (workspace_id, created_at DESC);
CREATE INDEX ix_executions_workflow_created ON workflow_executions (workflow_id, created_at DESC);
CREATE INDEX ix_executions_active ON workflow_executions (status) WHERE status IN ('PENDING', 'RUNNING', 'WAITING');

CREATE TABLE action_executions (
    id               UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    execution_id     UUID         NOT NULL REFERENCES workflow_executions (id) ON DELETE CASCADE,
    action_key       VARCHAR(64)  NOT NULL,
    action_type      VARCHAR(30)  NOT NULL,
    position         INTEGER      NOT NULL,
    status           VARCHAR(20)  NOT NULL
                     CHECK (status IN ('PENDING', 'RUNNING', 'COMPLETED', 'FAILED', 'RETRYING', 'SKIPPED')),
    attempt          INTEGER      NOT NULL DEFAULT 0,
    max_attempts     INTEGER      NOT NULL DEFAULT 3,
    due_at           TIMESTAMPTZ,   -- retry time, or end of a DELAY
    dispatched_at    TIMESTAMPTZ,
    started_at       TIMESTAMPTZ,
    finished_at      TIMESTAMPTZ,
    duration_ms      BIGINT,
    output           JSONB,
    error_category   VARCHAR(20)  CHECK (error_category IN ('RETRYABLE', 'PERMANENT', 'TIMEOUT', 'CANCELLED')),
    error_message    TEXT,
    lock_version     BIGINT       NOT NULL DEFAULT 0,
    UNIQUE (execution_id, position),
    UNIQUE (execution_id, action_key)
);
CREATE INDEX ix_action_exec_due ON action_executions (due_at) WHERE status IN ('RETRYING', 'RUNNING');
CREATE INDEX ix_action_exec_pending ON action_executions (dispatched_at) WHERE status = 'PENDING';

-- One row per attempt: the retry history.
CREATE TABLE action_attempts (
    id                  BIGSERIAL PRIMARY KEY,
    action_execution_id UUID        NOT NULL REFERENCES action_executions (id) ON DELETE CASCADE,
    attempt             INTEGER     NOT NULL,
    started_at          TIMESTAMPTZ NOT NULL,
    finished_at         TIMESTAMPTZ NOT NULL,
    outcome             VARCHAR(20) NOT NULL CHECK (outcome IN ('SUCCESS', 'RETRYABLE', 'PERMANENT', 'TIMEOUT')),
    error_message       TEXT,
    worker_id           VARCHAR(100),
    UNIQUE (action_execution_id, attempt)
);

-- Incoming webhook deliveries as received by the gateway.
CREATE TABLE webhook_events (
    id            UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    workflow_id   UUID         NOT NULL REFERENCES workflows (id) ON DELETE CASCADE,
    event_id      VARCHAR(200) NOT NULL,
    execution_id  UUID         REFERENCES workflow_executions (id) ON DELETE SET NULL,
    payload_bytes INTEGER      NOT NULL,
    source_ip     VARCHAR(64),
    received_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    UNIQUE (workflow_id, event_id)
);

-- ---------------------------------------------------------------------------
-- Action targets inside the platform
-- ---------------------------------------------------------------------------
CREATE TABLE data_records (
    id           UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    workspace_id UUID         NOT NULL REFERENCES workspaces (id) ON DELETE CASCADE,
    collection   VARCHAR(80)  NOT NULL,
    data         JSONB        NOT NULL,
    execution_id UUID         REFERENCES workflow_executions (id) ON DELETE SET NULL,
    source_action_execution_id UUID UNIQUE,   -- makes the SAVE_DATA action idempotent
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX ix_data_records_collection ON data_records (workspace_id, collection, created_at DESC);

CREATE TABLE internal_tasks (
    id           UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    workspace_id UUID         NOT NULL REFERENCES workspaces (id) ON DELETE CASCADE,
    title        VARCHAR(300) NOT NULL,
    details      TEXT,
    status       VARCHAR(20)  NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'DONE')),
    due_date     DATE,
    source_action_execution_id UUID UNIQUE,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE notifications (
    id           UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    workspace_id UUID         NOT NULL REFERENCES workspaces (id) ON DELETE CASCADE,
    title        VARCHAR(300) NOT NULL,
    body         TEXT,
    level        VARCHAR(10)  NOT NULL DEFAULT 'INFO' CHECK (level IN ('INFO', 'WARN', 'ERROR')),
    read_at      TIMESTAMPTZ,
    source_action_execution_id UUID UNIQUE,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX ix_notifications_workspace ON notifications (workspace_id, created_at DESC);

-- ---------------------------------------------------------------------------
-- Templates, audit, events, usage
-- ---------------------------------------------------------------------------
CREATE TABLE workflow_templates (
    id          UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    slug        VARCHAR(80)  NOT NULL UNIQUE,
    name        VARCHAR(160) NOT NULL,
    description TEXT         NOT NULL,
    category    VARCHAR(40)  NOT NULL,
    definition  JSONB        NOT NULL,   -- never contains secrets
    published   BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE audit_logs (
    id           BIGSERIAL PRIMARY KEY,
    workspace_id UUID,
    actor_id     UUID,
    action       VARCHAR(80)  NOT NULL,
    target_type  VARCHAR(40)  NOT NULL,
    target_id    VARCHAR(80),
    details      JSONB,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX ix_audit_workspace ON audit_logs (workspace_id, created_at DESC);

-- Transactional outbox: written in the same transaction as the state change,
-- relayed to Kafka afterwards.
CREATE TABLE outbox_events (
    id             UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    aggregate_type VARCHAR(40)  NOT NULL,
    aggregate_id   UUID         NOT NULL,
    event_type     VARCHAR(60)  NOT NULL,
    payload        JSONB        NOT NULL,
    created_at     TIMESTAMPTZ  NOT NULL DEFAULT now(),
    published_at   TIMESTAMPTZ,
    attempts       INTEGER      NOT NULL DEFAULT 0
);
CREATE INDEX ix_outbox_unpublished ON outbox_events (created_at) WHERE published_at IS NULL;

-- Consumer-side de-duplication for at-least-once Kafka delivery.
CREATE TABLE processed_events (
    consumer   VARCHAR(60) NOT NULL,
    event_id   UUID        NOT NULL,
    processed_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (consumer, event_id)
);

CREATE TABLE usage_records (
    workspace_id   UUID    NOT NULL REFERENCES workspaces (id) ON DELETE CASCADE,
    period         CHAR(7) NOT NULL,          -- 'YYYY-MM'
    executions     INTEGER NOT NULL DEFAULT 0,
    actions        INTEGER NOT NULL DEFAULT 0,
    http_calls     INTEGER NOT NULL DEFAULT 0,
    webhook_events INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (workspace_id, period)
);

CREATE TABLE workflow_daily_stats (
    workflow_id   UUID    NOT NULL REFERENCES workflows (id) ON DELETE CASCADE,
    day           DATE    NOT NULL,
    runs          INTEGER NOT NULL DEFAULT 0,
    succeeded     INTEGER NOT NULL DEFAULT 0,
    failed        INTEGER NOT NULL DEFAULT 0,
    total_duration_ms BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (workflow_id, day)
);
