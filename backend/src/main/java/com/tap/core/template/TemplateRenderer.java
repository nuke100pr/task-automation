package com.tap.core.template;

import com.tap.core.PathResolver;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Substitutes {@code {{path}}} placeholders in action configuration. This is plain
 * value substitution, not a template language: there are no loops, calls or expressions.
 *
 * <ul>
 *   <li>A string that is exactly one placeholder ({@code "{{trigger}}"}) is replaced by the raw value,
 *       so objects, lists and numbers keep their type.</li>
 *   <li>Placeholders inside longer strings are replaced by their text form; maps and lists are
 *       written as JSON by the supplied serializer. Missing values become an empty string.</li>
 * </ul>
 */
public final class TemplateRenderer {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\s*([A-Za-z0-9_.-]+)\\s*}}");
    private static final Pattern WHOLE = Pattern.compile("^\\s*\\{\\{\\s*([A-Za-z0-9_.-]+)\\s*}}\\s*$");
    private static final int MAX_DEPTH = 20;

    private final Function<Object, String> serializer;

    public TemplateRenderer(Function<Object, String> serializer) {
        this.serializer = serializer;
    }

    public Object render(Object template, Map<String, Object> context) {
        return render(template, context, 0);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> renderMap(Map<String, Object> template, Map<String, Object> context) {
        if (template == null) {
            return Map.of();
        }
        return (Map<String, Object>) render(template, context, 0);
    }

    private Object render(Object template, Map<String, Object> context, int depth) {
        if (depth > MAX_DEPTH) {
            throw new IllegalArgumentException("Configuration is nested too deeply");
        }
        if (template instanceof String s) {
            return renderString(s, context);
        }
        if (template instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                out.put(String.valueOf(e.getKey()), render(e.getValue(), context, depth + 1));
            }
            return out;
        }
        if (template instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(render(item, context, depth + 1));
            }
            return out;
        }
        return template;
    }

    private Object renderString(String s, Map<String, Object> context) {
        if (!s.contains("{{")) {
            return s;
        }
        Matcher whole = WHOLE.matcher(s);
        if (whole.matches()) {
            return PathResolver.resolve(context, whole.group(1));
        }
        Matcher m = PLACEHOLDER.matcher(s);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            Object value = PathResolver.resolve(context, m.group(1));
            m.appendReplacement(sb, Matcher.quoteReplacement(asText(value)));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private String asText(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof Map || value instanceof List) {
            return serializer.apply(value);
        }
        return String.valueOf(value);
    }
}
