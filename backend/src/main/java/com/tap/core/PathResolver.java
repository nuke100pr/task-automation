package com.tap.core;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Resolves dotted paths such as {@code trigger.issue.title} or {@code steps.fetch.output.items.0}
 * against nested maps and lists. Unknown paths resolve to {@code null}; nothing is ever executed.
 */
public final class PathResolver {

    public static final Pattern PATH = Pattern.compile("[A-Za-z_][A-Za-z0-9_-]*(\\.[A-Za-z0-9_-]+)*");
    private static final int MAX_SEGMENTS = 16;

    private PathResolver() {
    }

    public static boolean isValidPath(String path) {
        return path != null && path.length() <= 256 && PATH.matcher(path).matches()
                && path.split("\\.").length <= MAX_SEGMENTS;
    }

    public static Object resolve(Object root, String path) {
        if (!isValidPath(path)) {
            return null;
        }
        Object current = root;
        for (String segment : path.split("\\.")) {
            if (current instanceof Map<?, ?> map) {
                current = map.get(segment);
            } else if (current instanceof List<?> list) {
                int index;
                try {
                    index = Integer.parseInt(segment);
                } catch (NumberFormatException e) {
                    return null;
                }
                if (index < 0 || index >= list.size()) {
                    return null;
                }
                current = list.get(index);
            } else {
                return null;
            }
            if (current == null) {
                return null;
            }
        }
        return current;
    }
}
