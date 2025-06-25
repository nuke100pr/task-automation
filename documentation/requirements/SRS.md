# Software Requirements Specification

**Product:** Task Automation Platform (working name "Automations")
**Version of this document:** 1.0 — covers Stage 1 (MVP) and Stage 2 (core distributed backend), and states the scope of Stages 3–4.

## 1. Purpose

People repeat the same small chores every day: acknowledge a form submission, copy an order into a sheet, ping someone when an issue is opened, call an API every morning. The platform lets them describe such a chore once as a **workflow** — *when something happens → check conditions → perform actions* — and then runs it reliably on their behalf.

It is deliberately simpler than Zapier, Make or n8n in the user interface, and deliberately serious in the backend: persistent state, at-least-once delivery handled by idempotency, retries with backoff, dead-letter queues, crash recovery, tenant isolation and SSRF protection.

## 2. Users and roles

| Actor | Goals | Platform role / workspace role |
|---|---|---|
| Individual | Personal automations, schedules, notifications | USER; OWNER of a personal workspace |
| Freelancer / small business | Enquiry handling, acknowledgements, follow-up tasks | USER; OWNER/ADMIN/EDITOR in a team workspace |
| Developer | Webhooks, HTTP integrations, API keys, logs | USER with API keys |
| Platform administrator | Users, limits, abuse, failed runs, public templates | ADMIN (platform role) |

Workspace roles, from least to most privileged: **VIEWER** (read) → **EDITOR** (create/edit/run workflows, manage integrations) → **ADMIN** (add members, API keys) → **OWNER**.

## 3. Definitions

- **Workflow** — named automation in a workspace. Has a status (ENABLED, DISABLED, SUSPENDED) and a current version.
- **Workflow version** — immutable JSON definition: trigger, optional condition, ordered actions, failure policy.
- **Trigger** — WEBHOOK, SCHEDULE (ONCE, INTERVAL, CRON) or MANUAL.
- **Action** — one step: EMAIL, HTTP_REQUEST, SAVE_DATA, CREATE_TASK, NOTIFY, DELAY.
- **Execution (run)** — one triggering of a workflow, pinned to the version current at trigger time.
- **Action execution** — the state of one step within a run, with its attempt history.

## 4. Functional requirements

Status legend: ✅ implemented · 🟡 partially · ⏳ planned (later stage).

### FR-1 Accounts and workspaces
| ID | Requirement | Status |
|---|---|---|
| FR-1.1 | Register with email, password (≥ 8 chars) and name; a personal workspace is created | ✅ |
| FR-1.2 | Log in, receive a JWT (12 h); log out revokes the token (Redis deny-list) | ✅ |
| FR-1.3 | Passwords stored with BCrypt (cost 12); unknown-email logins take the same time as wrong passwords | ✅ |
| FR-1.4 | Create team workspaces, add existing users with a role | ✅ |
| FR-1.5 | Developer API keys (`X-API-Key`), stored hashed, restricted to one workspace, revocable | ✅ |
| FR-1.6 | Every workspace-scoped read/write checks membership and role; foreign resources return 404 | ✅ |

### FR-2 Workflow management
| ID | Requirement | Status |
|---|---|---|
| FR-2.1 | Create a workflow with name, description, trigger, optional condition, 1–20 actions, failure policy | ✅ |
| FR-2.2 | Every save creates a new immutable version; runs in progress keep their version | ✅ |
| FR-2.3 | Concurrent edits are detected (optimistic locking → HTTP 409) | ✅ |
| FR-2.4 | Enable, disable, soft-delete; admin can suspend (owner cannot re-enable) | ✅ |
| FR-2.5 | Definitions are validated on save with all problems reported at once | ✅ |
| FR-2.6 | Create from a public template; templates contain no secrets | ✅ |
| FR-2.7 | Drag-and-drop editor | ⏳ |

### FR-3 Triggers
| ID | Requirement | Status |
|---|---|---|
| FR-3.1 | Unique webhook URL per workflow: `POST /webhooks/{token}` | ✅ |
| FR-3.2 | Webhook auth: HMAC-SHA256 over `timestamp.body` with 5-minute window, GitHub `X-Hub-Signature-256`, or secret-URL-only mode | ✅ |
| FR-3.3 | Size limit (256 KB), JSON and form bodies accepted, others rejected (415) | ✅ |
| FR-3.4 | Sender delivery ids (`Idempotency-Key`, `X-GitHub-Delivery`, …) de-duplicate retries | ✅ |
| FR-3.5 | Acknowledge after persisting; never run the workflow inside the HTTP request | ✅ |
| FR-3.6 | Schedules: once at a time, every N seconds (≥ 60), cron (hourly/daily/weekly presets), in an IANA time zone | ✅ |
| FR-3.7 | Schedules survive restarts; missed slots follow FIRE_ONCE or SKIP | ✅ |
| FR-3.8 | Manual "run now" with a JSON payload and optional `Idempotency-Key` | ✅ |

