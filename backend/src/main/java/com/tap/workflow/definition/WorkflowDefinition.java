package com.tap.workflow.definition;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;
import java.util.Map;

/**
 * The versioned, immutable description of a workflow, stored as JSONB in {@code workflow_versions}.
 * For the MVP a workflow is linear: trigger → optional condition → ordered actions.
 * Each action may carry its own condition; when it is false the action is SKIPPED.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record WorkflowDefinition(
        Trigger trigger,
        Map<String, Object> condition,
        List<Action> actions,
        FailurePolicy failurePolicy) {

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Trigger(String type, Schedule schedule, String webhookAuthMode) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Schedule(String kind, String cron, Integer intervalSeconds, String runAt, String timeZone,
                           String misfirePolicy) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Action(String key, String type, Map<String, Object> config, Map<String, Object> condition,
                         Retry retry) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Retry(Integer maxAttempts, Integer initialDelaySeconds, Double multiplier, Integer maxDelaySeconds) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record FailurePolicy(String onActionFailure) {
    }

    public boolean continueOnFailure() {
        return failurePolicy != null && "CONTINUE".equalsIgnoreCase(failurePolicy.onActionFailure());
    }

    public Action action(String key) {
        return actions.stream().filter(a -> a.key().equals(key)).findFirst()
                .orElseThrow(() -> new IllegalStateException("Unknown action " + key));
    }
}
