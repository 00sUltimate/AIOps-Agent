package com.ultimate00s.aiops.trigger.infrastructure;

import static org.springframework.data.mongodb.core.query.Criteria.where;

import com.ultimate00s.aiops.config.DailySequence;
import com.ultimate00s.aiops.trigger.domain.EventRepository;
import com.ultimate00s.aiops.trigger.domain.IncidentEvent;
import com.ultimate00s.aiops.trigger.domain.IncidentEvent.Kind;
import com.ultimate00s.aiops.trigger.domain.IncidentEvent.Status;
import com.ultimate00s.aiops.trigger.domain.RuleResult;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Repository;

@Repository
class MongoEventRepository implements EventRepository {

    private final MongoTemplate mongo;
    private final DailySequence sequence;

    MongoEventRepository(MongoTemplate mongo, DailySequence sequence) {
        this.mongo = mongo;
        this.sequence = sequence;
    }

    @Override
    public String nextId(Instant at) {
        return sequence.next("event", "EVT", at);
    }

    @Override
    public void insert(IncidentEvent event) {
        mongo.insert(event);
    }

    @Override
    public boolean mergeOpen(String target, Kind kind, List<RuleResult> rules, double score, Instant firedAt) {
        Criteria open = where("target").is(target).and("status").is(Status.OPEN);
        // kind 가 없는 예전 문서는 과부하다.
        Criteria sameKind = kind == Kind.SCALE_IN ? open.and("kind").is(kind) : open.and("kind").ne(Kind.SCALE_IN);
        return mongo.updateFirst(Query.query(sameKind),
                new Update().set("rules", rules).set("score", score).set("lastFiredAt", firedAt),
                IncidentEvent.class).getMatchedCount() > 0;
    }

    @Override
    public long closeStaleOpen(String target, Instant before, Instant at) {
        return mongo.updateMulti(
                Query.query(where("target").is(target).and("status").is(Status.OPEN).and("openedAt").lt(before)),
                new Update().set("status", Status.CLOSED).set("closedAt", at), IncidentEvent.class)
                .getModifiedCount();
    }

    @Override
    public long closeOpenScaleIn(String target, Instant at) {
        return mongo.updateMulti(Query.query(where("target").is(target).and("status").is(Status.OPEN)
                .and("kind").is(Kind.SCALE_IN)),
                new Update().set("status", Status.CLOSED).set("closedAt", at), IncidentEvent.class)
                .getModifiedCount();
    }

    @Override
    public boolean existsOpen(String target) {
        return mongo.exists(Query.query(where("target").is(target).and("status").is(Status.OPEN)),
                IncidentEvent.class);
    }

    @Override
    public void close(String id, Instant at) {
        mongo.updateFirst(Query.query(where("_id").is(id)),
                new Update().set("status", Status.CLOSED).set("closedAt", at), IncidentEvent.class);
    }

    @Override
    public Optional<IncidentEvent> findById(String id) {
        return Optional.ofNullable(mongo.findById(id, IncidentEvent.class));
    }
}
