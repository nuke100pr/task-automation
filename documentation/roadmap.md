# Implementation roadmap

Each stage leaves a usable product. ✅ done · ⏳ next

## Stage 1 — MVP ✅
1. Schema and migrations (users, workspaces, workflows, versions, executions) ✅
2. Registration, login, JWT, personal workspaces ✅
3. Workflow CRUD with versioned JSON definitions and validation ✅
4. Webhook trigger, email action, execution history ✅
5. Dashboard: auth, workflow list, form editor, runs ✅

## Stage 2 — Core distributed backend ✅
1. Go gateway: routing, webhook verification, rate limiting, de-dup ✅
2. RabbitMQ dispatch and worker processes ✅
3. Explicit state machines with conditional SQL transitions ✅
4. Retries (categorised errors, backoff + jitter), DLQ, manual retry, cancel ✅
5. Idempotency at trigger, queue and effect level ✅
6. Scheduled workflows (once / interval / cron, time zones, misfire policies) ✅
7. Redis: shared rate limits, definition cache, token deny-list ✅
8. Crash recovery sweeper (lost messages, vanished workers, delays, overdue runs) ✅
9. HTTP action with SSRF protection, encrypted integrations, conditions, internal actions ✅
10. Usage limits, audit log, admin API, templates ✅
11. CI with end-to-end tests on real infrastructure ✅

## Stage 3 — Advanced engineering
1. Transactional outbox → Kafka → idempotent analytics consumer ✅
2. Benchmark harness (`benchmarks/`): webhook throughput, end-to-end latency, worker scaling, with environment recorded ⏳
3. Vert.x non-blocking HTTP adapter behind the `HTTP_REQUEST` handler, compared with `java.net.http` under the harness; connects to the SSRF-validated IP ⏳
4. Amazon SQS adapter as an alternative `TaskQueue` deployment mode (visibility timeout, redrive policy) ⏳
5. JVM investigations: JIT warm-up effects, heap and GC settings (G1 vs ZGC), thread-pool sizing, allocation profiling (JFR), NIO vs blocking I/O ⏳
6. JNI interoperability experiment as a separate documented module, outside the execution path ⏳
7. Branching (DAG) workflows ⏳

## Stage 4 — Public release
1. Production deployment (TLS, managed Postgres/RabbitMQ/Redis, egress firewall for workers) ⏳
2. Admin UI, feedback form, public demo workflows ⏳
3. Email verification and password reset ⏳
4. OpenAPI document generated from the controllers ⏳
5. Data retention jobs and execution partitioning ⏳
6. Drag-and-drop editor ⏳

See the [launch checklist](deployment/deployment.md#public-launch-checklist).
