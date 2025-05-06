package com.tap.engine;

import com.tap.actions.ActionException;
import com.tap.actions.ActionRegistry;
import com.tap.common.Json;
import com.tap.config.AppProperties;
import com.tap.core.Redactor;
import com.tap.core.conditions.ConditionEvaluator;
import com.tap.core.retry.BackoffPolicy;
import com.tap.core.state.ActionStatus;
import com.tap.core.state.ExecutionStatus;
import com.tap.core.template.TemplateRenderer;
import com.tap.events.OutboxWriter;
import com.tap.queue.ActionTask;
import com.tap.queue.TaskQueue;
import com.tap.usage.UsageService;
import com.tap.workflow.DefinitionCache;
import com.tap.workflow.definition.WorkflowDefinition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAspectSupport;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * The workflow engine: a persistent state machine over {@code workflow_executions} and
 * {@code action_executions}. PostgreSQL is the source of truth; RabbitMQ only carries "please run
 * action X" nudges. If a message is lost, duplicated or delivered late, the database state decides
 * what happens, and {@link EngineMaintenance} re-sends anything that stalls.
 *
 * <p>Each public method is one transaction. A run is advanced while holding its row lock, so two
 * workers finishing near-simultaneously cannot both dispatch the next action.
 */
@Service
public class WorkflowEngine {

    private static final Logger log = LoggerFactory.getLogger(WorkflowEngine.class);

    public enum StartOutcome { CREATED, DUPLICATE, NOT_FOUND, DISABLED, QUOTA_EXCEEDED, PAYLOAD_TOO_LARGE }

    public record StartResult(StartOutcome outcome, UUID executionId) {
    }

    /** What the worker learns when it claims an action. */
    public record Claim(UUID executionId, UUID actionId, UUID workspaceId, String key, String type, int attempt,
                        int maxAttempts, Map<String, Object> renderedConfig, BackoffPolicy backoff) {
    }

    public enum FailureOutcome { RETRY_SCHEDULED, FAILED, STALE }

    private final ExecutionRepository repo;
    private final DefinitionCache definitions;
    private final ConditionEvaluator conditions;
    private final TemplateRenderer templates;
    private final TaskQueue queue;
    private final OutboxWriter outbox;
    private final UsageService usage;
    private final JdbcClient jdbc;
    private final Json json;
    private final AppProperties props;

    public WorkflowEngine(ExecutionRepository repo, DefinitionCache definitions, ConditionEvaluator conditions,
                          TemplateRenderer templates, TaskQueue queue, OutboxWriter outbox, UsageService usage,
                          JdbcClient jdbc, Json json, AppProperties props) {
        this.repo = repo;
        this.definitions = definitions;
        this.conditions = conditions;
        this.templates = templates;
        this.queue = queue;
        this.outbox = outbox;
        this.usage = usage;
        this.jdbc = jdbc;
        this.json = json;
        this.props = props;
    }

    // ---------------------------------------------------------------------
    // Starting a run
    // ---------------------------------------------------------------------

