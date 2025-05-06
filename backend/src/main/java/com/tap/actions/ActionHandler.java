package com.tap.actions;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * One kind of workflow step. Adding an integration means adding one implementation of this
 * interface; the engine, worker and validator pick it up through {@link ActionRegistry}.
 */
public interface ActionHandler {

    /** Upper-case type name used in workflow definitions, e.g. {@code EMAIL}. */
    String type();

    /** Static checks of the (unrendered) configuration when a workflow is saved. Empty list means valid. */
    List<String> validate(Map<String, Object> config);

    /**
     * Performs the action. Implementations must be safe to call more than once for the same
     * {@code actionExecutionId}: messages are delivered at least once.
     */
    Map<String, Object> execute(Invocation invocation);

    record Invocation(UUID workspaceId, UUID executionId, UUID actionExecutionId, int attempt, String actionKey,
                      Map<String, Object> config) {

        /** Stable across retries of the same action, so external services can de-duplicate. */
        public String idempotencyKey() {
            return actionExecutionId.toString();
        }
    }

    static String string(Map<String, Object> config, String key) {
        Object v = config == null ? null : config.get(key);
        return v == null ? null : String.valueOf(v);
    }
}
