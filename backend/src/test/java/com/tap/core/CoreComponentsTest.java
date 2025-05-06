package com.tap.core;

import com.tap.core.net.SsrfGuard;
import com.tap.core.retry.BackoffPolicy;
import com.tap.core.state.ActionStatus;
import com.tap.core.state.ExecutionStatus;
import com.tap.core.template.TemplateRenderer;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CoreComponentsTest {

    // --- state machine -----------------------------------------------------

    @Test
    void executionTransitions() {
        assertTrue(ExecutionStatus.PENDING.canTransitionTo(ExecutionStatus.RUNNING));
        assertTrue(ExecutionStatus.RUNNING.canTransitionTo(ExecutionStatus.WAITING));
        assertTrue(ExecutionStatus.FAILED.canTransitionTo(ExecutionStatus.RUNNING));
        assertFalse(ExecutionStatus.COMPLETED.canTransitionTo(ExecutionStatus.RUNNING));
        assertFalse(ExecutionStatus.CANCELLED.canTransitionTo(ExecutionStatus.RUNNING));
        assertFalse(ExecutionStatus.PENDING.canTransitionTo(ExecutionStatus.COMPLETED));
        assertEquals(Set.of(ExecutionStatus.PENDING, ExecutionStatus.RUNNING, ExecutionStatus.WAITING),
                ExecutionStatus.predecessors(ExecutionStatus.CANCELLED));
    }

    @Test
    void actionTransitions() {
        assertTrue(ActionStatus.RUNNING.canTransitionTo(ActionStatus.RETRYING));
        assertTrue(ActionStatus.RETRYING.canTransitionTo(ActionStatus.RUNNING));
        assertFalse(ActionStatus.COMPLETED.canTransitionTo(ActionStatus.RUNNING));
        assertEquals(Set.of(ActionStatus.PENDING, ActionStatus.RETRYING), ActionStatus.predecessors(ActionStatus.RUNNING));
    }

    // --- templating --------------------------------------------------------

    @Test
    void templateRendering() {
        TemplateRenderer r = new TemplateRenderer(v -> "JSON");
        Map<String, Object> ctx = Map.of(
                "trigger", Map.of("name", "Asha", "amount", 42, "items", List.of("a", "b")),
                "steps", Map.of("fetch", Map.of("output", Map.of("status", 200))));
        assertEquals("Hi Asha!", r.render("Hi {{trigger.name}}!", ctx));
        assertEquals(42, r.render("{{ trigger.amount }}", ctx));
        assertEquals(Map.of("name", "Asha", "amount", 42, "items", List.of("a", "b")), r.render("{{trigger}}", ctx));
        assertEquals("items=JSON", r.render("items={{trigger.items}}", ctx));
        assertEquals("b", r.render("{{trigger.items.1}}", ctx));
        assertEquals("status 200", r.render("status {{steps.fetch.output.status}}", ctx));
        assertEquals("missing: ", r.render("missing: {{trigger.nothing}}", ctx));
        assertEquals("$1 literal \\", r.render("$1 literal \\", ctx));
        assertEquals(Map.of("to", List.of("Asha")), r.render(Map.of("to", List.of("{{trigger.name}}")), ctx));
    }

    // --- backoff -----------------------------------------------------------

    @Test
    void backoffGrowsAndCaps() {
        BackoffPolicy p = new BackoffPolicy(5, Duration.ofSeconds(10), 2.0, Duration.ofSeconds(60), 0.0);
        Random rnd = new Random(1);
        assertEquals(Duration.ofSeconds(10), p.delayAfter(1, rnd));
        assertEquals(Duration.ofSeconds(20), p.delayAfter(2, rnd));
        assertEquals(Duration.ofSeconds(40), p.delayAfter(3, rnd));
        assertEquals(Duration.ofSeconds(60), p.delayAfter(4, rnd));
        assertTrue(p.hasAttemptsLeft(4));
        assertFalse(p.hasAttemptsLeft(5));

        BackoffPolicy jittered = new BackoffPolicy(5, Duration.ofSeconds(10), 2.0, Duration.ofSeconds(60), 0.2);
        for (int i = 0; i < 100; i++) {
            long ms = jittered.delayAfter(1, rnd).toMillis();
            assertTrue(ms >= 8000 && ms <= 12000, "jitter out of range: " + ms);
        }
        assertThrows(IllegalArgumentException.class, () -> new BackoffPolicy(0, Duration.ofSeconds(1), 2, Duration.ofSeconds(1), 0));
    }

    // --- SSRF --------------------------------------------------------------

    private static SsrfGuard guardResolvingTo(String ip) {
        return new SsrfGuard(host -> new InetAddress[]{InetAddress.getByName(ip)}, false, Set.of(6379));
    }

    @Test
    void ssrfGuardBlocksInternalDestinations() {
        for (String ip : List.of("127.0.0.1", "10.1.2.3", "172.20.0.5", "192.168.1.1", "169.254.169.254",
                "100.64.0.1", "0.0.0.0", "::1", "fd00::1", "fe80::1", "::ffff:127.0.0.1")) {
            SsrfGuard g = guardResolvingTo(ip);
            assertThrows(SsrfGuard.BlockedDestinationException.class, () -> g.validate("https://example.com/x"), ip);
        }
        SsrfGuard publicGuard = guardResolvingTo("93.184.216.34");
        assertDoesNotThrow(() -> publicGuard.validate("https://example.com/path?q=1"));
        assertThrows(SsrfGuard.BlockedDestinationException.class, () -> publicGuard.validate("file:///etc/passwd"));
        assertThrows(SsrfGuard.BlockedDestinationException.class, () -> publicGuard.validate("http://user:pw@example.com/"));
        assertThrows(SsrfGuard.BlockedDestinationException.class, () -> publicGuard.validate("http://example.com:6379/"));
        assertThrows(SsrfGuard.BlockedDestinationException.class, () -> publicGuard.validate("http://localhost/"));
        assertThrows(SsrfGuard.BlockedDestinationException.class, () -> publicGuard.validate("http://metadata.google.internal/"));
    }

    // --- redaction ---------------------------------------------------------

    @Test
    void redactorMasksSecrets() {
        Map<String, Object> in = Map.of(
                "headers", Map.of("Authorization", "Bearer abc.def.ghi", "Accept", "application/json"),
                "api_key", "k-123",
                "note", "used Bearer abcdefghijkl to call https://bob:hunter2@example.com/");
        @SuppressWarnings("unchecked")
        Map<String, Object> out = (Map<String, Object>) Redactor.redact(in);
        assertEquals("***", ((Map<?, ?>) out.get("headers")).get("Authorization"));
        assertEquals("application/json", ((Map<?, ?>) out.get("headers")).get("Accept"));
        assertEquals("***", out.get("api_key"));
        assertEquals("used Bearer *** to call https://bob:***@example.com/", out.get("note"));
    }
}
