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
        Instant closedAt) {

    public enum Status { OPEN, DECIDED, CLOSED, SUPPRESSED }

    public enum SuppressReason { ACTIVE_DECISION, COOLDOWN }
}
