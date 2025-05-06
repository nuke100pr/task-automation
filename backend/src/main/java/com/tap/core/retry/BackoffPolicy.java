package com.tap.core.retry;

import java.time.Duration;
import java.util.random.RandomGenerator;

/**
 * Exponential backoff with jitter: delay(n) = min(max, initial * multiplier^(n-1)) * (1 ± jitter).
 * Jitter spreads retries out so many failed actions do not hit an external service at the same instant.
 */
public record BackoffPolicy(int maxAttempts, Duration initialDelay, double multiplier, Duration maxDelay, double jitter) {

    public static final BackoffPolicy DEFAULT = new BackoffPolicy(3, Duration.ofSeconds(10), 2.0, Duration.ofMinutes(10), 0.2);

    public BackoffPolicy {
        if (maxAttempts < 1 || maxAttempts > 10) {
            throw new IllegalArgumentException("maxAttempts must be between 1 and 10");
        }
        if (initialDelay.isNegative() || initialDelay.isZero()) {
            throw new IllegalArgumentException("initialDelay must be positive");
        }
        if (multiplier < 1.0 || multiplier > 10.0) {
            throw new IllegalArgumentException("multiplier must be between 1 and 10");
        }
        if (maxDelay.compareTo(initialDelay) < 0) {
            throw new IllegalArgumentException("maxDelay must be >= initialDelay");
        }
        if (jitter < 0 || jitter >= 1) {
            throw new IllegalArgumentException("jitter must be in [0, 1)");
        }
    }

    public static BackoffPolicy of(Integer maxAttempts, Integer initialDelaySeconds, Double multiplier, Integer maxDelaySeconds) {
        return new BackoffPolicy(
                maxAttempts != null ? maxAttempts : DEFAULT.maxAttempts,
                initialDelaySeconds != null ? Duration.ofSeconds(initialDelaySeconds) : DEFAULT.initialDelay,
                multiplier != null ? multiplier : DEFAULT.multiplier,
                maxDelaySeconds != null ? Duration.ofSeconds(maxDelaySeconds) : DEFAULT.maxDelay,
                DEFAULT.jitter);
    }

    /** True when another attempt is allowed after {@code attemptsMade} attempts. */
    public boolean hasAttemptsLeft(int attemptsMade) {
        return attemptsMade < maxAttempts;
    }

    /** Delay before the retry that follows failed attempt number {@code failedAttempt} (1-based). */
    public Duration delayAfter(int failedAttempt, RandomGenerator random) {
        double base = initialDelay.toMillis() * Math.pow(multiplier, Math.max(0, failedAttempt - 1));
        double capped = Math.min(base, maxDelay.toMillis());
        double factor = 1.0 + (jitter == 0 ? 0 : (random.nextDouble() * 2 - 1) * jitter);
        return Duration.ofMillis(Math.max(1, Math.round(capped * factor)));
    }
}