    /**
     * Persists a new run and queues its first action. Never executes actions itself, so it is
     * safe to call from an HTTP request. Calling it twice with the same {@code eventId} returns the
     * existing run (idempotent).
     */
    @Transactional
    public StartResult start(UUID workflowId, String triggerType, String eventId, Map<String, Object> payload,
                             boolean requireEnabled) {
        var wf = jdbc.sql("SELECT workspace_id, status, current_version_id FROM workflows WHERE id = :id AND deleted_at IS NULL")
                .param("id", workflowId)
                .query((rs, n) -> new Object[]{rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, UUID.class)})
                .optional();
        if (wf.isEmpty() || wf.get()[2] == null) {
            return new StartResult(StartOutcome.NOT_FOUND, null);
        }
        UUID workspaceId = (UUID) wf.get()[0];
        UUID versionId = (UUID) wf.get()[2];
        if (requireEnabled && !"ENABLED".equals(wf.get()[1])) {
            return new StartResult(StartOutcome.DISABLED, null);
        }
        Optional<UUID> existing = repo.findByEvent(workflowId, eventId);
        if (existing.isPresent()) {
            return new StartResult(StartOutcome.DUPLICATE, existing.get());
        }
        String payloadJson = json.write(payload == null ? Map.of() : payload);
        if (payloadJson.length() > props.limits().maxPayloadBytes()) {
            return new StartResult(StartOutcome.PAYLOAD_TOO_LARGE, null);
        }
        Optional<UUID> inserted = repo.insertExecution(workspaceId, workflowId, versionId, triggerType, eventId, payloadJson);
        if (inserted.isEmpty()) {   // lost a race with a concurrent delivery of the same event
            return new StartResult(StartOutcome.DUPLICATE, repo.findByEvent(workflowId, eventId).orElse(null));
        }
        if (!usage.tryReserveExecution(workspaceId)) {
            TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
            return new StartResult(StartOutcome.QUOTA_EXCEEDED, null);
        }
        UUID executionId = inserted.get();
        Map<String, Object> event = eventBody(workspaceId, workflowId, executionId);
        event.put("triggerType", triggerType);
        outbox.emit("execution", executionId, "workflow.triggered", event);

        WorkflowDefinition def = definitions.get(versionId);
        for (int i = 0; i < def.actions().size(); i++) {
            WorkflowDefinition.Action a = def.actions().get(i);
            repo.insertAction(executionId, a.key(), a.type().toUpperCase(Locale.ROOT), i, backoffOf(a).maxAttempts());
        }
        repo.transition(executionId, ExecutionStatus.RUNNING, null);
        outbox.emit("execution", executionId, "workflow.started", eventBody(workspaceId, workflowId, executionId));

