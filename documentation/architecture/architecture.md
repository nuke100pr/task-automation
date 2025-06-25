# Architecture

## 1. High-level view

```mermaid
flowchart LR
    U[User / browser] -->|HTTPS| GW
    EXT[External senders<br/>forms, GitHub, apps] -->|POST /webhooks/token| GW
    subgraph Edge
      GW[Go API gateway<br/>routing · rate limits · webhook auth · dedupe]
    end
    GW -->|/api/* proxy| API
    GW -->|/internal/webhooks| API
    GW <-->|rate counters · delivery ids| R[(Redis)]
    subgraph "Workflow service (Spring Boot, one jar)"
      API[REST API] --> ENG[Workflow engine<br/>state machine]
      SCH[Scheduler + sweeper] --> ENG
      ENG --> OUT[Outbox writer]
      RELAY[Outbox relay]
    end
    ENG <-->|state| PG[(PostgreSQL<br/>source of truth)]
    ENG -->|ActionTask ids| MQ{{RabbitMQ<br/>tap.actions.q}}
    MQ --> W1[Worker] & W2[Worker] & W3[Worker]
    W1 & W2 & W3 -->|claim / record| PG
    W1 & W2 & W3 --> X[SMTP · external APIs · internal tables]
    MQ -.->|rejected| DLQ{{tap.actions.dlq}}
    RELAY -->|events| K[[Kafka<br/>tap.workflow-events]]
    K --> AN[Analytics consumer] --> PG
    ENG <-->|definition cache| R
```

**Deployable units**

| Unit | Language | Why separate |
|---|---|---|
| Gateway | Go | Public edge with different scaling and failure profile: many small concurrent requests, no database. |
| Workflow service (API + scheduler) | Java / Spring Boot | Business logic, transactions, scheduling. |
| Workers | Same Java jar with `APP_WORKER_ENABLED=true`, `APP_SCHEDULER_ENABLED=false` | Scale with action volume; slow external calls must not starve the API. |

Splitting the engine, scheduler and action registry into separate services would add network hops and distributed transactions without a present need, so they stay one modular codebase (packages `engine`, `scheduling`, `actions`, `workflow`, …). The same jar runs in different roles.

## 2. Responsibilities of each technology

| Technology | Used for | Not used for |
|---|---|---|
| PostgreSQL | All persistent state: definitions, runs, steps, attempts, schedules, outbox, usage, audit | Queuing hot work (only polling of due work) |
| RabbitMQ | Distributing "run step X" tasks to competing workers; acknowledgements; dead-lettering | Storing state; timing retries (the DB does that) |
| Kafka | Lifecycle event stream (`workflow.triggered/started/completed/failed/cancelled`, `action.completed/failed`, `workflow.created/updated/enabled/disabled`) for decoupled consumers (analytics today) | Driving execution |
| Redis | Shared rate-limit counters, gateway delivery-id de-dup, JWT deny-list, definition cache | Anything that must survive Redis loss |
| Go | Webhook intake, API routing, rate limiting | Business rules |

Kafka is optional at runtime (`APP_KAFKA_ENABLED`). Without it, the outbox relay applies events to the analytics projection in process — same code path (`AnalyticsProjector`), same idempotency.

## 3. The workflow engine

### 3.1 Data model of a run
A run (`workflow_executions`) pins `workflow_version_id`. When it is created, one `action_executions` row per step is inserted as PENDING. Everything the engine needs to continue is in these rows, which is why a restart loses nothing.

### 3.2 State machines

```mermaid
stateDiagram-v2
    [*] --> PENDING
    PENDING --> RUNNING
    PENDING --> CANCELLED
    PENDING --> FAILED
    RUNNING --> WAITING: DELAY step
    WAITING --> RUNNING: delay elapsed
    RUNNING --> COMPLETED
    RUNNING --> FAILED
    RUNNING --> CANCELLED
    WAITING --> CANCELLED
    WAITING --> FAILED
    FAILED --> RUNNING: manual retry
    COMPLETED --> [*]
    CANCELLED --> [*]
```

```mermaid
stateDiagram-v2
    [*] --> PENDING
    PENDING --> RUNNING: claimed by worker
    PENDING --> SKIPPED: condition false / run stopped
    RUNNING --> COMPLETED
    RUNNING --> RETRYING: retryable error, attempts left
    RETRYING --> RUNNING: backoff elapsed, re-claimed
    RUNNING --> FAILED: permanent or attempts exhausted
    RETRYING --> FAILED
    FAILED --> PENDING: manual retry
```

