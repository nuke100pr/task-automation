package com.tap.worker;

import com.tap.actions.ActionException;
import com.tap.actions.ActionHandler;
import com.tap.actions.ActionRegistry;
import com.tap.config.AppProperties;
import com.tap.engine.WorkflowEngine;
import com.tap.queue.ActionTask;
import com.tap.queue.RabbitConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Optional;

/**
 * Consumes action tasks from RabbitMQ. Several worker processes (and several threads in each, see
 * {@code spring.rabbitmq.listener.simple.concurrency}) share the queue; RabbitMQ hands each message
 * to exactly one consumer at a time and redelivers it if that consumer dies before acknowledging.
 *
 * <p>Flow per message: claim in the database (skip if someone else has it) → run the handler outside
 * any transaction → record the result. Permanent failures are rejected without requeue, so the
 * message lands in the dead-letter queue for investigation; the database already says FAILED.
 */
@Component
public class ActionWorker {

    private static final Logger log = LoggerFactory.getLogger(ActionWorker.class);

    private final WorkflowEngine engine;
    private final ActionRegistry registry;
    private final String workerId;

    public ActionWorker(WorkflowEngine engine, ActionRegistry registry, AppProperties props) {
        this.engine = engine;
        this.registry = registry;
        this.workerId = props.worker().id();
    }

    @RabbitListener(queues = RabbitConfig.QUEUE, autoStartup = "${app.worker.enabled:true}")
    public void onTask(ActionTask task) {
        Optional<WorkflowEngine.Claim> claimed = engine.claim(task.executionId(), task.actionExecutionId());
        if (claimed.isEmpty()) {
            log.debug("Skipping duplicate or stale task {}", task.actionExecutionId());
            return;   // ack: nothing to do
        }
        WorkflowEngine.Claim claim = claimed.get();
        long start = System.nanoTime();
        try {
            ActionHandler handler = registry.handler(claim.type())
                    .orElseThrow(() -> ActionException.permanent("No handler for action type " + claim.type()));
            Map<String, Object> output = handler.execute(new ActionHandler.Invocation(claim.workspaceId(),
                    claim.executionId(), claim.actionId(), claim.attempt(), claim.key(), claim.renderedConfig()));
            engine.recordSuccess(claim, output, elapsedMs(start), workerId);
        } catch (ActionException e) {
            handleFailure(claim, e, start);
        } catch (RuntimeException e) {
            log.error("Unexpected error in action {} ({})", claim.key(), claim.type(), e);
            handleFailure(claim, new ActionException(ActionException.Category.RETRYABLE,
                    "Unexpected error: " + e.getClass().getSimpleName(), e), start);
        }
    }

    private void handleFailure(WorkflowEngine.Claim claim, ActionException e, long start) {
        WorkflowEngine.FailureOutcome outcome = engine.recordFailure(claim, e, elapsedMs(start), workerId);
        if (outcome == WorkflowEngine.FailureOutcome.FAILED) {
            throw new AmqpRejectAndDontRequeueException(
                    "Action " + claim.actionId() + " failed permanently: " + e.getMessage());
        }
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }
}