### FR-4 Conditions
| ID | Requirement | Status |
|---|---|---|
| FR-4.1 | Operators EQ, NEQ, GT, GTE, LT, LTE, CONTAINS, IS_EMPTY, IS_NOT_EMPTY, AND, OR, NOT | ✅ |
| FR-4.2 | Conditions are data evaluated by a restricted evaluator — no user code is executed; depth ≤ 8, nodes ≤ 64 | ✅ |
| FR-4.3 | Workflow-level condition (false → run completes, all steps SKIPPED) and per-step conditions | ✅ |

### FR-5 Actions
| ID | Requirement | Status |
|---|---|---|
| FR-5.1 | EMAIL over SMTP; up to 10 recipients; deterministic Message-ID | ✅ |
| FR-5.2 | HTTP_REQUEST with method, URL, headers, JSON/text body, connection auth, timeout ≤ 30 s, response mapping | ✅ |
| FR-5.3 | SAVE_DATA into a named collection (≤ 64 KB per record) | ✅ |
| FR-5.4 | CREATE_TASK with optional due date; NOTIFY with level | ✅ |
| FR-5.5 | DELAY up to 7 days without holding a thread | ✅ |
| FR-5.6 | `{{trigger.x}}` / `{{steps.key.output.y}}` substitution in configuration | ✅ |
| FR-5.7 | GitHub, Google Forms: via webhook trigger (GitHub signatures supported) | 🟡 |
| FR-5.8 | OAuth-based integrations (calendar etc.) | ⏳ |

### FR-6 Execution, retries, failures
| ID | Requirement | Status |
|---|---|---|
| FR-6.1 | Run states PENDING, RUNNING, WAITING, COMPLETED, FAILED, CANCELLED; step states PENDING, RUNNING, COMPLETED, FAILED, RETRYING, SKIPPED; illegal transitions impossible | ✅ |
| FR-6.2 | Steps distributed to workers through RabbitMQ; many workers in parallel | ✅ |
| FR-6.3 | Errors categorised RETRYABLE / TIMEOUT / PERMANENT; only the first two are retried | ✅ |
| FR-6.4 | Per-step retry limit and exponential backoff with jitter | ✅ |
| FR-6.5 | Permanently failed messages go to a dead-letter queue | ✅ |
| FR-6.6 | Failure policy STOP (fail the run) or CONTINUE | ✅ |
| FR-6.7 | Manual retry of failed runs (completed steps are kept), cancellation of active runs | ✅ |
| FR-6.8 | Unfinished runs resume after crashes; lost messages and vanished workers are detected | ✅ |

### FR-7 History, analytics, administration
| ID | Requirement | Status |
|---|---|---|
| FR-7.1 | Run list with filters; run detail with every step, attempt history, durations, errors, output | ✅ |
| FR-7.2 | Secrets masked in stored outputs, trigger payloads and audit records | ✅ |
| FR-7.3 | Dashboard: runs, successes, failures, average duration, recent and most-used workflows, monthly usage | ✅ |
| FR-7.4 | Admin: platform stats, users (disable), workspace limits, suspend workflows, failed runs, template management | ✅ (API) / ⏳ (admin UI) |
| FR-7.5 | Audit log of security-relevant changes | ✅ |
| FR-7.6 | Feedback collection, public demo workflows | ⏳ |

## 5. Non-functional requirements

| Area | Requirement | How it is met |
|---|---|---|
| Reliability | No lost runs or steps after a crash of any single process | PostgreSQL is the source of truth; queue messages carry ids only; sweeper re-dispatches stalled work |
| Idempotency | Duplicate triggers create one run; duplicate messages execute a step once internally | Unique `(workflow_id, trigger_event_id)`; conditional claim update; unique `source_action_execution_id` for internal effects; `Idempotency-Key` sent to external APIs |
| Honesty | No exactly-once claims for external effects | Documented: SMTP and arbitrary HTTP are at-least-once |
| Scalability | Stateless gateway and workers scale horizontally | Redis-shared rate limits; competing consumers; `SKIP LOCKED` / conditional updates for pollers |
| Security | Isolation, encrypted secrets, SSRF protection, signed webhooks, rate limits | See [security.md](../architecture/security.md) |
| Limits | Payload 256 KB; 20 actions; HTTP timeout ≤ 30 s, response ≤ 256 KB, ≤ 3 redirects; monthly executions per workspace; concurrent actions per workspace; max run duration 8 days | Config in `application.yml` and gateway env |
| Operability | Health probes, structured logs, metrics | Actuator health/metrics; JSON logs in the gateway |
| Maintainability | New action = one class | `ActionHandler` strategy + registry |

## 6. Out of scope for this version

Arbitrary user code, loops and branching graphs (definitions are linear; the model leaves room for a DAG), file attachments, multi-region deployment, billing.
