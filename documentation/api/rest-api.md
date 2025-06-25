# REST API

Base URL through the gateway: `https://<host>/api`. All bodies are JSON.

## Authentication
- `Authorization: Bearer <jwt>` from `/auth/login` or `/auth/register`, or
- `X-API-Key: tap_...` (developer key, limited to one workspace).

Workspace-scoped endpoints act on the workspace in `X-Workspace-Id`; without it, the caller's personal workspace.

## Errors
```json
{ "error": { "code": "validation_failed", "message": "Request validation failed", "details": { "name": "must not be blank" } },
  "timestamp": "2026-12-17T10:00:00Z" }
```
| Status | Codes |
|---|---|
| 400 | `invalid_request`, `validation_failed`, `invalid_workflow`, `invalid_condition` |
| 401 | `unauthenticated`, `invalid_credentials`, `invalid_api_key` |
| 403 | `forbidden` |
| 404 | `not_found` (also for resources in other workspaces) |
| 409 | `conflict`, `concurrent_modification`, `workflow_disabled` |
| 413 / 429 | `payload_too_large` / `quota_exceeded`, `rate_limited` |

## Pagination
List endpoints accept `page` (0-based) and `size` (max 100) and return `{ "items": [...], "page", "size", "total" }`.

## Endpoints

### Auth
| Method | Path | Notes |
|---|---|---|
| POST | `/auth/register` | `{email, password, displayName}` → `{token, expiresAt, user}` (201) |
| POST | `/auth/login` | `{email, password}` → `{token, expiresAt, user}` |
| POST | `/auth/logout` | Revokes the current token (204) |
| GET | `/auth/me` | Profile |
| POST/GET | `/auth/api-keys` | Create (key shown once) / list |
| DELETE | `/auth/api-keys/{id}` | Revoke |

### Workspaces
| Method | Path | Role |
|---|---|---|
| POST | `/workspaces` `{name}` | any user |
| GET | `/workspaces` | own memberships |
| GET | `/workspaces/{id}` | VIEWER (includes members) |
| POST | `/workspaces/{id}/members` `{email, role}` | ADMIN |

### Workflows
| Method | Path | Role | Notes |
|---|---|---|---|
| POST | `/workflows` | EDITOR | `{name, description, definition}` → created DISABLED |
| GET | `/workflows` | VIEWER | paginated, with last run status |
| GET | `/workflows/{id}` | VIEWER | definition, version, `lockVersion`, webhook URL (+ secret for editors), schedule |
| PUT | `/workflows/{id}` | EDITOR | new version; send `lockVersion` for conflict detection |
| DELETE | `/workflows/{id}` | EDITOR | soft delete, history kept |
| POST | `/workflows/{id}/enable` · `/disable` | EDITOR | |
| GET | `/workflows/{id}/versions` | VIEWER | |
| POST | `/workflows/{id}/run` | EDITOR | body = trigger payload; optional `Idempotency-Key` header → 202 `{executionId, status: accepted|duplicate}` |
| POST | `/workflows/{id}/webhook/rotate-secret` | EDITOR | |
| POST | `/workflows/from-template` | EDITOR | `{templateSlug, name?}` |
| GET | `/templates` | public | |

### Webhooks (public, gateway)
`POST /webhooks/{token}` — JSON or form body ≤ 256 KB.
Headers: `X-TAP-Timestamp` + `X-TAP-Signature: sha256=<hex HMAC-SHA256(secret, ts + "." + body)>` (or GitHub `X-Hub-Signature-256`), optional `Idempotency-Key`.
Responses: `202 {status:"accepted", eventId, executionId}`, `200 {status:"duplicate", ...}`, `401` bad signature, `404` unknown, `409` disabled, `413`, `415`, `429` (with `Retry-After`), `503` (safe to retry with the same key).

### Executions
| Method | Path | Notes |
|---|---|---|
| GET | `/executions?workflowId=&status=&page=&size=` | |
| GET | `/executions/{id}` | steps, attempts, outputs, errors (secrets masked) |
| POST | `/executions/{id}/retry` | only FAILED runs (409 otherwise) |
| POST | `/executions/{id}/cancel` | only PENDING/RUNNING/WAITING runs |

### Integrations
| Method | Path | Notes |
|---|---|---|
| POST | `/integrations` | `{name, kind: HTTP_BEARER|HTTP_BASIC|HTTP_HEADER, baseUrl?, secret:{...}}` |
| GET | `/integrations` | secrets always `***` |
| DELETE | `/integrations/{id}` | |

### Inbox
`GET /notifications?unreadOnly=`, `POST /notifications/{id}/read`, `GET /tasks?status=OPEN|DONE`, `POST /tasks/{id}/done`, `GET /records?collection=&page=`.

### Analytics
`GET /analytics/overview?days=30` — totals, success/failure, average duration, most-used, recent runs, active runs, monthly usage.
`GET /analytics/workflows/{id}?days=30` — daily series.

### Admin (platform ADMIN)
`GET /admin/stats`, `GET /admin/users`, `POST /admin/users/{id}/disable`, `PUT /admin/workspaces/{id}/limits`, `POST /admin/workflows/{id}/suspend`, `GET /admin/executions/failed`, `PUT /admin/templates`.

## Example
```bash
TOKEN=$(curl -s localhost:8000/api/auth/login -H 'Content-Type: application/json' \
  -d '{"email":"me@example.com","password":"..."}' | jq -r .token)

curl -s localhost:8000/api/workflows -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -d '{
  "name": "Daily fetch",
  "definition": {
    "trigger": {"type":"SCHEDULE","schedule":{"kind":"CRON","cron":"0 0 9 * * MON-FRI","timeZone":"Asia/Kolkata"}},
    "actions": [
      {"key":"fetch","type":"HTTP_REQUEST","config":{"method":"GET","url":"https://api.example.com/rates","timeoutSeconds":10}},
      {"key":"save","type":"SAVE_DATA","config":{"collection":"rates","data":"{{steps.fetch.output.body}}"}}
    ]
  }}'
```
