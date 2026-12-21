package com.ultimate00s.aiops.decision.domain;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

public interface DecisionRepository {

    /** 새 기록을 넣는다. 같은 ID 가 이미 있으면 예외로 실패한다. */
    Decision insert(Decision decision);

    /** 이미 있는 기록을 갱신한다 (진행 상태 반영). */
    Decision save(Decision decision);

    /** KST 날짜 기준 {@code DEC-yyyyMMdd-NNN} 을 발급한다. 동시 호출에도 겹치지 않는다. */
    String nextId(Instant decidedAt);

    /** 같은 대상의 IN_PROGRESS · PENDING_APPROVAL 판단이 since 이후에 있는가 (트리거 억제용). */
    boolean existsActiveSince(String target, Instant since);

    /** 같은 대상의 EXECUTED 판단이 since 이후에 있는가 (쿨다운 판정용). */
    boolean existsExecutedSince(String target, Instant since);

    /**
     * since 이후 LLM 을 실제로 부른 판단의 수 (AI 호출 시간당 상한용) — decidedBy=AI 이거나 aiError 가 있는 것.
     * LLM 을 부르지 않은 기본 정책 (설정 없음 · 상한 도달) 은 aiError 가 없어 세지 않는다.
     */
    long countAiAttemptsSince(Instant since);

    Optional<Decision> findById(String id);

    SearchResult search(Search search);

    OutcomeCounts counts(Instant from);

    Facets facets(Instant from);

    /** outcomes 가 null 이면 outcome 필터를 걸지 않는다. page 는 1부터. */
    record Search(Instant from, Set<Outcome> outcomes, String resource, String event, String q, int page, int size) {
    }

    record SearchResult(List<Decision> items, long total) {
    }

    record OutcomeCounts(long total, long executed, long noAction, long policyBlocked, long executionFailed,
            long pendingApproval, long other) {
    }

    record Facets(List<String> resources, List<String> events) {
    }
}
