package com.tap.queue;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Topology:
 * <pre>
 *   tap.actions (direct) --"action"--> tap.actions.q   (quorum, dead-letters to tap.actions.dlx)
 *   tap.actions.dlx (direct) --"action"--> tap.actions.dlq  (inspected by operators)
 * </pre>
 * Retry delays are not done with queue TTLs: the database holds {@code due_at} and the engine
 * re-publishes when it arrives. That keeps retry timing durable across restarts and avoids
 * RabbitMQ's head-of-line blocking with per-message TTLs.
 */
@Configuration
public class RabbitConfig {

    public static final String EXCHANGE = "tap.actions";
    public static final String QUEUE = "tap.actions.q";
    public static final String DLX = "tap.actions.dlx";
    public static final String DLQ = "tap.actions.dlq";
    public static final String ROUTING_KEY = "action";

    @Bean
    DirectExchange actionsExchange() {
        return new DirectExchange(EXCHANGE, true, false);
    }

    @Bean
    DirectExchange deadLetterExchange() {
        return new DirectExchange(DLX, true, false);
    }

    @Bean
    Queue actionsQueue() {
        return QueueBuilder.durable(QUEUE)
                .quorum()
                .deadLetterExchange(DLX)
                .deadLetterRoutingKey(ROUTING_KEY)
                .build();
    }

    @Bean
    Queue deadLetterQueue() {
        return QueueBuilder.durable(DLQ).build();
    }

    @Bean
    Binding actionsBinding() {
        return BindingBuilder.bind(actionsQueue()).to(actionsExchange()).with(ROUTING_KEY);
    }

    @Bean
    Binding deadLetterBinding() {
        return BindingBuilder.bind(deadLetterQueue()).to(deadLetterExchange()).with(ROUTING_KEY);
    }

    @Bean
    MessageConverter jsonMessageConverter() {
        return new Jackson2JsonMessageConverter();
    }

    @Bean
    RabbitTemplate rabbitTemplate(ConnectionFactory cf, MessageConverter converter) {
        RabbitTemplate template = new RabbitTemplate(cf);
        template.setMessageConverter(converter);
        template.setExchange(EXCHANGE);
        template.setRoutingKey(ROUTING_KEY);
        return template;
    }
}
