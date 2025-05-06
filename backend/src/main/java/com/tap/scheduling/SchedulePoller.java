package com.tap.scheduling;

import com.tap.config.AppProperties;
import com.tap.engine.WorkflowEngine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Fires due schedules. Schedule state lives in PostgreSQL, so restarts lose nothing.
 *
 * <p>Order of operations per due schedule: (1) start the run with event id
 * {@code schedule:<slot epoch>}; (2) advance {@code next_run_at} with a conditional update. If the
 * process dies between the two, the next pass starts the same slot again, the unique event id makes
 * that a no-op, and the schedule then advances. Several scheduler nodes are safe for the same reason.
 *
 * <p>Missed slots (the service was down): if a slot is later than the misfire grace period,
 * FIRE_ONCE runs it once and SKIP drops it. Either way, several missed slots collapse into at most
 * one run, and the next slot is computed from "now".
 */
@Component
public class SchedulePoller {

    private static final Logger log = LoggerFactory.getLogger(SchedulePoller.class);

    private final JdbcClient jdbc;
    private final WorkflowEngine engine;
    private final AppProperties props;

    public SchedulePoller(JdbcClient jdbc, WorkflowEngine engine, AppProperties props) {
        this.jdbc = jdbc;
        this.engine = engine;
        this.props = props;
    }

    record Due(UUID scheduleId, UUID workflowId, String kind, String cron, Integer intervalSeconds, OffsetDateTime runAt,
               String timeZone, String misfirePolicy, OffsetDateTime slot) {
    }

    @Scheduled(fixedDelay = 5000, initialDelay = 3000)
    public void tick() {
        if (!props.scheduler().enabled()) {
            return;
        }
        List<Due> due;
        try {
            due = jdbc.sql("""
                            SELECT s.id, s.workflow_id, s.kind, s.cron_expression, s.interval_seconds, s.run_at,
                                   s.time_zone, s.misfire_policy, s.next_run_at
                            FROM schedules s JOIN workflows w ON w.id = s.workflow_id
                            WHERE s.active AND s.next_run_at <= now() AND w.status = 'ENABLED' AND w.deleted_at IS NULL
                            ORDER BY s.next_run_at LIMIT 100
                            """)
                    .query((rs, n) -> new Due(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3),
                            rs.getString(4), (Integer) rs.getObject(5), rs.getObject(6, OffsetDateTime.class),
                            rs.getString(7), rs.getString(8), rs.getObject(9, OffsetDateTime.class)))
                    .list();
        } catch (RuntimeException e) {
            log.warn("Schedule poll failed: {}", e.getMessage());
            return;
        }
        for (Due d : due) {
            try {
                fire(d);
            } catch (RuntimeException e) {
                log.error("Schedule {} failed to fire", d.scheduleId(), e);
            }
        }
    }

    void fire(Due d) {
        Instant now = Instant.now();
        Duration late = Duration.between(d.slot().toInstant(), now);
        boolean withinGrace = late.compareTo(props.engine().misfireGrace()) <= 0;
        boolean run = withinGrace || "FIRE_ONCE".equals(d.misfirePolicy());

        if (run) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("scheduledFor", d.slot().toString());
            payload.put("firedAt", now.toString());
            payload.put("late", !withinGrace);
            payload.put("timeZone", d.timeZone());
            WorkflowEngine.StartResult result = engine.start(d.workflowId(), "SCHEDULE",
                    "schedule:" + d.slot().toEpochSecond(), payload, true);
            if (result.outcome() == WorkflowEngine.StartOutcome.QUOTA_EXCEEDED) {
                log.warn("Scheduled run of workflow {} skipped: monthly execution limit reached", d.workflowId());
            }
        } else {
            log.info("Skipping missed slot {} of workflow {} (misfire policy SKIP)", d.slot(), d.workflowId());
        }

        NextRunCalculator.Spec spec = new NextRunCalculator.Spec(d.kind(), d.cron(), d.intervalSeconds(), d.runAt(), d.timeZone());
        OffsetDateTime next = NextRunCalculator.next(spec, now, d.slot(), true).orElse(null);
        jdbc.sql("""
                        UPDATE schedules SET next_run_at = :n, active = :a,
                            last_run_at = CASE WHEN :ran THEN now() ELSE last_run_at END, updated_at = now()
                        WHERE id = :id AND next_run_at = :slot
                        """)
                .param("n", next).param("a", next != null).param("ran", run)
                .param("id", d.scheduleId()).param("slot", d.slot())
                .update();
    }
}
