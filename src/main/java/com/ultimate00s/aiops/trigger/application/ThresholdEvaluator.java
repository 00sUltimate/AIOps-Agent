package com.ultimate00s.aiops.trigger.application;

import com.ultimate00s.aiops.config.AiopsProperties.Rule;
import com.ultimate00s.aiops.trigger.domain.MetricsClient;
import com.ultimate00s.aiops.trigger.domain.RuleResult;
import com.ultimate00s.aiops.trigger.domain.Severity;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import org.springframework.stereotype.Component;

@Component
public class ThresholdEvaluator {

    private static final double PASS_SCORE = 1.0;

    private final MetricsClient metrics;

    public ThresholdEvaluator(MetricsClient metrics) {
        this.metrics = metrics;
    }

    /** title 은 임계값을 가장 크게 넘은 규칙의 것이고, 넘은 규칙이 없으면 null. */
    public record Evaluation(List<RuleResult> results, double score, boolean passed, boolean allEmpty, String title) {
    }

    public Evaluation evaluate(Map<String, Rule> rules) {
        List<RuleResult> results = new ArrayList<>();
        double score = 0;
        boolean criticalBreached = false;
        for (var entry : rules.entrySet()) {
            Rule rule = entry.getValue();
            RuleResult result = evaluate(entry.getKey(), rule);
            results.add(result);
            score += contribution(result, rule.weight());
            criticalBreached |= result.breached() && rule.severity() == Severity.CRITICAL;
        }
        boolean allEmpty = results.stream().allMatch(r -> r.value() == null);
        String title = results.stream().filter(RuleResult::breached)
                .max(Comparator.comparingDouble(r -> (r.value() - r.threshold()) / (r.threshold() > 0 ? r.threshold() : 1)))
                .map(RuleResult::title).orElse(null);
        return new Evaluation(List.copyOf(results), score, score >= PASS_SCORE || criticalBreached, allEmpty, title);
    }

    /** 축소 규칙 판정: 모든 규칙에 값이 있고 모두 임계 미만일 때만 통과한다 (규칙이 없어도 불통과). 점수 · 제목은 없다. */
    public Evaluation evaluateScaleIn(Map<String, Rule> rules) {
        List<RuleResult> results = rules.entrySet().stream().map(e -> evaluate(e.getKey(), e.getValue())).toList();
        boolean passed = !results.isEmpty()
                && results.stream().allMatch(r -> r.value() != null && r.value() < r.threshold());
        return new Evaluation(results, 0, passed, results.stream().allMatch(r -> r.value() == null), null);
    }

    /** 규칙 하나가 점수에 보태는 몫. */
    static double contribution(RuleResult result, double weight) {
        // 임계값 0 인 규칙은 비율을 정의할 수 없어 점수에서 뺀다 (critical 판정에는 쓰인다).
        return result.value() != null && result.threshold() > 0
                ? weight * Math.max(0, (result.value() - result.threshold()) / result.threshold())
                : 0;
    }

    /** 규칙 하나를 지금 시점으로 조회한다. 조회 실패는 예외로 전파한다. */
    public RuleResult evaluate(String name, Rule rule) {
        OptionalDouble value = metrics.query(rule.promql());
        boolean breached = value.isPresent() && value.getAsDouble() > rule.threshold();
        return new RuleResult(name, rule.title(), value.isPresent() ? value.getAsDouble() : null, rule.threshold(),
                rule.severity(), rule.unit(), breached);
    }
}
