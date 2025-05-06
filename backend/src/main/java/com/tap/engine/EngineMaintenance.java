package com.tap.engine;

import com.tap.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

/**
 * Self-healing loop that makes the engine crash-safe. Every few seconds it looks for work that
 * should have moved but did not, and nudges it:
 * <ol>
 *   <li>retries whose backoff has elapsed → re-published;</li>
 *   <li>PENDING actions whose message was lost or never sent (e.g. crash between commit and
 *       publish) or that were held back by the concurrency limit → re-published;</li>
 *   <li>RUNNING actions whose worker vanished → treated as a TIMEOUT failure (and retried);</li>
 *   <li>DELAY steps whose time has come → completed;</li>
 *   <li>runs older than the maximum duration → failed.</li>
 * </ol>
 * Candidates are found with plain selects; each one is then handled in its own transaction that
 * re-checks the state under the run's row lock. Several scheduler nodes can therefore run this at
 * once: the worst case is a duplicate queue message, which the worker's claim step discards.
 */
@Component
public class EngineMaintenance {

    private static final Logger log = LoggerFactory.getLogger(EngineMaintenance.class);
    private static final int BATCH = 200;

    private final JdbcClient jdbc;
    private final WorkflowEngine engine;
    private final AppProperties props;

    public EngineMaintenance(JdbcClient jdbc, WorkflowEngine engine, AppProperties props) {
        this.jdbc = jdbc;
        this.engine = engine;
        this.props = props;
    }

    private record Candidate(UUID executionId, UUID actionId, String type) {
    }

    @Scheduled(fixedDelayString = "${app.engine.poll-interval-ms:2000}", initialDelay = 5000)
    public void tick() {
        if (!props.scheduler().enabled()) {
            return;
        }
        try {
            dueRetries();
            stalePending();
            dueDelays();
            lostWorkers();
            overdueRuns();
        } catch (RuntimeException e) {
            log.warn("Engine maintenance pass failed: {}", e.getMessage());
        }
    }

    void dueRetries() {
        for (Candidate c : candidates("""
                SELECT execution_id, id, action_type FROM action_executions
                WHERE status = 'RETRYING' AND due_at <= now() ORDER BY due_at LIMIT :n
                """)) {
            safely(() -> engine.redispatch(c.executionId(), c.actionId(), c.type(), true));
        }
    }

    void stalePending() {
        for (Candidate c : candidates("""
                SELECT a.execution_id, a.id, a.action_type FROM action_executions a
                JOIN workflow_executions e ON e.id = a.execution_id
                WHERE a.status = 'PENDING' AND e.status = 'RUNNING' AND a.action_type <> 'DELAY'
                  AND ((a.dispatched_at IS NOT NULL AND a.dispatched_at < now() - make_interval(secs => %d))
                       OR (a.dispatched_at IS NULL AND a.due_at IS NOT NULL AND a.due_at <= now()))
                LIMIT :n
                """.formatted(props.engine().redispatchAfter().toSeconds()))) {
            safely(() -> engine.redispatch(c.executionId(), c.actionId(), c.type(), false));
        }
    }

    void dueDelays() {
        for (Candidate c : candidates("""
                SELECT execution_id, id, action_type FROM action_executions
                WHERE status = 'RUNNING' AND action_type = 'DELAY' AND due_at <= now() ORDER BY due_at LIMIT :n
                """)) {
            safely(() -> engine.finishDelay(c.executionId(), c.actionId()));
        }
    }

    void lostWorkers() {
        for (Candidate c : candidates("""
                SELECT execution_id, id, action_type FROM action_executions
                WHERE status = 'RUNNING' AND action_type <> 'DELAY' AND due_at <= now() LIMIT :n
                """)) {
            log.warn("Action {} had no result before its lease expired; treating as timeout", c.actionId());
            safely(() -> engine.timeOutRunningAction(c.executionId(), c.actionId()));
        }
    }

    void overdueRuns() {
        List<UUID> ids = jdbc.sql("""
                        SELECT id FROM workflow_executions
                        WHERE status IN ('PENDING', 'RUNNING', 'WAITING') AND created_at < now() - make_interval(secs => :s)
                        LIMIT :n
                        """)
                .param("s", (double) props.limits().maxExecutionDuration().toSeconds()).param("n", BATCH)
                .query(UUID.class).list();
        for (UUID id : ids) {
            safely(() -> engine.timeOutExecution(id));
        }
    }

    private List<Candidate> candidates(String sql) {
        return jdbc.sql(sql).param("n", BATCH)
                .query((rs, i) -> new Candidate(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3)))
                .list();
    }

    private static void safely(Runnable r) {
        try {
            r.run();
        } catch (RuntimeException e) {
            log.warn("Maintenance step failed: {}", e.getMessage());
        }
    }
}
