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
import com.ultimate00s.aiops.trigger.TriggerFakes.FakeWasCapacity;
import com.ultimate00s.aiops.trigger.TriggerFakes.RecordingHandler;
import com.ultimate00s.aiops.trigger.domain.EventRepository;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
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
        // 기본값 (30m · 0.1) 과 달라야 설정이 쓰이는지 보인다
        "aiops.policy.rejudge-suppress-window=20m", "aiops.policy.rejudge-score-margin=0.2",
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
    @Autowired EventRepository eventRepository;
    @Autowired AiopsProperties props;
    @Autowired FakeMetrics metrics;
    @Autowired RecordingHandler handler;
    @Autowired FakeWasCapacity wasCapacity;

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
        wasCapacity.atMax = false;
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

    /** 마지막으로 넘긴 이벤트의 판단이 at 시각에 이 결과로 끝난 상태를 만든다. */
    void judged(Outcome outcome, Instant at) {
        judged(outcome, at, DecidedBy.AI, null);
    }

    void judged(Outcome outcome, Instant at, DecidedBy by, String aiError) {
        String eventId = handler.handled.getLast().id();
        decisions.insert(new Decision(decisions.nextId(at), eventId, at, "t", WAS, "ECS / WAS", "r", "d", "r", "s",
                outcome, Mode.AUTO, by, 1L, null, null, null, null, null, null, null, null, aiError));
        eventRepository.close(eventId, at);
    }

    static Instant minutesAgo(long minutes) {
        return Instant.now().minus(minutes, ChronoUnit.MINUTES);
    }

    List<IncidentEvent> suppressed() {
        return events().stream().filter(e -> e.status() == Status.SUPPRESSED).toList();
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
        set("p95_high", 0.59); // 0.97 < 1.0, critical 규칙은 공백
        fire(WAS).andExpect(status().isAccepted());
        assertThat(events()).isEmpty();
        assertThat(handler.handled).isEmpty();
    }

    @Test
    void p95AtTwiceThresholdAlonePasses() throws Exception {
        set("p95_high", 0.61); // 1.03 ≥ 1.0
        fire(WAS).andExpect(status().isAccepted());
        assertThat(events()).singleElement().extracting(IncidentEvent::title).isEqualTo("WAS 응답 지연 상승");
        assertThat(handler.handled).hasSize(1);
    }

    // 수집 설정의 WAS job 은 was 이고 application 라벨은 붙지 않는다.
    @Test
    void wasCpuRuleReadsServiceAverageOfWasScrapeJob() {
        assertThat(promql(WAS, "cpu_high")).isEqualTo("avg(avg_over_time(process_cpu_usage{job=\"was\"}[1m]) * system_cpu_count{job=\"was\"}) / 0.5");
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

    @ParameterizedTest
    @EnumSource(names = {"NO_ACTION", "DRY_RUN", "POLICY_BLOCKED", "EXECUTION_FAILED"})
    void unactedDecisionSuppressesRefireOfSameOrBetterSituation(Outcome outcome) throws Exception {
        set("cpu_high", 2.0);
        fire(WAS);
        judged(outcome, minutesAgo(19));

        fire(WAS).andExpect(status().isAccepted());
        set("cpu_high", 1.5);
        fire(WAS).andExpect(status().isAccepted());

        assertThat(handler.handled).hasSize(1);
        assertThat(suppressed()).hasSize(2).extracting(IncidentEvent::suppressReason)
                .containsOnly(SuppressReason.UNCHANGED_SITUATION);
    }

    @Test
    void unactedDecisionOutsideWindowIsJudgedAgain() throws Exception {
        set("cpu_high", 1.5);
        fire(WAS);
        judged(Outcome.NO_ACTION, minutesAgo(21));
        fire(WAS);
        assertThat(handler.handled).hasSize(2);
    }

    @Test
    void higherScoreIsJudgedAgainAndBecomesTheNewBaseline() throws Exception {
        set("cpu_high", 1.5);
        fire(WAS);
        judged(Outcome.NO_ACTION, minutesAgo(10));
        set("cpu_high", 1.8);
        fire(WAS);
        assertThat(handler.handled).hasSize(2);

        judged(Outcome.NO_ACTION, minutesAgo(5));
        fire(WAS);
        assertThat(handler.handled).hasSize(2);
        assertThat(suppressed()).hasSize(1);
    }

    // 경계 행의 값은 부동소수점으로도 정확히 허용 폭의 끝이 되는 값이다.
    @ParameterizedTest
    @CsvSource({
            // 기준 1.2 (1 이상 — 상대 폭): 1.15배 · 정확히 1.2배 · 1.3배
            "cpu_high, 1.54, 1.666, 1", "cpu_high, 1.54, 1.708, 1", "cpu_high, 1.54, 1.792, 2",
            // 기준 2.0 (상대 폭): 2.3 · 2.6
            "cpu_high, 2.1, 2.31, 1", "cpu_high, 2.1, 2.52, 2",
            // 임계 근처, 기준 0.0125 (1 미만 — 절대 폭): 0.01875 · 0.12 · 0.23
            "error_5xx, 0.02025, 0.020375, 1", "error_5xx, 0.02025, 0.0224, 1", "error_5xx, 0.02025, 0.0246, 2"})
    void scoreRiseWithinMarginIsSuppressed(String rule, double before, double after, int judgements)
            throws Exception {
        set(rule, before);
        fire(WAS);
        judged(Outcome.NO_ACTION, minutesAgo(10));
        set(rule, after);
        fire(WAS);
        assertThat(handler.handled).hasSize(judgements);
    }

    // 직전 판단은 p95 4.0초 (기여 12.3) · 5xx 2.2% (0.1). 재알림은 p95 가 회복돼 합산 점수로는 언제나 나아졌다.
    @ParameterizedTest
    @CsvSource({"0.098, 2", "0.025, 1"}) // 5xx 기여 3.9 · 0.25 (허용 폭 안)
    void worsenedRuleIsJudgedAgainEvenWhenOtherRuleRecovers(double error5xx, int judgements) throws Exception {
        set("p95_high", 4.0);
        set("error_5xx", 0.022);
        fire(WAS);
        judged(Outcome.NO_ACTION, minutesAgo(10));
        set("p95_high", 0.3);
        set("error_5xx", error5xx);
        fire(WAS);
        assertThat(handler.handled).hasSize(judgements);
    }

    @Test
    void totalScoreRiseIsJudgedAgainEvenWhenEachRuleIsWithinMargin() throws Exception {
        set("cpu_high", 0.77); // 기여 0.1
        set("error_5xx", 0.022); // 0.1
        fire(WAS);
        judged(Outcome.NO_ACTION, minutesAgo(10));
        set("cpu_high", 0.875); // 0.25
        set("error_5xx", 0.025); // 0.25
        fire(WAS);
        assertThat(handler.handled).hasSize(2);
    }

    @Test
    void situationWorsenedByMergeDuringJudgementIsJudgedAgain() throws Exception {
        set("cpu_high", 1.5);
        fire(WAS);
        set("cpu_high", 2.0);
        fire(WAS); // 판단 중 병합
        judged(Outcome.NO_ACTION, minutesAgo(10));
        fire(WAS);
        assertThat(handler.handled).hasSize(2);
    }

    @Test
    void ruleBreachedByMergeDuringJudgementIsJudgedAgain() throws Exception {
        set("cpu_high", 1.5);
        fire(WAS);
        set("cpu_high", 0.5);
        set("error_5xx", 0.021);
        fire(WAS); // 판단 중 병합
        judged(Outcome.NO_ACTION, minutesAgo(10));
        fire(WAS);
        assertThat(handler.handled).hasSize(2);
    }

    @Test
    void eventStoredBeforeJudgedFieldFallsBackToStoredScoreAndRules() throws Exception {
        set("cpu_high", 1.5);
        fire(WAS);
        judged(Outcome.NO_ACTION, minutesAgo(10));
        mongo.updateMulti(new Query(), new Update().unset("judged"), IncidentEvent.class);
        fire(WAS);
        assertThat(handler.handled).hasSize(1);
        assertThat(suppressed()).hasSize(1);
        set("cpu_high", 2.0);
        fire(WAS);
        assertThat(handler.handled).hasSize(2);
    }

    @ParameterizedTest
    @CsvSource({"true, 2", "false, 1"})
    void refireIsJudgedAgainOnlyWhenTasksReachedMaxSinceLastDecision(boolean atMaxNow, int judgements)
            throws Exception {
        set("cpu_high", 1.5);
        fire(WAS);
        judged(Outcome.NO_ACTION, minutesAgo(10));
        wasCapacity.atMax = atMaxNow;
        fire(WAS);
        assertThat(handler.handled).hasSize(judgements);
        assertThat(suppressed()).hasSize(2 - judgements);
    }

    @Test
    void newlyBreachedRuleIsJudgedAgainEvenWithLowerScore() throws Exception {
        set("cpu_high", 1.5);
        fire(WAS);
        judged(Outcome.NO_ACTION, minutesAgo(10));
        set("cpu_high", 0.5);
        set("error_5xx", 0.021);
        fire(WAS);
        assertThat(handler.handled).hasSize(2);
        assertThat(handler.handled.getLast().score()).isLessThan(handler.handled.getFirst().score());
    }

    @Test
    void failedAiAttemptSuppressesButDecisionWithoutAiCallDoesNot() throws Exception {
        set("cpu_high", 1.5);
        fire(WAS);
        judged(Outcome.NO_ACTION, minutesAgo(10), DecidedBy.DEFAULT_POLICY, null); // 시간당 상한 도달 등
        fire(WAS);
        assertThat(handler.handled).hasSize(2);

        judged(Outcome.NO_ACTION, minutesAgo(5), DecidedBy.DEFAULT_POLICY, "TIMEOUT");
        fire(WAS);
        assertThat(handler.handled).hasSize(2);
        assertThat(suppressed()).hasSize(1);
    }

    @Test
    void decisionWithoutAiCallDoesNotHideEarlierAiDecision() throws Exception {
        set("cpu_high", 1.5);
        fire(WAS);
        judged(Outcome.NO_ACTION, minutesAgo(10));
        judged(Outcome.NO_ACTION, minutesAgo(5), DecidedBy.DEFAULT_POLICY, null);
        fire(WAS);
        assertThat(handler.handled).hasSize(1);
        assertThat(suppressed()).hasSize(1);
    }

    @Test
    void executionAfterUnactedDecisionLeavesOnlyCooldown() throws Exception {
        set("cpu_high", 1.5);
        fire(WAS);
        judged(Outcome.NO_ACTION, minutesAgo(15));
        judged(Outcome.EXECUTED, minutesAgo(6)); // cooldown(5m) 밖
        fire(WAS);
        assertThat(handler.handled).hasSize(2);
    }

    @Test
    void unactedDecisionOfOtherTargetWithSameResourceDoesNotSuppress() throws Exception {
        set("cpu_high", 1.5);
        fire(WAS);
        judged(Outcome.PENDING_APPROVAL, minutesAgo(18)); // 활성 판단 창(15m) 밖
        String eventId = handler.handled.getLast().id();
        decisions.insert(new Decision("DEC-OTHER", eventId, minutesAgo(5), "t", "postgres:main", "ECS / WAS", "r", "d",
                "r", "s", Outcome.NO_ACTION, Mode.AUTO, DecidedBy.AI, 1L, null, null, null, null, null, null, null,
                null, null));
        fire(WAS);
        assertThat(handler.handled).hasSize(2);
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
                null, null, null));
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
