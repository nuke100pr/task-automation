# Task Automation Platform

A workflow automation platform in the spirit of Zapier, Make and n8n, with a simple form-based editor and a production-minded backend.

**When something happens → check conditions → perform actions.**

- *When a form is submitted, save the enquiry, email an acknowledgement and create a follow-up task.*
- *When a GitHub issue is opened, send a notification.*
- *Every weekday at 09:00 (in my time zone), call an API and store the result.*
- *When an order over 5,000 arrives, notify the owner.*

[![CI](https://github.com/nuke100pr/task-automation/actions/workflows/ci.yml/badge.svg)](https://github.com/nuke100pr/task-automation/actions/workflows/ci.yml)

---

## Highlights

| | |
|---|---|
| **Persistent state machine** | Every run and step lives in PostgreSQL with explicit, database-enforced state transitions. Runs survive restarts and resume where they stopped. |
| **Reliable background execution** | Steps are distributed to competing workers through RabbitMQ. Lost messages, crashed workers and crashes between commit and publish are detected and repaired automatically. |
| **Idempotency end to end** | Duplicate webhooks create one run (gateway de-dup + unique DB key); duplicate queue messages are discarded at claim time; internal effects are exactly-once; external calls carry an `Idempotency-Key`. |
| **Retries done properly** | Retryable vs permanent errors, exponential backoff with jitter, durable retry timing, dead-letter queue, manual retry, cancellation. |
| **Versioned workflows** | Each save creates an immutable version; a run always uses the version it started with. |
| **Secure by default** | Signed webhooks (HMAC with replay window, GitHub signatures), encrypted credentials (AES-256-GCM), SSRF protection on every redirect hop, workspace isolation, rate limits, strict CSP. |
| **Event streaming** | Transactional outbox → Kafka → idempotent analytics consumer (or in-process when Kafka is off). |
| **Go gateway** | Standard-library-only edge service: webhook verification, Redis-backed rate limiting shared across replicas, API routing. |

## Architecture

```mermaid
flowchart LR
    U[Browser] --> GW[Go gateway]
    S[Webhook senders] --> GW
    GW <--> R[(Redis)]
    GW --> API[Spring Boot workflow service<br/>API · engine · scheduler · outbox]
    API <--> PG[(PostgreSQL)]
    API --> MQ{{RabbitMQ}}
    MQ --> W[Workers ×N]
    W <--> PG
    W --> X[Email · HTTP APIs · internal data]
    MQ -.-> DLQ{{Dead-letter queue}}
    API --> K[[Kafka]] --> AN[Analytics consumer] --> PG
```

| Component | Tech | Responsibility |
|---|---|---|
| `api-gateway/go` | Go 1.22, stdlib | Public entry point: `/webhooks/{token}` intake, `/api/*` proxy, rate limits, static dashboard |
| `backend` | Java 21, Spring Boot 3.3 | REST API, workflow engine, scheduler, outbox relay, and (in worker mode) action execution |
| `frontend` | HTML/CSS/JS | Dashboard: workflows, editor, runs, inbox, integrations, settings |
| PostgreSQL | 16 | Source of truth for all state |
| RabbitMQ | 3.13 | Task distribution, acknowledgements, dead letters |
| Redis | 7 | Rate-limit counters, delivery de-dup, token deny-list, definition cache |
| Kafka | 3.7 (optional) | Lifecycle event stream |

Details: [architecture](documentation/architecture/architecture.md) · [technology choices](documentation/architecture/tech-stack.md) · [security](documentation/architecture/security.md) · [database](documentation/database/schema.md) · [REST API](documentation/api/rest-api.md) · [requirements](documentation/requirements/SRS.md) · [roadmap](documentation/roadmap.md) · [deployment](documentation/deployment/deployment.md)

## Quick start

Requirements: Docker with Compose.

```bash
git clone https://github.com/nuke100pr/task-automation.git
cd task-automation
docker compose -f infrastructure/docker/docker-compose.yml up --build
```

| URL | What |
|---|---|
| http://localhost:8000 | Dashboard (sign up, then build a workflow) |
| http://localhost:8025 | Mailpit: every email the platform sends in development |
| http://localhost:15672 | RabbitMQ console (guest / guest) |

Scale workers: `docker compose -f infrastructure/docker/docker-compose.yml up --scale worker=4`
With Kafka: set `APP_KAFKA_ENABLED=true` in `infrastructure/docker/.env` and add `--profile events`.

### Try it in two minutes

1. Sign up at http://localhost:8000.
2. **Workflows → Templates → "Customer enquiry → follow-up task" → Use template**, then **Enable**.
3. Copy the webhook URL and signing secret from the workflow page and send a signed request:

```bash
URL='http://localhost:8000/webhooks/<token>'
SECRET='<signing secret>'
body='{"name":"Asha","email":"asha@example.com","message":"Need a quote","order_amount":7200}'
ts=$(date +%s)
sig=$(printf '%s.%s' "$ts" "$body" | openssl dgst -sha256 -hmac "$SECRET" | sed 's/^.* //')
curl -X POST "$URL" -H 'Content-Type: application/json' \
  -H "X-TAP-Timestamp: $ts" -H "X-TAP-Signature: sha256=$sig" \
  -H 'Idempotency-Key: enquiry-001' -d "$body"
```

4. Open **Runs** to watch each step, the email in Mailpit, the task and the large-order notification in **Inbox**. Send the same request again: it is reported as a duplicate and no second run is created.

## Workflow definition

The editor builds this JSON; it can also be sent directly to the API.

```json
{
  "trigger": { "type": "WEBHOOK", "webhookAuthMode": "HMAC" },
  "condition": { "field": "trigger.email", "op": "IS_NOT_EMPTY" },
  "actions": [
    { "key": "save", "type": "SAVE_DATA", "config": { "collection": "enquiries", "data": "{{trigger}}" } },
    { "key": "ack", "type": "EMAIL",
      "config": { "to": "{{trigger.email}}", "subject": "Thanks, {{trigger.name}}", "body": "We will reply soon." },
      "retry": { "maxAttempts": 4, "initialDelaySeconds": 30, "multiplier": 2, "maxDelaySeconds": 900 } },
    { "key": "big_order", "type": "NOTIFY",
      "condition": { "field": "trigger.order_amount", "op": "GT", "value": 5000 },
      "config": { "title": "Large order from {{trigger.name}}", "level": "WARN" } }
  ],
  "failurePolicy": { "onActionFailure": "STOP" }
}
```

- **Triggers:** `WEBHOOK`, `SCHEDULE` (`ONCE` / `INTERVAL` / 6-field `CRON`, IANA time zone, misfire policy `FIRE_ONCE` or `SKIP`), `MANUAL`.
- **Actions:** `EMAIL`, `HTTP_REQUEST`, `SAVE_DATA`, `CREATE_TASK`, `NOTIFY`, `DELAY`.
- **Conditions:** `EQ NEQ GT GTE LT LTE CONTAINS IS_EMPTY IS_NOT_EMPTY` combined with `AND OR NOT`, evaluated by a restricted evaluator (no user code runs).
- **Placeholders:** `{{trigger.path}}`, `{{steps.<key>.output.path}}`, `{{execution.id}}`.

## Repository layout

```text
.
├── api-gateway/go/          Go gateway (cmd/gateway, internal/{config,resp,ratelimit,webhook,server})
├── backend/                 Spring Boot service
│   └── src/main/java/com/tap/
│       ├── core/            framework-free domain logic: conditions, state machine, templating, backoff, SSRF guard, redaction
│       ├── engine/          workflow engine, execution repository, maintenance sweeper, execution API
│       ├── worker/          RabbitMQ consumer
│       ├── actions/         action handler strategy + registry (email, HTTP, internal actions)
│       ├── queue/           TaskQueue port and RabbitMQ adapter
│       ├── scheduling/      schedule sync, poller, next-run calculation
│       ├── events/          transactional outbox, relay, Kafka publisher/consumer, analytics projection
│       ├── workflow/        workflow CRUD, versioning, templates, definition validation, definition cache
│       ├── webhooks/        internal intake endpoints used by the gateway
│       ├── auth/ workspace/ integrations/ inbox/ analytics/ admin/ usage/ audit/ config/ common/
│   └── src/main/resources/db/migration/   Flyway SQL
├── frontend/                dashboard (index.html, app.js, styles.css)
├── infrastructure/docker/   docker-compose.yml, .env.example
├── documentation/           requirements, architecture, security, database, API, deployment, roadmap, interview notes
└── .github/workflows/ci.yml
```

## Development

```bash
# Infrastructure only
docker compose -f infrastructure/docker/docker-compose.yml up -d postgres redis rabbitmq mailpit

# Workflow service (API + scheduler + worker in one process)
cd backend && mvn spring-boot:run

# Gateway (serves the dashboard from ../../frontend)
cd api-gateway/go && go run ./cmd/gateway
```

Then open http://localhost:8000.

### Tests

```bash
cd backend && mvn test                    # unit tests
cd backend && TAP_IT=true mvn verify      # + end-to-end tests (needs the infrastructure above)
cd api-gateway/go && go test -race ./...  # gateway; set REDIS_ADDR=localhost:6379 for Redis tests
```

The end-to-end suite drives the real stack — REST API → engine → RabbitMQ → worker → PostgreSQL → SMTP — and checks idempotent runs, per-step conditions, delays, email delivery, SSRF blocking with permanent-failure handling and manual retry, webhook de-duplication and workspace isolation. CI runs everything on each push.

## Configuration

Key environment variables (see `application.yml` and `infrastructure/docker/.env.example`):

| Variable | Purpose |
|---|---|
| `APP_JWT_SECRET` | HS256 signing key (≥ 32 bytes) |
| `APP_ENCRYPTION_KEY` | Base64 of 32 random bytes for credential encryption |
| `APP_INTERNAL_TOKEN` | Shared secret between gateway and workflow service |
| `APP_PUBLIC_BASE_URL` | Base of webhook URLs shown to users |
| `APP_ADMIN_EMAILS` | Comma-separated emails that become platform admins at sign-up |
| `APP_WORKER_ENABLED` / `APP_SCHEDULER_ENABLED` | Role of the process |
| `APP_KAFKA_ENABLED` | Publish lifecycle events to Kafka |
| `SMTP_*`, `MAIL_FROM` | Outgoing mail |
| `RATE_*` (gateway) | Rate limits per minute |

## Status

Stage 1 (MVP) and Stage 2 (core distributed backend) are complete, plus the Kafka outbox pipeline from Stage 3. Planned next: Vert.x non-blocking HTTP adapter, Amazon SQS queue adapter, JVM/NIO performance investigations with reproducible benchmarks, admin UI and public deployment. See the [roadmap](documentation/roadmap.md).

No benchmark figures are published yet; they will be added only as measured results with their environment and workload.

## License

MIT
