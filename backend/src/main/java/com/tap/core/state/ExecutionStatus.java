package com.tap.core.state;

import java.util.EnumSet;
import java.util.Set;

/** Lifecycle of a workflow run. Transitions are enforced here and, through {@link #predecessors}, in SQL. */
public enum ExecutionStatus {
    PENDING, RUNNING, WAITING, COMPLETED, FAILED, CANCELLED;

    public Set<ExecutionStatus> allowedNext() {
        return switch (this) {
            case PENDING -> EnumSet.of(RUNNING, FAILED, CANCELLED);
            case RUNNING -> EnumSet.of(WAITING, COMPLETED, FAILED, CANCELLED);
            case WAITING -> EnumSet.of(RUNNING, FAILED, CANCELLED);
            case FAILED -> EnumSet.of(RUNNING);          // manual retry
            case COMPLETED, CANCELLED -> EnumSet.noneOf(ExecutionStatus.class);
        };
    }

    public boolean canTransitionTo(ExecutionStatus next) {
        return allowedNext().contains(next);
    }

    public boolean isTerminal() {
        return this == COMPLETED || this == CANCELLED;
    }

    public boolean isActive() {
        return this == PENDING || this == RUNNING || this == WAITING;
    }

    /** All states from which {@code target} may be entered. */
    public static Set<ExecutionStatus> predecessors(ExecutionStatus target) {
        Set<ExecutionStatus> result = EnumSet.noneOf(ExecutionStatus.class);
        for (ExecutionStatus s : values()) {
            if (s.canTransitionTo(target)) {
                result.add(s);
            }
        }
        return result;
    }
}
