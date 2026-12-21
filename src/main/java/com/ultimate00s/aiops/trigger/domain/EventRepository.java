package com.ultimate00s.aiops.trigger.domain;

import java.time.Instant;
import java.util.List;
import org.springframework.dao.DuplicateKeyException;

public interface EventRepository {

    /** KST 날짜 기준 {@code EVT-yyyyMMdd-NNN} 을 발급한다. */
    String nextId(Instant at);

    /** 같은 대상의 OPEN 이벤트가 이미 있으면 (부분 유니크 인덱스) {@link DuplicateKeyException}. */
    void insert(IncidentEvent event);

    /** 같은 대상의 OPEN 이벤트를 갱신한다. 없으면 false. */
    boolean mergeOpen(String target, List<RuleResult> rules, double score, Instant firedAt);

    void close(String id, Instant at);
}
