package com.tap.actions;

/**
 * Failure of an action, categorised so the engine knows whether to retry.
 * RETRYABLE: temporary (5xx, 429, network). PERMANENT: retrying cannot help (4xx, bad config).
 * TIMEOUT: the call took too long; retried like RETRYABLE.
 */
public class ActionException extends RuntimeException {

    public enum Category { RETRYABLE, PERMANENT, TIMEOUT }

    private final Category category;

    public ActionException(Category category, String message) {
        super(message);
        this.category = category;
    }

    public ActionException(Category category, String message, Throwable cause) {
        super(message, cause);
        this.category = category;
    }

    public Category category() {
        return category;
    }

    public boolean retryable() {
        return category != Category.PERMANENT;
    }

    public static ActionException permanent(String message) {
        return new ActionException(Category.PERMANENT, message);
    }

    public static ActionException retryable(String message) {
        return new ActionException(Category.RETRYABLE, message);
    }
}
