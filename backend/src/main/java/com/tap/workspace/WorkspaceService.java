package com.tap.workspace;

import com.tap.audit.AuditLog;
import com.tap.auth.AuthUser;
import com.tap.common.ApiException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Tenant isolation lives here: every workspace-scoped request goes through {@link #resolve}, which
 * checks membership and role before any data is read or written.
 */
@Service
public class WorkspaceService {

    public enum Role {
        VIEWER, EDITOR, ADMIN, OWNER;

        public boolean atLeast(Role other) {
            return ordinal() >= other.ordinal();
        }
    }

    private final JdbcClient jdbc;
    private final AuditLog audit;

    public WorkspaceService(JdbcClient jdbc, AuditLog audit) {
        this.jdbc = jdbc;
        this.audit = audit;
    }

    /**
     * Returns the workspace the request acts on, after checking the caller holds at least {@code minRole}.
     * Without an explicit header the caller's personal workspace is used. API keys are pinned to one workspace.
     */
    public UUID resolve(AuthUser user, UUID requested, Role minRole) {
        UUID workspaceId = requested;
        if (user.apiKeyWorkspaceId() != null) {
            if (requested != null && !requested.equals(user.apiKeyWorkspaceId())) {
                throw ApiException.forbidden("This API key is limited to a different workspace");
            }
            workspaceId = user.apiKeyWorkspaceId();
        }
        if (workspaceId == null) {
            workspaceId = jdbc.sql("SELECT id FROM workspaces WHERE owner_id = :u AND personal LIMIT 1")
                    .param("u", user.id()).query(UUID.class).optional()
                    .orElseThrow(() -> ApiException.notFound("Workspace"));
        }
        Role role = roleOf(user.id(), workspaceId)
                .orElseThrow(() -> ApiException.notFound("Workspace"));   // 404, not 403: do not reveal existence
        if (!role.atLeast(minRole)) {
            throw ApiException.forbidden("This action needs the " + minRole.name().toLowerCase(Locale.ROOT) + " role");
        }
        return workspaceId;
    }

    public Optional<Role> roleOf(UUID userId, UUID workspaceId) {
        return jdbc.sql("SELECT role FROM workspace_members WHERE workspace_id = :w AND user_id = :u")
                .param("w", workspaceId).param("u", userId)
                .query(String.class).optional().map(Role::valueOf);
    }

    @Transactional
    public Map<String, Object> create(AuthUser user, String name) {
        UUID id = jdbc.sql("INSERT INTO workspaces (name, owner_id) VALUES (:n, :o) RETURNING id")
                .param("n", name.trim()).param("o", user.id()).query(UUID.class).single();
        jdbc.sql("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES (:w, :u, 'OWNER')")
                .param("w", id).param("u", user.id()).update();
        audit.record(id, user.id(), "workspace.created", "workspace", id.toString(), Map.of("name", name));
        return get(user, id);
    }

    public List<Map<String, Object>> list(AuthUser user) {
        return jdbc.sql("""
                        SELECT w.id, w.name, w.personal, m.role, w.created_at
                        FROM workspaces w JOIN workspace_members m ON m.workspace_id = w.id
                        WHERE m.user_id = :u ORDER BY w.personal DESC, w.created_at
                        """)
                .param("u", user.id())
                .query((rs, n) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getObject("id", UUID.class));
                    m.put("name", rs.getString("name"));
                    m.put("personal", rs.getBoolean("personal"));
                    m.put("role", rs.getString("role"));
                    m.put("createdAt", rs.getObject("created_at", OffsetDateTime.class));
                    return m;
                }).list();
    }

    public Map<String, Object> get(AuthUser user, UUID id) {
        resolve(user, id, Role.VIEWER);
        Map<String, Object> ws = jdbc.sql("""
                        SELECT id, name, personal, monthly_execution_limit, created_at FROM workspaces WHERE id = :id
                        """)
                .param("id", id)
                .query((rs, n) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getObject("id", UUID.class));
                    m.put("name", rs.getString("name"));
                    m.put("personal", rs.getBoolean("personal"));
                    m.put("monthlyExecutionLimit", rs.getInt("monthly_execution_limit"));
                    m.put("createdAt", rs.getObject("created_at", OffsetDateTime.class));
                    return m;
                }).single();
        ws.put("members", jdbc.sql("""
                        SELECT u.id, u.email, u.display_name, m.role FROM workspace_members m
                        JOIN users u ON u.id = m.user_id WHERE m.workspace_id = :w ORDER BY m.joined_at
                        """)
                .param("w", id)
                .query((rs, n) -> Map.of(
                        "userId", rs.getObject("id", UUID.class),
                        "email", rs.getString("email"),
                        "displayName", rs.getString("display_name"),
                        "role", rs.getString("role"))).list());
        return ws;
    }

    @Transactional
    public void addMember(AuthUser user, UUID workspaceId, String email, Role role) {
        resolve(user, workspaceId, Role.ADMIN);
        if (role == Role.OWNER) {
            throw ApiException.badRequest("A workspace has exactly one owner");
        }
        UUID memberId = jdbc.sql("SELECT id FROM users WHERE lower(email) = :e")
                .param("e", email.trim().toLowerCase(Locale.ROOT)).query(UUID.class).optional()
                .orElseThrow(() -> ApiException.notFound("User"));
        try {
            jdbc.sql("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES (:w, :u, :r)")
                    .param("w", workspaceId).param("u", memberId).param("r", role.name()).update();
        } catch (DuplicateKeyException e) {
            throw ApiException.conflict("User is already a member");
        }
        audit.record(workspaceId, user.id(), "workspace.member_added", "user", memberId.toString(),
                Map.of("role", role.name()));
    }
}
