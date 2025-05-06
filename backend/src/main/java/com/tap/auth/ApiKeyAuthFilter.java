package com.tap.auth;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Authenticates {@code X-API-Key: tap_...} headers for developer integrations.
 * Only the SHA-256 hash of a key is stored, so a database leak does not reveal keys.
 * Not a Spring bean on purpose: it is added to the security chain only, not to the servlet chain.
 */
public class ApiKeyAuthFilter extends OncePerRequestFilter {

    public static final String HEADER = "X-API-Key";

    private final JdbcClient jdbc;

    public ApiKeyAuthFilter(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String key = request.getHeader(HEADER);
        if (key == null || key.isBlank()) {
            chain.doFilter(request, response);
            return;
        }
        Optional<AuthUser> user = lookup(key.trim());
        if (user.isEmpty()) {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            response.setContentType("application/json");
            response.getWriter().write("{\"error\":{\"code\":\"invalid_api_key\",\"message\":\"API key is invalid or revoked\"}}");
            return;
        }
        AuthUser u = user.get();
        var auth = new UsernamePasswordAuthenticationToken(u, null,
                List.of(new SimpleGrantedAuthority("ROLE_" + u.platformRole()), new SimpleGrantedAuthority("SCOPE_api_key")));
        SecurityContextHolder.getContext().setAuthentication(auth);
        try {
            chain.doFilter(request, response);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private Optional<AuthUser> lookup(String key) {
        String hash = ApiKeys.sha256Hex(key);
        Optional<AuthUser> user = jdbc.sql("""
                        SELECT u.id, u.email, u.platform_role, k.workspace_id
                        FROM api_credentials k
                        JOIN users u ON u.id = k.user_id
                        JOIN workspace_members m ON m.workspace_id = k.workspace_id AND m.user_id = u.id
                        WHERE k.key_hash = :hash AND NOT k.revoked AND u.enabled
                        """)
                .param("hash", hash)
                .query((rs, n) -> new AuthUser(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                        rs.getObject(4, UUID.class)))
                .optional();
        user.ifPresent(u -> jdbc.sql("UPDATE api_credentials SET last_used_at = now() WHERE key_hash = :hash")
                .param("hash", hash).update());
        return user;
    }
}
