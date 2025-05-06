package com.tap.auth;

import com.tap.common.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.UUID;

/**
 * The authenticated principal. {@code apiKeyWorkspaceId} is set when the request used a developer
 * API key; such requests are confined to that one workspace.
 */
public record AuthUser(UUID id, String email, String platformRole, UUID apiKeyWorkspaceId) {

    public boolean isAdmin() {
        return "ADMIN".equals(platformRole);
    }

    public static AuthUser current() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof AuthUser user) {
            return user;
        }
        throw new ApiException(HttpStatus.UNAUTHORIZED, "unauthenticated", "Authentication required");
    }
}
