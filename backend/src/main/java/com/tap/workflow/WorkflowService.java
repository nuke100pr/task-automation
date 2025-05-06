package com.tap.workflow;

import com.tap.audit.AuditLog;
import com.tap.auth.ApiKeys;
import com.tap.auth.AuthUser;
import com.tap.common.ApiException;
import com.tap.common.CredentialCipher;
import com.tap.common.Json;
import com.tap.config.AppProperties;
import com.tap.engine.WorkflowEngine;
import com.tap.events.OutboxWriter;
import com.tap.scheduling.ScheduleService;
import com.tap.workflow.definition.DefinitionValidator;
import com.tap.workflow.definition.WorkflowDefinition;
import com.tap.workspace.WorkspaceService;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Workflow CRUD. Every save writes a new immutable row in {@code workflow_versions}; runs pin the
 * version they started with, so editing a workflow never changes a run already in progress.
 */
@Service
public class WorkflowService {

    private final JdbcClient jdbc;
    private final Json json;
    private final WorkspaceService workspaces;
    private final DefinitionValidator validator;
    private final ScheduleService schedules;
    private final CredentialCipher cipher;
    private final OutboxWriter outbox;
    private final AuditLog audit;
    private final WorkflowEngine engine;
    private final AppProperties props;

    public WorkflowService(JdbcClient jdbc, Json json, WorkspaceService workspaces, DefinitionValidator validator,
                           ScheduleService schedules, CredentialCipher cipher, OutboxWriter outbox, AuditLog audit,
                           WorkflowEngine engine, AppProperties props) {
        this.jdbc = jdbc;
        this.json = json;
        this.workspaces = workspaces;
        this.validator = validator;
        this.schedules = schedules;
        this.cipher = cipher;
        this.outbox = outbox;
        this.audit = audit;
        this.engine = engine;
        this.props = props;
    }

    public record SaveRequest(String name, String description, WorkflowDefinition definition, Long lockVersion) {
    }

    // ---- commands ---------------------------------------------------------

    @Transactional
    public Map<String, Object> create(AuthUser user, UUID workspaceHeader, SaveRequest req) {
        UUID ws = workspaces.resolve(user, workspaceHeader, WorkspaceService.Role.EDITOR);
        WorkflowDefinition def = normalize(req.definition());
        validator.validate(def);
        UUID id = jdbc.sql("""
                        INSERT INTO workflows (workspace_id, name, description, created_by) VALUES (:w, :n, :d, :u) RETURNING id
                        """)
                .param("w", ws).param("n", req.name().trim()).param("d", req.description()).param("u", user.id())
                .query(UUID.class).single();
        newVersion(id, def, user.id());
        syncTriggers(id, def, false);
        audit.record(ws, user.id(), "workflow.created", "workflow", id.toString(), Map.of("name", req.name()));
        outbox.emit("workflow", id, "workflow.created", Map.of("workspaceId", ws.toString(), "workflowId", id.toString()));
        return get(user, id);
    }

    @Transactional
    public Map<String, Object> update(AuthUser user, UUID id, SaveRequest req) {
        Row wf = load(user, id, WorkspaceService.Role.EDITOR);
        WorkflowDefinition def = normalize(req.definition());
        validator.validate(def);
        long expected = req.lockVersion() == null ? wf.lockVersion() : req.lockVersion();
        int n = jdbc.sql("""
                        UPDATE workflows SET name = :n, description = :d, lock_version = lock_version + 1, updated_at = now()
                        WHERE id = :id AND lock_version = :v AND deleted_at IS NULL
                        """)
                .param("n", req.name().trim()).param("d", req.description()).param("id", id).param("v", expected)
                .update();
        if (n == 0) {
            throw new OptimisticLockingFailureException("workflow " + id);
        }
        int version = newVersion(id, def, user.id());
        syncTriggers(id, def, "ENABLED".equals(wf.status()));
        audit.record(wf.workspaceId(), user.id(), "workflow.updated", "workflow", id.toString(), Map.of("version", version));
        outbox.emit("workflow", id, "workflow.updated",
                Map.of("workspaceId", wf.workspaceId().toString(), "workflowId", id.toString(), "version", version));
        return get(user, id);
    }

