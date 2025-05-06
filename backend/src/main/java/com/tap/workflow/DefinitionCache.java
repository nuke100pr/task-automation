package com.tap.workflow;

import com.tap.common.ApiException;
import com.tap.common.Json;
import com.tap.workflow.definition.WorkflowDefinition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

/**
 * Read-through Redis cache of workflow definitions, keyed by version id.
 * Versions are immutable, so the cache never needs invalidation: an edit creates a new key.
 * Redis is an optimisation only; if it is down every read falls back to PostgreSQL.
 */
@Component
public class DefinitionCache {

    private static final Logger log = LoggerFactory.getLogger(DefinitionCache.class);
    private static final String PREFIX = "wfv:";
    private static final Duration TTL = Duration.ofHours(6);

    private final StringRedisTemplate redis;
    private final JdbcClient jdbc;
    private final Json json;

    public DefinitionCache(StringRedisTemplate redis, JdbcClient jdbc, Json json) {
        this.redis = redis;
        this.jdbc = jdbc;
        this.json = json;
    }

    public WorkflowDefinition get(UUID versionId) {
        String raw = null;
        try {
            raw = redis.opsForValue().get(PREFIX + versionId);
        } catch (RuntimeException e) {
            log.debug("Redis unavailable for definition cache: {}", e.getMessage());
        }
        if (raw == null) {
            raw = load(versionId).orElseThrow(() -> ApiException.notFound("Workflow version"));
            try {
                redis.opsForValue().set(PREFIX + versionId, raw, TTL);
            } catch (RuntimeException e) {
                log.debug("Could not populate definition cache: {}", e.getMessage());
            }
        }
        return json.read(raw, WorkflowDefinition.class);
    }

    private Optional<String> load(UUID versionId) {
        return jdbc.sql("SELECT definition::text FROM workflow_versions WHERE id = :id")
                .param("id", versionId).query(String.class).optional();
    }
}
