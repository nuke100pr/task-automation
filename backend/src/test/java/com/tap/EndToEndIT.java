package com.tap;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Full path through the real infrastructure: REST API → engine → RabbitMQ → worker → PostgreSQL.
 * Needs PostgreSQL, Redis, RabbitMQ and an SMTP catcher (CI starts them as service containers).
 * Run locally with: docker compose -f infrastructure/docker/docker-compose.yml up -d postgres redis rabbitmq mailhog
 * then TAP_IT=true mvn verify.
 */
@EnabledIfEnvironmentVariable(named = "TAP_IT", matches = "true")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"app.engine.poll-interval-ms=500", "app.security.internal-token=it-token"})
class EndToEndIT {

    @Autowired
    TestRestTemplate http;

    @SuppressWarnings({"unchecked", "rawtypes"})
    private Map<String, Object> call(HttpMethod method, String path, String token, Object body, HttpStatus expected,
                                     Map<String, String> extraHeaders) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) {
            h.setBearerAuth(token);
        }
        if (extraHeaders != null) {
            extraHeaders.forEach(h::set);
        }
        ResponseEntity<Map> r = http.exchange(path, method, new HttpEntity<>(body, h), Map.class);
        assertEquals(expected, r.getStatusCode(), () -> method + " " + path + " → " + r.getBody());
        return r.getBody();
    }

    private Map<String, Object> call(HttpMethod method, String path, String token, Object body, HttpStatus expected) {
        return call(method, path, token, body, expected, null);
    }

    private String register() {
        String email = "it-" + UUID.randomUUID() + "@example.com";
        Map<String, Object> s = call(HttpMethod.POST, "/auth/register", null,
                Map.of("email", email, "password", "correct-horse-battery", "displayName", "IT User"), HttpStatus.CREATED);
        return (String) s.get("token");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> awaitTerminal(String token, Object executionId) throws InterruptedException {
        for (int i = 0; i < 120; i++) {
            Map<String, Object> e = call(HttpMethod.GET, "/executions/" + executionId, token, null, HttpStatus.OK);
            String status = (String) e.get("status");
            if (List.of("COMPLETED", "FAILED", "CANCELLED").contains(status)) {
                return e;
            }
            Thread.sleep(250);
        }
        throw new AssertionError("Execution did not finish in time");
    }

    @Test
    @SuppressWarnings("unchecked")
    void manualRunExecutesEveryActionThroughTheQueue() throws Exception {
        String token = register();
        Map<String, Object> definition = Map.of(
                "trigger", Map.of("type", "MANUAL"),
                "condition", Map.of("field", "trigger.email", "op", "IS_NOT_EMPTY"),
                "actions", List.of(
                        Map.of("key", "save", "type", "SAVE_DATA",
                                "config", Map.of("collection", "enquiries", "data", "{{trigger}}")),
                        Map.of("key", "ack", "type", "EMAIL",
                                "config", Map.of("to", "{{trigger.email}}", "subject", "Thanks {{trigger.name}}", "body", "Hello")),
                        Map.of("key", "pause", "type", "DELAY", "config", Map.of("seconds", 1)),
                        Map.of("key", "follow_up", "type", "CREATE_TASK",
                                "config", Map.of("title", "Call {{trigger.name}}", "dueInDays", 1)),
                        Map.of("key", "big", "type", "NOTIFY",
                                "condition", Map.of("field", "trigger.order_amount", "op", "GT", "value", 5000),
                                "config", Map.of("title", "Big order"))),
                "failurePolicy", Map.of("onActionFailure", "STOP"));
        Map<String, Object> wf = call(HttpMethod.POST, "/workflows", token,
                Map.of("name", "Enquiry", "definition", definition), HttpStatus.CREATED);
        String id = String.valueOf(wf.get("id"));
        call(HttpMethod.POST, "/workflows/" + id + "/enable", token, null, HttpStatus.OK);

        Map<String, String> idem = Map.of("Idempotency-Key", "order-42");
        Map<String, Object> run = call(HttpMethod.POST, "/workflows/" + id + "/run", token,
                Map.of("email", "buyer@example.com", "name", "Asha", "order_amount", 1200), HttpStatus.ACCEPTED, idem);
        Map<String, Object> again = call(HttpMethod.POST, "/workflows/" + id + "/run", token,
                Map.of("email", "buyer@example.com", "name", "Asha", "order_amount", 1200), HttpStatus.ACCEPTED, idem);
        assertEquals(run.get("executionId"), again.get("executionId"), "same Idempotency-Key must not start a second run");
        assertEquals("duplicate", again.get("status"));

        Map<String, Object> done = awaitTerminal(token, run.get("executionId"));
        assertEquals("COMPLETED", done.get("status"), () -> String.valueOf(done));
        List<Map<String, Object>> actions = (List<Map<String, Object>>) done.get("actions");
        assertEquals(List.of("COMPLETED", "COMPLETED", "COMPLETED", "COMPLETED", "SKIPPED"),
                actions.stream().map(a -> a.get("status")).toList());

        Map<String, Object> records = call(HttpMethod.GET, "/records?collection=enquiries", token, null, HttpStatus.OK);
        assertEquals(1, ((List<?>) records.get("items")).size());

        // The condition on the whole workflow: no email → completes without running anything.
        Map<String, Object> skipped = call(HttpMethod.POST, "/workflows/" + id + "/run", token,
                Map.of("name", "No email"), HttpStatus.ACCEPTED);
        Map<String, Object> skippedDone = awaitTerminal(token, skipped.get("executionId"));
        assertEquals(Boolean.FALSE, skippedDone.get("conditionResult"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void blockedDestinationFailsPermanentlyAndCanBeRetried() throws Exception {
        String token = register();
        Map<String, Object> definition = Map.of(
                "trigger", Map.of("type", "MANUAL"),
                "actions", List.of(Map.of("key", "call", "type", "HTTP_REQUEST",
                        "config", Map.of("method", "GET", "url", "http://169.254.169.254/latest/meta-data/"),
                        "retry", Map.of("maxAttempts", 2, "initialDelaySeconds", 1))));
        Map<String, Object> wf = call(HttpMethod.POST, "/workflows", token,
                Map.of("name", "SSRF probe", "definition", definition), HttpStatus.CREATED);
        Map<String, Object> run = call(HttpMethod.POST, "/workflows/" + wf.get("id") + "/run", token, Map.of(), HttpStatus.ACCEPTED);
        Map<String, Object> done = awaitTerminal(token, run.get("executionId"));
        assertEquals("FAILED", done.get("status"));
        Map<String, Object> action = ((List<Map<String, Object>>) done.get("actions")).get(0);
        assertEquals("PERMANENT", action.get("errorCategory"));
        assertEquals(1, action.get("attempt"), "permanent errors are not retried");

        Map<String, Object> retried = call(HttpMethod.POST, "/executions/" + run.get("executionId") + "/retry", token,
                null, HttpStatus.OK);
        assertNotNull(retried.get("status"));
        assertEquals("FAILED", awaitTerminal(token, run.get("executionId")).get("status"));
        call(HttpMethod.POST, "/executions/" + run.get("executionId") + "/cancel", token, null, HttpStatus.CONFLICT);
    }

    @Test
    void webhookIntakeIsIdempotentPerEventId() {
        String token = register();
        Map<String, Object> definition = Map.of(
                "trigger", Map.of("type", "WEBHOOK"),
                "actions", List.of(Map.of("key", "note", "type", "NOTIFY", "config", Map.of("title", "Hook {{trigger.n}}"))));
        Map<String, Object> wf = call(HttpMethod.POST, "/workflows", token,
                Map.of("name", "Hook", "definition", definition), HttpStatus.CREATED);
        @SuppressWarnings("unchecked")
        String url = (String) ((Map<String, Object>) wf.get("webhook")).get("url");
        String hookToken = url.substring(url.lastIndexOf('/') + 1);

        Map<String, String> internal = Map.of("X-Internal-Token", "it-token", "X-Event-Id", "evt-1");
        // Disabled workflows reject deliveries.
        call(HttpMethod.POST, "/internal/webhooks/" + hookToken + "/events", null, Map.of("n", 1), HttpStatus.CONFLICT, internal);
        call(HttpMethod.POST, "/workflows/" + wf.get("id") + "/enable", token, null, HttpStatus.OK);

        Map<String, Object> first = call(HttpMethod.POST, "/internal/webhooks/" + hookToken + "/events", null,
                Map.of("n", 1), HttpStatus.ACCEPTED, internal);
        Map<String, Object> second = call(HttpMethod.POST, "/internal/webhooks/" + hookToken + "/events", null,
                Map.of("n", 1), HttpStatus.OK, internal);
        assertEquals(first.get("executionId"), second.get("executionId"));
        assertEquals("duplicate", second.get("status"));

        call(HttpMethod.GET, "/internal/webhooks/" + hookToken, null, null, HttpStatus.UNAUTHORIZED,
                Map.of("X-Internal-Token", "wrong"));
        Map<String, Object> cfg = call(HttpMethod.GET, "/internal/webhooks/" + hookToken, null, null, HttpStatus.OK,
                Map.of("X-Internal-Token", "it-token"));
        assertTrue((Boolean) cfg.get("enabled"));
    }

    @Test
    void workspacesAreIsolated() {
        String alice = register();
        String bob = register();
        Map<String, Object> wf = call(HttpMethod.POST, "/workflows", alice, Map.of("name", "Private",
                "definition", Map.of("trigger", Map.of("type", "MANUAL"),
                        "actions", List.of(Map.of("key", "n", "type", "NOTIFY", "config", Map.of("title", "x"))))),
                HttpStatus.CREATED);
        call(HttpMethod.GET, "/workflows/" + wf.get("id"), bob, null, HttpStatus.NOT_FOUND);
        call(HttpMethod.POST, "/workflows/" + wf.get("id") + "/run", bob, Map.of(), HttpStatus.NOT_FOUND);
        call(HttpMethod.GET, "/workflows", null, null, HttpStatus.UNAUTHORIZED);
    }
}
