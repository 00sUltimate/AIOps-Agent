package com.ultimate00s.aiops.trigger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ultimate00s.aiops.config.AiopsProperties;
import com.ultimate00s.aiops.config.AiopsProperties.Rule;
import com.ultimate00s.aiops.decision.domain.Decision;
import com.ultimate00s.aiops.decision.domain.Decision.DecidedBy;
import com.ultimate00s.aiops.decision.domain.Decision.Mode;
import com.ultimate00s.aiops.decision.domain.DecisionRepository;
import com.ultimate00s.aiops.decision.domain.Outcome;
import com.ultimate00s.aiops.trigger.TriggerFakes.FakeMetrics;
import com.ultimate00s.aiops.trigger.TriggerFakes.RecordingHandler;
import com.ultimate00s.aiops.trigger.domain.EventRepository;
import com.ultimate00s.aiops.trigger.domain.IncidentEvent;
import com.ultimate00s.aiops.trigger.domain.IncidentEvent.Kind;
import com.ultimate00s.aiops.trigger.domain.IncidentEvent.Status;
import com.ultimate00s.aiops.trigger.domain.IncidentEvent.SuppressReason;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;

// 축소 알림 (scale_in="true") 과 과부하 알림의 병합 · 억제 · 우선순위.
@Testcontainers
@Import(TriggerFakes.class)
@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(properties = {"aiops.console.password=test-password", "aiops.webhook.token=test-token",
        "AIOPS_POSTGRES_ASG_NAME=asg-pg"})
class ScaleInTriggerTests {

    @Container
    @ServiceConnection
    static final MongoDBContainer MONGO = new MongoDBContainer("mongo:7");

    static final String PG = "postgres:main";

    @Autowired WebApplicationContext context;
    @Autowired MongoTemplate mongo;
    @Autowired DecisionRepository decisions;
    @Autowired AiopsProperties props;
    @Autowired FakeMetrics metrics;
    @Autowired RecordingHandler handler;
    @MockitoSpyBean EventRepository eventRepository;

    @BeforeEach
    void setUp() {
        mongo.remove(new Query(), IncidentEvent.class);
        mongo.remove(new Query(), Decision.class);
        metrics.values.clear();
        metrics.queried.clear();
        handler.handled.clear();
        props.policy().targets().values().forEach(t -> t.scaleInRules().values()
                .forEach(r -> metrics.values.put(r.promql(), r.threshold() / 2)));
    }

    Rule scaleInRule(String name) {
        return props.policy().targets().get(PG).scaleInRules().get(name);
    }

    void overloaded() {
        metrics.values.put(props.policy().targets().get(PG).rules().get("cpu_high").promql(), 0.9);
    }

    static String alert(String target, boolean scaleIn) {
        return "{\"status\":\"firing\",\"labels\":{\"target\":\"" + target + "\""
                + (scaleIn ? ",\"scale_in\":\"true\"" : "") + "}}";
    }

    void send(String... alerts) throws Exception {
        MockMvcBuilders.webAppContextSetup(context).build().perform(post(AlertWebhookTests.URL)
                .header("Authorization", AlertWebhookTests.AUTH).contentType(MediaType.APPLICATION_JSON)
                .content("{\"alerts\":[" + String.join(",", alerts) + "]}")).andExpect(status().isAccepted());
    }

    void fireScaleIn() throws Exception {
        send(alert(PG, true));
    }

    void fireOverload() throws Exception {
        overloaded();
        send(alert(PG, false));
    }

    List<IncidentEvent> events(Kind kind) {
        return mongo.findAll(IncidentEvent.class).stream().filter(e -> e.kind() == kind).toList();
    }

    /** 마지막으로 넘긴 이벤트의 판단이 minutes 분 전에 이 결과로 끝난 상태를 만든다. */
    void judged(Outcome outcome, long minutes) {
        eventRepository.close(recorded(outcome, minutes), Instant.now().minus(minutes, ChronoUnit.MINUTES));
    }

