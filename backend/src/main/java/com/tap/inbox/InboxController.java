package com.tap.inbox;

import com.tap.auth.AuthUser;
import com.tap.common.ApiException;
import com.tap.common.Json;
import com.tap.workspace.WorkspaceService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Read side of the internal actions: notifications, tasks and saved data records. */
@RestController
public class InboxController {

    private static final String WS = "X-Workspace-Id";

    private final JdbcClient jdbc;
    private final WorkspaceService workspaces;
    private final Json json;

    public InboxController(JdbcClient jdbc, WorkspaceService workspaces, Json json) {
        this.jdbc = jdbc;
        this.workspaces = workspaces;
        this.json = json;
    }

    @GetMapping("/notifications")
    public List<Map<String, Object>> notifications(@RequestHeader(value = WS, required = false) UUID wsHeader,
                                                   @RequestParam(defaultValue = "false") boolean unreadOnly) {
        UUID ws = workspaces.resolve(AuthUser.current(), wsHeader, WorkspaceService.Role.VIEWER);
        return jdbc.sql("SELECT id, title, body, level, read_at, created_at FROM notifications WHERE workspace_id = :ws"
                        + (unreadOnly ? " AND read_at IS NULL" : "") + " ORDER BY created_at DESC LIMIT 100")
                .param("ws", ws)
                .query((rs, n) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getObject(1, UUID.class));
                    m.put("title", rs.getString(2));
                    m.put("body", rs.getString(3));
                    m.put("level", rs.getString(4));
                    m.put("readAt", rs.getObject(5, OffsetDateTime.class));
                    m.put("createdAt", rs.getObject(6, OffsetDateTime.class));
                    return m;
                }).list();
    }

    @PostMapping("/notifications/{id}/read")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void markRead(@PathVariable UUID id, @RequestHeader(value = WS, required = false) UUID wsHeader) {
        UUID ws = workspaces.resolve(AuthUser.current(), wsHeader, WorkspaceService.Role.VIEWER);
        if (jdbc.sql("UPDATE notifications SET read_at = COALESCE(read_at, now()) WHERE id = :id AND workspace_id = :ws")
                .param("id", id).param("ws", ws).update() == 0) {
            throw ApiException.notFound("Notification");
        }
    }

    @GetMapping("/tasks")
    public List<Map<String, Object>> tasks(@RequestHeader(value = WS, required = false) UUID wsHeader,
                                           @RequestParam(defaultValue = "OPEN") String status) {
        UUID ws = workspaces.resolve(AuthUser.current(), wsHeader, WorkspaceService.Role.VIEWER);
        return jdbc.sql("""
                        SELECT id, title, details, status, due_date, created_at FROM internal_tasks
                        WHERE workspace_id = :ws AND status = :s ORDER BY due_date NULLS LAST, created_at DESC LIMIT 200
                        """)
                .param("ws", ws).param("s", "DONE".equals(status) ? "DONE" : "OPEN")
                .query((rs, n) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getObject(1, UUID.class));
                    m.put("title", rs.getString(2));
                    m.put("details", rs.getString(3));
                    m.put("status", rs.getString(4));
                    LocalDate due = rs.getObject(5, LocalDate.class);
                    m.put("dueDate", due == null ? null : due.toString());
                    m.put("createdAt", rs.getObject(6, OffsetDateTime.class));
                    return m;
                }).list();
    }

    @PostMapping("/tasks/{id}/done")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void completeTask(@PathVariable UUID id, @RequestHeader(value = WS, required = false) UUID wsHeader) {
        UUID ws = workspaces.resolve(AuthUser.current(), wsHeader, WorkspaceService.Role.EDITOR);
        if (jdbc.sql("UPDATE internal_tasks SET status = 'DONE' WHERE id = :id AND workspace_id = :ws")
                .param("id", id).param("ws", ws).update() == 0) {
            throw ApiException.notFound("Task");
        }
    }

    @GetMapping("/records")
    public Map<String, Object> records(@RequestHeader(value = WS, required = false) UUID wsHeader,
                                       @RequestParam(required = false) String collection,
                                       @RequestParam(defaultValue = "0") int page) {
        UUID ws = workspaces.resolve(AuthUser.current(), wsHeader, WorkspaceService.Role.VIEWER);
        List<Map<String, Object>> collections = jdbc.sql("""
                        SELECT collection, count(*) FROM data_records WHERE workspace_id = :ws GROUP BY collection ORDER BY collection
                        """)
                .param("ws", ws)
                .query((rs, n) -> Map.<String, Object>of("name", rs.getString(1), "count", rs.getLong(2))).list();
        List<Map<String, Object>> items = collection == null ? List.of() : jdbc.sql("""
                        SELECT id, data::text, execution_id, created_at FROM data_records
                        WHERE workspace_id = :ws AND collection = :c ORDER BY created_at DESC LIMIT 50 OFFSET :o
                        """)
                .param("ws", ws).param("c", collection).param("o", Math.max(page, 0) * 50)
                .query((rs, n) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getObject(1, UUID.class));
                    m.put("data", json.readAny(rs.getString(2)));
                    m.put("executionId", rs.getObject(3, UUID.class));
                    m.put("createdAt", rs.getObject(4, OffsetDateTime.class));
                    return m;
                }).list();
        return Map.of("collections", collections, "items", items);
    }
}
