# Technology choices

| Concern | Choice | Why | Alternatives considered |
|---|---|---|---|
| Core service | Java 21, Spring Boot 3.3 | Mature transaction management, dependency injection, validation, security and AMQP/Kafka/Redis integrations; records and switch expressions keep domain code compact | Kotlin (same platform, less common in target roles); Go (great for the edge, weaker transaction/ORM ecosystem for rich domain logic) |
| Data access | Spring `JdbcClient` with explicit SQL | The engine depends on precise SQL: conditional state updates, `FOR UPDATE SKIP LOCKED`, `ON CONFLICT`, JSONB. Explicit SQL makes each guarantee visible and reviewable | JPA/Hibernate: convenient CRUD, but hides the statements that carry correctness |
| Database | PostgreSQL 16 | Transactions, row locks, `SKIP LOCKED`, partial indexes, JSONB for versioned definitions, `ON CONFLICT` upserts | MySQL (weaker JSON and `SKIP LOCKED` ergonomics), MongoDB (no multi-row transactions needed here at this level of simplicity) |
| Migrations | Flyway | Versioned, reviewable SQL | Liquibase |
| Gateway | Go 1.22, standard library only | Cheap goroutine-per-request concurrency, small static binary, fast start, no dependency surface on the public edge. The Redis client is ~200 lines of RESP | Spring Cloud Gateway (another JVM to tune at the edge), Nginx + Lua |
| Task queue | RabbitMQ (quorum queue + DLX) | Per-message acknowledgements, competing consumers, dead-lettering — exactly the semantics of a job queue | Kafka (log semantics; per-message retry/ack is awkward), Redis lists (weaker durability) |
| Event stream | Kafka (optional) | Replayable, partitioned log; several independent consumer groups can read the same history | RabbitMQ fan-out (no replay); direct DB reads (couples consumers to the schema) |
| Cache / counters | Redis 7 | Atomic counters with expiry (rate limits), `SET NX PX` (de-dup), TTL keys (JWT deny-list) | In-process only (does not work across replicas) |
| Auth | JWT (HS256) via Spring Security resource server; BCrypt; API keys hashed with SHA-256 | Stateless API nodes; standard validation pipeline; revocation via Redis | Server sessions (sticky state), OAuth provider (later, for SSO) |
| Secrets at rest | AES-256-GCM with versioned ciphertext | Authenticated encryption in the JDK; the `v1:` prefix allows key rotation | KMS envelope encryption (recommended for production hosting; drop-in behind `CredentialCipher`) |
| Mail | Spring Mail / SMTP; Mailpit for development | Works with any provider | Provider SDKs (lock-in) |
| Frontend | Plain HTML/CSS/JS, no build | Backend is the focus; strict CSP (`script-src 'self'`) is easy without a framework | React/Vite (later, with the drag-and-drop editor) |
| Packaging | Docker images, Docker Compose | One command to run the whole platform | Kubernetes manifests (Stage 4) |
| CI | GitHub Actions with real Postgres/Redis/RabbitMQ/SMTP service containers | End-to-end tests exercise the real queue and database on every push | Testcontainers (needs Docker-in-Docker in some environments) |

## Why one Spring Boot jar in several roles

The API, scheduler, engine and workers share the domain model and the database. Making them separate services would require distributed transactions or sagas for what is today one local transaction. Running the same jar with role flags gives the operational benefit (independent scaling of workers) without the cost. A part should become its own service when it gets a different scaling profile, release cadence or team.

## Why RabbitMQ *and* Kafka

They answer different questions:
- RabbitMQ: "who will do this job, exactly one worker at a time, and what if it fails?" — acknowledgements, redelivery, DLQ.
- Kafka: "what happened, in order, for anyone who wants to know, now or later?" — retained log, consumer groups, replay.

Execution never depends on Kafka. Analytics never touches RabbitMQ.