    /** 마지막으로 넘긴 이벤트의 판단 기록만 남기고 이벤트는 그대로 둔다. 이벤트 ID 를 돌려준다. */
    String recorded(Outcome outcome, long minutes) {
        String eventId = handler.handled.getLast().id();
        Instant at = Instant.now().minus(minutes, ChronoUnit.MINUTES);
        decisions.insert(new Decision(decisions.nextId(at), eventId, at, "t", PG,
                props.policy().targets().get(PG).resource(), "r", "d", "r", "s", outcome, Mode.AUTO, DecidedBy.AI, 1L,
                null, null, null, null, null, null, null, null, null));
        return eventId;
    }

    /** 다른 대상 (redis:main) 의 과부하 판단이 방금 이 결과로 남은 상태를 만든다. */
    void otherTargetOverloadDecided(Outcome outcome) {
        Instant now = Instant.now();
        eventRepository.insert(new IncidentEvent("EVT-OTHER", "redis:main", "r", "t", List.of(), 0, Status.CLOSED,
                null, now, now, now, null, Kind.OVERLOAD));
        decisions.insert(new Decision("DEC-OTHER", "EVT-OTHER", now, "t", "redis:main", "r", "r", "d", "r", "s",
                outcome, Mode.AUTO, DecidedBy.AI, 1L, null, null, null, null, null, null, null, null, null));
    }

    @Test
    void scaleInAlertCreatesScaleInEvent() throws Exception {
        fireScaleIn();
        assertThat(handler.handled).singleElement().satisfies(e -> {
            assertThat(e.kind()).isEqualTo(Kind.SCALE_IN);
            assertThat(e.status()).isEqualTo(Status.OPEN);
            assertThat(e.rules()).extracting(r -> r.name()).containsExactlyInAnyOrder("cpu_sum", "conn_sum",
                    "repl_lag");
        });
        assertThat(events(Kind.SCALE_IN)).hasSize(1);
    }

    @Test
    void ruleAtThresholdOrWithoutValueMakesNoScaleInEvent() throws Exception {
        metrics.values.put(scaleInRule("conn_sum").promql(), scaleInRule("conn_sum").threshold());
        fireScaleIn();
        metrics.values.remove(scaleInRule("conn_sum").promql());
        fireScaleIn();
        assertThat(mongo.findAll(IncidentEvent.class)).isEmpty();
        assertThat(handler.handled).isEmpty();
    }

    @Test
    void targetsWithoutScaleInRulesOrAsgNameIgnoreScaleInAlertWithLog(CapturedOutput output) throws Exception {
        // WAS 과부하 규칙이 넘어 있어도 축소 알림이 과부하 이벤트를 만들지 않는다.
        metrics.values.put(props.policy().targets().get("ecs:was-api").rules().get("cpu_high").promql(), 0.99);
        send(alert("ecs:was-api", true), alert("redis:main", true)); // redis 는 ASG 이름이 비어 있다
        assertThat(mongo.findAll(IncidentEvent.class)).isEmpty();
        assertThat(handler.handled).isEmpty();
        assertThat(metrics.queried).isEmpty();
        assertThat(output).contains("축소 알림 무시: target=ecs:was-api", "축소 알림 무시: target=redis:main");
    }

    @Test
    void repeatedScaleInAlertMergesIntoOpenScaleInEvent() throws Exception {
        fireScaleIn();
        fireScaleIn();
        assertThat(mongo.findAll(IncidentEvent.class)).hasSize(1);
        assertThat(handler.handled).hasSize(1);
    }

    @Test
    void scaleInAlertIsSuppressedNotMergedWhileOverloadIsOpen() throws Exception {
        fireOverload();
        // kind 필드가 생기기 전에 저장된 과부하 이벤트도 같게 다룬다.
        mongo.updateMulti(new Query(), new Update().unset("kind"), IncidentEvent.class);
        IncidentEvent before = events(Kind.OVERLOAD).getFirst();
        fireScaleIn();
        assertThat(events(Kind.OVERLOAD)).containsExactly(before);
        assertThat(events(Kind.SCALE_IN)).singleElement().satisfies(e -> {
            assertThat(e.status()).isEqualTo(Status.SUPPRESSED);
            assertThat(e.suppressReason()).isEqualTo(SuppressReason.ACTIVE_DECISION);
        });
        assertThat(handler.handled).hasSize(1);

        fireOverload(); // 예전 문서에도 병합된다
        assertThat(events(Kind.OVERLOAD)).hasSize(1);
        assertThat(handler.handled).hasSize(1);
    }

