package com.tap.actions.handlers;

import com.tap.actions.ActionException;
import com.tap.actions.ActionHandler;
import com.tap.common.Json;
import com.tap.config.AppProperties;
import com.tap.core.PathResolver;
import com.tap.core.net.SsrfGuard;
import com.tap.integrations.IntegrationService;
import com.tap.usage.UsageService;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Calls an external HTTP API. Safety measures:
 * <ul>
 *   <li>every destination, including each redirect hop, passes the {@link SsrfGuard};</li>
 *   <li>redirects are followed manually and at most {@code maxRedirects} times;</li>
 *   <li>connect and request timeouts are bounded, and the response body is read up to a size limit;</li>
 *   <li>credentials come from an encrypted integration connection, never from the workflow definition;</li>
 *   <li>an {@code Idempotency-Key} header is sent so APIs that support it can de-duplicate retries.</li>
 * </ul>
 */
@Component
public class HttpRequestActionHandler implements ActionHandler {

    private static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD");
    private static final Set<String> FORBIDDEN_HEADERS = Set.of(
            "host", "content-length", "connection", "expect", "upgrade", "transfer-encoding", "te", "trailer");

    private final HttpClient client;
    private final SsrfGuard guard;
    private final Json json;
    private final IntegrationService integrations;
    private final UsageService usage;
    private final Duration maxTimeout;
    private final int maxResponseBytes;
    private final int maxRedirects;

    public HttpRequestActionHandler(SsrfGuard guard, Json json, IntegrationService integrations, UsageService usage,
                                    AppProperties props) {
        this.guard = guard;
        this.json = json;
        this.integrations = integrations;
        this.usage = usage;
        this.maxTimeout = props.httpAction().maxTimeout();
        this.maxResponseBytes = props.httpAction().maxResponseBytes();
        this.maxRedirects = props.httpAction().maxRedirects();
        this.client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    @Override
    public String type() {
        return "HTTP_REQUEST";
    }

    @Override
    public List<String> validate(Map<String, Object> config) {
        List<String> errors = new ArrayList<>();
        String url = ActionHandler.string(config, "url");
        if (url == null || url.isBlank()) {
            errors.add("'url' is required");
        } else if (!url.contains("{{") && !(url.startsWith("http://") || url.startsWith("https://"))) {
            errors.add("'url' must start with http:// or https://");
        }
        String method = ActionHandler.string(config, "method");
        if (method != null && !METHODS.contains(method.toUpperCase(Locale.ROOT))) {
            errors.add("'method' must be one of " + METHODS);
        }
        Object headers = config.get("headers");
        if (headers != null && !(headers instanceof Map)) {
            errors.add("'headers' must be an object");
        }
        if (headers instanceof Map<?, ?> h) {
            for (Object name : h.keySet()) {
                if (FORBIDDEN_HEADERS.contains(String.valueOf(name).toLowerCase(Locale.ROOT))) {
                    errors.add("header '" + name + "' cannot be set");
                }
            }
        }
        Object mapping = config.get("responseMapping");
        if (mapping != null && !(mapping instanceof Map)) {
            errors.add("'responseMapping' must be an object of name → path, e.g. {\"id\": \"body.id\"}");
        }
        return errors;
    }

    @Override
    public Map<String, Object> execute(Invocation inv) {
        Map<String, Object> cfg = inv.config();
        String method = String.valueOf(cfg.getOrDefault("method", "GET")).toUpperCase(Locale.ROOT);
        if (!METHODS.contains(method)) {
            throw ActionException.permanent("Unsupported method " + method);
        }
        URI uri;
        try {
            uri = guard.validate(String.valueOf(cfg.get("url")));
        } catch (SsrfGuard.BlockedDestinationException e) {
            throw ActionException.permanent("Blocked destination: " + e.getMessage());
        }
        Duration timeout = timeout(cfg.get("timeoutSeconds"));

        Map<String, String> headers = new LinkedHashMap<>();
        if (cfg.get("headers") instanceof Map<?, ?> h) {
            h.forEach((k, v) -> headers.put(String.valueOf(k), String.valueOf(v)));
        }
        String connection = ActionHandler.string(cfg, "connection");
        if (connection != null && !connection.isBlank()) {
            headers.putAll(integrations.authHeaders(inv.workspaceId(), connection));
        }
        headers.putIfAbsent("Idempotency-Key", inv.idempotencyKey());
        headers.putIfAbsent("User-Agent", "TaskAutomationPlatform/1.0");

        byte[] body = null;
        Object rawBody = cfg.get("body");
        if (rawBody != null && !method.equals("GET") && !method.equals("HEAD")) {
            if (rawBody instanceof Map || rawBody instanceof List) {
                body = json.write(rawBody).getBytes(StandardCharsets.UTF_8);
                headers.putIfAbsent("Content-Type", "application/json");
            } else {
                body = String.valueOf(rawBody).getBytes(StandardCharsets.UTF_8);
                headers.putIfAbsent("Content-Type", "text/plain; charset=utf-8");
            }
        }

        usage.increment(inv.workspaceId(), UsageService.Counter.HTTP_CALLS);
        long started = System.nanoTime();
        try {
            for (int hop = 0; ; hop++) {
                HttpRequest request = build(uri, method, headers, body, timeout);
                HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
                int status = response.statusCode();
                if (isRedirect(status) && response.headers().firstValue("Location").isPresent()) {
                    response.body().close();
                    if (hop >= maxRedirects) {
                        throw ActionException.permanent("Too many redirects");
                    }
                    URI next = uri.resolve(response.headers().firstValue("Location").get());
                    try {
                        uri = guard.validate(next);
                    } catch (SsrfGuard.BlockedDestinationException e) {
                        throw ActionException.permanent("Redirect to a blocked destination: " + e.getMessage());
                    }
                    if (status == 303 || ((status == 301 || status == 302) && method.equals("POST"))) {
                        method = "GET";
                        body = null;
                        headers.remove("Content-Type");
                    }
                    continue;
                }
                return result(response, status, cfg, System.nanoTime() - started);
            }
        } catch (HttpTimeoutException e) {
            throw new ActionException(ActionException.Category.TIMEOUT, "Request timed out after " + timeout.toSeconds() + "s");
        } catch (IOException e) {
            throw new ActionException(ActionException.Category.RETRYABLE, "Network error: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw ActionException.retryable("Interrupted");
        } catch (IllegalArgumentException e) {
            throw ActionException.permanent("Invalid request: " + e.getMessage());
        }
    }

    private HttpRequest build(URI uri, String method, Map<String, String> headers, byte[] body, Duration timeout) {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri).timeout(timeout);
        headers.forEach((k, v) -> {
            if (!FORBIDDEN_HEADERS.contains(k.toLowerCase(Locale.ROOT)) && !v.contains("\n") && !v.contains("\r")) {
                b.header(k, v);
            }
        });
        HttpRequest.BodyPublisher publisher = body == null
                ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body);
        return b.method(method, publisher).build();
    }

