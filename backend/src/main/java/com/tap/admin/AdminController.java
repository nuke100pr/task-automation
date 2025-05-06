package com.tap.admin;

import com.tap.audit.AuditLog;
import com.tap.auth.AuthUser;
import com.tap.common.ApiException;
import com.tap.common.Json;
import com.tap.scheduling.ScheduleService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Platform administration. Every route requires ROLE_ADMIN (see SecurityConfig). */
@RestController
public class AdminController {

    private final JdbcClient jdbc;
    private final AuditLog audit;
    private final ScheduleService schedules;
    private final Json json;

    public AdminController(JdbcClient jdbc, AuditLog audit, ScheduleService schedules, Json json) {
        this.jdbc = jdbc;
        this.audit = audit;
        this.schedules = schedules;
        this.json = json;
    }

    @GetMapping("/admin/stats")
    public Map<String, Object> stats() {
        return jdbc.sql("""
                        SELECT (SELECT count(*) FROM users) AS users,
                               (SELECT count(*) FROM workspaces) AS workspaces,
                               (SELECT count(*) FROM workflows WHERE deleted_at IS NULL) AS workflows,
                               (SELECT count(*) FROM workflows WHERE status = 'ENABLED' AND deleted_at IS NULL) AS enabled,
                               (SELECT count(*) FROM workflow_executions WHERE created_at > now() - interval '24 hours') AS runs_24h,
                               (SELECT count(*) FROM workflow_executions WHERE status = 'FAILED' AND created_at > now() - interval '24 hours') AS failed_24h,
                               (SELECT count(*) FROM outbox_events WHERE published_at IS NULL) AS outbox_backlog
                        """)
                .query((rs, n) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    for (String c : List.of("users", "workspaces", "workflows", "enabled", "runs_24h", "failed_24h", "outbox_backlog")) {
                        m.put(c, rs.getLong(c));
                    }
                    return m;
                }).single();
    }

    @GetMapping("/admin/users")
    public List<Map<String, Object>> users(@RequestParam(defaultValue = "0") int page) {
        return jdbc.sql("""
                        SELECT id, email, display_name, platform_role, enabled, created_at FROM users
                        ORDER BY created_at DESC LIMIT 50 OFFSET :o
                        """)
                .param("o", Math.max(page, 0) * 50)
                .query((rs, n) -> Map.<String, Object>of("id", rs.getObject(1, UUID.class), "email", rs.getString(2),
                        "displayName", rs.getString(3), "platformRole", rs.getString(4), "enabled", rs.getBoolean(5),
                        "createdAt", rs.getObject(6, OffsetDateTime.class)))
                .list();
    }

    @PostMapping("/admin/users/{id}/disable")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void disableUser(@PathVariable UUID id) {
        if (id.equals(AuthUser.current().id())) {
            throw ApiException.badRequest("You cannot disable your own account");
        }
        if (jdbc.sql("UPDATE users SET enabled = FALSE, updated_at = now() WHERE id = :id").param("id", id).update() == 0) {
            throw ApiException.notFound("User");
        }
        jdbc.sql("UPDATE api_credentials SET revoked = TRUE WHERE user_id = :id").param("id", id).update();
        audit.record(null, AuthUser.current().id(), "admin.user_disabled", "user", id.toString(), null);
    }

    public record LimitRequest(@NotNull @Min(0) Integer monthlyExecutionLimit) {
    }

    @PutMapping("/admin/workspaces/{id}/limits")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void setLimits(@PathVariable UUID id, @Valid @RequestBody LimitRequest req) {
        if (jdbc.sql("UPDATE workspaces SET monthly_execution_limit = :l WHERE id = :id")
                .param("l", req.monthlyExecutionLimit()).param("id", id).update() == 0) {
            throw ApiException.notFound("Workspace");
        }
        audit.record(id, AuthUser.current().id(), "admin.limits_changed", "workspace", id.toString(),
                Map.of("monthlyExecutionLimit", req.monthlyExecutionLimit()));
    }

    /** Stops an abusive workflow. Its owner cannot re-enable it; only an admin can. */
    @PostMapping("/admin/workflows/{id}/suspend")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    public void suspend(@PathVariable UUID id) {
        if (jdbc.sql("UPDATE workflows SET status = 'SUSPENDED', updated_at = now() WHERE id = :id").param("id", id).update() == 0) {
            throw ApiException.notFound("Workflow");
        }
        schedules.deactivate(id);
        audit.record(null, AuthUser.current().id(), "admin.workflow_suspended", "workflow", id.toString(), null);
    }

    @GetMapping("/admin/executions/failed")
    public List<Map<String, Object>> failed(@RequestParam(defaultValue = "50") int limit) {
        return jdbc.sql("""
                        SELECT e.id, e.workspace_id, w.name, e.error_message, e.finished_at,
                               (SELECT string_agg(a.action_key || ': ' || COALESCE(a.error_message, ''), ' | ')
                                FROM action_executions a WHERE a.execution_id = e.id AND a.status = 'FAILED') AS failures
                        FROM workflow_executions e JOIN workflows w ON w.id = e.workflow_id
                        WHERE e.status = 'FAILED' ORDER BY e.finished_at DESC NULLS LAST LIMIT :l
                        """)
                .param("l", Math.min(Math.max(limit, 1), 200))
                .query((rs, n) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("executionId", rs.getObject(1, UUID.class));
                    m.put("workspaceId", rs.getObject(2, UUID.class));
                    m.put("workflowName", rs.getString(3));
                    m.put("errorMessage", rs.getString(4));
                    m.put("finishedAt", rs.getObject(5, OffsetDateTime.class));
                    m.put("failedActions", rs.getString(6));
                    return m;
                }).list();
    }

    public record TemplateRequest(@NotBlank @Pattern(regexp = "[a-z0-9-]{3,80}") String slug, @NotBlank String name,
                                  @NotBlank String description, @NotBlank String category,
                                  @NotNull Map<String, Object> definition, Boolean published) {
    }

    /** Creates or replaces a public template. Templates must never contain secrets: reviewed by the admin. */
    @PutMapping("/admin/templates")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void upsertTemplate(@Valid @RequestBody TemplateRequest req) {
        jdbc.sql("""
                        INSERT INTO workflow_templates (slug, name, description, category, definition, published)
                        VALUES (:s, :n, :d, :c, CAST(:def AS jsonb), :p)
                        ON CONFLICT (slug) DO UPDATE SET name = EXCLUDED.name, description = EXCLUDED.description,
                            category = EXCLUDED.category, definition = EXCLUDED.definition, published = EXCLUDED.published
                        """)
                .param("s", req.slug()).param("n", req.name()).param("d", req.description()).param("c", req.category())
                .param("def", json.write(req.definition())).param("p", req.published() == null || req.published())
                .update();
        audit.record(null, AuthUser.current().id(), "admin.template_saved", "template", req.slug(), null);
    }
}
