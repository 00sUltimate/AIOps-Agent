package com.ultimate00s.aiops.config;

import static org.springframework.data.mongodb.core.query.Criteria.where;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import org.bson.Document;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Component;

// 판단 · 이벤트 ID 가 같은 방식 (KST 날짜별 카운터 컬렉션) 으로 번호를 받도록 공용으로 둔다.
@Component
public class DailySequence {

    private static final String COUNTERS = "aiops_counters";
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final MongoTemplate mongo;

    DailySequence(MongoTemplate mongo) {
        this.mongo = mongo;
    }

    /** {@code PREFIX-yyyyMMdd-NNN}. 카운터 키는 {@code name-yyyyMMdd}. */
    public String next(String name, String idPrefix, Instant at) {
        String day = DAY.format(at.atZone(KST));
        // findAndModify + upsert 는 원자적이라 같은 날 동시 호출에서도 seq 가 겹치지 않는다.
        Document counter = mongo.findAndModify(
                Query.query(where("_id").is(name + "-" + day)),
                new Update().inc("seq", 1),
                FindAndModifyOptions.options().upsert(true).returnNew(true),
                Document.class, COUNTERS);
        if (counter == null) {
            throw new IllegalStateException("ID 카운터를 갱신하지 못했습니다: " + name + "-" + day);
        }
        return "%s-%s-%03d".formatted(idPrefix, day, counter.getInteger("seq"));
    }
}
