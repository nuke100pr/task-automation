package com.tap.audit;

import com.tap.common.Json;
import com.tap.core.Redactor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.UUID;

/** Append-only audit trail of security-relevant and administrative actions. */
@Component
public class AuditLog {

    private final JdbcClient jdbc;
    private final Json json;

    public AuditLog(JdbcClient jdbc, Json json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public void record(UUID workspaceId, UUID actorId, String action, String targetType, String targetId,
                       Map<String, Object> details) {
        jdbc.sql("""
                        INSERT INTO audit_logs (workspace_id, actor_id, action, target_type, target_id, details)
                        VALUES (:w, :a, :action, :tt, :tid, CAST(:details AS jsonb))
                        """)
                .param("w", workspaceId)
                .param("a", actorId)
                .param("action", action)
                .param("tt", targetType)
                .param("tid", targetId)
                .param("details", details == null ? null : json.write(Redactor.redactMap(details)))
                .update();
    }
}