    @Transactional
    public Map<String, Object> setEnabled(AuthUser user, UUID id, boolean enabled) {
        Row wf = load(user, id, WorkspaceService.Role.EDITOR);
        if ("SUSPENDED".equals(wf.status()) && !user.isAdmin()) {
            throw ApiException.forbidden("This workflow was suspended by an administrator");
        }
        jdbc.sql("UPDATE workflows SET status = :s, lock_version = lock_version + 1, updated_at = now() WHERE id = :id")
                .param("s", enabled ? "ENABLED" : "DISABLED").param("id", id).update();
        WorkflowDefinition def = currentDefinition(id);
        syncTriggers(id, def, enabled);
        String event = enabled ? "workflow.enabled" : "workflow.disabled";
        audit.record(wf.workspaceId(), user.id(), event, "workflow", id.toString(), null);
        outbox.emit("workflow", id, event, Map.of("workspaceId", wf.workspaceId().toString(), "workflowId", id.toString()));
        return get(user, id);
    }

    @Transactional
    public void delete(AuthUser user, UUID id) {
        Row wf = load(user, id, WorkspaceService.Role.EDITOR);
        jdbc.sql("UPDATE workflows SET deleted_at = now(), status = 'DISABLED', updated_at = now() WHERE id = :id")
                .param("id", id).update();
        schedules.deactivate(id);
        audit.record(wf.workspaceId(), user.id(), "workflow.deleted", "workflow", id.toString(), null);
    }

    @Transactional
    public Map<String, Object> rotateWebhookSecret(AuthUser user, UUID id) {
        Row wf = load(user, id, WorkspaceService.Role.EDITOR);
        int n = jdbc.sql("UPDATE workflow_triggers SET webhook_secret_enc = :s, updated_at = now() "
                        + "WHERE workflow_id = :id AND trigger_type = 'WEBHOOK'")
                .param("s", cipher.encrypt(ApiKeys.randomToken(32))).param("id", id).update();
        if (n == 0) {
            throw ApiException.badRequest("This workflow does not use a webhook trigger");
        }
        audit.record(wf.workspaceId(), user.id(), "workflow.webhook_secret_rotated", "workflow", id.toString(), null);
        return get(user, id);
    }

