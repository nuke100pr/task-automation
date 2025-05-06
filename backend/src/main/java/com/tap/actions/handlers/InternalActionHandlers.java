package com.tap.actions.handlers;

import com.tap.actions.ActionException;
import com.tap.actions.ActionHandler;
import com.tap.common.Json;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Actions whose effect stays inside the platform's own database. Each insert carries the action
 * execution id in a UNIQUE column, so a redelivered message cannot create a second row: these
 * actions are effectively exactly-once even though delivery is at-least-once.
 */
@Configuration
public class InternalActionHandlers {

    private static final Pattern COLLECTION = Pattern.compile("[a-z][a-z0-9_]{0,79}");
    private static final int MAX_RECORD_BYTES = 64 * 1024;

    @Bean
    ActionHandler saveDataHandler(JdbcClient jdbc, Json json) {
        return new ActionHandler() {
            public String type() {
                return "SAVE_DATA";
            }

            public List<String> validate(Map<String, Object> config) {
                String c = ActionHandler.string(config, "collection");
                List<String> errors = new ArrayList<>();
                if (c == null || !COLLECTION.matcher(c).matches()) {
                    errors.add("'collection' must be lower_snake_case");
                }
                if (!config.containsKey("data")) {
                    errors.add("'data' is required (an object, or \"{{trigger}}\")");
                }
                return errors;
            }

            public Map<String, Object> execute(Invocation inv) {
                Object data = inv.config().get("data");
                Object record = data instanceof Map || data instanceof List ? data : Map.of("value", String.valueOf(data));
                String body = json.write(record);
                if (body.length() > MAX_RECORD_BYTES) {
                    throw ActionException.permanent("Record is larger than 64 KB");
                }
                UUID id = jdbc.sql("""
                                INSERT INTO data_records (workspace_id, collection, data, execution_id, source_action_execution_id)
                                VALUES (:w, :c, CAST(:d AS jsonb), :e, :a)
                                ON CONFLICT (source_action_execution_id) DO UPDATE SET collection = EXCLUDED.collection
                                RETURNING id
                                """)
                        .param("w", inv.workspaceId()).param("c", ActionHandler.string(inv.config(), "collection"))
                        .param("d", body).param("e", inv.executionId()).param("a", inv.actionExecutionId())
                        .query(UUID.class).single();
                return Map.of("recordId", id);
            }
        };
    }

    @Bean
    ActionHandler createTaskHandler(JdbcClient jdbc) {
        return new ActionHandler() {
            public String type() {
                return "CREATE_TASK";
            }

            public List<String> validate(Map<String, Object> config) {
                return ActionHandler.string(config, "title") == null ? List.of("'title' is required") : List.of();
            }

            public Map<String, Object> execute(Invocation inv) {
                String title = truncate(ActionHandler.string(inv.config(), "title"), 300);
                if (title == null || title.isBlank()) {
                    throw ActionException.permanent("Task title is empty");
                }
                LocalDate due = null;
                String days = ActionHandler.string(inv.config(), "dueInDays");
                if (days != null) {
                    try {
                        due = LocalDate.now().plusDays(Math.max(0, Math.min(3650, Integer.parseInt(days))));
                    } catch (NumberFormatException e) {
                        throw ActionException.permanent("dueInDays must be a whole number");
                    }
                }
                UUID id = jdbc.sql("""
                                INSERT INTO internal_tasks (workspace_id, title, details, due_date, source_action_execution_id)
                                VALUES (:w, :t, :d, :due, :a)
                                ON CONFLICT (source_action_execution_id) DO UPDATE SET title = EXCLUDED.title
                                RETURNING id
                                """)
                        .param("w", inv.workspaceId()).param("t", title)
                        .param("d", truncate(ActionHandler.string(inv.config(), "details"), 10_000))
                        .param("due", due).param("a", inv.actionExecutionId())
                        .query(UUID.class).single();
                return Map.of("taskId", id);
            }
        };
    }

    @Bean
    ActionHandler notifyHandler(JdbcClient jdbc) {
        return new ActionHandler() {
            public String type() {
                return "NOTIFY";
            }

            public List<String> validate(Map<String, Object> config) {
                List<String> errors = new ArrayList<>();
                if (ActionHandler.string(config, "title") == null) {
                    errors.add("'title' is required");
                }
                String level = ActionHandler.string(config, "level");
                if (level != null && !Set.of("INFO", "WARN", "ERROR").contains(level)) {
                    errors.add("'level' must be INFO, WARN or ERROR");
                }
                return errors;
            }

            public Map<String, Object> execute(Invocation inv) {
                String level = ActionHandler.string(inv.config(), "level");
                UUID id = jdbc.sql("""
                                INSERT INTO notifications (workspace_id, title, body, level, source_action_execution_id)
                                VALUES (:w, :t, :b, :l, :a)
                                ON CONFLICT (source_action_execution_id) DO UPDATE SET title = EXCLUDED.title
                                RETURNING id
                                """)
                        .param("w", inv.workspaceId())
                        .param("t", truncate(ActionHandler.string(inv.config(), "title"), 300))
                        .param("b", truncate(ActionHandler.string(inv.config(), "body"), 10_000))
                        .param("l", level == null ? "INFO" : level)
                        .param("a", inv.actionExecutionId())
                        .query(UUID.class).single();
                return Map.of("notificationId", id);
            }
        };
    }

    private static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
