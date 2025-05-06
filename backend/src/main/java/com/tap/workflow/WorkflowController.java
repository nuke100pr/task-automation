package com.tap.workflow;

import com.tap.auth.AuthUser;
import com.tap.common.Json;
import com.tap.workflow.definition.WorkflowDefinition;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
public class WorkflowController {

    private static final String WS = "X-Workspace-Id";

    private final WorkflowService workflows;
    private final JdbcClient jdbc;
    private final Json json;

    public WorkflowController(WorkflowService workflows, JdbcClient jdbc, Json json) {
        this.workflows = workflows;
        this.jdbc = jdbc;
        this.json = json;
    }

    public record SaveWorkflow(@NotBlank @Size(max = 160) String name,
                               @Size(max = 2000) String description,
                               @NotNull WorkflowDefinition definition,
                               Long lockVersion) {
        WorkflowService.SaveRequest toRequest() {
            return new WorkflowService.SaveRequest(name, description, definition, lockVersion);
        }
    }

    public record FromTemplate(@NotBlank String templateSlug, @Size(max = 160) String name) {
    }

    @PostMapping("/workflows")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> create(@Valid @RequestBody SaveWorkflow req, @RequestHeader(value = WS, required = false) UUID ws) {
        return workflows.create(AuthUser.current(), ws, req.toRequest());
    }

    @GetMapping("/workflows")
    public Map<String, Object> list(@RequestHeader(value = WS, required = false) UUID ws,
                                    @RequestParam(defaultValue = "0") int page,
                                    @RequestParam(defaultValue = "20") int size) {
        return workflows.list(AuthUser.current(), ws, page, size);
    }

    @GetMapping("/workflows/{id}")
    public Map<String, Object> get(@PathVariable UUID id) {
        return workflows.get(AuthUser.current(), id);
    }

    @GetMapping("/workflows/{id}/versions")
    public List<Map<String, Object>> versions(@PathVariable UUID id) {
        return workflows.versions(AuthUser.current(), id);
    }

    @PutMapping("/workflows/{id}")
    public Map<String, Object> update(@PathVariable UUID id, @Valid @RequestBody SaveWorkflow req) {
        return workflows.update(AuthUser.current(), id, req.toRequest());
    }

    @DeleteMapping("/workflows/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable UUID id) {
        workflows.delete(AuthUser.current(), id);
    }

    @PostMapping("/workflows/{id}/enable")
    public Map<String, Object> enable(@PathVariable UUID id) {
        return workflows.setEnabled(AuthUser.current(), id, true);
    }

    @PostMapping("/workflows/{id}/disable")
    public Map<String, Object> disable(@PathVariable UUID id) {
        return workflows.setEnabled(AuthUser.current(), id, false);
    }

    @PostMapping("/workflows/{id}/webhook/rotate-secret")
    public Map<String, Object> rotate(@PathVariable UUID id) {
        return workflows.rotateWebhookSecret(AuthUser.current(), id);
    }

    /** Runs a workflow immediately with the given JSON as its trigger payload. */
    @PostMapping("/workflows/{id}/run")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, Object> run(@PathVariable UUID id,
                                   @RequestBody(required = false) Map<String, Object> payload,
                                   @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        return workflows.runNow(AuthUser.current(), id, payload == null ? Map.of() : payload, idempotencyKey);
    }

    @PostMapping("/workflows/from-template")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> fromTemplate(@Valid @RequestBody FromTemplate req,
                                            @RequestHeader(value = WS, required = false) UUID ws) {
        return workflows.createFromTemplate(AuthUser.current(), ws, req.templateSlug(), req.name());
    }

    @GetMapping("/templates")
    public List<Map<String, Object>> templates() {
        return jdbc.sql("""
                        SELECT slug, name, description, category, definition::text FROM workflow_templates
                        WHERE published ORDER BY category, name
                        """)
                .query((rs, n) -> Map.<String, Object>of(
                        "slug", rs.getString(1),
                        "name", rs.getString(2),
                        "description", rs.getString(3),
                        "category", rs.getString(4),
                        "definition", json.readMap(rs.getString(5))))
                .list();
    }
}