    public Map<String, Object> runNow(AuthUser user, UUID id, Map<String, Object> payload, String idempotencyKey) {
        load(user, id, WorkspaceService.Role.EDITOR);
        String eventId = "manual:" + (idempotencyKey == null || idempotencyKey.isBlank()
                ? UUID.randomUUID().toString() : idempotencyKey.trim());
        if (eventId.length() > 200) {
            throw ApiException.badRequest("Idempotency-Key is too long");
        }
        WorkflowEngine.StartResult r = engine.start(id, "MANUAL", eventId, payload, false);
        return switch (r.outcome()) {
            case CREATED -> Map.of("executionId", r.executionId(), "status", "accepted");
            case DUPLICATE -> Map.of("executionId", r.executionId(), "status", "duplicate");
            case QUOTA_EXCEEDED -> throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "quota_exceeded",
                    "This workspace has used its monthly execution allowance");
            case PAYLOAD_TOO_LARGE -> throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "payload_too_large",
                    "Payload is larger than " + props.limits().maxPayloadBytes() + " bytes");
            default -> throw ApiException.notFound("Workflow");
        };
    }

    @Transactional
    public Map<String, Object> createFromTemplate(AuthUser user, UUID workspaceHeader, String slug, String name) {
        var tpl = jdbc.sql("SELECT name, description, definition::text FROM workflow_templates WHERE slug = :s AND published")
                .param("s", slug)
                .query((rs, n) -> new String[]{rs.getString(1), rs.getString(2), rs.getString(3)})
                .optional().orElseThrow(() -> ApiException.notFound("Template"));
        WorkflowDefinition def = json.read(tpl[2], WorkflowDefinition.class);
        return create(user, workspaceHeader, new SaveRequest(name == null || name.isBlank() ? tpl[0] : name, tpl[1], def, null));
    }

    // ---- queries ----------------------------------------------------------

    public Map<String, Object> list(AuthUser user, UUID workspaceHeader, int page, int size) {
        UUID ws = workspaces.resolve(user, workspaceHeader, WorkspaceService.Role.VIEWER);
        int limit = Math.min(Math.max(size, 1), 100);
        int offset = Math.max(page, 0) * limit;
        List<Map<String, Object>> items = jdbc.sql("""
                        SELECT w.id, w.name, w.description, w.status, w.updated_at, v.version, t.trigger_type,
                               (SELECT e.status FROM workflow_executions e WHERE e.workflow_id = w.id
                                ORDER BY e.created_at DESC LIMIT 1) AS last_status,
                               (SELECT max(e.created_at) FROM workflow_executions e WHERE e.workflow_id = w.id) AS last_run_at
                        FROM workflows w
                        LEFT JOIN workflow_versions v ON v.id = w.current_version_id
                        LEFT JOIN workflow_triggers t ON t.workflow_id = w.id
                        WHERE w.workspace_id = :ws AND w.deleted_at IS NULL
                        ORDER BY w.updated_at DESC LIMIT :limit OFFSET :offset
                        """)
                .param("ws", ws).param("limit", limit).param("offset", offset)
                .query((rs, n) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getObject("id", UUID.class));
                    m.put("name", rs.getString("name"));
                    m.put("description", rs.getString("description"));
                    m.put("status", rs.getString("status"));
                    m.put("version", rs.getInt("version"));
                    m.put("triggerType", rs.getString("trigger_type"));
                    m.put("lastStatus", rs.getString("last_status"));
                    m.put("lastRunAt", rs.getObject("last_run_at", OffsetDateTime.class));
                    m.put("updatedAt", rs.getObject("updated_at", OffsetDateTime.class));
                    return m;
                }).list();
        long total = jdbc.sql("SELECT count(*) FROM workflows WHERE workspace_id = :ws AND deleted_at IS NULL")
                .param("ws", ws).query(Long.class).single();
        return Map.of("items", items, "page", Math.max(page, 0), "size", limit, "total", total);
    }

    public Map<String, Object> get(AuthUser user, UUID id) {
        Row wf = load(user, id, WorkspaceService.Role.VIEWER);
        boolean canEdit = workspaces.roleOf(user.id(), wf.workspaceId())
                .map(r -> r.atLeast(WorkspaceService.Role.EDITOR)).orElse(false);
        Map<String, Object> out = jdbc.sql("""
                        SELECT w.id, w.workspace_id, w.name, w.description, w.status, w.lock_version, w.created_at, w.updated_at,
                               v.version, v.definition::text AS definition
                        FROM workflows w JOIN workflow_versions v ON v.id = w.current_version_id WHERE w.id = :id
                        """)
                .param("id", id)
                .query((rs, n) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getObject("id", UUID.class));
                    m.put("workspaceId", rs.getObject("workspace_id", UUID.class));
                    m.put("name", rs.getString("name"));
                    m.put("description", rs.getString("description"));
                    m.put("status", rs.getString("status"));
                    m.put("lockVersion", rs.getLong("lock_version"));
                    m.put("version", rs.getInt("version"));
                    m.put("definition", json.readMap(rs.getString("definition")));
                    m.put("createdAt", rs.getObject("created_at", OffsetDateTime.class));
                    m.put("updatedAt", rs.getObject("updated_at", OffsetDateTime.class));
                    return m;
                }).single();

        jdbc.sql("SELECT trigger_type, webhook_token, webhook_auth_mode, webhook_secret_enc FROM workflow_triggers WHERE workflow_id = :id")
                .param("id", id)
                .query((rs, n) -> {
                    if (rs.getString("webhook_token") != null) {
                        Map<String, Object> hook = new LinkedHashMap<>();
                        hook.put("url", props.security().publicBaseUrl() + "/webhooks/" + rs.getString("webhook_token"));
                        hook.put("authMode", rs.getString("webhook_auth_mode"));
                        hook.put("signatureHeader", "X-TAP-Signature: sha256=hex(HMAC_SHA256(secret, timestamp + '.' + body))");
                        hook.put("timestampHeader", "X-TAP-Timestamp: unix seconds");
                        if (canEdit && rs.getString("webhook_secret_enc") != null) {
                            hook.put("signingSecret", cipher.decrypt(rs.getString("webhook_secret_enc")));
                        }
                        out.put("webhook", hook);
                    }
                    return 0;
                }).list();
        jdbc.sql("SELECT next_run_at, last_run_at, active, time_zone FROM schedules WHERE workflow_id = :id")
                .param("id", id)
                .query((rs, n) -> {
                    Map<String, Object> s = new LinkedHashMap<>();
                    s.put("nextRunAt", rs.getObject("next_run_at", OffsetDateTime.class));
                    s.put("lastRunAt", rs.getObject("last_run_at", OffsetDateTime.class));
                    s.put("active", rs.getBoolean("active"));
                    s.put("timeZone", rs.getString("time_zone"));
                    out.put("schedule", s);
                    return 0;
                }).list();
        return out;
    }

    public List<Map<String, Object>> versions(AuthUser user, UUID id) {
        load(user, id, WorkspaceService.Role.VIEWER);
        return jdbc.sql("""
                        SELECT v.id, v.version, v.created_at, u.email FROM workflow_versions v JOIN users u ON u.id = v.created_by
                        WHERE v.workflow_id = :id ORDER BY v.version DESC
                        """)
                .param("id", id)
                .query((rs, n) -> Map.<String, Object>of(
                        "id", rs.getObject("id", UUID.class),
                        "version", rs.getInt("version"),
                        "createdAt", rs.getObject("created_at", OffsetDateTime.class),
                        "createdBy", rs.getString("email")))
                .list();
    }

    // ---- internals --------------------------------------------------------

    record Row(UUID id, UUID workspaceId, String status, long lockVersion) {
    }

    Row load(AuthUser user, UUID id, WorkspaceService.Role role) {
        Row row = jdbc.sql("SELECT id, workspace_id, status, lock_version FROM workflows WHERE id = :id AND deleted_at IS NULL")
                .param("id", id)
                .query((rs, n) -> new Row(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3), rs.getLong(4)))
                .optional().orElseThrow(() -> ApiException.notFound("Workflow"));
        workspaces.resolve(user, row.workspaceId(), role);
        return row;
    }

    private int newVersion(UUID workflowId, WorkflowDefinition def, UUID userId) {
        // Lock the parent row so concurrent saves get consecutive version numbers.
        jdbc.sql("SELECT id FROM workflows WHERE id = :id FOR UPDATE").param("id", workflowId).query(UUID.class).single();
        int version = jdbc.sql("SELECT COALESCE(max(version), 0) + 1 FROM workflow_versions WHERE workflow_id = :id")
                .param("id", workflowId).query(Integer.class).single();
        UUID versionId = jdbc.sql("""
                        INSERT INTO workflow_versions (workflow_id, version, definition, created_by)
                        VALUES (:w, :v, CAST(:d AS jsonb), :u) RETURNING id
                        """)
                .param("w", workflowId).param("v", version).param("d", json.write(def)).param("u", userId)
                .query(UUID.class).single();
        jdbc.sql("UPDATE workflows SET current_version_id = :v WHERE id = :id").param("v", versionId).param("id", workflowId).update();
        return version;
    }

    private WorkflowDefinition currentDefinition(UUID workflowId) {
        String raw = jdbc.sql("""
                        SELECT v.definition::text FROM workflows w JOIN workflow_versions v ON v.id = w.current_version_id
                        WHERE w.id = :id
                        """)
                .param("id", workflowId).query(String.class).single();
        return json.read(raw, WorkflowDefinition.class);
    }

    private void syncTriggers(UUID workflowId, WorkflowDefinition def, boolean enabled) {
        String type = def.trigger().type();
        String authMode = def.trigger().webhookAuthMode() == null ? "HMAC" : def.trigger().webhookAuthMode();
        jdbc.sql("""
                        INSERT INTO workflow_triggers (workflow_id, trigger_type, webhook_auth_mode) VALUES (:w, :t, :m)
                        ON CONFLICT (workflow_id) DO UPDATE SET trigger_type = EXCLUDED.trigger_type,
                            webhook_auth_mode = EXCLUDED.webhook_auth_mode, updated_at = now()
                        """)
                .param("w", workflowId).param("t", type).param("m", authMode).update();
        if ("WEBHOOK".equals(type)) {
            // The token and secret survive edits, so the URL configured in external systems keeps working.
            jdbc.sql("""
                            UPDATE workflow_triggers SET webhook_token = :tok, webhook_secret_enc = :sec
                            WHERE workflow_id = :w AND webhook_token IS NULL
                            """)
                    .param("tok", ApiKeys.randomToken(24)).param("sec", cipher.encrypt(ApiKeys.randomToken(32)))
                    .param("w", workflowId).update();
        }
        schedules.sync(workflowId, def, enabled);
    }

    static WorkflowDefinition normalize(WorkflowDefinition def) {
        if (def == null || def.trigger() == null) {
            return def;
        }
        WorkflowDefinition.Trigger t = def.trigger();
        WorkflowDefinition.Trigger trigger = new WorkflowDefinition.Trigger(upper(t.type()), t.schedule(),
                t.webhookAuthMode() == null ? null : upper(t.webhookAuthMode()));
        List<WorkflowDefinition.Action> actions = def.actions() == null ? null : def.actions().stream()
                .map(a -> a == null ? null : new WorkflowDefinition.Action(a.key(), upper(a.type()),
                        a.config() == null ? Map.of() : a.config(), a.condition(), a.retry()))
                .toList();
        WorkflowDefinition.FailurePolicy fp = def.failurePolicy() == null
                ? new WorkflowDefinition.FailurePolicy("STOP")
                : new WorkflowDefinition.FailurePolicy(upper(def.failurePolicy().onActionFailure()));
        return new WorkflowDefinition(trigger, def.condition(), actions, fp);
    }

    private static String upper(String s) {
        return s == null ? null : s.toUpperCase(Locale.ROOT);
    }
}
