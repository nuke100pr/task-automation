package com.tap.integrations;

import com.tap.actions.ActionException;
import com.tap.audit.AuditLog;
import com.tap.auth.AuthUser;
import com.tap.common.ApiException;
import com.tap.common.CredentialCipher;
import com.tap.common.Json;
import com.tap.workspace.WorkspaceService;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Stores credentials for external services, encrypted with AES-GCM. The API never returns a
 * secret after it is saved; workflows reference a connection by name and the worker decrypts it
 * only at the moment of the call.
 */
@Service
public class IntegrationService {

    private final JdbcClient jdbc;
    private final CredentialCipher cipher;
    private final Json json;
    private final WorkspaceService workspaces;
    private final AuditLog audit;

    public IntegrationService(JdbcClient jdbc, CredentialCipher cipher, Json json, WorkspaceService workspaces,
                              AuditLog audit) {
        this.jdbc = jdbc;
        this.cipher = cipher;
        this.json = json;
        this.workspaces = workspaces;
        this.audit = audit;
    }

    public record CreateRequest(String name, String kind, String baseUrl, Map<String, String> secret) {
    }

    public Map<String, Object> create(AuthUser user, UUID workspaceHeader, CreateRequest req) {
        UUID ws = workspaces.resolve(user, workspaceHeader, WorkspaceService.Role.EDITOR);
        Map<String, String> secret = req.secret() == null ? Map.of() : req.secret();
        switch (req.kind()) {
            case "HTTP_BEARER" -> require(secret, "token");
            case "HTTP_BASIC" -> {
                require(secret, "username");
                require(secret, "password");
            }
            case "HTTP_HEADER" -> {
                require(secret, "header");
                require(secret, "value");
            }
            default -> throw ApiException.badRequest("kind must be HTTP_BEARER, HTTP_BASIC or HTTP_HEADER");
        }
        UUID id;
        try {
            id = jdbc.sql("""
                            INSERT INTO integration_connections (workspace_id, name, kind, base_url, secret_enc, created_by)
                            VALUES (:w, :n, :k, :u, :s, :c) RETURNING id
                            """)
                    .param("w", ws).param("n", req.name().trim()).param("k", req.kind()).param("u", req.baseUrl())
                    .param("s", cipher.encrypt(json.write(secret))).param("c", user.id())
                    .query(UUID.class).single();
        } catch (DuplicateKeyException e) {
            throw ApiException.conflict("A connection with this name already exists");
        }
        audit.record(ws, user.id(), "integration.created", "integration", id.toString(),
                Map.of("name", req.name(), "kind", req.kind()));
        return Map.of("id", id, "name", req.name().trim(), "kind", req.kind());
    }

    public List<Map<String, Object>> list(AuthUser user, UUID workspaceHeader) {
        UUID ws = workspaces.resolve(user, workspaceHeader, WorkspaceService.Role.VIEWER);
        return jdbc.sql("""
                        SELECT id, name, kind, base_url, created_at FROM integration_connections
                        WHERE workspace_id = :w ORDER BY name
                        """)
                .param("w", ws)
                .query((rs, n) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getObject("id", UUID.class));
                    m.put("name", rs.getString("name"));
                    m.put("kind", rs.getString("kind"));
                    m.put("baseUrl", rs.getString("base_url"));
                    m.put("createdAt", rs.getObject("created_at", OffsetDateTime.class));
                    m.put("secret", "***");
                    return m;
                }).list();
    }

    public void delete(AuthUser user, UUID workspaceHeader, UUID id) {
        UUID ws = workspaces.resolve(user, workspaceHeader, WorkspaceService.Role.EDITOR);
        int n = jdbc.sql("DELETE FROM integration_connections WHERE id = :id AND workspace_id = :w")
                .param("id", id).param("w", ws).update();
        if (n == 0) {
            throw ApiException.notFound("Integration");
        }
        audit.record(ws, user.id(), "integration.deleted", "integration", id.toString(), null);
    }

    /** Called by the worker. Returns the HTTP headers that authenticate against the named connection. */
    public Map<String, String> authHeaders(UUID workspaceId, String name) {
        var row = jdbc.sql("SELECT kind, secret_enc FROM integration_connections WHERE workspace_id = :w AND name = :n")
                .param("w", workspaceId).param("n", name)
                .query((rs, i) -> new String[]{rs.getString(1), rs.getString(2)})
                .optional()
                .orElseThrow(() -> ActionException.permanent("Integration connection '" + name + "' does not exist"));
        Map<String, Object> secret = json.readMap(cipher.decrypt(row[1]));
        return switch (row[0]) {
            case "HTTP_BEARER" -> Map.of("Authorization", "Bearer " + secret.get("token"));
            case "HTTP_BASIC" -> Map.of("Authorization", "Basic " + Base64.getEncoder().encodeToString(
                    (secret.get("username") + ":" + secret.get("password")).getBytes(StandardCharsets.UTF_8)));
            case "HTTP_HEADER" -> Map.of(String.valueOf(secret.get("header")), String.valueOf(secret.get("value")));
            default -> throw ActionException.permanent("Connection kind " + row[0] + " cannot be used for HTTP");
        };
    }

    private static void require(Map<String, String> secret, String field) {
        String v = secret.get(field);
        if (v == null || v.isBlank()) {
            throw ApiException.badRequest("secret." + field + " is required");
        }
    }
}