    @Test
    void overloadClosesOpenScaleInEventAndIsJudged() throws Exception {
        fireScaleIn();
        fireOverload();
        assertThat(events(Kind.SCALE_IN)).singleElement().extracting(IncidentEvent::status).isEqualTo(Status.CLOSED);
        assertThat(events(Kind.OVERLOAD)).singleElement().extracting(IncidentEvent::status).isEqualTo(Status.OPEN);
        assertThat(handler.handled).extracting(IncidentEvent::kind).containsExactly(Kind.SCALE_IN, Kind.OVERLOAD);
    }

    @Test
    void suppressedOverloadStillClosesOpenScaleInEvent() throws Exception {
        fireOverload();
        judged(Outcome.NO_ACTION, 20);
        fireScaleIn();
        fireOverload();
        assertThat(events(Kind.OVERLOAD)).extracting(IncidentEvent::status)
                .containsExactlyInAnyOrder(Status.CLOSED, Status.SUPPRESSED);
        assertThat(events(Kind.SCALE_IN)).singleElement().extracting(IncidentEvent::status).isEqualTo(Status.CLOSED);
    }

    @Test
    void overloadWinsWhenScaleInEventSlipsInJustBeforeInsert() throws Exception {
        Instant now = Instant.now();
        IncidentEvent rival = new IncidentEvent("EVT-RIVAL", PG, "r", "t", List.of(), 0, Status.OPEN, null, now, now,
                null, null, Kind.SCALE_IN);
        doAnswer(inv -> {
            mongo.insert(rival);
            return inv.callRealMethod();
        }).doCallRealMethod().when(eventRepository).insert(any());
        fireOverload();
        assertThat(handler.handled).singleElement().extracting(IncidentEvent::kind).isEqualTo(Kind.OVERLOAD);
        assertThat(mongo.findById("EVT-RIVAL", IncidentEvent.class).status()).isEqualTo(Status.CLOSED);
    }

    @Test
    void overloadIsKeptWhenCollidingScaleInEventClosesItself() throws Exception {
        Instant now = Instant.now();
        IncidentEvent rival = new IncidentEvent("EVT-RIVAL", PG, "r", "t", List.of(), 0, Status.OPEN, null, now, now,
                null, null, Kind.SCALE_IN);
        doAnswer(inv -> {
            mongo.insert(rival);
            try {
                return inv.callRealMethod();
            } finally {
                eventRepository.close(rival.id(), now);
            }
        }).doCallRealMethod().when(eventRepository).insert(any());
        fireOverload();
        assertThat(handler.handled).singleElement().extracting(IncidentEvent::kind).isEqualTo(Kind.OVERLOAD);
        assertThat(events(Kind.OVERLOAD)).singleElement().extracting(IncidentEvent::status).isEqualTo(Status.OPEN);
    }

    @Test
    void overloadIsHandledFirstWhenOneBodyHasBoth() throws Exception {
        overloaded();
        send(alert(PG, true), alert(PG, false));
        assertThat(handler.handled).singleElement().extracting(IncidentEvent::kind).isEqualTo(Kind.OVERLOAD);
    }

    @Test
    void scaleInIsSuppressedDuringCooldownAndAfterUnactedScaleInDecision() throws Exception {
        fireOverload();
        judged(Outcome.EXECUTED, 1);
        fireScaleIn();
        assertThat(events(Kind.SCALE_IN)).singleElement().extracting(IncidentEvent::suppressReason)
                .isEqualTo(SuppressReason.COOLDOWN);

        mongo.remove(new Query(), IncidentEvent.class);
        mongo.remove(new Query(), Decision.class);
        fireScaleIn();
        judged(Outcome.DRY_RUN, 10);
        fireScaleIn();
        assertThat(events(Kind.SCALE_IN)).extracting(IncidentEvent::suppressReason)
                .containsExactlyInAnyOrder(null, SuppressReason.UNCHANGED_SITUATION);
    }

