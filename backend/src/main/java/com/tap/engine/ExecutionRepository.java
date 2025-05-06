package com.tap.engine;

import com.tap.core.state.ActionStatus;
import com.tap.core.state.ExecutionStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * All SQL for executions. State changes are conditional updates
 * ({@code ... WHERE status IN (allowed predecessors)}), so two workers or a worker and the
 * sweeper can never both move the same row: whoever updates 0 rows lost the race and backs off.
 */
@Repository
public class ExecutionRepository {

    public record ExecutionRow(UUID id, UUID workspaceId, UUID workflowId, UUID versionId, ExecutionStatus status,
                               String triggerType, String triggerPayload) {
    }

    public record ActionRow(UUID id, String key, String type, int position, ActionStatus status, int attempt,
                            int maxAttempts, String output, String errorCategory) {
    }

    public record ClaimRow(int attempt, String key, String type, int maxAttempts, UUID workspaceId,
                           UUID workflowId, UUID versionId, String triggerPayload) {
    }

    private final JdbcClient jdbc;

    public ExecutionRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    static List<String> names(Collection<? extends Enum<?>> values) {
        return values.stream().map(Enum::name).toList();
    }

    // ---- executions -------------------------------------------------------

    public Optional<UUID> insertExecution(UUID workspaceId, UUID workflowId, UUID versionId, String triggerType,
                                          String eventId, String payloadJson) {
        return jdbc.sql("""
                        INSERT INTO workflow_executions
                            (workspace_id, workflow_id, workflow_version_id, trigger_type, trigger_event_id, trigger_payload, status)
                        VALUES (:ws, :wf, :v, :tt, :ev, CAST(:p AS jsonb), 'PENDING')
                        ON CONFLICT (workflow_id, trigger_event_id) DO NOTHING
                        RETURNING id
                        """)
                .param("ws", workspaceId).param("wf", workflowId).param("v", versionId).param("tt", triggerType)
                .param("ev", eventId).param("p", payloadJson)
                .query(UUID.class).optional();
    }

    public Optional<UUID> findByEvent(UUID workflowId, String eventId) {
        return jdbc.sql("SELECT id FROM workflow_executions WHERE workflow_id = :wf AND trigger_event_id = :ev")
                .param("wf", workflowId).param("ev", eventId).query(UUID.class).optional();
    }

    /** Row lock that serialises every state change of one run. */
    public Optional<ExecutionRow> lock(UUID executionId) {
        return jdbc.sql("""
                        SELECT id, workspace_id, workflow_id, workflow_version_id, status, trigger_type, trigger_payload::text
                        FROM workflow_executions WHERE id = :id FOR UPDATE
                        """)
                .param("id", executionId)
                .query((rs, n) -> new ExecutionRow(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                        rs.getObject(3, UUID.class), rs.getObject(4, UUID.class),
                        ExecutionStatus.valueOf(rs.getString(5)), rs.getString(6), rs.getString(7)))
                .optional();
    }

    /**
     * Moves a run to {@code to} if it is currently in a legal predecessor state.
     * Returns the run's duration in ms when it ends, empty if the transition did not happen.
     */
    public Optional<Long> transition(UUID executionId, ExecutionStatus to, String errorMessage) {
        return jdbc.sql("""
                        UPDATE workflow_executions SET
                            status = :to,
                            started_at = CASE WHEN :to = 'RUNNING' THEN COALESCE(started_at, now()) ELSE started_at END,
                            finished_at = CASE WHEN :to IN ('COMPLETED', 'FAILED', 'CANCELLED') THEN now() ELSE NULL END,
                            error_message = :err,
                            lock_version = lock_version + 1
                        WHERE id = :id AND status IN (:from)
                        RETURNING COALESCE(EXTRACT(EPOCH FROM (now() - COALESCE(started_at, created_at))) * 1000, 0)::bigint
                        """)
                .param("to", to.name()).param("err", errorMessage).param("id", executionId)
                .param("from", names(ExecutionStatus.predecessors(to)))
                .query(Long.class).optional();
    }

    public void setConditionResult(UUID executionId, boolean result) {
        jdbc.sql("UPDATE workflow_executions SET condition_result = :r WHERE id = :id")
                .param("r", result).param("id", executionId).update();
    }

