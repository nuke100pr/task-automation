package com.tap.core.state;

import java.util.EnumSet;
import java.util.Set;

/** Lifecycle of one action inside a run. */
public enum ActionStatus {
    PENDING, RUNNING, COMPLETED, FAILED, RETRYING, SKIPPED;

    public Set<ActionStatus> allowedNext() {
        return switch (this) {
            case PENDING -> EnumSet.of(RUNNING, SKIPPED, FAILED);
            case RUNNING -> EnumSet.of(COMPLETED, FAILED, RETRYING, SKIPPED);
            case RETRYING -> EnumSet.of(RUNNING, FAILED, SKIPPED);
            case FAILED -> EnumSet.of(PENDING);          // manual retry
            case SKIPPED -> EnumSet.of(PENDING);         // manual retry of a run stopped early
            case COMPLETED -> EnumSet.noneOf(ActionStatus.class);
        };
    }

    public boolean canTransitionTo(ActionStatus next) {
        return allowedNext().contains(next);
    }

    public boolean isDone() {
        return this == COMPLETED || this == SKIPPED || this == FAILED;
    }

    public static Set<ActionStatus> predecessors(ActionStatus target) {
        Set<ActionStatus> result = EnumSet.noneOf(ActionStatus.class);
        for (ActionStatus s : values()) {
            if (s.canTransitionTo(target)) {
                result.add(s);
            }
        }
        return result;
    }
}
