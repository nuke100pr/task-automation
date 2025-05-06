package com.tap.actions;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Registry of action handlers keyed by type. DELAY has no handler: the engine itself
 * implements it by parking the run in WAITING until the delay ends.
 */
@Component
public class ActionRegistry {

    public static final String DELAY = "DELAY";
    public static final long MAX_DELAY_SECONDS = 7L * 24 * 3600;

    private final Map<String, ActionHandler> handlers = new TreeMap<>();

    public ActionRegistry(List<ActionHandler> all) {
        for (ActionHandler h : all) {
            if (handlers.put(h.type(), h) != null) {
                throw new IllegalStateException("Duplicate action handler for " + h.type());
            }
        }
    }

    public boolean isKnown(String type) {
        return DELAY.equals(type) || handlers.containsKey(type);
    }

    public List<String> knownTypes() {
        List<String> types = new ArrayList<>(handlers.keySet());
        types.add(DELAY);
        return types;
    }

    public Optional<ActionHandler> handler(String type) {
        return Optional.ofNullable(handlers.get(type));
    }

    public List<String> validateConfig(String type, Map<String, Object> config) {
        if (DELAY.equals(type)) {
            Object s = config == null ? null : config.get("seconds");
            long seconds;
            try {
                seconds = Long.parseLong(String.valueOf(s));
            } catch (NumberFormatException e) {
                return List.of("seconds is required for DELAY");
            }
            return seconds < 1 || seconds > MAX_DELAY_SECONDS
                    ? List.of("seconds must be between 1 and " + MAX_DELAY_SECONDS) : List.of();
        }
        return handler(type).map(h -> h.validate(config == null ? Map.of() : config)).orElse(List.of("unknown type"));
    }

    public static long delaySeconds(Map<String, Object> config) {
        return Long.parseLong(String.valueOf(config.get("seconds")));
    }
}
