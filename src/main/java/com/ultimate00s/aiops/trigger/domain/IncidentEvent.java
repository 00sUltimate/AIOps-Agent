package com.ultimate00s.aiops.trigger.domain;

import java.time.Instant;
import java.util.List;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

@Document("aiops_events")
public record IncidentEvent(
        @Id String id,
        String target,
        String resource,
        String title,
        List<RuleResult> rules,
        double score,
        Status status,
        SuppressReason suppressReason,
        Instant openedAt,
        Instant lastFiredAt,
        Instant closedAt,
        Judged judged,
        Kind kind) {

    // kind 필드가 생기기 전에 저장된 이벤트는 모두 과부하다.
    public IncidentEvent {
        kind = kind == null ? Kind.OVERLOAD : kind;
    }

    public enum Kind { OVERLOAD, SCALE_IN }

    public enum Status { OPEN, DECIDED, CLOSED, SUPPRESSED }

    public enum SuppressReason { ACTIVE_DECISION, COOLDOWN, UNCHANGED_SITUATION }

    /**
     * 판단을 시작할 때의 점수와 넘은 규칙들. 병합이 rules · score 를 덮어써도 바뀌지 않는다. 이 필드 이전 이벤트는 null.
     * atMax 는 그때 WAS 태스크가 최대치에 닿아 있었는지 — 축소 이벤트와 이 값이 생기기 전 이벤트는 null.
     */
    public record Judged(double score, List<BreachedRule> breachedRules, Boolean atMax) {
    }

    /** score 는 이 규칙이 이벤트 점수에 보탠 몫이다. */
    public record BreachedRule(String name, double score) {
    }
}
