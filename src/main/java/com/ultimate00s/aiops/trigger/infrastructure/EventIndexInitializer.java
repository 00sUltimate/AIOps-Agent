package com.ultimate00s.aiops.trigger.infrastructure;

import static org.springframework.data.mongodb.core.query.Criteria.where;

import com.ultimate00s.aiops.trigger.domain.IncidentEvent;
import com.ultimate00s.aiops.trigger.domain.IncidentEvent.Status;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.index.PartialIndexFilter;
import org.springframework.stereotype.Component;

// 대상당 OPEN 이벤트를 하나로 보장하는 부분 유니크 인덱스. 동시 웹훅의 중복 삽입을 DB 가 막는다.
@Component
@ConditionalOnProperty(name = "aiops.trigger.ensure-index", havingValue = "true", matchIfMissing = true)
class EventIndexInitializer implements ApplicationRunner {

    private final MongoTemplate mongo;

    EventIndexInitializer(MongoTemplate mongo) {
        this.mongo = mongo;
    }

    @Override
    public void run(ApplicationArguments args) {
        mongo.indexOps(IncidentEvent.class).createIndex(new Index().on("target", Sort.Direction.ASC).unique()
                .named("target_open_unique")
                .partial(PartialIndexFilter.of(where("status").is(Status.OPEN.name()))));
    }
}
