package com.ultimate00s.aiops.trigger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ultimate00s.aiops.config.AiopsProperties;
import com.ultimate00s.aiops.decision.domain.Decision;
import com.ultimate00s.aiops.decision.domain.Decision.DecidedBy;
import com.ultimate00s.aiops.decision.domain.Decision.Mode;
import com.ultimate00s.aiops.decision.domain.DecisionRepository;
import com.ultimate00s.aiops.decision.domain.Outcome;
import com.ultimate00s.aiops.trigger.TriggerFakes.FakeMetrics;
import com.ultimate00s.aiops.trigger.TriggerFakes.RecordingHandler;
import com.ultimate00s.aiops.trigger.domain.IncidentEvent;
import com.ultimate00s.aiops.trigger.domain.IncidentEvent.Status;
import com.ultimate00s.aiops.trigger.domain.IncidentEvent.SuppressReason;
import jakarta.servlet.Filter;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;

@Testcontainers
@Import(TriggerFakes.class)
@SpringBootTest(properties = {"aiops.console.password=test-password", "aiops.webhook.token=test-token",
        "aiops.policy.targets[redis\\:main].alert-only=true"})
class AlertWebhookTests {

    @Container
    @ServiceConnection
    static final MongoDBContainer MONGO = new MongoDBContainer("mongo:7");

    static final String URL = "/internal/v1/alerts";
    static final String AUTH = "Bearer test-token";
    static final String WAS = "ecs:was-api";

    @Autowired WebApplicationContext context;
    @Autowired @Qualifier("springSecurityFilterChain") Filter securityFilterChain;
    @Autowired MongoTemplate mongo;
    @Autowired DecisionRepository decisions;
    @Autowired AiopsProperties props;
    @Autowired FakeMetrics metrics;
    @Autowired RecordingHandler handler;

    MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(securityFilterChain).build();
        mongo.remove(new Query(), IncidentEvent.class);
        mongo.remove(new Query(), Decision.class);
        mongo.remove(new Query(), "aiops_counters");
        metrics.values.clear();
        metrics.queried.clear();
        handler.handled.clear();
        handler.failure = null;
    }

    String promql(String target, String rule) {
        return props.policy().targets().get(target).rules().get(rule).promql();
    }

    void set(String rule, double value) {
        metrics.values.put(promql(WAS, rule), value);
    }

    static String body(String status, String target) {
        return "{\"alerts\":[{\"status\":\"" + status + "\",\"labels\":{\"alertname\":\"x\",\"target\":\""
                + target + "\"}}],\"receiver\":\"aiops\"}";
    }

    ResultActions fire(String target) throws Exception {
        return mvc.perform(post(URL).header("Authorization", AUTH).contentType(MediaType.APPLICATION_JSON)
                .content(body("firing", target)));
    }

    ResultActions send(String json) throws Exception {
        return mvc.perform(post(URL).header("Authorization", AUTH).contentType(MediaType.APPLICATION_JSON)
                .content(json));
    }

    static String alert(String labels) {
        return "{\"status\":\"firing\",\"labels\":{" + labels + "}}";
    }

    List<IncidentEvent> events() {
        return mongo.findAll(IncidentEvent.class);
    }

    void decision(Outcome outcome, Instant at) {
        decision(WAS, outcome, at);
    }

    void decision(String target, Outcome outcome, Instant at) {
        decisions.save(new Decision(decisions.nextId(at), null, at, "t", target, "ECS / WAS", "r", "d", "r", "s", outcome,
                Mode.AUTO, DecidedBy.AI, 1L, null, null, null, null, null, null, null, null, null));
    }

    @Test
    void breachCreatesOpenEventAndCallsHandlerOnce() throws Exception {
        set("cpu_high", 1.5); // critical 이라 임계 초과만으로 통과
        fire(WAS).andExpect(status().isAccepted());
        assertThat(events()).singleElement().satisfies(e -> {
            assertThat(e.status()).isEqualTo(Status.OPEN);
            assertThat(e.id()).matches("EVT-\\d{8}-001");
            assertThat(e.title()).isEqualTo("WAS CPU 임계치 초과");
            assertThat(e.resource()).isEqualTo("ECS / WAS");
            assertThat(e.rules()).hasSize(3);
        });
        assertThat(handler.handled).hasSize(1);
    }

    @Test
    void refireMergesWithoutNewRequest() throws Exception {
        set("cpu_high", 1.5);
        fire(WAS);
        Instant first = events().get(0).lastFiredAt();
        Thread.sleep(5);
        set("cpu_high", 2.0);
        fire(WAS).andExpect(status().isAccepted());
        assertThat(events()).singleElement().satisfies(e -> {
            assertThat(e.lastFiredAt()).isAfter(first);
            assertThat(e.rules().stream().filter(r -> r.name().equals("cpu_high")).findFirst().get().value())
                    .isEqualTo(2.0);
        });
        assertThat(handler.handled).hasSize(1);
    }

    @Test
    void lowScoreMakesNoEvent() throws Exception {
        set("p95_high", 0.9); // 0.125 < 1.0, critical 규칙은 공백
        fire(WAS).andExpect(status().isAccepted());
        assertThat(events()).isEmpty();
        assertThat(handler.handled).isEmpty();
    }

    // 수집 설정의 WAS job 은 was 이고 application 라벨은 붙지 않는다.
    @Test
    void wasCpuRuleReadsServiceAverageOfWasScrapeJob() {
        assertThat(promql(WAS, "cpu_high")).isEqualTo("avg(process_cpu_usage{job=\"was\"})");
    }

    @Test
    void cpuBreachAlonePasses() throws Exception {
        set("cpu_high", 0.71);
        fire(WAS).andExpect(status().isAccepted());
        assertThat(events()).singleElement().extracting(IncidentEvent::title).isEqualTo("WAS CPU 임계치 초과");
        assertThat(handler.handled).hasSize(1);
    }

    @Test
    void criticalRuleAlonePasses() throws Exception {
        set("error_5xx", 0.03);
        fire(WAS);
        assertThat(events()).singleElement().extracting(IncidentEvent::title).isEqualTo("WAS 5xx 비율 상승");
        assertThat(handler.handled).hasSize(1);
    }

    @Test
    void allMetricsEmptyMakesNoEvent() throws Exception {
        fire(WAS).andExpect(status().isAccepted());
        assertThat(events()).isEmpty();
        assertThat(handler.handled).isEmpty();
    }

    @Test
    void alertOnlyTargetMakesNoEvent() throws Exception {
        metrics.values.put(promql("redis:main", "cpu_high"), 0.95); // alert-only 가 아니면 통과할 값
        fire("redis:main").andExpect(status().isAccepted());
        assertThat(events()).isEmpty();
        assertThat(handler.handled).isEmpty();
    }

    @Test
    void activeDecisionSuppressesOnlyInsideWindow() throws Exception {
        set("cpu_high", 1.5);
        decision(Outcome.IN_PROGRESS, Instant.now().minus(1, ChronoUnit.MINUTES));
        fire(WAS);
        assertThat(events()).singleElement().satisfies(e -> {
            assertThat(e.status()).isEqualTo(Status.SUPPRESSED);
            assertThat(e.suppressReason()).isEqualTo(SuppressReason.ACTIVE_DECISION);
        });
        assertThat(handler.handled).isEmpty();

        mongo.remove(new Query(), IncidentEvent.class);
        mongo.remove(new Query(), Decision.class);
        decision(Outcome.IN_PROGRESS, Instant.now().minus(1, ChronoUnit.HOURS)); // window(15m) 밖
        fire(WAS);
        assertThat(events()).singleElement().extracting(IncidentEvent::status).isEqualTo(Status.OPEN);
        assertThat(handler.handled).hasSize(1);
    }

    @Test
    void cooldownSuppresses() throws Exception {
        set("cpu_high", 1.5);
        decision(Outcome.EXECUTED, Instant.now().minus(1, ChronoUnit.MINUTES));
        fire(WAS);
        assertThat(events()).singleElement().satisfies(e -> {
            assertThat(e.status()).isEqualTo(Status.SUPPRESSED);
            assertThat(e.suppressReason()).isEqualTo(SuppressReason.COOLDOWN);
        });
        assertThat(handler.handled).isEmpty();
    }

    @Test
    void pendingApprovalInsideWindowSuppresses() throws Exception {
        set("cpu_high", 1.5);
        decision(Outcome.PENDING_APPROVAL, Instant.now().minus(1, ChronoUnit.MINUTES));
        fire(WAS);
        assertThat(events()).singleElement().extracting(IncidentEvent::suppressReason)
                .isEqualTo(SuppressReason.ACTIVE_DECISION);
        assertThat(handler.handled).isEmpty();
    }

    @Test
    void otherTargetDecisionsDoNotSuppress() throws Exception {
        set("cpu_high", 1.5);
        decision("postgres:main", Outcome.IN_PROGRESS, Instant.now().minus(1, ChronoUnit.MINUTES));
        decision("postgres:main", Outcome.EXECUTED, Instant.now().minus(1, ChronoUnit.MINUTES));
        fire(WAS);
        assertThat(events()).singleElement().extracting(IncidentEvent::status).isEqualTo(Status.OPEN);
        assertThat(handler.handled).hasSize(1);
    }

    @Test
    void executedOutsideCooldownDoesNotSuppress() throws Exception {
        set("cpu_high", 1.5);
        decision(Outcome.EXECUTED, Instant.now().minus(10, ChronoUnit.MINUTES)); // cooldown(5m) 밖
        fire(WAS);
        assertThat(events()).singleElement().extracting(IncidentEvent::status).isEqualTo(Status.OPEN);
        assertThat(handler.handled).hasSize(1);
    }

    @Test
    void handlerFailureClosesEventSoNextFiringRequestsAgain() throws Exception {
        set("cpu_high", 1.5);
        handler.failure = new IllegalStateException("처리 실패");
        fire(WAS).andExpect(status().isAccepted());
        assertThat(events()).singleElement().satisfies(e -> {
            assertThat(e.status()).isEqualTo(Status.CLOSED);
            assertThat(e.closedAt()).isNotNull();
        });
        handler.failure = null;
        fire(WAS);
        assertThat(handler.handled).hasSize(2);
        assertThat(events().stream().filter(e -> e.status() == Status.OPEN)).hasSize(1);
    }

    @Test
    void staleOpenEventExpiresAndNewOneOpens() throws Exception {
        set("cpu_high", 1.5);
        Instant old = Instant.now().minus(1, ChronoUnit.HOURS); // window(15m) 보다 오래됨
        mongo.insert(new IncidentEvent("EVT-OLD", WAS, "ECS / WAS", "old", List.of(), 1.0, Status.OPEN, null, old, old,
                null));
        fire(WAS);
        assertThat(mongo.findById("EVT-OLD", IncidentEvent.class)).satisfies(e -> {
            assertThat(e.status()).isEqualTo(Status.CLOSED);
            assertThat(e.closedAt()).isNotNull();
        });
        assertThat(events().stream().filter(e -> e.status() == Status.OPEN)).hasSize(1);
        assertThat(handler.handled).hasSize(1);
    }

    @Test
    void freshOpenEventIsNotExpired() throws Exception {
        set("cpu_high", 1.5);
        fire(WAS);
        fire(WAS);
        assertThat(events()).singleElement().extracting(IncidentEvent::status).isEqualTo(Status.OPEN);
        assertThat(handler.handled).hasSize(1);
    }

    @Test
    void infiniteValueBreachesAndIsStored() throws Exception {
        set("p95_high", Double.POSITIVE_INFINITY);
        fire(WAS).andExpect(status().isAccepted());
        assertThat(events()).singleElement().satisfies(e -> {
            assertThat(e.title()).isEqualTo("WAS 응답 지연 상승");
            assertThat(e.score()).isEqualTo(Double.POSITIVE_INFINITY);
            assertThat(e.rules().stream().filter(r -> r.name().equals("p95_high")).findFirst().get().value())
                    .isEqualTo(Double.POSITIVE_INFINITY);
        });
        assertThat(handler.handled).hasSize(1);
    }

    @Test
    void missingOrWrongTokenIs401() throws Exception {
        mvc.perform(post(URL).contentType(MediaType.APPLICATION_JSON).content(body("firing", WAS)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("ERR_UNAUTHORIZED"));
        mvc.perform(post(URL).header("Authorization", "Bearer nope").contentType(MediaType.APPLICATION_JSON)
                .content(body("firing", WAS)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("ERR_UNAUTHORIZED"));
        assertThat(metrics.queried).isEmpty();
    }

    @Test
    void resolvedAndUnknownTargetAreIgnored() throws Exception {
        set("cpu_high", 1.5);
        mvc.perform(post(URL).header("Authorization", AUTH).contentType(MediaType.APPLICATION_JSON)
                .content(body("resolved", WAS))).andExpect(status().isAccepted());
        fire("unknown:x").andExpect(status().isAccepted());
        assertThat(events()).isEmpty();
        assertThat(metrics.queried).isEmpty();
        assertThat(handler.handled).isEmpty();
    }

    @Test
    void alertWithoutTargetLabelIsIgnored() throws Exception {
        set("cpu_high", 1.5);
        send("{\"alerts\":[" + alert("\"alertname\":\"x\"") + "]}").andExpect(status().isAccepted());
        assertThat(events()).isEmpty();
        assertThat(handler.handled).isEmpty();
    }

    @Test
    void legacyAiopsTargetLabelIsIgnored() throws Exception {
        set("cpu_high", 1.5);
        send("{\"alerts\":[" + alert("\"aiops_target\":\"" + WAS + "\"") + "]}").andExpect(status().isAccepted());
        assertThat(events()).isEmpty();
        assertThat(handler.handled).isEmpty();
    }

    @Test
    void notifyOnlyAlertIsIgnoredEvenForKnownTarget() throws Exception {
        set("cpu_high", 1.5);
        send("{\"alerts\":[" + alert("\"target\":\"" + WAS + "\",\"notify_only\":\"true\"") + "]}")
                .andExpect(status().isAccepted());
        assertThat(events()).isEmpty();
        assertThat(metrics.queried).isEmpty();
        assertThat(handler.handled).isEmpty();
    }

    @Test
    void mixedPayloadHandlesOnlyRegularAlert() throws Exception {
        set("cpu_high", 1.5);
        send("{\"alerts\":[" + alert("\"target\":\"postgres:main\",\"notify_only\":\"true\"") + ","
                + alert("\"target\":\"" + WAS + "\"") + "]}").andExpect(status().isAccepted());
        assertThat(events()).singleElement().extracting(IncidentEvent::target).isEqualTo(WAS);
        assertThat(handler.handled).hasSize(1);
    }

    @Test
    void concurrentWebhooksCreateOneOpenEvent() throws Exception {
        set("cpu_high", 1.5);
        int n = 8;
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> results = new java.util.ArrayList<>();
        for (int i = 0; i < n; i++) {
            results.add(pool.submit(() -> {
                go.await();
                return fire(WAS).andReturn().getResponse().getStatus();
            }));
        }
        go.countDown();
        for (Future<Integer> f : results) {
            assertThat(f.get()).isEqualTo(202);
        }
        pool.shutdown();
        assertThat(events().stream().filter(e -> e.status() == Status.OPEN)).hasSize(1);
        assertThat(handler.handled).hasSize(1);
    }
}
