package com.tap.events;

import com.tap.common.Json;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Transactional outbox. Lifecycle events are inserted in the same database transaction as the
 * state change they describe, so an event exists if and only if the change was committed.
 * {@link OutboxRelay} later delivers them to Kafka (or applies them locally when Kafka is off).
 */
@Component
public class OutboxWriter {

    private final JdbcClient jdbc;
    private final Json json;

    public OutboxWriter(JdbcClient jdbc, Json json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /** Must run inside the caller's transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void emit(String aggregateType, UUID aggregateId, String eventType, Map<String, Object> payload) {
        Map<String, Object> body = new LinkedHashMap<>(payload);
        body.put("occurredAt", OffsetDateTime.now(ZoneOffset.UTC).toString());
        jdbc.sql("""
                        INSERT INTO outbox_events (aggregate_type, aggregate_id, event_type, payload)
                        VALUES (:t, :id, :e, CAST(:p AS jsonb))
                        """)
                .param("t", aggregateType).param("id", aggregateId).param("e", eventType).param("p", json.write(body))
                .update();
    }
}
