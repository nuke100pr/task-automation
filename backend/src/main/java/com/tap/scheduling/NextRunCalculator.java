package com.tap.scheduling;

import org.springframework.scheduling.support.CronExpression;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Locale;
import java.util.Optional;

/**
 * Computes the next fire time of a schedule. Cron expressions are evaluated in the schedule's own
 * time zone (so "09:00 every day" stays 09:00 local time across daylight-saving changes);
 * results are stored in UTC.
 */
public final class NextRunCalculator {

    public record Spec(String kind, String cron, Integer intervalSeconds, OffsetDateTime runAt, String timeZone) {
    }

    private NextRunCalculator() {
    }

    /**
     * @param after          only times strictly after this instant are returned
     * @param lastScheduled  the previous scheduled slot (anchor for intervals); may be null
     * @param alreadyFired   for ONCE schedules: whether the single run has happened
     */
    public static Optional<OffsetDateTime> next(Spec spec, Instant after, OffsetDateTime lastScheduled, boolean alreadyFired) {
        ZoneId zone = ZoneId.of(spec.timeZone() == null ? "UTC" : spec.timeZone());
        switch (spec.kind().toUpperCase(Locale.ROOT)) {
            case "CRON" -> {
                ZonedDateTime next = CronExpression.parse(spec.cron()).next(ZonedDateTime.ofInstant(after, zone));
                return Optional.ofNullable(next).map(z -> z.toOffsetDateTime().withOffsetSameInstant(ZoneOffset.UTC));
            }
            case "INTERVAL" -> {
                Duration step = Duration.ofSeconds(spec.intervalSeconds());
                if (lastScheduled == null) {
                    return Optional.of(OffsetDateTime.ofInstant(after.plus(step), ZoneOffset.UTC));
                }
                Instant anchor = lastScheduled.toInstant();
                long missed = Math.max(0, Duration.between(anchor, after).toSeconds() / step.toSeconds());
                Instant candidate = anchor.plus(step.multipliedBy(missed + 1));
                while (!candidate.isAfter(after)) {
                    candidate = candidate.plus(step);
                }
                return Optional.of(OffsetDateTime.ofInstant(candidate, ZoneOffset.UTC));
            }
            case "ONCE" -> {
                return alreadyFired ? Optional.empty()
                        : Optional.of(spec.runAt().withOffsetSameInstant(ZoneOffset.UTC));
            }
            default -> throw new IllegalArgumentException("Unknown schedule kind " + spec.kind());
        }
    }
}
