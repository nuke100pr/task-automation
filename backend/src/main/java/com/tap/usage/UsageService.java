package com.tap.usage;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.UUID;

/** Persistent monthly usage counters (short-lived rate counters live in Redis, at the gateway). */
@Service
public class UsageService {

    public enum Counter {
        EXECUTIONS("executions"), ACTIONS("actions"), HTTP_CALLS("http_calls"), WEBHOOK_EVENTS("webhook_events");

        final String column;

        Counter(String column) {
            this.column = column;
        }
    }

    private final JdbcClient jdbc;

    public UsageService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public static String currentPeriod() {
        return YearMonth.now(ZoneOffset.UTC).toString();
    }

    public void increment(UUID workspaceId, Counter counter) {
        // The column name comes from the enum, never from user input.
        jdbc.sql("INSERT INTO usage_records (workspace_id, period, " + counter.column + ") VALUES (:w, :p, 1) "
                        + "ON CONFLICT (workspace_id, period) DO UPDATE SET " + counter.column
                        + " = usage_records." + counter.column + " + 1")
                .param("w", workspaceId).param("p", currentPeriod()).update();
    }

    /**
     * Atomically reserves one execution if the workspace is under its monthly limit.
     * The conditional upsert makes the check and the increment a single statement, so two
     * concurrent triggers cannot both squeeze past the limit.
     */
    public boolean tryReserveExecution(UUID workspaceId) {
        int updated = jdbc.sql("""
                        INSERT INTO usage_records (workspace_id, period, executions)
                        SELECT :w, :p, 1 FROM workspaces w WHERE w.id = :w AND w.monthly_execution_limit > 0
                        ON CONFLICT (workspace_id, period) DO UPDATE SET executions = usage_records.executions + 1
                        WHERE usage_records.executions < (SELECT monthly_execution_limit FROM workspaces WHERE id = :w)
                        """)
                .param("w", workspaceId).param("p", currentPeriod()).update();
        return updated > 0;
    }
}
