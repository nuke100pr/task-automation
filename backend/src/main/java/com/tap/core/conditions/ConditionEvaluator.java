package com.tap.core.conditions;

import com.tap.core.PathResolver;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * A restricted condition evaluator. Conditions are data (a JSON tree), never code:
 *
 * <pre>
 * {"op": "AND", "conditions": [
 *     {"field": "trigger.email", "op": "IS_NOT_EMPTY"},
 *     {"field": "trigger.order_amount", "op": "GT", "value": 5000}
 * ]}
 * </pre>
 *
 * Supported operators: EQ, NEQ, GT, GTE, LT, LTE, CONTAINS, IS_EMPTY, IS_NOT_EMPTY, AND, OR, NOT.
 * Depth and size are bounded so a user cannot submit a pathological tree.
 */
public final class ConditionEvaluator {

    public static final int MAX_DEPTH = 8;
    public static final int MAX_NODES = 64;

    private static final Set<String> LOGICAL = Set.of("AND", "OR", "NOT");
    private static final Set<String> UNARY = Set.of("IS_EMPTY", "IS_NOT_EMPTY");
    private static final Set<String> BINARY = Set.of("EQ", "NEQ", "GT", "GTE", "LT", "LTE", "CONTAINS");

    /** Throws {@link ConditionException} if the tree is not a valid condition. A null tree is valid (always true). */
    public void validate(Map<String, Object> condition) {
        if (condition == null) {
            return;
        }
        int[] nodes = {0};
        validateNode(condition, 1, nodes);
    }

    /** Evaluates the condition against the context. A null condition means "always run". */
    public boolean evaluate(Map<String, Object> condition, Map<String, Object> context) {
        if (condition == null) {
            return true;
        }
        validate(condition);
        return eval(condition, context);
    }

    @SuppressWarnings("unchecked")
    private void validateNode(Object raw, int depth, int[] nodes) {
        if (!(raw instanceof Map<?, ?> node)) {
            throw new ConditionException("Each condition must be an object");
        }
        if (depth > MAX_DEPTH) {
            throw new ConditionException("Condition is nested too deeply (max " + MAX_DEPTH + ")");
        }
        if (++nodes[0] > MAX_NODES) {
            throw new ConditionException("Condition has too many clauses (max " + MAX_NODES + ")");
        }
        String op = opOf((Map<String, Object>) node);
        if (LOGICAL.contains(op)) {
            Object children = node.get("conditions");
            if (!(children instanceof List<?> list) || list.isEmpty()) {
                throw new ConditionException(op + " needs a non-empty 'conditions' list");
            }
            if (op.equals("NOT") && list.size() != 1) {
                throw new ConditionException("NOT takes exactly one condition");
            }
            for (Object child : list) {
                validateNode(child, depth + 1, nodes);
            }
            return;
        }
        Object field = node.get("field");
        if (!(field instanceof String f) || !PathResolver.isValidPath(f)) {
            throw new ConditionException("Invalid field path: " + field);
        }
        if (BINARY.contains(op) && !node.containsKey("value")) {
            throw new ConditionException(op + " needs a 'value'");
        }
        if (!BINARY.contains(op) && !UNARY.contains(op)) {
            throw new ConditionException("Unsupported operator: " + op);
        }
    }

    @SuppressWarnings("unchecked")
    private boolean eval(Map<String, Object> node, Map<String, Object> context) {
        String op = opOf(node);
        switch (op) {
            case "AND" -> {
                for (Object c : (List<?>) node.get("conditions")) {
                    if (!eval((Map<String, Object>) c, context)) {
                        return false;
                    }
                }
                return true;
            }
            case "OR" -> {
                for (Object c : (List<?>) node.get("conditions")) {
                    if (eval((Map<String, Object>) c, context)) {
                        return true;
                    }
                }
                return false;
            }
            case "NOT" -> {
                return !eval((Map<String, Object>) ((List<?>) node.get("conditions")).get(0), context);
            }
            default -> {
                Object actual = PathResolver.resolve(context, (String) node.get("field"));
                Object expected = node.get("value");
                return compare(op, actual, expected);
            }
        }
    }

    private static boolean compare(String op, Object actual, Object expected) {
        return switch (op) {
            case "IS_EMPTY" -> isEmpty(actual);
            case "IS_NOT_EMPTY" -> !isEmpty(actual);
            case "EQ" -> looselyEquals(actual, expected);
            case "NEQ" -> !looselyEquals(actual, expected);
            case "GT" -> numericCompare(actual, expected) > 0;
            case "GTE" -> numericCompare(actual, expected) >= 0;
            case "LT" -> {
                int c = numericCompare(actual, expected);
                yield c != Integer.MIN_VALUE && c < 0;
            }
            case "LTE" -> {
                int c = numericCompare(actual, expected);
                yield c != Integer.MIN_VALUE && c <= 0;
            }
            case "CONTAINS" -> contains(actual, expected);
            default -> throw new ConditionException("Unsupported operator: " + op);
        };
    }

    static boolean isEmpty(Object v) {
        if (v == null) {
            return true;
        }
        if (v instanceof CharSequence s) {
            return s.toString().isBlank();
        }
        if (v instanceof Collection<?> c) {
            return c.isEmpty();
        }
        if (v instanceof Map<?, ?> m) {
            return m.isEmpty();
        }
        return false;
    }

    static boolean looselyEquals(Object a, Object b) {
        if (a == null || b == null) {
            return a == b;
        }
        BigDecimal na = toNumber(a);
        BigDecimal nb = toNumber(b);
        if (na != null && nb != null) {
            return na.compareTo(nb) == 0;
        }
        if (a instanceof Boolean || b instanceof Boolean) {
            return String.valueOf(a).equalsIgnoreCase(String.valueOf(b));
        }
        if (a instanceof Map || a instanceof Collection || b instanceof Map || b instanceof Collection) {
            return a.equals(b);
        }
        return String.valueOf(a).equals(String.valueOf(b));
    }

    /** Returns Integer.MIN_VALUE when the operands are not both numeric, which makes every ordering test false. */
    static int numericCompare(Object a, Object b) {
        BigDecimal na = toNumber(a);
        BigDecimal nb = toNumber(b);
        if (na == null || nb == null) {
            return Integer.MIN_VALUE;
        }
        return Integer.signum(na.compareTo(nb));
    }

    static boolean contains(Object haystack, Object needle) {
        if (haystack == null || needle == null) {
            return false;
        }
        if (haystack instanceof Collection<?> c) {
            for (Object item : c) {
                if (looselyEquals(item, needle)) {
                    return true;
                }
            }
            return false;
        }
        if (haystack instanceof Map<?, ?> m) {
            return m.containsKey(String.valueOf(needle));
        }
        return String.valueOf(haystack).contains(String.valueOf(needle));
    }

    static BigDecimal toNumber(Object v) {
        if (v instanceof BigDecimal d) {
            return d;
        }
        if (v instanceof Number n) {
            try {
                return new BigDecimal(n.toString());
            } catch (NumberFormatException e) {
                return null; // NaN / Infinity
            }
        }
        if (v instanceof CharSequence s) {
            String t = s.toString().trim();
            if (t.isEmpty() || t.length() > 64) {
                return null;
            }
            try {
                return new BigDecimal(t);
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    private static String opOf(Map<String, Object> node) {
        Object op = node.get("op");
        if (!(op instanceof String s) || s.isBlank()) {
            throw new ConditionException("Each condition needs an 'op'");
        }
        return s.toUpperCase(Locale.ROOT);
    }
}
