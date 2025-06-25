# Interview notes

## Resume entry

**Task Automation Platform** — Java 21, Spring Boot, Go, PostgreSQL, RabbitMQ, Kafka, Redis, Docker
- Built a multi-tenant workflow automation platform (webhook, schedule and manual triggers; email, HTTP, data, task, notification and delay actions) with a form-based editor and versioned workflow definitions.
- Designed a crash-safe execution engine: database-enforced state machines, RabbitMQ competing workers, lease-based detection of lost workers, exponential backoff with jitter, dead-letter queues and manual retry.
- Made processing idempotent end to end (unique trigger event keys, conditional claims, exactly-once internal effects, idempotency keys for external APIs) under at-least-once delivery.
- Wrote a dependency-free Go gateway with HMAC webhook verification, replay protection, Redis-backed distributed rate limiting with local fallback, and delivery de-duplication.
- Added a transactional outbox streaming lifecycle events to Kafka for an idempotent analytics consumer; SSRF protection, AES-GCM credential encryption and workspace isolation throughout.
- CI runs end-to-end tests against real PostgreSQL, Redis, RabbitMQ and SMTP on every push.

## Questions and answers

**Why Java/Spring Boot for the core and Go for the gateway?**
The core needs transactions, validation, security and messaging integrations — Spring gives these with little glue. The gateway is a thin, highly concurrent edge with no database; Go gives cheap goroutines, a small static binary and fast start-up with only the standard library.

**How does the engine work?**
A run pins a workflow version and creates one row per step. `advance()` runs under the run's row lock: skip finished steps, evaluate the next step's condition, and either dispatch it to RabbitMQ after commit, park the run for a DELAY, or finish the run. Workers claim, execute outside any transaction, then record the result and call `advance()` again.

**How is state represented and protected?**
Enums define legal transitions; the repository turns them into `UPDATE … WHERE status IN (predecessors)`. A racing or illegal transition updates zero rows. Results must also match the attempt number, so a late worker cannot overwrite a newer attempt.

**RabbitMQ vs Kafka here?**
RabbitMQ carries jobs: one consumer per message, acks, redelivery, DLQ. Kafka carries facts: an ordered, retained log that several consumers can read independently and replay. Execution never depends on Kafka.

**How do retries and DLQs work?**
Errors are categorised. Retryable ones move the step to RETRYING with `due_at` computed by exponential backoff with jitter; a sweeper re-publishes when due. Keeping retry timing in the database makes it durable and avoids per-message TTL head-of-line blocking. Exhausted or permanent failures mark the step FAILED and reject the message into the DLQ.

**How are duplicate webhooks handled?**
The gateway remembers accepted delivery ids in Redis (only after the backend accepted, so failures don't block retries). The database has a unique key on `(workflow_id, trigger_event_id)`, so even concurrent duplicates create one run.

**What does idempotency mean, and where is exactly-once impossible?**
Doing something twice has the same effect as once. Internal writes are exactly-once via unique `source_action_execution_id`. SMTP and arbitrary HTTP are at-least-once: a crash after the remote side acted but before we recorded it causes a repeat. We send an `Idempotency-Key` so cooperating APIs can de-duplicate, and we don't claim more.

**How do runs recover after a crash?**
Everything is in PostgreSQL. The sweeper re-publishes PENDING steps whose message may be lost, turns expired worker leases into TIMEOUT failures, completes due delays and fails overdue runs. Schedules advance with compare-and-set after starting a run with a deterministic event id, so a crash in between is harmless.

**How do transactions keep things consistent?**
Run creation, step rows, quota reservation and outbox events commit together. Queue publishing happens after commit; if it fails, the sweeper covers it. The outbox guarantees an event exists if and only if its state change committed.

**How does Redis help?**
Shared rate-limit counters (atomic `INCR` + `PEXPIRE` in a Lua script), delivery-id de-dup, JWT deny-list, and a cache of immutable workflow versions — immutability means no invalidation. Redis loss degrades performance, not correctness.

**Concurrency in Java and Go here?**
Spring AMQP listener containers run N consumer threads per worker process with bounded prefetch; correctness comes from the database, not from in-memory locks. In Go each request runs in its own goroutine; shared maps are mutex-protected; the Redis pool is a buffered channel; tests run with the race detector.

**How do you scale horizontally?**
Gateways and workers are stateless; add replicas. Several scheduler nodes are safe thanks to `SKIP LOCKED`, compare-and-set and the claim step. PostgreSQL scales vertically, with read replicas and partitioning of executions later.

**How are external integrations secured?**
Credentials are AES-GCM encrypted and decrypted only in the worker. HTTP actions pass an SSRF guard on every redirect hop (private, link-local, metadata, CGNAT, IPv6 ULA, mapped addresses, infrastructure ports blocked), with bounded timeouts and response sizes. The remaining DNS-rebinding gap is documented with mitigations.

**NIO, JIT, GC, Vert.x?**
Not yet measured — they are the Stage 3 investigations. The plan: compare blocking `java.net.http` workers with a Vert.x event-loop adapter for HTTP steps under a reproducible load, and study warm-up and GC settings with JFR. Numbers will only be reported from measurements.

**Trade-offs made**
One modular Spring service instead of microservices (no distributed transactions); linear workflows before DAGs; polling for due work (simple, durable) instead of delayed-message plugins; explicit SQL over JPA for visible guarantees; JSONB definitions instead of normalised action tables (immutability for free).