    // ---- actions ----------------------------------------------------------

    public void insertAction(UUID executionId, String key, String type, int position, int maxAttempts) {
        jdbc.sql("""
                        INSERT INTO action_executions (execution_id, action_key, action_type, position, status, max_attempts)
                        VALUES (:e, :k, :t, :p, 'PENDING', :m)
                        """)
                .param("e", executionId).param("k", key).param("t", type).param("p", position).param("m", maxAttempts)
                .update();
    }

    public List<ActionRow> actions(UUID executionId) {
        return jdbc.sql("""
                        SELECT id, action_key, action_type, position, status, attempt, max_attempts, output::text, error_category
                        FROM action_executions WHERE execution_id = :e ORDER BY position
                        """)
                .param("e", executionId)
                .query((rs, n) -> new ActionRow(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                        rs.getInt(4), ActionStatus.valueOf(rs.getString(5)), rs.getInt(6), rs.getInt(7),
                        rs.getString(8), rs.getString(9)))
                .list();
    }

    /** PENDING/RETRYING → RUNNING, only while the run itself is RUNNING. Empty means "someone else has it". */
    public Optional<ClaimRow> claim(UUID actionId, Duration lease) {
        return jdbc.sql("""
                        UPDATE action_executions a SET
                            status = 'RUNNING', attempt = a.attempt + 1, started_at = now(),
                            due_at = now() + make_interval(secs => :lease), lock_version = a.lock_version + 1
                        FROM workflow_executions e
                        WHERE a.id = :id AND e.id = a.execution_id
                          AND a.status IN ('PENDING', 'RETRYING') AND a.action_type <> 'DELAY'
                          AND e.status = 'RUNNING'
                        RETURNING a.attempt, a.action_key, a.action_type, a.max_attempts,
                                  e.workspace_id, e.workflow_id, e.workflow_version_id, e.trigger_payload::text
                        """)
                .param("id", actionId).param("lease", (double) lease.toSeconds())
                .query((rs, n) -> new ClaimRow(rs.getInt(1), rs.getString(2), rs.getString(3), rs.getInt(4),
                        rs.getObject(5, UUID.class), rs.getObject(6, UUID.class), rs.getObject(7, UUID.class),
                        rs.getString(8)))
                .optional();
    }

    public boolean complete(UUID actionId, int attempt, long durationMs, String outputJson) {
        return jdbc.sql("""
                        UPDATE action_executions SET status = 'COMPLETED', finished_at = now(), duration_ms = :d,
                            output = CAST(:o AS jsonb), error_category = NULL, error_message = NULL, due_at = NULL,
                            lock_version = lock_version + 1
                        WHERE id = :id AND status = 'RUNNING' AND attempt = :a
                        """)
                .param("d", durationMs).param("o", outputJson).param("id", actionId).param("a", attempt)
                .update() == 1;
    }

    public boolean scheduleRetry(UUID actionId, int attempt, Duration delay, String category, String message) {
        return jdbc.sql("""
                        UPDATE action_executions SET status = 'RETRYING', due_at = now() + make_interval(secs => :s),
                            error_category = :c, error_message = :m, dispatched_at = NULL, lock_version = lock_version + 1
                        WHERE id = :id AND status = 'RUNNING' AND attempt = :a
                        """)
                .param("s", delay.toMillis() / 1000.0).param("c", category).param("m", message)
                .param("id", actionId).param("a", attempt)
                .update() == 1;
    }

    public boolean fail(UUID actionId, int attempt, String category, String message) {
        return jdbc.sql("""
                        UPDATE action_executions SET status = 'FAILED', finished_at = now(), due_at = NULL,
                            duration_ms = (EXTRACT(EPOCH FROM (now() - started_at)) * 1000)::bigint,
                            error_category = :c, error_message = :m, lock_version = lock_version + 1
                        WHERE id = :id AND status = 'RUNNING' AND attempt = :a
                        """)
                .param("c", category).param("m", message).param("id", actionId).param("a", attempt)
                .update() == 1;
    }

