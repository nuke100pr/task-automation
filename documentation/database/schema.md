# Database design

PostgreSQL 16, managed by Flyway (`backend/src/main/resources/db/migration`). The full DDL is in [`V1__init.sql`](../../backend/src/main/resources/db/migration/V1__init.sql); public templates are seeded by `V2__seed_templates.sql`.

## ER diagram

```mermaid
erDiagram
    users ||--o{ workspace_members : "is member"
    workspaces ||--o{ workspace_members : has
    users ||--o{ api_credentials : owns
    workspaces ||--o{ api_credentials : "scoped to"
    workspaces ||--o{ workflows : contains
    workflows ||--o{ workflow_versions : "versioned as"
    workflows ||--o| workflow_triggers : "trigger projection"
    workflows ||--o| schedules : "scheduled by"
    workspaces ||--o{ integration_connections : stores
    workflows ||--o{ workflow_executions : runs
    workflow_versions ||--o{ workflow_executions : "pinned by"
    workflow_executions ||--o{ action_executions : steps
    action_executions ||--o{ action_attempts : "retry history"
    workflows ||--o{ webhook_events : receives
    workspaces ||--o{ data_records : "SAVE_DATA"
    workspaces ||--o{ internal_tasks : "CREATE_TASK"
    workspaces ||--o{ notifications : "NOTIFY"
    workspaces ||--o{ usage_records : "monthly usage"
    workflows ||--o{ workflow_daily_stats : "analytics"
```

Standalone tables: `workflow_templates`, `audit_logs`, `outbox_events`, `processed_events`.

## Tables

| Table | Purpose | Notable constraints / indexes |
|---|---|---|
| `users` | Accounts | unique `lower(email)`; `platform_role` USER/ADMIN |
| `workspaces`, `workspace_members` | Tenancy and roles | PK `(workspace_id, user_id)`; role check OWNER/ADMIN/EDITOR/VIEWER |
| `api_credentials` | Developer keys | unique `key_hash` (SHA-256) |
| `workflows` | Workflow head: name, status, current version | `lock_version` for optimistic locking; partial index on live workflows |
| `workflow_versions` | Immutable JSONB definitions | unique `(workflow_id, version)` |
| `workflow_triggers` | Indexed projection of the current trigger | unique `webhook_token`; encrypted signing secret |
| `schedules` | Persistent schedule state | unique per workflow; partial index on `next_run_at WHERE active` |
| `integration_connections` | Encrypted credentials | unique `(workspace_id, name)` |
| `workflow_executions` | Runs | **unique `(workflow_id, trigger_event_id)`** = trigger idempotency; partial index on active runs |
| `action_executions` | Step state | unique `(execution_id, position)` and `(execution_id, action_key)`; `due_at` for retries, delays and worker leases |
| `action_attempts` | One row per attempt (retry history) | unique `(action_execution_id, attempt)` |
| `webhook_events` | Accepted deliveries | unique `(workflow_id, event_id)` |
| `data_records`, `internal_tasks`, `notifications` | Targets of internal actions | **unique `source_action_execution_id`** = exactly-once internal effects |
| `workflow_templates` | Public templates (no secrets) | unique `slug` |
| `audit_logs` | Security and admin trail | index `(workspace_id, created_at)` |
| `outbox_events` | Transactional outbox | partial index on unpublished |
| `processed_events` | Consumer de-dup | PK `(consumer, event_id)` |
| `usage_records` | Monthly counters | PK `(workspace_id, period)` |
| `workflow_daily_stats` | Analytics projection | PK `(workflow_id, day)` |

## Design notes

- **Where the prompt listed separate `WorkflowActions` / `WorkflowConditions` tables**, actions and conditions live inside the versioned JSONB definition: a version is one immutable document, which makes "an edit never changes a running execution" trivially true and keeps reads to one row. Only data that must be queried (webhook token, schedule) is projected into its own table.
- **Retry jobs** are not a separate table: a retry is an `action_executions` row in `RETRYING` with `due_at`, and every attempt is recorded in `action_attempts`.
- **Idempotency keys** are enforced where they matter, by unique constraints (`trigger_event_id`, `webhook_events.event_id`, `source_action_execution_id`, `processed_events`), plus short-lived delivery ids in Redis at the gateway.
- **State transitions** are conditional updates (`WHERE status IN (…)`), so concurrent writers cannot corrupt state; run-level changes additionally take the run's row lock.
- **Quota** is reserved with a single conditional upsert on `usage_records`, so concurrent triggers cannot overshoot the monthly limit.
- **Growth:** `workflow_executions`, `action_executions`, `action_attempts` and `outbox_events` are the large tables. Next steps when needed: monthly partitioning of executions, a retention job for old runs and published outbox rows.
