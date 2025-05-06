package com.tap.events;

import com.tap.common.Json;
import com.tap.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;

/**
 * Polls the outbox and hands events to the {@link EventPublisher}. Rows are locked with
 * {@code FOR UPDATE SKIP LOCKED}, so several relays can run in parallel without sending an event
 * twice in the normal case. If the process dies after Kafka acknowledged but before the row is
 * marked, the event is sent again: delivery is at-least-once and consumers de-duplicate by event id.
 * Events are relayed in creation order and the relay stops at the first failure to keep that order.
 */
@Component
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final EventPublisher publisher;
    private final Json json;
    private final AppProperties props;

    public OutboxRelay(JdbcClient jdbc, TransactionTemplate tx, EventPublisher publisher, Json json, AppProperties props) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.publisher = publisher;
        this.json = json;
        this.props = props;
    }

    @Scheduled(fixedDelay = 1000, initialDelay = 4000)
    public void relay() {
        if (!props.scheduler().enabled()) {
            return;
        }
        try {
            Integer sent;
            do {
                sent = tx.execute(status -> relayBatch());
            } while (sent != null && sent == 100);
        } catch (RuntimeException e) {
            log.warn("Outbox relay pass failed: {}", e.getMessage());
        }
    }

    private int relayBatch() {
        List<EventEnvelope> batch = jdbc.sql("""
                        SELECT id, event_type, aggregate_type, aggregate_id, payload::text FROM outbox_events
                        WHERE published_at IS NULL ORDER BY created_at LIMIT 100 FOR UPDATE SKIP LOCKED
                        """)
                .query((rs, n) -> new EventEnvelope(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                        rs.getObject(4, UUID.class), json.readMap(rs.getString(5))))
                .list();
        int sent = 0;
        for (EventEnvelope e : batch) {
            try {
                publisher.publish(e);
            } catch (RuntimeException ex) {
                jdbc.sql("UPDATE outbox_events SET attempts = attempts + 1 WHERE id = :id").param("id", e.eventId()).update();
                log.warn("Could not publish event {} ({}): {}", e.eventId(), e.type(), ex.getMessage());
                break;
            }
            jdbc.sql("UPDATE outbox_events SET published_at = now(), attempts = attempts + 1 WHERE id = :id")
                    .param("id", e.eventId()).update();
            sent++;
        }
        return sent;
    }
}
