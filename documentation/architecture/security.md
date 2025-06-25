# Security model

## Identity and access
- **Passwords:** BCrypt, cost 12. Login for an unknown email runs a dummy BCrypt check so response time does not reveal which emails exist. Gateway limits `/api/auth/login` and `/api/auth/register` to 10 requests per minute per IP.
- **Sessions:** HS256 JWT (issuer `tap`, 12 h, unique `jti`). Logout stores the `jti` in Redis until the token would have expired. If Redis is down, revocation checks are skipped (availability over strictness; documented trade-off).
- **API keys:** `tap_` + 256 random bits, shown once, stored as SHA-256. Each key is pinned to one workspace; a request with a key cannot reach another workspace even if the user is a member there.
- **Workspace isolation:** every workspace-scoped operation calls `WorkspaceService.resolve(user, workspace, minimumRole)`. Resources outside the caller's workspaces return **404**, not 403, so their existence is not revealed. Execution, workflow and integration lookups always derive the workspace from the resource itself, never from a client-supplied id alone.
- **Admin:** `/admin/**` requires the `ADMIN` platform role, granted only to emails listed in `APP_ADMIN_EMAILS` at registration.

## Webhooks
- Unguessable token in the URL (192 random bits).
- Default mode **HMAC**: `X-TAP-Signature: sha256=hex(HMAC_SHA256(secret, timestamp + "." + rawBody))` with `X-TAP-Timestamp` within ±5 minutes (replay protection). GitHub's `X-Hub-Signature-256` is accepted with the same secret. Comparisons are constant-time.
- **TOKEN_ONLY** mode exists for senders that cannot sign (e.g. some form tools); the UI warns that the URL is then the only credential.
- Signature is checked *before* revealing whether the workflow is enabled.
- Body ≤ 256 KB (gateway and service both enforce), JSON or form only, rate limited per token and per IP.
- The signing secret is stored encrypted, kept by the gateway only in process memory (30 s cache), never in Redis or logs. Webhook paths are logged as `/webhooks/{token}`.
- Secrets can be rotated (`POST /workflows/{id}/webhook/rotate-secret`).

## Internal endpoints
`/internal/**` on the workflow service requires `X-Internal-Token` (constant-time comparison). The gateway never proxies `/api/internal/**` or actuator endpoints other than health, and strips any client-supplied `X-Internal-Token`. In production the workflow service must not be exposed publicly at all — only the gateway is.

## Integration credentials
- Stored AES-256-GCM encrypted (`v1:` + base64(IV ‖ ciphertext ‖ tag)), random 96-bit IV per value, key from `APP_ENCRYPTION_KEY`.
- Never returned by the API after creation (`"secret": "***"`).
- Decrypted only inside the worker at the moment of the HTTP call; workflow definitions reference connections by name, so templates and exported definitions contain no secrets.

## Server-side request forgery (HTTP actions)
`SsrfGuard` validates every destination, **including every redirect hop** (redirects are followed manually, at most 3):
- schemes http/https only, no `user:password@` in URLs;
- host names `localhost`, `*.localhost`, `*.internal`, `*.local`, `metadata.google.internal` refused;
- all resolved addresses must be public: loopback, RFC 1918, link-local (incl. `169.254.169.254`), CGNAT `100.64/10`, `0/8`, multicast/reserved, IPv6 ULA `fc00::/7`, link-local `fe80::/10` and IPv4-mapped forms are refused;
- infrastructure ports (Postgres, Redis, RabbitMQ, Kafka, Docker, SSH, SMTP) refused;
- connect timeout 5 s, request timeout ≤ 30 s, response body read up to 256 KB; header injection (CR/LF) and hop-by-hop headers dropped.

**Known gap:** the JDK HTTP client resolves the host again after validation, so a DNS-rebinding attacker with a very short TTL could answer differently on the second lookup. Mitigations: run workers in a network segment with egress rules that block private ranges (recommended in [deployment](../deployment/deployment.md)), and the planned Vert.x adapter that connects to the validated IP directly.

## Data exposure
- `Redactor` masks values under keys that look like secrets (`password`, `token`, `secret`, `authorization`, `api_key`, `cookie`, …), `Bearer`/`Basic` credentials and `user:password@` in URLs. It is applied to step outputs before storage, error messages, displayed trigger payloads and audit details.
- Error responses never include stack traces.

## Browser
Strict Content-Security-Policy (`default-src 'self'`; no inline scripts or styles), `X-Frame-Options: DENY`, `nosniff`, `no-referrer`. The dashboard only inserts text with `textContent`.

## Abuse controls
Per-IP and per-token rate limits (Redis, shared across gateway replicas, with an in-process fallback), monthly execution allowance per workspace (atomic reservation in SQL), per-workspace concurrent step cap, maximum run duration, admin suspension of workflows and disabling of users (which also revokes their API keys).