    private Map<String, Object> result(HttpResponse<InputStream> response, int status, Map<String, Object> cfg,
                                       long elapsedNanos) throws IOException {
        byte[] bytes;
        try (InputStream in = response.body()) {
            bytes = in.readNBytes(maxResponseBytes + 1);
        }
        boolean truncated = bytes.length > maxResponseBytes;
        String text = new String(bytes, 0, Math.min(bytes.length, maxResponseBytes), StandardCharsets.UTF_8);
        String contentType = response.headers().firstValue("Content-Type").orElse("");
        Object parsed = text;
        if (!truncated && contentType.toLowerCase(Locale.ROOT).contains("json") && !text.isBlank()) {
            try {
                parsed = json.mapper().readValue(text, Object.class);
            } catch (IOException ignored) {
                // keep the raw text
            }
        }

        if (status == 408 || status == 425 || status == 429 || status >= 500) {
            throw ActionException.retryable("Remote service answered HTTP " + status);
        }
        if (status >= 400) {
            throw ActionException.permanent("Remote service answered HTTP " + status + ": " + abbreviate(text, 300));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", status);
        out.put("contentType", contentType);
        out.put("body", parsed);
        out.put("truncated", truncated);
        out.put("durationMs", elapsedNanos / 1_000_000);
        if (cfg.get("responseMapping") instanceof Map<?, ?> mapping) {
            Map<String, Object> mapped = new LinkedHashMap<>();
            mapping.forEach((name, path) -> mapped.put(String.valueOf(name), PathResolver.resolve(out, String.valueOf(path))));
            out.put("mapped", mapped);
        }
        return out;
    }

    private Duration timeout(Object raw) {
        long seconds = 10;
        if (raw != null) {
            try {
                seconds = Long.parseLong(String.valueOf(raw));
            } catch (NumberFormatException ignored) {
                // default
            }
        }
        Duration requested = Duration.ofSeconds(Math.max(1, seconds));
        return requested.compareTo(maxTimeout) > 0 ? maxTimeout : requested;
    }

    private static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private static String abbreviate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
