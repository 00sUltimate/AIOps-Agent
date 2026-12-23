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
        Judged judged) {

    public enum Status { OPEN, DECIDED, CLOSED, SUPPRESSED }

    public enum SuppressReason { ACTIVE_DECISION, COOLDOWN, UNCHANGED_SITUATION }

    /** 판단을 시작할 때의 점수와 넘은 규칙 이름. 병합이 rules · score 를 덮어써도 바뀌지 않는다. */
    public record Judged(double score, List<String> breachedRules) {

        public static Judged of(double score, List<RuleResult> rules) {
            return new Judged(score, rules.stream().filter(RuleResult::breached).map(RuleResult::name).toList());
        }
    }

    /** 재판단 억제의 기준값. 이 필드가 생기기 전에 저장된 이벤트는 저장된 rules · score 로 대신한다. */
    public Judged judgedOrStored() {
        return judged != null ? judged : Judged.of(score, rules);
    }
}
