package com.tap.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

@ConfigurationProperties(prefix = "app")
public record AppProperties(
        Toggle scheduler,
        Worker worker,
        Kafka kafka,
        Security security,
        Mail mail,
        HttpAction httpAction,
        Limits limits,
        Engine engine) {

    public record Toggle(boolean enabled) {
    }

    public record Worker(boolean enabled, String id) {
    }

    public record Kafka(boolean enabled, String topic) {
    }

    public record Security(String jwtSecret, Duration jwtTtl, String internalToken, String encryptionKey,
                           String publicBaseUrl) {
    }

    public record Mail(String from) {
    }

    public record HttpAction(boolean allowPrivateNetworks, Duration maxTimeout, int maxResponseBytes, int maxRedirects) {
    }

    public record Limits(int maxPayloadBytes, int maxActionsPerWorkflow, int maxConcurrentActionsPerWorkspace,
                         Duration maxExecutionDuration) {
    }

    public record Engine(Duration redispatchAfter, Duration runningActionTimeout, long pollIntervalMs,
                         Duration misfireGrace) {
    }
}