The allowed transitions live in `ExecutionStatus` / `ActionStatus`. The repository turns them into conditional SQL — `UPDATE … WHERE id = ? AND status IN (<legal predecessors>)` — so the database itself refuses an illegal or racing transition (0 rows updated). Every change of a run happens while holding the run's row lock (`SELECT … FOR UPDATE`), so two workers finishing at the same moment cannot both dispatch the next step.

### 3.3 Advancing a run (linear MVP)
`WorkflowEngine.advance` walks the steps in order:
- COMPLETED / SKIPPED → next;
- FAILED → STOP policy fails the run (remaining steps SKIPPED), CONTINUE moves on;
- RUNNING / RETRYING → wait (one step at a time);
- PENDING → evaluate the step condition against `{trigger, steps}`; false → SKIPPED; DELAY → park the run in WAITING with `due_at`; otherwise dispatch to RabbitMQ **after the transaction commits**.

When no step remains, the run completes. The design leaves room for branching: a definition could carry dependencies per step, and `advance` would dispatch every PENDING step whose dependencies are done.

### 3.4 Delivery guarantees

| Hazard | What happens |
|---|---|
| Process dies after commit, before publishing to RabbitMQ | Step is PENDING with `dispatched_at` set; sweeper re-publishes after `redispatch-after` (2 min). |
| RabbitMQ unavailable when publishing | Logged; same recovery as above. |
| Message delivered twice / redelivered after worker crash | Worker's claim is `UPDATE … SET status='RUNNING' WHERE status IN ('PENDING','RETRYING')`; the second claim updates 0 rows and the message is acknowledged without work. |
| Worker dies mid-step | Claim set a lease (`due_at = now + 5 min`). Sweeper turns an expired lease into a TIMEOUT failure, which is retried if attempts remain. |
| Worker finishes after its lease expired | Result update requires `status='RUNNING' AND attempt = n`; a stale result is ignored. |
| Same webhook delivered twice | Gateway short-circuits known delivery ids; the database unique key `(workflow_id, trigger_event_id)` guarantees one run regardless. |

**Internal effects** (SAVE_DATA, CREATE_TASK, NOTIFY) write with a unique `source_action_execution_id`, so they happen exactly once. **External effects** (SMTP, arbitrary HTTP) are *at-least-once*: if a worker crashes after the remote side acted but before the result was recorded, the step runs again. The platform sends `Idempotency-Key: <action execution id>` on HTTP calls and a stable `Message-ID` on emails so receivers that support de-duplication can use it. It does not claim exactly-once for them.

### 3.5 Retries and dead letters
- Retryable: network errors, timeouts, HTTP 408/425/429/5xx, SMTP server errors. Permanent: other 4xx, invalid configuration, blocked destinations, bad addresses.
- Delay before attempt *n+1*: `min(maxDelay, initial × multiplier^(n−1)) × (1 ± 20 %)`.
- Retry timing lives in the database (`due_at`), not in RabbitMQ TTL queues: it survives restarts and avoids the head-of-line blocking of per-message TTLs. The sweeper re-publishes due retries.
- A step that fails permanently is recorded FAILED **and** its message is rejected without requeue → `tap.actions.dlx` → `tap.actions.dlq` for inspection. Unexpected listener exceptions also dead-letter (never loop), and since the database still shows the step as pending, the sweeper retries it.

## 4. Sequence diagrams

### 4.1 Webhook → run (workflow A)

```mermaid
sequenceDiagram
    autonumber
    participant S as Sender
    participant G as Go gateway
    participant R as Redis
    participant B as Workflow service
    participant DB as PostgreSQL
    participant Q as RabbitMQ
    participant W as Worker
    S->>G: POST /webhooks/{token} (+ signature, Idempotency-Key)
    G->>R: rate-limit counters (EVAL INCR)
    G->>G: size limit, read raw body
    G->>B: GET /internal/webhooks/{token} (cached 30 s)
    G->>G: verify HMAC(ts.body), timestamp window
    G->>R: GET wh:seen:{token}:{key}
    alt already accepted
      G-->>S: 200 duplicate + executionId
    else new
      G->>B: POST /internal/webhooks/{token}/events (X-Event-Id)
      B->>DB: BEGIN; insert run (unique event id); reserve quota; insert steps; outbox; COMMIT
      B-->>Q: publish ActionTask (after commit)
      B-->>G: 202 executionId
      G->>R: SET wh:seen:… NX PX 24h
      G-->>S: 202 accepted
    end
    Q->>W: ActionTask
    W->>DB: claim (PENDING→RUNNING, lease)
    W->>W: execute EMAIL / HTTP / …
    W->>DB: record result; advance run; outbox
    W-->>Q: next ActionTask (after commit)
```

### 4.2 Retry with backoff (workflow D)

