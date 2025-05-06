package com.tap.workflow.definition;

import com.tap.actions.ActionRegistry;
import com.tap.common.ApiException;
import com.tap.config.AppProperties;
import com.tap.core.conditions.ConditionEvaluator;
import com.tap.core.conditions.ConditionException;
import com.tap.core.retry.BackoffPolicy;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Component;

import java.time.DateTimeException;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Rejects definitions that the engine cannot run safely, with every problem listed at once. */
@Component
public class DefinitionValidator {

    private static final Pattern KEY = Pattern.compile("[a-z][a-z0-9_]{0,63}");
    private static final Set<String> TRIGGERS = Set.of("WEBHOOK", "SCHEDULE", "MANUAL");

    private final ConditionEvaluator conditions;
    private final ActionRegistry registry;
    private final AppProperties props;

    public DefinitionValidator(ConditionEvaluator conditions, ActionRegistry registry, AppProperties props) {
        this.conditions = conditions;
        this.registry = registry;
        this.props = props;
    }

    public void validate(WorkflowDefinition def) {
        List<String> errors = new ArrayList<>();
        if (def == null) {
            throw ApiException.badRequest("Workflow definition is required");
        }
        validateTrigger(def.trigger(), errors);
        checkCondition("condition", def.condition(), errors);

        if (def.actions() == null || def.actions().isEmpty()) {
            errors.add("At least one action is required");
        } else {
            int max = props.limits().maxActionsPerWorkflow();
            if (def.actions().size() > max) {
                errors.add("A workflow can have at most " + max + " actions");
            }
            Set<String> keys = new HashSet<>();
            for (int i = 0; i < def.actions().size(); i++) {
                WorkflowDefinition.Action a = def.actions().get(i);
                String where = "actions[" + i + "]";
                if (a == null) {
                    errors.add(where + " is empty");
                    continue;
                }
                if (a.key() == null || !KEY.matcher(a.key()).matches()) {
                    errors.add(where + ".key must be lower_snake_case (letters, digits, underscore)");
                } else if (!keys.add(a.key())) {
                    errors.add(where + ".key '" + a.key() + "' is used twice");
                }
                String type = a.type() == null ? "" : a.type().toUpperCase(Locale.ROOT);
                if (!registry.isKnown(type)) {
                    errors.add(where + ".type '" + a.type() + "' is not supported; use one of " + registry.knownTypes());
                } else {
                    errors.addAll(registry.validateConfig(type, a.config()).stream().map(e -> where + ".config: " + e).toList());
                }
                checkCondition(where + ".condition", a.condition(), errors);
                if (a.retry() != null) {
                    try {
                        WorkflowDefinition.Retry r = a.retry();
                        BackoffPolicy.of(r.maxAttempts(), r.initialDelaySeconds(), r.multiplier(), r.maxDelaySeconds());
                    } catch (IllegalArgumentException e) {
                        errors.add(where + ".retry: " + e.getMessage());
                    }
                }
            }
        }
        if (def.failurePolicy() != null && def.failurePolicy().onActionFailure() != null
                && !Set.of("STOP", "CONTINUE").contains(def.failurePolicy().onActionFailure().toUpperCase(Locale.ROOT))) {
            errors.add("failurePolicy.onActionFailure must be STOP or CONTINUE");
        }
        if (!errors.isEmpty()) {
            throw new ApiException(org.springframework.http.HttpStatus.BAD_REQUEST, "invalid_workflow",
                    String.join("; ", errors));
        }
    }

    private void validateTrigger(WorkflowDefinition.Trigger t, List<String> errors) {
        if (t == null || t.type() == null || !TRIGGERS.contains(t.type().toUpperCase(Locale.ROOT))) {
            errors.add("trigger.type must be one of " + TRIGGERS);
            return;
        }
        if (t.webhookAuthMode() != null && !Set.of("HMAC", "TOKEN_ONLY").contains(t.webhookAuthMode())) {
            errors.add("trigger.webhookAuthMode must be HMAC or TOKEN_ONLY");
        }
        if (!"SCHEDULE".equalsIgnoreCase(t.type())) {
            return;
        }
        WorkflowDefinition.Schedule s = t.schedule();
        if (s == null || s.kind() == null) {
            errors.add("trigger.schedule.kind is required (ONCE, INTERVAL or CRON)");
            return;
        }
        try {
            ZoneId.of(s.timeZone() == null ? "UTC" : s.timeZone());
        } catch (DateTimeException e) {
            errors.add("trigger.schedule.timeZone is not a valid IANA zone, e.g. Asia/Kolkata");
        }
        if (s.misfirePolicy() != null && !Set.of("FIRE_ONCE", "SKIP").contains(s.misfirePolicy())) {
            errors.add("trigger.schedule.misfirePolicy must be FIRE_ONCE or SKIP");
        }
        switch (s.kind().toUpperCase(Locale.ROOT)) {
            case "CRON" -> {
                if (s.cron() == null || !CronExpression.isValidExpression(s.cron())) {
                    errors.add("trigger.schedule.cron must be a 6-field cron, e.g. '0 0 9 * * MON-FRI'");
                }
            }
            case "INTERVAL" -> {
                if (s.intervalSeconds() == null || s.intervalSeconds() < 60) {
                    errors.add("trigger.schedule.intervalSeconds must be at least 60");
                }
            }
            case "ONCE" -> {
                try {
                    OffsetDateTime.parse(s.runAt());
                } catch (RuntimeException e) {
                    errors.add("trigger.schedule.runAt must be an ISO-8601 time with offset, e.g. 2027-01-01T09:00:00+05:30");
                }
            }
            default -> errors.add("trigger.schedule.kind must be ONCE, INTERVAL or CRON");
        }
    }

    private void checkCondition(String where, java.util.Map<String, Object> condition, List<String> errors) {
        try {
            conditions.validate(condition);
        } catch (ConditionException e) {
            errors.add(where + ": " + e.getMessage());
        }
    }
}
