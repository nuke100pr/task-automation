package com.tap.engine;

import com.tap.auth.AuthUser;
import com.tap.common.ApiException;
import com.tap.common.Json;
import com.tap.core.Redactor;
import com.tap.workspace.WorkspaceService;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Execution history: list runs, inspect one run step by step, retry or cancel it. */
@RestController
public class ExecutionController {

    private static final Set<String> STATUSES = Set.of("PENDING", "RUNNING", "WAITING", "COMPLETED", "FAILED", "CANCELLED");

    private final JdbcClient jdbc;
    private final WorkspaceService workspaces;
    private final WorkflowEngine engine;
    private final Json json;

    public ExecutionController(JdbcClient jdbc, WorkspaceService workspaces, WorkflowEngine engine, Json json) {
        this.jdbc = jdbc;
        this.workspaces = workspaces;
        this.engine = engine;
        this.json = json;
    }

    @GetMapping("/executions")
    public Map<String, Object> list(@RequestHeader(value = "X-Workspace-Id", required = false) UUID wsHeader,
                                    @RequestParam(required = false) UUID workflowId,
                                    @RequestParam(required = false) String status,
                                    @RequestParam(defaultValue = "0") int page,
                                    @RequestParam(defaultValue = "25") int size) {
        UUID ws = workspaces.resolve(AuthUser.current(), wsHeader, WorkspaceService.Role.VIEWER);
        if (status != null && !STATUSES.contains(status)) {
            throw ApiException.badRequest("Unknown status " + status);
        }
        int limit = Math.min(Math.max(size, 1), 100);
        int offset = Math.max(page, 0) * limit;
        String where = " WHERE e.workspace_id = :ws"
                + (workflowId != null ? " AND e.workflow_id = :wf" : "")
                + (status != null ? " AND e.status = :st" : "");
        var items = bind(jdbc.sql("""
                        SELECT e.id, e.workflow_id, w.name, v.version, e.trigger_type, e.status, e.error_message,
                               e.created_at, e.started_at, e.finished_at,
                               (EXTRACT(EPOCH FROM (e.finished_at - e.started_at)) * 1000)::bigint AS duration_ms,
                               (SELECT count(*) FROM action_executions a WHERE a.execution_id = e.id AND a.status = 'COMPLETED') AS done,
                               (SELECT count(*) FROM action_executions a WHERE a.execution_id = e.id) AS total
                        FROM workflow_executions e
                        JOIN workflows w ON w.id = e.workflow_id
                        JOIN workflow_versions v ON v.id = e.workflow_version_id
                        """ + where + " ORDER BY e.created_at DESC LIMIT :limit OFFSET :offset"), ws, workflowId, status)
                .param("limit", limit).param("offset", offset)
                .query((rs, n) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getObject("id", UUID.class));
                    m.put("workflowId", rs.getObject("workflow_id", UUID.class));
                    m.put("workflowName", rs.getString("name"));
                    m.put("workflowVersion", rs.getInt("version"));
                    m.put("triggerType", rs.getString("trigger_type"));
                    m.put("status", rs.getString("status"));
                    m.put("errorMessage", rs.getString("error_message"));
                    m.put("createdAt", rs.getObject("created_at", OffsetDateTime.class));
                    m.put("startedAt", rs.getObject("started_at", OffsetDateTime.class));
                    m.put("finishedAt", rs.getObject("finished_at", OffsetDateTime.class));
                    m.put("durationMs", rs.getObject("duration_ms"));
                    m.put("actionsCompleted", rs.getLong("done"));
                    m.put("actionsTotal", rs.getLong("total"));
                    return m;
                }).list();
        long total = bind(jdbc.sql("SELECT count(*) FROM workflow_executions e" + where), ws, workflowId, status)
                .query(Long.class).single();
        return Map.of("items", items, "page", Math.max(page, 0), "size", limit, "total", total);
    }

    @GetMapping("/executions/{id}")
    public Map<String, Object> get(@PathVariable UUID id) {
        authorize(id, WorkspaceService.Role.VIEWER);
        Map<String, Object> exec = jdbc.sql("""
                        SELECT e.id, e.workflow_id, w.name, v.version, e.trigger_type, e.trigger_event_id, e.trigger_payload::text,
                               e.status, e.condition_result, e.error_message, e.created_at, e.started_at, e.finished_at,
                               (EXTRACT(EPOCH FROM (e.finished_at - e.started_at)) * 1000)::bigint AS duration_ms
                        FROM workflow_executions e JOIN workflows w ON w.id = e.workflow_id
                        JOIN workflow_versions v ON v.id = e.workflow_version_id
                        WHERE e.id = :id
                        """)
                .param("id", id)
                .query((rs, n) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getObject("id", UUID.class));
                    m.put("workflowId", rs.getObject("workflow_id", UUID.class));
                    m.put("workflowName", rs.getString("name"));
                    m.put("workflowVersion", rs.getInt("version"));
                    m.put("triggerType", rs.getString("trigger_type"));
                    m.put("triggerEventId", rs.getString("trigger_event_id"));
                    m.put("triggerPayload", Redactor.redact(json.readAny(rs.getString("trigger_payload"))));
                    m.put("status", rs.getString("status"));
                    m.put("conditionResult", rs.getObject("condition_result"));
                    m.put("errorMessage", rs.getString("error_message"));
                    m.put("createdAt", rs.getObject("created_at", OffsetDateTime.class));
                    m.put("startedAt", rs.getObject("started_at", OffsetDateTime.class));
                    m.put("finishedAt", rs.getObject("finished_at", OffsetDateTime.class));
                    m.put("durationMs", rs.getObject("duration_ms"));
                    return m;
                }).single();

        List<Map<String, Object>> actions = jdbc.sql("""
                        SELECT id, action_key, action_type, position, status, attempt, max_attempts, due_at, started_at,
                               finished_at, duration_ms, output::text, error_category, error_message
                        FROM action_executions WHERE execution_id = :id ORDER BY position
                        """)
                .param("id", id)
                .query((rs, n) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getObject("id", UUID.class));
                    m.put("key", rs.getString("action_key"));
                    m.put("type", rs.getString("action_type"));
                    m.put("position", rs.getInt("position"));
                    m.put("status", rs.getString("status"));
                    m.put("attempt", rs.getInt("attempt"));
                    m.put("maxAttempts", rs.getInt("max_attempts"));
                    m.put("nextAttemptAt", "RETRYING".equals(rs.getString("status"))
                            ? rs.getObject("due_at", OffsetDateTime.class) : null);
                    m.put("startedAt", rs.getObject("started_at", OffsetDateTime.class));
                    m.put("finishedAt", rs.getObject("finished_at", OffsetDateTime.class));
                    m.put("durationMs", rs.getObject("duration_ms"));
                    m.put("output", rs.getString("output") == null ? null : json.readAny(rs.getString("output")));
                    m.put("errorCategory", rs.getString("error_category"));
                    m.put("errorMessage", rs.getString("error_message"));
                    return m;
                }).list();
        List<Map<String, Object>> attempts = jdbc.sql("""
                        SELECT t.action_execution_id, t.attempt, t.started_at, t.finished_at, t.outcome, t.error_message, t.worker_id
                        FROM action_attempts t JOIN action_executions a ON a.id = t.action_execution_id
                        WHERE a.execution_id = :id ORDER BY a.position, t.attempt
                        """)
                .param("id", id)
                .query((rs, n) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("actionId", rs.getObject(1, UUID.class));
                    m.put("attempt", rs.getInt(2));
                    m.put("startedAt", rs.getObject(3, OffsetDateTime.class));
                    m.put("finishedAt", rs.getObject(4, OffsetDateTime.class));
                    m.put("outcome", rs.getString(5));
                    m.put("errorMessage", rs.getString(6));
                    m.put("workerId", rs.getString(7));
                    return m;
                }).list();
        for (Map<String, Object> a : actions) {
            List<Map<String, Object>> mine = new ArrayList<>();
            for (Map<String, Object> t : attempts) {
                if (a.get("id").equals(t.get("actionId"))) {
                    mine.add(t);
                }
            }
            a.put("attempts", mine);
        }
        exec.put("actions", actions);
        return exec;
    }

    @PostMapping("/executions/{id}/retry")
    public Map<String, Object> retry(@PathVariable UUID id) {
        authorize(id, WorkspaceService.Role.EDITOR);
        if (!engine.retry(id)) {
            throw ApiException.conflict("Only FAILED runs can be retried");
        }
        return get(id);
    }

    @PostMapping("/executions/{id}/cancel")
    public Map<String, Object> cancel(@PathVariable UUID id) {
        authorize(id, WorkspaceService.Role.EDITOR);
        if (!engine.cancel(id)) {
            throw ApiException.conflict("Only pending, running or waiting runs can be cancelled");
        }
        return get(id);
    }

    private void authorize(UUID executionId, WorkspaceService.Role role) {
        UUID ws = jdbc.sql("SELECT workspace_id FROM workflow_executions WHERE id = :id")
                .param("id", executionId).query(UUID.class).optional()
                .orElseThrow(() -> ApiException.notFound("Execution"));
        workspaces.resolve(AuthUser.current(), ws, role);
    }

    private static JdbcClient.StatementSpec bind(JdbcClient.StatementSpec spec, UUID ws, UUID workflowId, String status) {
        spec = spec.param("ws", ws);
        if (workflowId != null) {
            spec = spec.param("wf", workflowId);
        }
        if (status != null) {
            spec = spec.param("st", status);
        }
        return spec;
    }
}
