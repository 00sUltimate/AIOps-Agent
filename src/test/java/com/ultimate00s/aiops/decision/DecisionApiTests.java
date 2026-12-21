package com.ultimate00s.aiops.decision;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ultimate00s.aiops.decision.domain.Decision;
import com.ultimate00s.aiops.decision.domain.Decision.DecidedBy;
import com.ultimate00s.aiops.decision.domain.Decision.Mode;
import com.ultimate00s.aiops.decision.domain.DecisionRepository;
import com.ultimate00s.aiops.decision.domain.Outcome;
import jakarta.servlet.Filter;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;

@Testcontainers
@SpringBootTest(properties = {"aiops.console.password=test-password", "aiops.webhook.token=test-token"})
class DecisionApiTests {

    @Container
    @ServiceConnection
    static final MongoDBContainer MONGO = new MongoDBContainer("mongo:7");

    // spring-security-test 의존성을 늘리지 않으려고 Basic 헤더를 직접 만든다.
    static final String BASIC = "Basic " + java.util.Base64.getEncoder().encodeToString("admin:test-password".getBytes());
    static final String URL = "/api/v1/aiops/decisions";

    @Autowired WebApplicationContext context;
    @Autowired @Qualifier("springSecurityFilterChain") Filter securityFilterChain;
    @Autowired DecisionRepository repository;
    @Autowired MongoTemplate mongo;

