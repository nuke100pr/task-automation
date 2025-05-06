package com.tap.webhooks;

import com.tap.common.ApiException;
import com.tap.common.CredentialCipher;
import com.tap.common.Json;
import com.tap.config.AppProperties;
import com.tap.engine.WorkflowEngine;
import com.tap.usage.UsageService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Endpoints used only by the Go gateway, on the private network, authenticated with a shared
 * internal token. The gateway has already checked the signature, size, rate limit and duplicate
 * delivery; this service persists the run and returns immediately — the workflow runs asynchronously.
 */
@RestController
public class InternalWebhookController {

    private final JdbcClient jdbc;
    private final WorkflowEngine engine;
    private final CredentialCipher cipher;
    private final UsageService usage;
    private final Json json;
    private final byte[] internalToken;

    public InternalWebhookController(JdbcClient jdbc, WorkflowEngine engine, CredentialCipher cipher, UsageService usage,
                                     Json json, AppProperties props) {
        this.jdbc = jdbc;
        this.engine = engine;
        this.cipher = cipher;
        this.usage = usage;
        this.json = json;
        this.internalToken = props.security().internalToken().getBytes(StandardCharsets.UTF_8);
    }

    /** Webhook configuration for the gateway (cached there for a short time). */
    @GetMapping("/internal/webhooks/{token}")
    public Map<String, Object> config(@PathVariable String token, @RequestHeader(value = "X-Internal-Token", required = false) String auth) {
        checkInternal(auth);
        return jdbc.sql("""
                        SELECT t.workflow_id, w.workspace_id, w.status, t.webhook_auth_mode, t.webhook_secret_enc
                        FROM workflow_triggers t JOIN workflows w ON w.id = t.workflow_id
                        WHERE t.webhook_token = :t AND t.trigger_type = 'WEBHOOK' AND w.deleted_at IS NULL
                        """)
                .param("t", token)
                .query((rs, n) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("workflowId", rs.getObject(1, UUID.class));
                    m.put("workspaceId", rs.getObject(2, UUID.class));
                    m.put("enabled", "ENABLED".equals(rs.getString(3)));
                    m.put("authMode", rs.getString(4));
                    m.put("signingSecret", cipher.decrypt(rs.getString(5)));
                    return m;
                })
                .optional().orElseThrow(() -> ApiException.notFound("Webhook"));
    }

    @PostMapping("/internal/webhooks/{token}/events")
    public ResponseEntity<Map<String, Object>> receive(@PathVariable String token,
                                                       @RequestHeader(value = "X-Internal-Token", required = false) String auth,
                                                       @RequestHeader("X-Event-Id") String eventId,
                                                       @RequestHeader(value = "X-Source-Ip", required = false) String sourceIp,
                                                       @RequestBody(required = false) String body) {
        checkInternal(auth);
        if (eventId.isBlank() || eventId.length() > 200) {
            throw ApiException.badRequest("X-Event-Id must be 1-200 characters");
        }
        UUID workflowId = jdbc.sql("""
                        SELECT t.workflow_id FROM workflow_triggers t JOIN workflows w ON w.id = t.workflow_id
                        WHERE t.webhook_token = :t AND t.trigger_type = 'WEBHOOK' AND w.deleted_at IS NULL
                        """)
                .param("t", token).query(UUID.class).optional()
                .orElseThrow(() -> ApiException.notFound("Webhook"));

        Map<String, Object> payload = toPayload(body);
        WorkflowEngine.StartResult result = engine.start(workflowId, "WEBHOOK", "webhook:" + eventId, payload, true);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("eventId", eventId);
        return switch (result.outcome()) {
            case CREATED -> {
                recordDelivery(workflowId, eventId, result.executionId(), body, sourceIp);
                response.put("executionId", result.executionId());
                response.put("status", "accepted");
                yield ResponseEntity.status(HttpStatus.ACCEPTED).body(response);
            }
            case DUPLICATE -> {
                response.put("executionId", result.executionId());
                response.put("status", "duplicate");
                yield ResponseEntity.ok(response);
            }
            case DISABLED -> throw new ApiException(HttpStatus.CONFLICT, "workflow_disabled", "This workflow is not enabled");
            case QUOTA_EXCEEDED -> throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "quota_exceeded",
                    "The workspace has used its monthly execution allowance");
            case PAYLOAD_TOO_LARGE -> throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "payload_too_large", "Payload too large");
            case NOT_FOUND -> throw ApiException.notFound("Webhook");
        };
    }

    private Map<String, Object> toPayload(String body) {
        if (body == null || body.isBlank()) {
            return Map.of();
        }
        Object parsed = json.readAny(body);
        if (parsed instanceof Map<?, ?> m) {
            @SuppressWarnings("unchecked")
            Map<String, Object> map = (Map<String, Object>) m;
            return map;
        }
        Map<String, Object> wrapped = new LinkedHashMap<>();
        wrapped.put("body", parsed);
        return wrapped;
    }

    private void recordDelivery(UUID workflowId, String eventId, UUID executionId, String body, String sourceIp) {
        jdbc.sql("""
                        INSERT INTO webhook_events (workflow_id, event_id, execution_id, payload_bytes, source_ip)
                        VALUES (:w, :e, :x, :b, :ip) ON CONFLICT (workflow_id, event_id) DO NOTHING
                        """)
                .param("w", workflowId).param("e", eventId).param("x", executionId)
                .param("b", body == null ? 0 : body.getBytes(StandardCharsets.UTF_8).length)
                .param("ip", sourceIp == null ? null : sourceIp.substring(0, Math.min(64, sourceIp.length())))
                .update();
        jdbc.sql("SELECT workspace_id FROM workflows WHERE id = :id").param("id", workflowId).query(UUID.class)
                .optional().ifPresent(ws -> usage.increment(ws, UsageService.Counter.WEBHOOK_EVENTS));
    }

    private void checkInternal(String provided) {
        if (provided == null || !MessageDigest.isEqual(internalToken, provided.getBytes(StandardCharsets.UTF_8))) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "unauthorized", "Internal endpoint");
        }
    }
}
