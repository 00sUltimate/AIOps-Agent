package com.ultimate00s.aiops.decision.infrastructure;

import static org.springframework.data.mongodb.core.query.Criteria.where;

import com.ultimate00s.aiops.decision.domain.Decision;
import com.ultimate00s.aiops.decision.domain.DecisionRepository;
import com.ultimate00s.aiops.decision.domain.Outcome;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import org.bson.Document;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Repository;

@Repository
class MongoDecisionRepository implements DecisionRepository {

    private static final String COUNTERS = "aiops_counters";
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final MongoTemplate mongo;

    MongoDecisionRepository(MongoTemplate mongo) {
        this.mongo = mongo;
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
        String day = DAY.format(decidedAt.atZone(KST));
        // findAndModify + upsert 는 원자적이라 같은 날 동시 호출에서도 seq 가 겹치지 않는다.
        Document counter = mongo.findAndModify(
                Query.query(where("_id").is("decision-" + day)),
                new Update().inc("seq", 1),
                FindAndModifyOptions.options().upsert(true).returnNew(true),
                Document.class, COUNTERS);
        if (counter == null) {
            throw new IllegalStateException("판단 ID 카운터를 갱신하지 못했습니다: " + day);
        }
        return "DEC-%s-%03d".formatted(day, counter.getInteger("seq"));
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
