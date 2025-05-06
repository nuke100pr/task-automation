package com.tap.events;

import com.tap.common.Json;
import com.tap.config.AppProperties;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;

import java.util.concurrent.TimeUnit;

/**
 * Two deployment modes for lifecycle events:
 * <ul>
 *   <li>{@code app.kafka.enabled=true}: the relay publishes to Kafka; an analytics consumer group
 *       reads the topic. Other consumers (audit export, billing, ...) can be added without touching
 *       the engine.</li>
 *   <li>{@code app.kafka.enabled=false} (MVP default): the relay applies events to the analytics
 *       projection in-process, so the product works without a Kafka cluster.</li>
 * </ul>
 * Kafka is never used to drive workflow execution; that is RabbitMQ's job.
 */
public class EventingConfig {

    private EventingConfig() {
    }

    @Configuration
    @ConditionalOnProperty(name = "app.kafka.enabled", havingValue = "true")
    static class KafkaMode {

        @Bean
        NewTopic workflowEventsTopic(AppProperties props) {
            // Keyed by aggregate id, so all events of one run stay ordered within a partition.
            return TopicBuilder.name(props.kafka().topic()).partitions(6).replicas(1).build();
        }

        @Bean
        EventPublisher kafkaEventPublisher(KafkaTemplate<String, String> kafka, Json json, AppProperties props) {
            return event -> {
                try {
                    kafka.send(props.kafka().topic(), event.aggregateId().toString(), json.write(event))
                            .get(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted while publishing", e);
                } catch (Exception e) {
                    throw new IllegalStateException("Kafka publish failed: " + e.getMessage(), e);
                }
            };
        }

        @Bean
        AnalyticsKafkaConsumer analyticsKafkaConsumer(AnalyticsProjector projector, Json json) {
            return new AnalyticsKafkaConsumer(projector, json);
        }
    }

    @Configuration
    @ConditionalOnProperty(name = "app.kafka.enabled", havingValue = "false", matchIfMissing = true)
    static class LocalMode {

        @Bean
        EventPublisher localEventPublisher(AnalyticsProjector projector) {
            return projector::apply;
        }
    }

    /** Consumer group "tap-analytics". Offsets are committed per record after the projection commits. */
    public static class AnalyticsKafkaConsumer {

        private static final Logger log = LoggerFactory.getLogger(AnalyticsKafkaConsumer.class);
        private final AnalyticsProjector projector;
        private final Json json;

        AnalyticsKafkaConsumer(AnalyticsProjector projector, Json json) {
            this.projector = projector;
            this.json = json;
        }

        @KafkaListener(topics = "${app.kafka.topic}", groupId = "tap-analytics")
        public void onEvent(ConsumerRecord<String, String> record) {
            EventEnvelope event = json.read(record.value(), EventEnvelope.class);
            log.debug("Kafka event {} {} (partition {}, offset {})", event.type(), event.eventId(),
                    record.partition(), record.offset());
            projector.apply(event);
        }
    }
}
