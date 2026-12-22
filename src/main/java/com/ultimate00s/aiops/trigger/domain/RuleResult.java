package com.ultimate00s.aiops.trigger.domain;

/** value 가 null 이면 지표가 비어 있던 규칙이다. */
public record RuleResult(String name, String title, Double value, double threshold, Severity severity, Unit unit,
        boolean breached) {

    /** 콘솔 응답용 사본: JSON 숫자로 쓸 수 없는 NaN · ±Inf 값을 null 로 바꾼다 (breached 는 그대로). */
    public RuleResult withFiniteValue() {
        return value == null || Double.isFinite(value) ? this
                : new RuleResult(name, title, null, threshold, severity, unit, breached);
    }
}