    MockMvc mvc;
    Instant now;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(securityFilterChain).build();
        mongo.remove(new org.springframework.data.mongodb.core.query.Query(), Decision.class);
        mongo.remove(new org.springframework.data.mongodb.core.query.Query(), "aiops_counters");
        now = Instant.now();
    }

    Decision save(String id, Instant at, String event, String resource, String title, Outcome outcome) {
        return repository.save(new Decision(id, null, at, event, "ecs:was-api", resource, "ap-northeast-2", title,
                "근거 " + title, "요약", outcome, Mode.AUTO, DecidedBy.AI, 1000L, null, null, null, null, null,
                null, null, null, null));
    }

    ResultActions call(String url) throws Exception {
        return mvc.perform(get(url).header("Authorization", BASIC));
    }

    @Test
    void ensuresDecidedAtIndexOnStartup() {
        assertThat(mongo.indexOps(Decision.class).getIndexInfo()).anyMatch(i -> i.getName().equals("decidedAt_-1"));
    }

    @Test
    void listsNewestFirstWithPagingAndTotal() throws Exception {
        for (int i = 0; i < 5; i++) {
            save("DEC-" + i, now.minus(i, ChronoUnit.MINUTES), "e", "r", "t" + i, Outcome.EXECUTED);
        }
        call(URL + "?size=2&page=2").andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].id").value("DEC-2"))
                .andExpect(jsonPath("$.items[1].id").value("DEC-3"))
                .andExpect(jsonPath("$.page").value(2)).andExpect(jsonPath("$.size").value(2))
                .andExpect(jsonPath("$.total").value(5));
        call(URL).andExpect(jsonPath("$.items[0].id").value("DEC-0")).andExpect(jsonPath("$.size").value(8));
    }

    @Test
    void filtersByOutcomeResourceEventAndQ() throws Exception {
        save("DEC-A", now, "CPU 초과", "ECS / WAS", "태스크 추가 (2+)", Outcome.EXECUTED);
        save("DEC-B", now.minusSeconds(1), "5xx 급증", "ALB / WAS", "조치 없음", Outcome.NO_ACTION);
        save("DEC-C", now.minusSeconds(2), "CPU 초과", "ECS / WAS", "차단됨", Outcome.POLICY_BLOCKED);
        save("DEC-D", now.minusSeconds(3), "CPU 초과", "ECS / WAS", "실패", Outcome.EXECUTION_FAILED);
        save("DEC-E", now.minusSeconds(4), "CPU 초과", "ECS / WAS", "승인", Outcome.PENDING_APPROVAL);

        call(URL + "?outcome=NO_ACTION").andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].id").value("DEC-B"));
        call(URL + "?outcome=NEEDS_CHECK").andExpect(jsonPath("$.total").value(3))
                .andExpect(jsonPath("$.items[*].id", org.hamcrest.Matchers.contains("DEC-C", "DEC-D", "DEC-E")));
        call(URL + "?resource=ALB / WAS").andExpect(jsonPath("$.total").value(1));
        call(URL + "?event=5xx 급증").andExpect(jsonPath("$.total").value(1));
        // 대소문자 무시, id 일부 일치
        call(URL + "?q=dec-b").andExpect(jsonPath("$.total").value(1));
        call(URL + "?q=조치").andExpect(jsonPath("$.total").value(1));
        // 정규식 메타문자는 리터럴: "(2+)" 는 그 문자열만, "." 은 모든 문자에 맞지 않는다.
        call(URL + "?q=(2+)").andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.items[0].id").value("DEC-A"));
        call(URL + "?q=.*").andExpect(jsonPath("$.total").value(0));
    }

    @Test
    void summaryAndFacetsFollowOnlyThePeriod() throws Exception {
        save("DEC-1", now, "e1", "r1", "a", Outcome.EXECUTED);
        save("DEC-2", now, "e2", "r2", "b", Outcome.DRY_RUN);
        save("DEC-3", now, "e1", "r1", "c", Outcome.IN_PROGRESS);
        save("DEC-4", now, "e1", "r1", "d", Outcome.POLICY_BLOCKED);
        save("DEC-OLD", now.minus(48, ChronoUnit.HOURS), "old", "rold", "x", Outcome.EXECUTION_FAILED);

        call(URL + "?outcome=EXECUTED&resource=r1&q=a")
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.summary.total").value(4))
                .andExpect(jsonPath("$.summary.executed").value(1))
                .andExpect(jsonPath("$.summary.policyBlocked").value(1))
                .andExpect(jsonPath("$.summary.executionFailed").value(0))
                .andExpect(jsonPath("$.summary.other").value(2))
                .andExpect(jsonPath("$.facets.resources", org.hamcrest.Matchers.contains("r1", "r2")))
                .andExpect(jsonPath("$.facets.events", org.hamcrest.Matchers.contains("e1", "e2")));
        call(URL + "?hours=72").andExpect(jsonPath("$.summary.total").value(5))
                .andExpect(jsonPath("$.summary.executionFailed").value(1));
    }

    @Test
    void detailReturnsDocumentWithIdAnd404() throws Exception {
        save("DEC-X", now, "e", "r", "t", Outcome.EXECUTED);
        call(URL + "/DEC-X").andExpect(status().isOk()).andExpect(jsonPath("$.id").value("DEC-X"))
                .andExpect(jsonPath("$.outcome").value("EXECUTED")).andExpect(jsonPath("$.mode").value("AUTO"));
        call(URL + "/DEC-NONE").andExpect(status().isNotFound())
                .andExpect(jsonPath("$.status").value(404))
                .andExpect(jsonPath("$.code").value("ERR_DECISION_NOT_FOUND"));
    }

    @Test
    void invalidParametersAre400() throws Exception {
        for (String bad : List.of("hours=0", "hours=721", "hours=abc", "size=0", "size=101", "page=0",
                "outcome=BOGUS", "outcome=needs_check")) {
            call(URL + "?" + bad).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("ERR_VALIDATION"));
        }
    }

    @Test
    void unauthenticatedGetsProblemBodyAndBasicChallenge() throws Exception {
        mvc.perform(get(URL)).andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", org.hamcrest.Matchers.startsWith("Basic")))
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.code").value("ERR_UNAUTHORIZED"));
    }

    @Test
    void concurrentNextIdNeverCollides() throws Exception {
        int n = 40;
        Set<String> ids = ConcurrentHashMap.newKeySet();
        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            List<Future<?>> futures = IntStream.range(0, n)
                    .mapToObj(i -> pool.submit(() -> ids.add(repository.nextId(now)))).collect(java.util.stream.Collectors.toList());
            for (Future<?> f : futures) {
                f.get();
            }
        }
        assertThat(ids).hasSize(n);
    }

    @Test
    void nextIdUsesKstDate() {
        // UTC 14:59 은 KST 23:59 (같은 날), UTC 15:00 은 KST 다음 날 00:00
        assertThat(repository.nextId(Instant.parse("2026-12-21T14:59:59Z"))).isEqualTo("DEC-20261221-001");
        assertThat(repository.nextId(Instant.parse("2026-12-21T15:00:00Z"))).isEqualTo("DEC-20261222-001");
        assertThat(repository.nextId(Instant.parse("2026-12-21T00:00:00Z"))).isEqualTo("DEC-20261221-002");
    }
}
