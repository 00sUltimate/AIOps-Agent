package com.ultimate00s.aiops.trigger.domain;

/** value 가 null 이면 지표가 비어 있던 규칙이다. */
public record RuleResult(String name, String title, Double value, double threshold, Severity severity, Unit unit,
        boolean breached) {
}