```mermaid
sequenceDiagram
    participant Q as RabbitMQ
    participant W as Worker
    participant DB as PostgreSQL
    participant M as Sweeper
    participant X as External API
    Q->>W: ActionTask
    W->>DB: claim attempt 1
    W->>X: request
    X-->>W: 503
    W->>DB: RUNNING→RETRYING, due_at = now + 10s·jitter, attempt row
    Note over W,Q: message acked — retry timing lives in the DB
    M->>DB: due retries? (every 2 s)
    M-->>Q: re-publish ActionTask
    Q->>W: ActionTask
    W->>DB: claim attempt 2
    W->>X: request
    X-->>W: 200
    W->>DB: COMPLETED; advance run
```
If attempts run out, the step becomes FAILED, the run follows its failure policy, and the message is dead-lettered.

### 4.3 Scheduled run (workflow B)

```mermaid
sequenceDiagram
    participant P as SchedulePoller (every 5 s)
    participant DB as PostgreSQL
    participant E as Engine
    P->>DB: schedules due (next_run_at <= now, workflow ENABLED)
    alt late beyond grace and policy SKIP
      P->>P: skip slot
    else
      P->>E: start(workflow, SCHEDULE, eventId = schedule:<slot epoch>)
      E->>DB: run + steps (unique event id ⇒ idempotent)
    end
    P->>DB: UPDATE schedules SET next_run_at = next(slot, now) WHERE id = ? AND next_run_at = slot
```
Cron is evaluated in the schedule's IANA zone (09:00 stays 09:00 across daylight saving). If the process dies between starting the run and advancing the schedule, the next pass starts the same slot again and the unique event id turns that into a no-op.

### 4.4 Event streaming (workflow F)

```mermaid
sequenceDiagram
    participant E as Engine tx
    participant DB as PostgreSQL
    participant RL as Outbox relay
    participant K as Kafka
    participant C as Analytics consumer
    E->>DB: state change + INSERT outbox_events (same tx)
    RL->>DB: SELECT … WHERE published_at IS NULL FOR UPDATE SKIP LOCKED
    RL->>K: send(key = aggregate id) and wait for ack
    RL->>DB: published_at = now()
    K->>C: event
    C->>DB: INSERT processed_events (dedupe) + upsert workflow_daily_stats (one tx)
```

## 5. Concurrency

- **Workers:** each process runs `WORKER_CONCURRENCY` listener threads (prefetch 5); processes are competing consumers on one quorum queue. Scale with `docker compose up --scale worker=N`.
- **Pollers** (scheduler, sweeper, outbox relay) may run on several nodes: schedule advancement is a compare-and-set on `next_run_at`, the relay uses `SKIP LOCKED`, and the sweeper re-checks state under the run lock. The worst outcome of overlap is a duplicate queue message, which the claim step discards.
- **Gateway:** Go's `net/http` serves each request on its own goroutine; shared state (config cache, local limiter) is mutex-protected; the Redis client is a channel-based connection pool. Tests run with `-race`.
- **Per-workspace fairness:** at most `max-concurrent-actions-per-workspace` steps run at once for one workspace; further steps are deferred and picked up by the sweeper (a soft cap: messages already in flight are not counted).

## 6. Horizontal scaling

| Component | How it scales | Shared state |
|---|---|---|
| Gateway | Any number of replicas behind a load balancer | Redis (limits, delivery ids) |
| API/scheduler nodes | Several replicas are safe (see §5) | PostgreSQL |
| Workers | Add processes / threads | PostgreSQL, RabbitMQ |
| PostgreSQL | Vertical first; read replicas for history and analytics; partition `workflow_executions` by month when large | — |
| RabbitMQ | Quorum queue on a 3-node cluster | — |
| Kafka | Partitions keyed by aggregate id | — |

## 7. Planned components (Stage 3)

- **Vert.x integration adapter** — a non-blocking HTTP executor for HTTP_REQUEST steps. Today each HTTP step occupies a worker thread for the duration of the call; Vert.x would let one event loop hold thousands of in-flight calls. It would also close the DNS-rebinding gap by connecting to the address the SSRF guard validated. To be justified by a benchmark against the current `java.net.http` implementation.
- **Amazon SQS adapter** — a second implementation of the `TaskQueue` port plus an SQS listener, selected by configuration *instead of* RabbitMQ (visibility timeout ≈ lease, redrive policy ≈ DLQ).
- **JVM investigations** — NIO vs blocking I/O, JIT warm-up, heap/GC settings, thread-pool sizing, with reproducible harnesses under `benchmarks/`.
- **JNI** — only as a separate, documented interoperability experiment, never in the execution path.

See [roadmap](../roadmap.md).
