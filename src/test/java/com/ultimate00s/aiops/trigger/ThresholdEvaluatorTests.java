package com.ultimate00s.aiops.trigger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import com.ultimate00s.aiops.config.AiopsProperties.Rule;
import com.ultimate00s.aiops.trigger.application.ThresholdEvaluator;
import com.ultimate00s.aiops.trigger.application.ThresholdEvaluator.Evaluation;
import com.ultimate00s.aiops.trigger.domain.Severity;
import com.ultimate00s.aiops.trigger.domain.Unit;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ThresholdEvaluatorTests {

    static Rule rule(String q, double t, double w, Severity s) {
        return new Rule(q, q, t, w, s, Unit.COUNT);
    }

    Evaluation eval(Map<String, Double> values, Map<String, Rule> rules) {
        TriggerFakes.FakeMetrics metrics = new TriggerFakes.FakeMetrics();
        metrics.values.putAll(values);
        return new ThresholdEvaluator(metrics).evaluate(rules);
    }

    @Test
    void scoreIsWeightedRelativeExcess() {
        Map<String, Rule> rules = new LinkedHashMap<>();
        rules.put("a", rule("a", 10, 1.0, Severity.WARNING));
        rules.put("b", rule("b", 10, 0.5, Severity.WARNING));
        Evaluation e = eval(Map.of("a", 15.0, "b", 30.0), rules); // 0.5*1 + 2*0.5
        assertThat(e.score()).isCloseTo(1.5, within(1e-9));
        assertThat(e.passed()).isTrue();
        assertThat(e.title()).isEqualTo("b");
    }

    @Test
    void belowThresholdAddsNothing() {
        Evaluation e = eval(Map.of("a", 5.0), Map.of("a", rule("a", 10, 1.0, Severity.WARNING)));
        assertThat(e.score()).isZero();
        assertThat(e.passed()).isFalse();
        assertThat(e.title()).isNull();
    }

    @Test
    void zeroThresholdRuleIsExcludedFromScore() {
        Evaluation e = eval(Map.of("a", 100.0), Map.of("a", rule("a", 0, 1.0, Severity.WARNING)));
        assertThat(e.score()).isZero();
        assertThat(e.passed()).isFalse();
    }

    @Test
    void criticalBreachPassesAlone() {
        Evaluation e = eval(Map.of("a", 11.0), Map.of("a", rule("a", 10, 1.0, Severity.CRITICAL)));
        assertThat(e.score()).isLessThan(1.0);
        assertThat(e.passed()).isTrue();
    }

    @Test
    void infinityBreachesWithoutBreakingScoreOrTitle() {
        Map<String, Rule> rules = new LinkedHashMap<>();
        rules.put("a", rule("a", 10, 1.0, Severity.WARNING));
        rules.put("b", rule("b", 10, 1.0, Severity.WARNING));
        Evaluation e = eval(Map.of("a", Double.POSITIVE_INFINITY, "b", 20.0), rules);
        assertThat(e.score()).isEqualTo(Double.POSITIVE_INFINITY);
        assertThat(e.passed()).isTrue();
        assertThat(e.title()).isEqualTo("a");
        Evaluation low = eval(Map.of("a", Double.NEGATIVE_INFINITY), Map.of("a", rule("a", 10, 1.0, Severity.WARNING)));
        assertThat(low.passed()).isFalse();
    }

    @Test
    void emptyValuesAreFlagged() {
        Evaluation e = eval(Map.of(), Map.of("a", rule("a", 10, 1.0, Severity.CRITICAL)));
        assertThat(e.allEmpty()).isTrue();
        assertThat(e.passed()).isFalse();
    }

    @Test
    void scaleInPassesOnlyWhenEveryRuleHasValueBelowThreshold() {
        TriggerFakes.FakeMetrics metrics = new TriggerFakes.FakeMetrics();
        ThresholdEvaluator evaluator = new ThresholdEvaluator(metrics);
        Map<String, Rule> rules = Map.of("a", rule("a", 10, 1.0, Severity.WARNING),
                "b", rule("b", 10, 1.0, Severity.WARNING));
        metrics.values.putAll(Map.of("a", 1.0, "b", 9.9));
        assertThat(evaluator.evaluateScaleIn(rules).passed()).isTrue();
        metrics.values.put("b", 10.0);
        assertThat(evaluator.evaluateScaleIn(rules).passed()).isFalse();
        metrics.values.remove("b");
        assertThat(evaluator.evaluateScaleIn(rules).passed()).isFalse();
        assertThat(evaluator.evaluateScaleIn(Map.of()).passed()).isFalse();
    }

    @Test
    void valueEqualToThresholdIsNotBreached() {
        Evaluation e = eval(Map.of("a", 10.0), Map.of("a", rule("a", 10, 1.0, Severity.CRITICAL)));
        assertThat(e.results()).singleElement().extracting(r -> r.breached()).isEqualTo(false);
        assertThat(e.passed()).isFalse();
        assertThat(e.title()).isNull();
    }
}
