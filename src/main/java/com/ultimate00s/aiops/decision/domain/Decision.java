package com.ultimate00s.aiops.decision.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.List;
import java.util.Map;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

@Document("aiops_decisions")
public record Decision(
        @Id String id,
        String eventId,
        Instant decidedAt,
        String eventTitle,
        String target,
        String resource,
        String region,
        String decisionTitle,
        String reasonSummary,
        String summary,
        Outcome outcome,
        Mode mode,
        DecidedBy decidedBy,
        Long durationMs,
        Evidence evidence,
        List<Option> options,
        Action action,
        Policy policy,
        Execution execution,
        List<Verification> verification,
        List<TimelineEntry> timeline,
        List<Message> transcript,
        String aiError) {

    // 조회 · 집계가 의존하는 필드는 저장 전에 막는다.
    public Decision {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(decidedAt, "decidedAt");
        Objects.requireNonNull(outcome, "outcome");
    }

    public enum Mode { OFF, DRY_RUN, AUTO }

    public enum DecidedBy { AI, DEFAULT_POLICY }

    public enum ExecutionStatus { SUCCESS, FAILED, SKIPPED }

    public record Evidence(String source, List<Metric> metrics, String note) {
    }

    public record Metric(String name, String value, String note, boolean breached) {
    }

    public record Option(String title, String description, boolean selected) {
    }

    // level 은 L1~L4 문자열, params 는 조치 종류마다 모양이 달라 Map 으로 둔다.
    public record Action(String type, Map<String, Object> params, String level, double confidence) {
    }

    public record Policy(boolean passed, List<String> violations) {
    }

    public record Execution(String target, String operation, ExecutionStatus status, String error) {
    }

    public record Verification(String name, String before, String after, boolean improved) {
    }

    public record TimelineEntry(Instant at, String stage, String detail) {
    }

    // role 은 system · user · assistant · tool
    public record Message(String role, String content, String toolName, String toolArguments) {
    }
}