    public void recordAttempt(UUID actionId, int attempt, long durationMs, String outcome, String error, String worker) {
        jdbc.sql("""
                        INSERT INTO action_attempts (action_execution_id, attempt, started_at, finished_at, outcome, error_message, worker_id)
                        VALUES (:id, :a, now() - make_interval(secs => :d), now(), :o, :e, :w)
                        ON CONFLICT (action_execution_id, attempt) DO NOTHING
                        """)
                .param("id", actionId).param("a", attempt).param("d", durationMs / 1000.0).param("o", outcome)
                .param("e", error).param("w", worker)
                .update();
    }

    public void skip(UUID actionId, String category) {
        jdbc.sql("""
                        UPDATE action_executions SET status = 'SKIPPED', finished_at = now(), due_at = NULL,
                            error_category = :c, lock_version = lock_version + 1
                        WHERE id = :id AND status IN (:from)
                        """)
                .param("c", category).param("id", actionId)
                .param("from", names(ActionStatus.predecessors(ActionStatus.SKIPPED)))
                .update();
    }

    /** Skips every action that has not run yet (used on STOP failures and cancellation). */
    public void skipRemaining(UUID executionId) {
        jdbc.sql("""
                        UPDATE action_executions SET status = 'SKIPPED', finished_at = now(), due_at = NULL,
                            error_category = 'CANCELLED', lock_version = lock_version + 1
                        WHERE execution_id = :e
                          AND (status IN ('PENDING', 'RETRYING') OR (status = 'RUNNING' AND action_type = 'DELAY'))
                        """)
                .param("e", executionId).update();
    }

    public void startDelay(UUID actionId, long seconds) {
        jdbc.sql("""
                        UPDATE action_executions SET status = 'RUNNING', attempt = attempt + 1, started_at = now(),
                            due_at = now() + make_interval(secs => :s), lock_version = lock_version + 1
                        WHERE id = :id AND status = 'PENDING'
                        """)
                .param("s", (double) seconds).param("id", actionId).update();
    }

    public boolean finishDelay(UUID actionId) {
        return jdbc.sql("""
                        UPDATE action_executions SET status = 'COMPLETED', finished_at = now(), due_at = NULL,
                            duration_ms = (EXTRACT(EPOCH FROM (now() - started_at)) * 1000)::bigint,
                            output = '{}'::jsonb, lock_version = lock_version + 1
                        WHERE id = :id AND status = 'RUNNING' AND action_type = 'DELAY'
                        """)
                .param("id", actionId).update() == 1;
    }

    public boolean markDispatched(UUID actionId) {
        return jdbc.sql("UPDATE action_executions SET dispatched_at = now(), due_at = NULL WHERE id = :id AND status = 'PENDING'")
                .param("id", actionId).update() == 1;
    }

    /** Leaves the action PENDING and asks the sweeper to try again shortly (workspace concurrency limit). */
    public void deferDispatch(UUID actionId, Duration wait) {
        jdbc.sql("UPDATE action_executions SET dispatched_at = NULL, due_at = now() + make_interval(secs => :s) "
                        + "WHERE id = :id AND status = 'PENDING'")
                .param("s", (double) wait.toSeconds()).param("id", actionId).update();
    }

    public int runningActionsInWorkspace(UUID workspaceId) {
        return jdbc.sql("""
                        SELECT count(*) FROM action_executions a JOIN workflow_executions e ON e.id = a.execution_id
                        WHERE e.workspace_id = :w AND a.status = 'RUNNING' AND a.action_type <> 'DELAY'
                        """)
                .param("w", workspaceId).query(Integer.class).single();
    }

    /** Manual retry: failed actions and those skipped because the run stopped go back to PENDING. */
    public int resetForRetry(UUID executionId) {
        return jdbc.sql("""
                        UPDATE action_executions SET status = 'PENDING', attempt = 0, started_at = NULL, finished_at = NULL,
                            due_at = NULL, dispatched_at = NULL, duration_ms = NULL, output = NULL,
                            error_category = NULL, error_message = NULL, lock_version = lock_version + 1
                        WHERE execution_id = :e
                          AND (status = 'FAILED' OR (status = 'SKIPPED' AND error_category = 'CANCELLED'))
                        """)
                .param("e", executionId).update();
    }
}
