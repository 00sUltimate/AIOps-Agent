package com.ultimate00s.aiops.trigger.domain;

import com.ultimate00s.aiops.trigger.domain.IncidentEvent.Kind;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;

public interface EventRepository {

    /** KST 날짜 기준 {@code EVT-yyyyMMdd-NNN} 을 발급한다. */
    String nextId(Instant at);

    /** 같은 대상의 OPEN 이벤트가 이미 있으면 (부분 유니크 인덱스) {@link DuplicateKeyException}. */
    void insert(IncidentEvent event);

    /** 같은 대상 · 같은 종류의 OPEN 이벤트를 갱신한다. 없으면 false. */
    boolean mergeOpen(String target, Kind kind, List<RuleResult> rules, double score, Instant firedAt);

    /** 같은 대상의 OPEN 이벤트 중 openedAt 이 before 보다 오래된 것을 닫고 닫은 개수를 돌려준다. */
    long closeStaleOpen(String target, Instant before, Instant at);

    /** 같은 대상의 OPEN 축소 이벤트를 닫고 닫은 개수를 돌려준다. */
    long closeOpenScaleIn(String target, Instant at);

    /** 종류와 무관하게 같은 대상의 OPEN 이벤트가 있는가. */
    boolean existsOpen(String target);

    void close(String id, Instant at);

    Optional<IncidentEvent> findById(String id);
}
