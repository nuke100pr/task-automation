package com.tap.events;

/** Delivers outbox events. Throws if delivery is not confirmed, so the relay retries later. */
public interface EventPublisher {
    void publish(EventEnvelope event);
}
