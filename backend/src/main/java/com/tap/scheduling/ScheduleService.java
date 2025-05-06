package com.tap.scheduling;

import com.tap.workflow.definition.WorkflowDefinition;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Locale;
import java.util.UUID;

/** Keeps the {@code schedules} row in step with a workflow's current definition and status. */
@Service
public class ScheduleService {

    private final JdbcClient jdbc;

    public ScheduleService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void sync(UUID workflowId, WorkflowDefinition def, boolean enabled) {
        WorkflowDefinition.Trigger t = def.trigger();
        if (!"SCHEDULE".equals(t.type())) {
            jdbc.sql("DELETE FROM schedules WHERE workflow_id = :w").param("w", workflowId).update();
            return;
        }
        WorkflowDefinition.Schedule s = t.schedule();
        String kind = s.kind().toUpperCase(Locale.ROOT);
        OffsetDateTime runAt = "ONCE".equals(kind) ? OffsetDateTime.parse(s.runAt()) : null;
        String zone = s.timeZone() == null ? "UTC" : s.timeZone();
        NextRunCalculator.Spec spec = new NextRunCalculator.Spec(kind, s.cron(), s.intervalSeconds(), runAt, zone);
        OffsetDateTime next = enabled ? NextRunCalculator.next(spec, Instant.now(), null, false).orElse(null) : null;

        jdbc.sql("""
                        INSERT INTO schedules (workflow_id, kind, cron_expression, interval_seconds, run_at, time_zone,
                                               misfire_policy, next_run_at, active, updated_at)
                        VALUES (:w, :k, :c, :i, :r, :z, :m, :n, :a, now())
                        ON CONFLICT (workflow_id) DO UPDATE SET
                            kind = EXCLUDED.kind, cron_expression = EXCLUDED.cron_expression,
                            interval_seconds = EXCLUDED.interval_seconds, run_at = EXCLUDED.run_at,
                            time_zone = EXCLUDED.time_zone, misfire_policy = EXCLUDED.misfire_policy,
                            next_run_at = EXCLUDED.next_run_at, active = EXCLUDED.active, updated_at = now()
                        """)
                .param("w", workflowId).param("k", kind).param("c", s.cron()).param("i", s.intervalSeconds())
                .param("r", runAt).param("z", zone)
                .param("m", s.misfirePolicy() == null ? "FIRE_ONCE" : s.misfirePolicy())
                .param("n", next).param("a", enabled && next != null)
                .update();
    }

    public void deactivate(UUID workflowId) {
        jdbc.sql("UPDATE schedules SET active = FALSE, next_run_at = NULL, updated_at = now() WHERE workflow_id = :w")
                .param("w", workflowId).update();
    }
}
