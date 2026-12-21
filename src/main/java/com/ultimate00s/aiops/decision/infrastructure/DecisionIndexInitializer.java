package com.ultimate00s.aiops.decision.infrastructure;

import com.ultimate00s.aiops.decision.domain.Decision;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.stereotype.Component;

// Boot 4 는 자동 인덱스 생성이 꺼져 있어 기동 시 직접 만든다. 이미 있으면 아무 일도 하지 않는다.
@Component
@ConditionalOnProperty(name = "aiops.decision.ensure-index", havingValue = "true", matchIfMissing = true)
class DecisionIndexInitializer implements ApplicationRunner {

    private final MongoTemplate mongo;

    DecisionIndexInitializer(MongoTemplate mongo) {
        this.mongo = mongo;
    }

    @Override
    public void run(ApplicationArguments args) {
        mongo.indexOps(Decision.class).createIndex(new Index().on("decidedAt", Sort.Direction.DESC));
    }
}
