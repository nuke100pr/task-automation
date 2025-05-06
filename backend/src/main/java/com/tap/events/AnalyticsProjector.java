package com.tap.events;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

/**
 * Builds the per-workflow daily statistics behind the dashboard from lifecycle events.
 * Idempotent: the event id is recorded in {@code processed_events} in the same transaction, so a
 * redelivered event is ignored.
 */
@Component
public class AnalyticsProjector {

    private static final String CONSUMER = "analytics";

    private final JdbcClient jdbc;

    public AnalyticsProjector(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public void apply(EventEnvelope event) {
        int fresh = jdbc.sql("INSERT INTO processed_events (consumer, event_id) VALUES (:c, :e) ON CONFLICT DO NOTHING")
                .param("c", CONSUMER).param("e", event.eventId()).update();
        if (fresh == 0) {
            return;
        }
        String type = event.type();
        if (!type.equals("workflow.completed") && !type.equals("workflow.failed") && !type.equals("workflow.cancelled")) {
            return;
        }
        Object wf = event.payload().get("workflowId");
        if (wf == null) {
            return;
        }
        LocalDate day = parseDay(event.payload().get("occurredAt"));
        long duration = event.payload().get("durationMs") instanceof Number n ? n.longValue() : 0L;
        jdbc.sql("""
                        INSERT INTO workflow_daily_stats (workflow_id, day, runs, succeeded, failed, total_duration_ms)
                        VALUES (:w, :d, 1, :s, :f, :ms)
                        ON CONFLICT (workflow_id, day) DO UPDATE SET
                            runs = workflow_daily_stats.runs + 1,
                            succeeded = workflow_daily_stats.succeeded + EXCLUDED.succeeded,
                            failed = workflow_daily_stats.failed + EXCLUDED.failed,
                            total_duration_ms = workflow_daily_stats.total_duration_ms + EXCLUDED.total_duration_ms
                        """)
                .param("w", UUID.fromString(String.valueOf(wf))).param("d", day)
                .param("s", type.equals("workflow.completed") ? 1 : 0)
                .param("f", type.equals("workflow.failed") ? 1 : 0)
                .param("ms", duration)
                .update();
    }

    private static LocalDate parseDay(Object occurredAt) {
        try {
            return OffsetDateTime.parse(String.valueOf(occurredAt)).withOffsetSameInstant(ZoneOffset.UTC).toLocalDate();
        } catch (RuntimeException e) {
            return LocalDate.now(ZoneOffset.UTC);
        }
    }
}
