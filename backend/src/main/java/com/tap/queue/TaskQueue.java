package com.tap.queue;

/**
 * Port for the background task queue. RabbitMQ is the default adapter; an Amazon SQS adapter is
 * planned as an alternative deployment mode (one or the other, never both in the same path).
 */
public interface TaskQueue {

    void publish(ActionTask task);
}
