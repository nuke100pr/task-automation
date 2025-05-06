package com.tap.core.conditions;

/** Thrown when a condition definition is malformed. */
public class ConditionException extends RuntimeException {
    public ConditionException(String message) {
        super(message);
    }
}