        Map<String, Object> ctx = Map.of("trigger", payload == null ? Map.of() : payload);
        boolean pass = conditions.evaluate(def.condition(), ctx);
        repo.setConditionResult(executionId, pass);
        if (!pass) {
            for (ExecutionRepository.ActionRow a : repo.actions(executionId)) {
                repo.skip(a.id(), null);
            }
            finish(workspaceId, workflowId, executionId, ExecutionStatus.COMPLETED, "Condition not met; no actions ran");
        } else {
            advance(executionId);
        }
        return new StartResult(StartOutcome.CREATED, executionId);
    }

    // ---------------------------------------------------------------------
    // Moving a run forward
    // ---------------------------------------------------------------------

    /** Finds the next action to run and dispatches it, or finishes the run. Caller must hold a transaction. */
    void advance(UUID executionId) {
        ExecutionRepository.ExecutionRow exec = repo.lock(executionId).orElseThrow();
        if (exec.status() != ExecutionStatus.RUNNING) {
            return;
        }
        WorkflowDefinition def = definitions.get(exec.versionId());
        List<ExecutionRepository.ActionRow> actions = repo.actions(executionId);
        int failed = 0;
        for (ExecutionRepository.ActionRow a : actions) {
            switch (a.status()) {
                case COMPLETED, SKIPPED -> {
                    continue;
                }
                case FAILED -> {
                    if (def.continueOnFailure()) {
                        failed++;
                        continue;
                    }
                    failRun(exec, "Action '" + a.key() + "' failed");
                    return;
                }
                case RUNNING, RETRYING -> {
                    return;   // linear workflow: one action at a time
                }
                case PENDING -> {
                    WorkflowDefinition.Action actionDef = def.action(a.key());
                    Map<String, Object> ctx = context(exec, actions);
                    if (!conditions.evaluate(actionDef.condition(), ctx)) {
                        repo.skip(a.id(), null);
                        continue;
                    }
                    if (ActionRegistry.DELAY.equals(a.type())) {
                        repo.startDelay(a.id(), ActionRegistry.delaySeconds(actionDef.config()));
                        repo.transition(executionId, ExecutionStatus.WAITING, null);
                        return;
                    }
                    dispatch(exec.workspaceId(), executionId, a.id(), a.type());
                    return;
                }
            }
        }
        finish(exec.workspaceId(), exec.workflowId(), executionId, ExecutionStatus.COMPLETED,
                failed == 0 ? null : failed + " action(s) failed; the run continued because the failure policy is CONTINUE");
    }

    /** Queues an action once the surrounding transaction commits, respecting the workspace concurrency limit. */
    void dispatch(UUID workspaceId, UUID executionId, UUID actionId, String type) {
        int limit = props.limits().maxConcurrentActionsPerWorkspace();
        if (limit > 0 && repo.runningActionsInWorkspace(workspaceId) >= limit) {
            repo.deferDispatch(actionId, Duration.ofSeconds(5));
            return;
        }
        if (repo.markDispatched(actionId)) {
            publishAfterCommit(new ActionTask(executionId, actionId, type));
        }
    }

    private void publishAfterCommit(ActionTask task) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            safePublish(task);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                safePublish(task);
            }
        });
    }

    private void safePublish(ActionTask task) {
        try {
            queue.publish(task);
        } catch (RuntimeException e) {
            // Not fatal: the action is PENDING with dispatched_at set, so the sweeper re-sends it.
            log.warn("Could not publish action {} (will be re-dispatched): {}", task.actionExecutionId(), e.getMessage());
        }
    }

    // ---------------------------------------------------------------------
    // Worker callbacks
    // ---------------------------------------------------------------------

    /** Claims an action for execution. Empty when it is already running, finished, or the run was cancelled. */
    @Transactional
    public Optional<Claim> claim(UUID executionId, UUID actionId) {
        Optional<ExecutionRepository.ClaimRow> row = repo.claim(actionId, props.engine().runningActionTimeout());
        if (row.isEmpty()) {
            return Optional.empty();
        }
        ExecutionRepository.ClaimRow c = row.get();
        WorkflowDefinition def = definitions.get(c.versionId());
        WorkflowDefinition.Action actionDef = def.action(c.key());
        ExecutionRepository.ExecutionRow exec = new ExecutionRepository.ExecutionRow(executionId, c.workspaceId(),
                c.workflowId(), c.versionId(), ExecutionStatus.RUNNING, null, c.triggerPayload());
        Map<String, Object> ctx = context(exec, repo.actions(executionId));
        Map<String, Object> rendered = templates.renderMap(actionDef.config(), ctx);
        return Optional.of(new Claim(executionId, actionId, c.workspaceId(), c.key(), c.type(), c.attempt(),
                c.maxAttempts(), rendered, backoffOf(actionDef)));
    }

    @Transactional
    public void recordSuccess(Claim claim, Map<String, Object> output, long durationMs, String workerId) {
        String outputJson = json.write(Redactor.redact(output == null ? Map.of() : output));
        if (!repo.complete(claim.actionId(), claim.attempt(), durationMs, outputJson)) {
            log.info("Ignoring stale result for action {} attempt {}", claim.actionId(), claim.attempt());
            return;
        }
        repo.recordAttempt(claim.actionId(), claim.attempt(), durationMs, "SUCCESS", null, workerId);
        usage.increment(claim.workspaceId(), UsageService.Counter.ACTIONS);
        Map<String, Object> ev = actionEvent(claim);
        ev.put("durationMs", durationMs);
        outbox.emit("action", claim.actionId(), "action.completed", ev);
        advance(claim.executionId());
    }

    @Transactional
    public FailureOutcome recordFailure(Claim claim, ActionException error, long durationMs, String workerId) {
        String message = Redactor.redactText(abbreviate(error.getMessage(), 2000));
        String category = error.category().name();
        repo.recordAttempt(claim.actionId(), claim.attempt(), durationMs, category, message, workerId);
        if (error.retryable() && claim.attempt() < claim.maxAttempts()) {
            Duration delay = claim.backoff().delayAfter(claim.attempt(), ThreadLocalRandom.current());
            if (!repo.scheduleRetry(claim.actionId(), claim.attempt(), delay, category, message)) {
                return FailureOutcome.STALE;
            }
            log.info("Action {} attempt {}/{} failed ({}); retrying in {}s", claim.key(), claim.attempt(),
                    claim.maxAttempts(), category, delay.toSeconds());
            return FailureOutcome.RETRY_SCHEDULED;
        }
        if (!repo.fail(claim.actionId(), claim.attempt(), category, message)) {
            return FailureOutcome.STALE;
        }
        Map<String, Object> ev = actionEvent(claim);
        ev.put("errorCategory", category);
        outbox.emit("action", claim.actionId(), "action.failed", ev);
        advance(claim.executionId());   // applies the STOP / CONTINUE failure policy
        return FailureOutcome.FAILED;
    }

    // ---------------------------------------------------------------------
    // Called by the sweeper
    // ---------------------------------------------------------------------

    @Transactional
    public void finishDelay(UUID executionId, UUID actionId) {
        repo.lock(executionId);
        if (repo.finishDelay(actionId) && repo.transition(executionId, ExecutionStatus.RUNNING, null).isPresent()) {
            advance(executionId);
        }
    }

    /** A worker claimed an action and never reported back (crash, kill -9, network partition). */
    @Transactional
    public void timeOutRunningAction(UUID executionId, UUID actionId) {
        repo.lock(executionId);
        var row = jdbc.sql("""
                        SELECT a.attempt, a.max_attempts, a.action_key, a.action_type, e.workspace_id, e.workflow_version_id
                        FROM action_executions a JOIN workflow_executions e ON e.id = a.execution_id
                        WHERE a.id = :id AND a.status = 'RUNNING' AND a.due_at <= now()
                        """)
                .param("id", actionId)
                .query((rs, n) -> new Object[]{rs.getInt(1), rs.getInt(2), rs.getString(3), rs.getString(4),
                        rs.getObject(5, UUID.class), rs.getObject(6, UUID.class)})
                .optional();
        if (row.isEmpty()) {
            return;
        }
        Object[] r = row.get();
        WorkflowDefinition def = definitions.get((UUID) r[5]);
        Claim claim = new Claim(executionId, actionId, (UUID) r[4], (String) r[2], (String) r[3], (Integer) r[0],
                (Integer) r[1], Map.of(), backoffOf(def.action((String) r[2])));
        recordFailure(claim, new ActionException(ActionException.Category.TIMEOUT,
                "No result from the worker within " + props.engine().runningActionTimeout().toSeconds() + "s"), 0, "sweeper");
    }

    /** Re-sends an action whose message may have been lost, or that was deferred by the concurrency limit. */
    @Transactional
    public void redispatch(UUID executionId, UUID actionId, String type, boolean retrying) {
        ExecutionRepository.ExecutionRow exec = repo.lock(executionId).orElse(null);
        if (exec == null || exec.status() != ExecutionStatus.RUNNING) {
            return;
        }
        if (retrying) {
            // Lease: if no worker claims it before this passes, the sweeper sends it again.
            jdbc.sql("UPDATE action_executions SET dispatched_at = now(), due_at = now() + make_interval(secs => :s) "
                            + "WHERE id = :id AND status = 'RETRYING'")
                    .param("s", (double) props.engine().redispatchAfter().toSeconds()).param("id", actionId).update();
            publishAfterCommit(new ActionTask(executionId, actionId, type));
        } else {
            dispatch(exec.workspaceId(), executionId, actionId, type);
        }
    }

    @Transactional
    public void timeOutExecution(UUID executionId) {
        ExecutionRepository.ExecutionRow exec = repo.lock(executionId).orElse(null);
        if (exec == null || !exec.status().isActive()) {
            return;
        }
        repo.skipRemaining(executionId);
        failRun(exec, "Run exceeded the maximum duration of " + props.limits().maxExecutionDuration().toHours() + "h");
    }

    // ---------------------------------------------------------------------
    // User operations
    // ---------------------------------------------------------------------

    @Transactional
    public boolean cancel(UUID executionId) {
        ExecutionRepository.ExecutionRow exec = repo.lock(executionId).orElse(null);
        if (exec == null || !exec.status().canTransitionTo(ExecutionStatus.CANCELLED)) {
            return false;
        }
        repo.skipRemaining(executionId);
        finish(exec.workspaceId(), exec.workflowId(), executionId, ExecutionStatus.CANCELLED, "Cancelled by user");
        return true;
    }

    /** Manual retry of a FAILED run: failed and stopped actions run again; completed ones are kept. */
    @Transactional
    public boolean retry(UUID executionId) {
        ExecutionRepository.ExecutionRow exec = repo.lock(executionId).orElse(null);
        if (exec == null || exec.status() != ExecutionStatus.FAILED) {
            return false;
        }
        repo.resetForRetry(executionId);
        repo.transition(executionId, ExecutionStatus.RUNNING, null);
        Map<String, Object> ev = eventBody(exec.workspaceId(), exec.workflowId(), executionId);
        ev.put("manualRetry", true);
        outbox.emit("execution", executionId, "workflow.started", ev);
        advance(executionId);
        return true;
    }

    // ---------------------------------------------------------------------

    private void failRun(ExecutionRepository.ExecutionRow exec, String reason) {
        repo.skipRemaining(exec.id());
        finish(exec.workspaceId(), exec.workflowId(), exec.id(), ExecutionStatus.FAILED, reason);
    }

    private void finish(UUID workspaceId, UUID workflowId, UUID executionId, ExecutionStatus to, String message) {
        Optional<Long> duration = repo.transition(executionId, to, message);
        if (duration.isEmpty()) {
            return;
        }
        Map<String, Object> ev = eventBody(workspaceId, workflowId, executionId);
        ev.put("status", to.name());
        ev.put("durationMs", duration.get());
        String type = switch (to) {
            case COMPLETED -> "workflow.completed";
            case FAILED -> "workflow.failed";
            case CANCELLED -> "workflow.cancelled";
            default -> throw new IllegalArgumentException(to.name());
        };
        outbox.emit("execution", executionId, type, ev);
    }

    /** The data placeholders and conditions can see: the trigger payload and outputs of finished steps. */
    private Map<String, Object> context(ExecutionRepository.ExecutionRow exec, List<ExecutionRepository.ActionRow> actions) {
        Map<String, Object> steps = new HashMap<>();
        for (ExecutionRepository.ActionRow a : actions) {
            if (a.status() == ActionStatus.COMPLETED || a.status() == ActionStatus.FAILED || a.status() == ActionStatus.SKIPPED) {
                Map<String, Object> step = new HashMap<>();
                step.put("status", a.status().name());
                step.put("output", a.output() == null ? Map.of() : json.readAny(a.output()));
                steps.put(a.key(), step);
            }
        }
        Map<String, Object> ctx = new HashMap<>();
        ctx.put("trigger", json.readMap(exec.triggerPayload()));
        ctx.put("steps", steps);
        ctx.put("execution", Map.of("id", exec.id().toString(), "workflowId", exec.workflowId().toString()));
        return ctx;
    }

    private static BackoffPolicy backoffOf(WorkflowDefinition.Action a) {
        WorkflowDefinition.Retry r = a.retry();
        return r == null ? BackoffPolicy.DEFAULT
                : BackoffPolicy.of(r.maxAttempts(), r.initialDelaySeconds(), r.multiplier(), r.maxDelaySeconds());
    }

    private static Map<String, Object> eventBody(UUID workspaceId, UUID workflowId, UUID executionId) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("workspaceId", workspaceId.toString());
        m.put("workflowId", workflowId.toString());
        m.put("executionId", executionId.toString());
        return m;
    }

    private static Map<String, Object> actionEvent(Claim claim) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("workspaceId", claim.workspaceId().toString());
        m.put("executionId", claim.executionId().toString());
        m.put("actionKey", claim.key());
        m.put("actionType", claim.type());
        m.put("attempt", claim.attempt());
        return m;
    }

    private static String abbreviate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
