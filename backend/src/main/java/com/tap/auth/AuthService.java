package com.tap.auth;

import com.tap.audit.AuditLog;
import com.tap.common.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class AuthService {

    private final JdbcClient jdbc;
    private final PasswordEncoder passwords;
    private final JwtService jwt;
    private final AuditLog audit;
    private final Set<String> adminEmails;
    /** Checked for unknown emails so that they take as long as a wrong password. */
    private final String dummyHash;

    public AuthService(JdbcClient jdbc, PasswordEncoder passwords, JwtService jwt, AuditLog audit,
                       @Value("${app.security.admin-emails:}") String adminEmails) {
        this.jdbc = jdbc;
        this.passwords = passwords;
        this.jwt = jwt;
        this.audit = audit;
        this.adminEmails = Arrays.stream(adminEmails.split(","))
                .map(s -> s.trim().toLowerCase(Locale.ROOT)).filter(s -> !s.isEmpty()).collect(Collectors.toSet());
        this.dummyHash = passwords.encode(UUID.randomUUID().toString());
    }

    public record Session(String token, String expiresAt, Map<String, Object> user) {
    }

    @Transactional
    public Session register(String email, String password, String displayName) {
        String normalized = email.trim().toLowerCase(Locale.ROOT);
        String role = adminEmails.contains(normalized) ? "ADMIN" : "USER";
        UUID userId;
        try {
            userId = jdbc.sql("""
                            INSERT INTO users (email, password_hash, display_name, platform_role)
                            VALUES (:email, :hash, :name, :role) RETURNING id
                            """)
                    .param("email", normalized)
                    .param("hash", passwords.encode(password))
                    .param("name", displayName.trim())
                    .param("role", role)
                    .query(UUID.class).single();
        } catch (DuplicateKeyException e) {
            throw ApiException.conflict("An account with this email already exists");
        }
        UUID workspaceId = jdbc.sql("""
                        INSERT INTO workspaces (name, personal, owner_id) VALUES (:name, TRUE, :owner) RETURNING id
                        """)
                .param("name", displayName.trim() + "'s workspace")
                .param("owner", userId)
                .query(UUID.class).single();
        jdbc.sql("INSERT INTO workspace_members (workspace_id, user_id, role) VALUES (:w, :u, 'OWNER')")
                .param("w", workspaceId).param("u", userId).update();
        audit.record(workspaceId, userId, "user.registered", "user", userId.toString(), null);
        JwtService.IssuedToken token = jwt.issue(userId, normalized, role);
        return new Session(token.token(), token.expiresAt().toString(), profile(userId));
    }

    public Session login(String email, String password) {
        String normalized = email.trim().toLowerCase(Locale.ROOT);
        var row = jdbc.sql("SELECT id, password_hash, platform_role, enabled FROM users WHERE lower(email) = :email")
                .param("email", normalized)
                .query((rs, n) -> new Object[]{rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getBoolean(4)})
                .optional();
        if (row.isEmpty()) {
            passwords.matches(password, dummyHash);
            throw invalidCredentials();
        }
        Object[] r = row.get();
        if (!passwords.matches(password, (String) r[1]) || !(Boolean) r[3]) {
            throw invalidCredentials();
        }
        UUID userId = (UUID) r[0];
        JwtService.IssuedToken token = jwt.issue(userId, normalized, (String) r[2]);
        return new Session(token.token(), token.expiresAt().toString(), profile(userId));
    }

    public Map<String, Object> profile(UUID userId) {
        return jdbc.sql("""
                        SELECT u.id, u.email, u.display_name, u.platform_role, u.created_at,
                               (SELECT w.id FROM workspaces w WHERE w.owner_id = u.id AND w.personal LIMIT 1) AS personal_workspace_id
                        FROM users u WHERE u.id = :id
                        """)
                .param("id", userId)
                .query((rs, n) -> Map.<String, Object>of(
                        "id", rs.getObject("id", UUID.class),
                        "email", rs.getString("email"),
                        "displayName", rs.getString("display_name"),
                        "platformRole", rs.getString("platform_role"),
                        "createdAt", rs.getObject("created_at", java.time.OffsetDateTime.class).toString(),
                        "personalWorkspaceId", String.valueOf(rs.getObject("personal_workspace_id", UUID.class))))
                .optional()
                .orElseThrow(() -> ApiException.notFound("User"));
    }

    @Transactional
    public Map<String, Object> createApiKey(UUID userId, UUID workspaceId, String name) {
        String key = ApiKeys.generate();
        UUID id = jdbc.sql("""
                        INSERT INTO api_credentials (user_id, workspace_id, name, key_prefix, key_hash)
                        VALUES (:u, :w, :name, :prefix, :hash) RETURNING id
                        """)
                .param("u", userId).param("w", workspaceId).param("name", name)
                .param("prefix", key.substring(0, 10)).param("hash", ApiKeys.sha256Hex(key))
                .query(UUID.class).single();
        audit.record(workspaceId, userId, "api_key.created", "api_key", id.toString(), Map.of("name", name));
        return Map.of("id", id, "name", name, "key", key,
                "note", "Store this key now. It will not be shown again.");
    }

    public java.util.List<Map<String, Object>> listApiKeys(UUID userId) {
        return jdbc.sql("""
                        SELECT id, name, key_prefix, workspace_id, last_used_at, revoked, created_at
                        FROM api_credentials WHERE user_id = :u ORDER BY created_at DESC
                        """)
                .param("u", userId)
                .query((rs, n) -> {
                    Map<String, Object> m = new java.util.LinkedHashMap<>();
                    m.put("id", rs.getObject("id", UUID.class));
                    m.put("name", rs.getString("name"));
                    m.put("prefix", rs.getString("key_prefix"));
                    m.put("workspaceId", rs.getObject("workspace_id", UUID.class));
                    m.put("lastUsedAt", rs.getObject("last_used_at", java.time.OffsetDateTime.class));
                    m.put("revoked", rs.getBoolean("revoked"));
                    m.put("createdAt", rs.getObject("created_at", java.time.OffsetDateTime.class));
                    return m;
                }).list();
    }

    public void revokeApiKey(UUID userId, UUID keyId) {
        int n = jdbc.sql("UPDATE api_credentials SET revoked = TRUE WHERE id = :id AND user_id = :u")
                .param("id", keyId).param("u", userId).update();
        if (n == 0) {
            throw ApiException.notFound("API key");
        }
    }

    private static ApiException invalidCredentials() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "invalid_credentials", "Email or password is incorrect");
    }
}
