package com.tap.workspace;

import com.tap.auth.AuthUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
public class WorkspaceController {

    private final WorkspaceService workspaces;

    public WorkspaceController(WorkspaceService workspaces) {
        this.workspaces = workspaces;
    }

    public record CreateWorkspace(@NotBlank @Size(max = 120) String name) {
    }

    public record AddMember(@NotBlank @Email String email, @NotNull WorkspaceService.Role role) {
    }

    @PostMapping("/workspaces")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> create(@Valid @RequestBody CreateWorkspace req) {
        return workspaces.create(AuthUser.current(), req.name());
    }

    @GetMapping("/workspaces")
    public List<Map<String, Object>> list() {
        return workspaces.list(AuthUser.current());
    }

    @GetMapping("/workspaces/{id}")
    public Map<String, Object> get(@PathVariable UUID id) {
        return workspaces.get(AuthUser.current(), id);
    }

    @PostMapping("/workspaces/{id}/members")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void addMember(@PathVariable UUID id, @Valid @RequestBody AddMember req) {
        workspaces.addMember(AuthUser.current(), id, req.email(), req.role());
    }
}
