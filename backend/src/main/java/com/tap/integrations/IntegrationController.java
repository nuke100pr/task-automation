package com.tap.integrations;

import com.tap.auth.AuthUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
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
public class IntegrationController {

    private final IntegrationService integrations;

    public IntegrationController(IntegrationService integrations) {
        this.integrations = integrations;
    }

    public record CreateIntegration(@NotBlank @Size(max = 120) @Pattern(regexp = "[A-Za-z0-9 _.-]+") String name,
                                    @NotBlank String kind,
                                    @Size(max = 2048) String baseUrl,
                                    Map<String, String> secret) {
    }

    @PostMapping("/integrations")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> create(@Valid @RequestBody CreateIntegration req,
                                      @RequestHeader(value = "X-Workspace-Id", required = false) UUID ws) {
        return integrations.create(AuthUser.current(), ws,
                new IntegrationService.CreateRequest(req.name(), req.kind(), req.baseUrl(), req.secret()));
    }

    @GetMapping("/integrations")
    public List<Map<String, Object>> list(@RequestHeader(value = "X-Workspace-Id", required = false) UUID ws) {
        return integrations.list(AuthUser.current(), ws);
    }

    @DeleteMapping("/integrations/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable UUID id, @RequestHeader(value = "X-Workspace-Id", required = false) UUID ws) {
        integrations.delete(AuthUser.current(), ws, id);
    }
}
