package com.tap.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Masks secrets before anything is stored in execution history or written to logs. */
public final class Redactor {

    public static final String MASK = "***";
    private static final Pattern SENSITIVE_KEY = Pattern.compile(
            "(?i).*(pass(word|wd)?|secret|token|authorization|api[-_]?key|cookie|credential|private[-_]?key|signature).*");
    private static final Pattern BEARER = Pattern.compile("(?i)(bearer|basic)\\s+[A-Za-z0-9._~+/=-]{8,}");
    private static final Pattern URL_PASSWORD = Pattern.compile("(?i)(https?://[^:/\\s]+:)[^@\\s]+@");

    private Redactor() {
    }

    public static boolean isSensitiveKey(String key) {
        return key != null && SENSITIVE_KEY.matcher(key).matches();
    }

    public static Object redact(Object value) {
        return redact(value, 0);
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> redactMap(Map<String, Object> value) {
        return value == null ? null : (Map<String, Object>) redact(value, 0);
    }

    public static String redactText(String text) {
        if (text == null) {
            return null;
        }
        String out = BEARER.matcher(text).replaceAll("$1 " + MASK);
        return URL_PASSWORD.matcher(out).replaceAll("$1" + MASK + "@");
    }

    private static Object redact(Object value, int depth) {
        if (depth > 32) {
            return MASK;
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                String key = String.valueOf(e.getKey());
                out.put(key, isSensitiveKey(key) && e.getValue() != null ? MASK : redact(e.getValue(), depth + 1));
            }
            return out;
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(redact(item, depth + 1));
            }
            return out;
        }
        if (value instanceof String s) {
            return redactText(s);
        }
        return value;
    }
}
