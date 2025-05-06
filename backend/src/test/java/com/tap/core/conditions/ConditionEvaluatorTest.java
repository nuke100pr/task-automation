package com.tap.core.conditions;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConditionEvaluatorTest {

    private final ConditionEvaluator evaluator = new ConditionEvaluator();
    private final Map<String, Object> ctx = Map.of("trigger", Map.of(
            "email", "a@example.com",
            "name", "",
            "order_amount", "7500",
            "tags", List.of("vip", "new"),
            "issue", Map.of("title", "Crash on login")));

    private static Map<String, Object> leaf(String field, String op, Object value) {
        return value == null ? Map.of("field", field, "op", op) : Map.of("field", field, "op", op, "value", value);
    }

    @Test
    void nullConditionAlwaysPasses() {
        assertTrue(evaluator.evaluate(null, ctx));
    }

    @Test
    void numericComparisonCoercesStrings() {
        assertTrue(evaluator.evaluate(leaf("trigger.order_amount", "GT", 5000), ctx));
        assertFalse(evaluator.evaluate(leaf("trigger.order_amount", "LT", 5000), ctx));
        assertTrue(evaluator.evaluate(leaf("trigger.order_amount", "GTE", "7500.00"), ctx));
        assertTrue(evaluator.evaluate(leaf("trigger.order_amount", "EQ", 7500), ctx));
    }

    @Test
    void orderingOnNonNumbersIsFalseNotAnError() {
        assertFalse(evaluator.evaluate(leaf("trigger.email", "GT", 1), ctx));
        assertFalse(evaluator.evaluate(leaf("trigger.email", "LT", 1), ctx));
        assertFalse(evaluator.evaluate(leaf("trigger.missing", "LTE", 1), ctx));
    }

    @Test
    void emptinessChecks() {
        assertTrue(evaluator.evaluate(leaf("trigger.email", "IS_NOT_EMPTY", null), ctx));
        assertTrue(evaluator.evaluate(leaf("trigger.name", "IS_EMPTY", null), ctx));
        assertTrue(evaluator.evaluate(leaf("trigger.nope", "IS_EMPTY", null), ctx));
    }

    @Test
    void containsWorksOnStringsAndLists() {
        assertTrue(evaluator.evaluate(leaf("trigger.issue.title", "CONTAINS", "login"), ctx));
        assertTrue(evaluator.evaluate(leaf("trigger.tags", "CONTAINS", "vip"), ctx));
        assertFalse(evaluator.evaluate(leaf("trigger.tags", "CONTAINS", "old"), ctx));
    }

    @Test
    void logicalOperatorsCompose() {
        Map<String, Object> and = Map.of("op", "AND", "conditions", List.of(
                leaf("trigger.email", "IS_NOT_EMPTY", null),
                Map.of("op", "OR", "conditions", List.of(
                        leaf("trigger.order_amount", "GT", 10000),
                        leaf("trigger.tags", "CONTAINS", "vip")))));
        assertTrue(evaluator.evaluate(and, ctx));
        Map<String, Object> not = Map.of("op", "NOT", "conditions", List.of(leaf("trigger.email", "IS_EMPTY", null)));
        assertTrue(evaluator.evaluate(not, ctx));
    }

    @Test
    void rejectsMalformedAndOversizedTrees() {
        assertThrows(ConditionException.class, () -> evaluator.validate(Map.of("op", "EVAL", "field", "x")));
        assertThrows(ConditionException.class, () -> evaluator.validate(Map.of("op", "EQ", "field", "x")));
        assertThrows(ConditionException.class, () -> evaluator.validate(Map.of("op", "EQ", "field", "a;b", "value", 1)));
        assertThrows(ConditionException.class, () -> evaluator.validate(Map.of("op", "AND", "conditions", List.of())));

        Map<String, Object> deep = leaf("trigger.email", "IS_EMPTY", null);
        for (int i = 0; i < ConditionEvaluator.MAX_DEPTH + 1; i++) {
            deep = Map.of("op", "NOT", "conditions", List.of(deep));
        }
        Map<String, Object> finalDeep = deep;
        assertThrows(ConditionException.class, () -> evaluator.validate(finalDeep));
    }
}
