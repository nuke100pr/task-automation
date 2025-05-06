package com.tap.auth;

import com.tap.workspace.WorkspaceService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
public class AuthController {

    private final AuthService auth;
    private final JwtService jwt;
    private final WorkspaceService workspaces;

    public AuthController(AuthService auth, JwtService jwt, WorkspaceService workspaces) {
        this.auth = auth;
        this.jwt = jwt;
        this.workspaces = workspaces;
    }

    public record RegisterRequest(@NotBlank @Email @Size(max = 320) String email,
                                  @NotBlank @Size(min = 8, max = 128) String password,
                                  @NotBlank @Size(max = 120) String displayName) {
    }

    public record LoginRequest(@NotBlank String email, @NotBlank String password) {
    }

    public record ApiKeyRequest(@NotBlank @Size(max = 120) String name) {
    }

    @PostMapping("/auth/register")
    @ResponseStatus(HttpStatus.CREATED)
    public AuthService.Session register(@Valid @RequestBody RegisterRequest req) {
        return auth.register(req.email(), req.password(), req.displayName());
    }

    @PostMapping("/auth/login")
    public AuthService.Session login(@Valid @RequestBody LoginRequest req) {
        return auth.login(req.email(), req.password());
    }

    @PostMapping("/auth/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void logout(Authentication authentication) {
        if (authentication != null && authentication.getCredentials() instanceof Jwt token) {
            jwt.revoke(token);
        }
    }

    @GetMapping("/auth/me")
    public Map<String, Object> me() {
        return auth.profile(AuthUser.current().id());
    }

    @PostMapping("/auth/api-keys")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> createApiKey(@Valid @RequestBody ApiKeyRequest req,
                                            @RequestHeader(value = "X-Workspace-Id", required = false) UUID workspaceHeader) {
        AuthUser user = AuthUser.current();
        UUID workspaceId = workspaces.resolve(user, workspaceHeader, WorkspaceService.Role.ADMIN);
        return auth.createApiKey(user.id(), workspaceId, req.name());
    }

    @GetMapping("/auth/api-keys")
    public List<Map<String, Object>> listApiKeys() {
        return auth.listApiKeys(AuthUser.current().id());
    }

    @DeleteMapping("/auth/api-keys/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revokeApiKey(@PathVariable UUID id) {
        auth.revokeApiKey(AuthUser.current().id(), id);
    }
}
