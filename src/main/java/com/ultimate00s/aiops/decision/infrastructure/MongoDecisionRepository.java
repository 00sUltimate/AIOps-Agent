package com.ultimate00s.aiops.decision.infrastructure;

import static org.springframework.data.mongodb.core.query.Criteria.where;

import com.ultimate00s.aiops.config.DailySequence;
import com.ultimate00s.aiops.decision.domain.Decision;
import com.ultimate00s.aiops.decision.domain.DecisionRepository;
import com.ultimate00s.aiops.decision.domain.Outcome;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import org.bson.Document;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Repository;

@Repository
class MongoDecisionRepository implements DecisionRepository {

    private final MongoTemplate mongo;
    private final DailySequence sequence;

    MongoDecisionRepository(MongoTemplate mongo, DailySequence sequence) {
        this.mongo = mongo;
        this.sequence = sequence;
    }

    @Override
    public Decision insert(Decision decision) {
        return mongo.insert(decision);
    }

    @Override
    public Decision save(Decision decision) {
        return mongo.save(decision);
    }

    @Override
    public String nextId(Instant decidedAt) {
        return sequence.next("decision", "DEC", decidedAt);
    }

    @Override
    public boolean existsActiveSince(String target, Instant since) {
        return mongo.exists(Query.query(where("target").is(target)
                .and("outcome").in(Outcome.IN_PROGRESS, Outcome.PENDING_APPROVAL)
                .and("decidedAt").gte(since)), Decision.class);
    }

    @Override
    public boolean existsExecutedSince(String target, Instant since) {
        // shortcut: 쿨다운을 실행 시각이 아니라 감지 시각 (decidedAt) 기준으로 잰다, 판단 기록에 실행 시각 필드가 생기면 그것으로 바꾼다
        return mongo.exists(Query.query(where("target").is(target)
                .and("outcome").is(Outcome.EXECUTED)
                .and("decidedAt").gte(since)), Decision.class);
    }

    @Override
    public long countAiAttemptsSince(Instant since) {
        return mongo.count(Query.query(where("decidedAt").gte(since).orOperator(
                where("decidedBy").is(Decision.DecidedBy.AI), where("aiError").ne(null))), Decision.class);
    }

    @Override
    public Optional<Decision> findById(String id) {
        return Optional.ofNullable(mongo.findById(id, Decision.class));
    }

    @Override
    public SearchResult search(Search c) {
        List<Criteria> all = new ArrayList<>();
        all.add(where("decidedAt").gte(c.from()));
        if (c.outcomes() != null) {
            all.add(where("outcome").in(c.outcomes()));
        }
        if (c.resource() != null) {
            all.add(where("resource").is(c.resource()));
        }
        if (c.event() != null) {
            all.add(where("eventTitle").is(c.event()));
        }
        if (c.q() != null) {
            Pattern p = Pattern.compile(Pattern.quote(c.q()), Pattern.CASE_INSENSITIVE);
            all.add(new Criteria().orOperator(where("_id").regex(p), where("eventTitle").regex(p),
                    where("decisionTitle").regex(p), where("reasonSummary").regex(p)));
        }
        Query filter = Query.query(new Criteria().andOperator(all));
        long total = mongo.count(filter, Decision.class);
        // 같은 시각 항목의 순서가 페이지마다 흔들리지 않도록 _id 로 보조 정렬한다.
        Query page = Query.of(filter)
                .with(Sort.by(Sort.Order.desc("decidedAt"), Sort.Order.desc("_id")))
                .skip((long) (c.page() - 1) * c.size())
                .limit(c.size());
        return new SearchResult(mongo.find(page, Decision.class), total);
    }

    @Override
    public OutcomeCounts counts(Instant from) {
        Aggregation agg = Aggregation.newAggregation(
                Aggregation.match(where("decidedAt").gte(from)),
                Aggregation.group("outcome").count().as("n"));
        Map<Outcome, Long> byOutcome = new EnumMap<>(Outcome.class);
        for (Document d : mongo.aggregate(agg, Decision.class, Document.class)) {
            byOutcome.put(Outcome.valueOf(d.getString("_id")), ((Number) d.get("n")).longValue());
        }
        long total = byOutcome.values().stream().mapToLong(Long::longValue).sum();
        long executed = byOutcome.getOrDefault(Outcome.EXECUTED, 0L);
        long noAction = byOutcome.getOrDefault(Outcome.NO_ACTION, 0L);
        long blocked = byOutcome.getOrDefault(Outcome.POLICY_BLOCKED, 0L);
        long failed = byOutcome.getOrDefault(Outcome.EXECUTION_FAILED, 0L);
        long pending = byOutcome.getOrDefault(Outcome.PENDING_APPROVAL, 0L);
        return new OutcomeCounts(total, executed, noAction, blocked, failed, pending,
                total - executed - noAction - blocked - failed - pending);
    }

    @Override
    public Facets facets(Instant from) {
        Query period = Query.query(where("decidedAt").gte(from));
        return new Facets(distinct(period, "resource"), distinct(period, "eventTitle"));
    }

    private List<String> distinct(Query period, String field) {
        return mongo.findDistinct(period, field, Decision.class, String.class).stream().sorted().toList();
    }
}
