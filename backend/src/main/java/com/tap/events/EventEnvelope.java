package com.tap.events;

import java.util.Map;
import java.util.UUID;

/** What goes on the Kafka topic. {@code eventId} lets consumers de-duplicate at-least-once delivery. */
public record EventEnvelope(UUID eventId, String type, String aggregateType, UUID aggregateId, Map<String, Object> payload) {
}
