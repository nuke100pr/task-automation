package com.tap.analytics;

import com.tap.auth.AuthUser;
import com.tap.common.ApiException;
import com.tap.usage.UsageService;
import com.tap.workspace.WorkspaceService;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Product-level execution analytics, read from the event-driven {@code workflow_daily_stats} projection. */
@RestController
public class AnalyticsController {

    private final JdbcClient jdbc;
    private final WorkspaceService workspaces;

    public AnalyticsController(JdbcClient jdbc, WorkspaceService workspaces) {
        this.jdbc = jdbc;
        this.workspaces = workspaces;
    }

    @GetMapping("/analytics/overview")
    public Map<String, Object> overview(@RequestHeader(value = "X-Workspace-Id", required = false) UUID wsHeader,
                                        @RequestParam(defaultValue = "30") int days) {
        UUID ws = workspaces.resolve(AuthUser.current(), wsHeader, WorkspaceService.Role.VIEWER);
        int window = Math.min(Math.max(days, 1), 365);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("windowDays", window);
        jdbc.sql("""
                        SELECT COALESCE(sum(s.runs), 0), COALESCE(sum(s.succeeded), 0), COALESCE(sum(s.failed), 0),
                               COALESCE(sum(s.total_duration_ms), 0)
                        FROM workflow_daily_stats s JOIN workflows w ON w.id = s.workflow_id
                        WHERE w.workspace_id = :ws AND s.day >= current_date - :days
                        """)
                .param("ws", ws).param("days", window)
                .query((rs, n) -> {
                    long runs = rs.getLong(1);
                    out.put("totalRuns", runs);
                    out.put("succeeded", rs.getLong(2));
                    out.put("failed", rs.getLong(3));
                    out.put("averageDurationMs", runs == 0 ? 0 : rs.getLong(4) / runs);
                    return 0;
                }).list();
        out.put("mostUsed", jdbc.sql("""
                        SELECT w.id, w.name, sum(s.runs) AS runs FROM workflow_daily_stats s
                        JOIN workflows w ON w.id = s.workflow_id
                        WHERE w.workspace_id = :ws AND s.day >= current_date - :days AND w.deleted_at IS NULL
                        GROUP BY w.id, w.name ORDER BY runs DESC LIMIT 5
                        """)
                .param("ws", ws).param("days", window)
                .query((rs, n) -> Map.of("workflowId", rs.getObject(1, UUID.class), "name", rs.getString(2), "runs", rs.getLong(3)))
                .list());
        out.put("recentlyTriggered", jdbc.sql("""
                        SELECT e.id, w.name, e.status, e.trigger_type, e.created_at FROM workflow_executions e
                        JOIN workflows w ON w.id = e.workflow_id WHERE e.workspace_id = :ws
                        ORDER BY e.created_at DESC LIMIT 10
                        """)
                .param("ws", ws)
                .query((rs, n) -> Map.of("executionId", rs.getObject(1, UUID.class), "workflowName", rs.getString(2),
                        "status", rs.getString(3), "triggerType", rs.getString(4),
                        "createdAt", rs.getObject(5, OffsetDateTime.class)))
                .list());
        out.put("activeRuns", jdbc.sql("SELECT count(*) FROM workflow_executions WHERE workspace_id = :ws "
                        + "AND status IN ('PENDING', 'RUNNING', 'WAITING')")
                .param("ws", ws).query(Long.class).single());
        out.put("usageThisMonth", jdbc.sql("""
                        SELECT u.executions, u.actions, u.http_calls, u.webhook_events, w.monthly_execution_limit
                        FROM workspaces w LEFT JOIN usage_records u ON u.workspace_id = w.id AND u.period = :p
                        WHERE w.id = :ws
                        """)
                .param("ws", ws).param("p", UsageService.currentPeriod())
                .query((rs, n) -> Map.of("executions", rs.getLong(1), "actions", rs.getLong(2), "httpCalls", rs.getLong(3),
                        "webhookEvents", rs.getLong(4), "monthlyExecutionLimit", rs.getLong(5)))
                .single());
        return out;
    }

    @GetMapping("/analytics/workflows/{id}")
    public Map<String, Object> workflow(@PathVariable UUID id, @RequestParam(defaultValue = "30") int days) {
        UUID ws = jdbc.sql("SELECT workspace_id FROM workflows WHERE id = :id").param("id", id).query(UUID.class)
                .optional().orElseThrow(() -> ApiException.notFound("Workflow"));
        workspaces.resolve(AuthUser.current(), ws, WorkspaceService.Role.VIEWER);
        int window = Math.min(Math.max(days, 1), 365);
        List<Map<String, Object>> series = jdbc.sql("""
                        SELECT day, runs, succeeded, failed, total_duration_ms FROM workflow_daily_stats
                        WHERE workflow_id = :id AND day >= current_date - :days ORDER BY day
                        """)
                .param("id", id).param("days", window)
                .query((rs, n) -> {
                    long runs = rs.getLong(2);
                    return Map.<String, Object>of("day", rs.getObject(1, LocalDate.class).toString(), "runs", runs,
                            "succeeded", rs.getLong(3), "failed", rs.getLong(4),
                            "averageDurationMs", runs == 0 ? 0 : rs.getLong(5) / runs);
                }).list();
        return Map.of("workflowId", id, "windowDays", window, "daily", series);
    }
}