    @Test
    void overloadIsJudgedWhileScaleInDecisionIsInProgress() throws Exception {
        fireScaleIn();
        recorded(Outcome.IN_PROGRESS, 0);
        otherTargetOverloadDecided(Outcome.IN_PROGRESS);
        fireOverload();
        assertThat(events(Kind.SCALE_IN)).singleElement().extracting(IncidentEvent::status).isEqualTo(Status.CLOSED);
        assertThat(handler.handled).extracting(IncidentEvent::kind).containsExactly(Kind.SCALE_IN, Kind.OVERLOAD);
    }

    @Test
    void overloadIsJudgedDuringCooldownOfExecutedScaleIn() throws Exception {
        fireScaleIn();
        judged(Outcome.EXECUTED, 1);
        otherTargetOverloadDecided(Outcome.EXECUTED);
        fireOverload();
        assertThat(handler.handled).extracting(IncidentEvent::kind).containsExactly(Kind.SCALE_IN, Kind.OVERLOAD);
    }

    // 축소 판단이 더 최근에 있어도 그 앞의 과부하 판단은 계속 과부하를 억제한다.
    @ParameterizedTest
    @CsvSource({"IN_PROGRESS, ACTIVE_DECISION", "PENDING_APPROVAL, ACTIVE_DECISION", "EXECUTED, COOLDOWN"})
    void overloadDecisionStillSuppressesBothKinds(Outcome outcome, SuppressReason reason) throws Exception {
        fireOverload();
        judged(outcome, 2);
        Instant now = Instant.now();
        eventRepository.insert(new IncidentEvent("EVT-IN", PG, "r", "t", List.of(), 0, Status.CLOSED, null, now, now,
                now, null, Kind.SCALE_IN));
        decisions.insert(new Decision("DEC-IN", "EVT-IN", now, "t", PG, "r", "r", "d", "r", "s", outcome, Mode.AUTO,
                DecidedBy.AI, 1L, null, null, null, null, null, null, null, null, null));
        fireOverload();
        fireScaleIn();
        assertThat(handler.handled).hasSize(1);
        assertThat(mongo.findAll(IncidentEvent.class).stream().filter(e -> e.status() == Status.SUPPRESSED))
                .hasSize(2).extracting(IncidentEvent::suppressReason).containsOnly(reason);
    }

    @ParameterizedTest
    @CsvSource({"IN_PROGRESS, ACTIVE_DECISION", "EXECUTED, COOLDOWN"})
    void scaleInDecisionStillSuppressesScaleIn(Outcome outcome, SuppressReason reason) throws Exception {
        fireScaleIn();
        judged(outcome, 1);
        fireScaleIn();
        assertThat(handler.handled).hasSize(1);
        assertThat(events(Kind.SCALE_IN)).extracting(IncidentEvent::suppressReason)
                .containsExactlyInAnyOrder(null, reason);
    }

    @Test
    void unactedDecisionOfOneKindNeitherSuppressesNorHidesTheOther() throws Exception {
        fireOverload();
        judged(Outcome.NO_ACTION, 20);
        fireScaleIn(); // 과부하 판단은 축소를 억제하지 않는다
        assertThat(handler.handled).hasSize(2);
        judged(Outcome.DRY_RUN, 10);
        fireOverload(); // 사이에 낀 축소 판단이 과부하의 재판단 억제를 풀지 않는다
        assertThat(handler.handled).hasSize(2);
        assertThat(events(Kind.OVERLOAD)).extracting(IncidentEvent::suppressReason)
                .containsExactlyInAnyOrder(null, SuppressReason.UNCHANGED_SITUATION);
    }
}
