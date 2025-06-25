# Deployment

## Single host (Docker Compose)

```bash
cp infrastructure/docker/.env.example infrastructure/docker/.env   # fill in every secret
docker compose -f infrastructure/docker/docker-compose.yml up -d --build --scale worker=2
```

Put a TLS-terminating reverse proxy (Caddy, Nginx, a cloud load balancer) in front of port 8000 and set `TRUST_PROXY=true` and `APP_PUBLIC_BASE_URL=https://your-domain`. Expose **only** the gateway. PostgreSQL, Redis, RabbitMQ and the workflow service stay on the private network (remove their `ports:` mappings in production).

## Process roles

| Process | Env | Count |
|---|---|---|
| gateway | `BACKEND_URL`, `INTERNAL_TOKEN`, `REDIS_ADDR` | 2+ behind the load balancer |
| backend (API + scheduler + relay) | `APP_WORKER_ENABLED=false` | 1–2 (safe to run several) |
| worker | `APP_SCHEDULER_ENABLED=false`, `WORKER_CONCURRENCY` | scale with step volume |

## Secrets
- `APP_JWT_SECRET`: ≥ 32 random bytes (`openssl rand -base64 48`).
- `APP_ENCRYPTION_KEY`: exactly 32 bytes, base64 (`openssl rand -base64 32`). Back it up — losing it makes stored credentials unreadable.
- `APP_INTERNAL_TOKEN`: random, identical for gateway and backend.

## Network hardening
- Workers make outbound requests on behalf of users. Besides the in-app SSRF guard, give workers an egress policy that denies private ranges and the cloud metadata address.
- Use managed services with TLS where possible; set `REDIS_PASSWORD` and RabbitMQ credentials.

## Observability
- Health: gateway `/healthz`; backend `/actuator/health/liveness` and `/readiness`.
- Metrics: `/actuator/metrics` (JVM, HTTP, Hikari, RabbitMQ listener).
- Watch: `tap.actions.dlq` depth, `outbox_events` backlog (`GET /admin/stats`), failed runs (`GET /admin/executions/failed`).

## Backups
Nightly PostgreSQL dumps or managed point-in-time recovery. Redis and RabbitMQ hold no state that cannot be rebuilt: the database is the source of truth and the sweeper re-dispatches pending work.

## Public launch checklist
- [ ] All secrets replaced; `.env` not committed
- [ ] Only the gateway reachable from the internet; TLS on
- [ ] `TRUST_PROXY=true` only behind your own proxy
- [ ] Real SMTP provider with SPF/DKIM for `MAIL_FROM`
- [ ] `APP_ADMIN_EMAILS` set; admin account created
- [ ] Monthly execution limits and rate limits reviewed
- [ ] Worker egress firewall in place
- [ ] Database backups verified by a test restore
- [ ] Alerts on DLQ depth, outbox backlog, error rate
- [ ] Email verification / password reset (Stage 4)
- [ ] Terms of use and privacy notice; feedback channel
- [ ] Public demo workflows published as templates
