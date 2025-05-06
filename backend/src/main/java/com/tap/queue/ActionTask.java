package com.tap.queue;

import java.util.UUID;

/**
 * The message put on the task queue. It carries only identifiers: the worker reads the current
 * state from PostgreSQL, so a stale or duplicated message can never carry stale data.
 */
public record ActionTask(UUID executionId, UUID actionExecutionId, String actionType) {
}
