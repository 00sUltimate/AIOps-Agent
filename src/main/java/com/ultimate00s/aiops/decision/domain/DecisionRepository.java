package com.ultimate00s.aiops.decision.domain;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

public interface DecisionRepository {

    Decision save(Decision decision);

    /** KST 날짜 기준 {@code DEC-yyyyMMdd-NNN} 을 발급한다. 동시 호출에도 겹치지 않는다. */
    String nextId(Instant decidedAt);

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
