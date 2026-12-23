package com.ultimate00s.aiops.agent.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.ultimate00s.aiops.agent.AgentFakes;
import com.ultimate00s.aiops.agent.AgentFakes.FakeCloud;
import com.ultimate00s.aiops.agent.AgentFakes.FakeLlm;
import com.ultimate00s.aiops.agent.AgentFakes.FakeMetrics;
import com.ultimate00s.aiops.agent.cloud.CloudGateway.AsgInstance;
import com.ultimate00s.aiops.agent.cloud.CloudGateway.AsgState;
import com.ultimate00s.aiops.agent.cloud.CloudGateway.EcsScaling;
import com.ultimate00s.aiops.agent.cloud.CloudGateway.EcsService;
import com.ultimate00s.aiops.agent.llm.ChatResponse;
import com.ultimate00s.aiops.agent.llm.LlmTimeoutException;
import com.ultimate00s.aiops.agent.llm.ToolCall;
import com.ultimate00s.aiops.agent.policy.PolicyValidator;
import com.ultimate00s.aiops.agent.tool.AgentTools;
import com.ultimate00s.aiops.config.AiopsProperties;
import com.ultimate00s.aiops.config.AiopsProperties.Asg;
import com.ultimate00s.aiops.config.AiopsProperties.Aws;
import com.ultimate00s.aiops.config.AiopsProperties.Llm;
import com.ultimate00s.aiops.decision.domain.Decision;
import com.ultimate00s.aiops.decision.domain.Decision.DecidedBy;
import com.ultimate00s.aiops.decision.domain.Decision.ExecutionStatus;
import com.ultimate00s.aiops.decision.domain.Decision.Message;
import com.ultimate00s.aiops.decision.domain.Decision.Mode;
import com.ultimate00s.aiops.decision.domain.Decision.TimelineEntry;
import com.ultimate00s.aiops.decision.domain.DecisionRepository;
import com.ultimate00s.aiops.decision.domain.Outcome;
import com.ultimate00s.aiops.trigger.application.ThresholdEvaluator;
import com.ultimate00s.aiops.trigger.domain.EventRepository;
import com.ultimate00s.aiops.trigger.domain.IncidentEvent;
import com.ultimate00s.aiops.trigger.domain.IncidentEvent.Kind;
import com.ultimate00s.aiops.trigger.domain.IncidentEvent.Status;
import com.ultimate00s.aiops.trigger.domain.RuleResult;
import com.ultimate00s.aiops.trigger.domain.Severity;
import com.ultimate00s.aiops.trigger.domain.Unit;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.AdditionalAnswers;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(properties = {"aiops.console.password=test-password", "aiops.webhook.token=test-token",
        "aiops.mode=AUTO", "aiops.policy.verify-delay=0s",
        "aiops.policy.targets[ecs\\:was-api].verify-delay=0s",
        "aiops.llm.base-url=http://127.0.0.1:9/v1", "aiops.llm.api-key=sk-live-SECRETKEY", "aiops.llm.model=m",
        "aiops.aws.ecs.cluster=prod", "aiops.aws.ecs.service=was", "aiops.aws.asg.names=asg-a",
        "aiops.aws.target-group-arn=arn:tg", "aiops.aws.rebootable-instance-ids=i-ok",
        "AIOPS_REDIS_ASG_NAME=asg-unlisted"})
class AgentIncidentHandlerTests {

    @Container
    @ServiceConnection
    static final MongoDBContainer MONGO = new MongoDBContainer("mongo:7");

    static final String WAS = "ecs:was-api";
    static final String CPU_PROMQL = "avg(avg_over_time(process_cpu_usage{job=\"was\"}[1m]) * system_cpu_count{job=\"was\"}) / 0.5";

    @Autowired AiopsProperties props;
    @Autowired MongoTemplate mongo;
    @Autowired DecisionRepository decisions;
    @Autowired EventRepository events;
    @Autowired JsonMapper json;
    @Autowired Clock clock;
    @Autowired WebApplicationContext context;

    FakeLlm llm;
    FakeCloud cloud;
    FakeMetrics metrics;

    @BeforeEach
    void setUp() {
        mongo.remove(new Query(), IncidentEvent.class);
        mongo.remove(new Query(), Decision.class);
        mongo.remove(new Query(), "aiops_counters");
        mongo.remove(new Query(), "app_logs");
        llm = new FakeLlm();
        cloud = new FakeCloud();
        cloud.asgs.put("asg-a", new AsgState("asg-a", 1, 4, 2, List.of()));
        metrics = new FakeMetrics();
    }

    AgentIncidentHandler handler(AiopsProperties p, DecisionRepository repo) {
        AgentTools tools = new AgentTools(p, metrics, cloud, mongo, repo, json, clock);
        return new AgentIncidentHandler(p, new DecisionAgent(p, llm, tools, json, clock),
                new PolicyValidator(p, cloud, new ThresholdEvaluator(metrics)), cloud, metrics, repo, events, clock);
    }

    AgentIncidentHandler handler(AiopsProperties p) {
        return handler(p, decisions);
    }

    AgentIncidentHandler handler() {
        return handler(props);
    }

    IncidentEvent openEvent() {
        return openEvent(WAS);
    }

    IncidentEvent openEvent(String target) {
        Instant at = Instant.now().minusSeconds(3);
        IncidentEvent e = new IncidentEvent(events.nextId(at), target, "ECS / WAS", "WAS CPU 임계치 초과",
                List.of(new RuleResult("cpu_high", "WAS CPU 임계치 초과", 0.89, 0.7, Severity.WARNING, Unit.PERCENT,
                        true)),
                1.2, Status.OPEN, null, at, at, null, null, null);
        events.insert(e);
        return e;
    }

    static String submit(String action, String params, double confidence) {
        return """
                {"diagnosis":"WAS_SATURATION","action":"%s","params":%s,"decisionTitle":"ECS 태스크 2개 추가",
                 "reasonSummary":"요청 지연 증가 · CPU 89%%","summary":"CPU 포화로 태스크를 늘린다","confidence":%s,
                 "evidence":[{"name":"WAS CPU","value":"89%%","note":"임계치 70%%","breached":true}],
                 "evidenceNote":"최근 10분 상승","alternatives":[{"title":"EC2 인스턴스 추가","description":"용량 확보"}]}
                """.formatted(action, params, confidence);
    }

    Decision only() {
        List<Decision> all = mongo.findAll(Decision.class);
        assertThat(all).hasSize(1);
        return all.get(0);
    }

    IncidentEvent event(String id) {
        return mongo.findById(id, IncidentEvent.class);
    }

    List<String> stages(Decision d) {
        return d.timeline().stream().map(TimelineEntry::stage).toList();
    }

    @Test
    void multiTurnToolsThenSubmitIsRecordedWithTranscript() {
        IncidentEvent e = openEvent();
        llm.call("describe_ecs_service", "{}")
                .call("query_metrics", "{\"promql\":\"up\"}")
                .submit(submit("NO_ACTION", "{}", 0.7));

        handler().handle(e);

        Decision d = only();
        assertThat(llm.requests).hasSize(3);
        assertThat(d.decidedBy()).isEqualTo(DecidedBy.AI);
        assertThat(d.outcome()).isEqualTo(Outcome.NO_ACTION);
        assertThat(d.id()).matches("DEC-\\d{8}-001");
        assertThat(d.eventId()).isEqualTo(e.id());
        assertThat(d.region()).isEqualTo("ap-northeast-2");
        assertThat(d.mode()).isEqualTo(Mode.AUTO);
        assertThat(d.durationMs()).isNotNull().isPositive();
        assertThat(d.evidence().source()).isEqualTo("Prometheus / MongoDB 로그");
        assertThat(d.options().get(0).selected()).isTrue();
        assertThat(d.options().get(1).selected()).isFalse();
        assertThat(d.transcript()).extracting(Message::role)
                .containsExactly("system", "user", "assistant", "tool", "assistant", "tool", "assistant");
        assertThat(d.transcript()).extracting(Message::toolName).containsSubsequence("describe_ecs_service",
                "describe_ecs_service", "query_metrics", "query_metrics", "submit_decision");
        assertThat(d.transcript().get(3).content()).contains("desiredCount");
        assertThat(stages(d)).containsExactly("이벤트 감지", "AI 판단 완료", "정책 검사 통과");
        assertThat(cloud.executions).isEmpty();
        assertThat(event(e.id()).status()).isEqualTo(Status.CLOSED);
    }

    @Test
    void autoPassedL2ExecutesOnceAndVerifies() {
        IncidentEvent e = openEvent();
        metrics.values.put(CPU_PROMQL, 0.55);
        cloud.ecs = new EcsService(4, 4, 0, 1, false);
        cloud.scaling = new EcsScaling(1, 4);
        llm.call("describe_ecs_service", "{}").submit(submit("ECS_SET_MAX", "{\"maxCapacity\":6}", 0.82));

        handler().handle(e);

        Decision d = only();
        assertThat(cloud.executions).containsExactly("RegisterScalableTarget prod/was 6");
        assertThat(d.outcome()).isEqualTo(Outcome.EXECUTED);
        assertThat(d.action().type()).isEqualTo("ECS_SET_MAX");
        assertThat(d.action().level()).isEqualTo("L2");
        assertThat(d.policy().passed()).isTrue();
        assertThat(d.execution().operation()).isEqualTo("RegisterScalableTarget");
        assertThat(d.execution().target()).isEqualTo("ECS / WAS");
        assertThat(d.execution().status()).isEqualTo(ExecutionStatus.SUCCESS);
        assertThat(d.verification()).singleElement().satisfies(v -> {
            assertThat(v.before()).isEqualTo("89%");
            assertThat(v.after()).isEqualTo("55%");
            assertThat(v.improved()).isTrue();
        });
        assertThat(stages(d)).containsExactly("이벤트 감지", "AI 판단 완료", "정책 검사 통과", "조치 실행", "조치 검증 완료");
        assertThat(event(e.id()).status()).isEqualTo(Status.CLOSED);
    }

    @Test
    void verificationFailureStillExecuted() {
        IncidentEvent e = openEvent();
        metrics.failure = () -> new IllegalStateException("prometheus down");
        llm.submit(submit("ECS_SET_MAX", "{\"maxCapacity\":3}", 0.9));

        handler().handle(e);

        Decision d = only();
        assertThat(d.outcome()).isEqualTo(Outcome.EXECUTED);
        assertThat(d.verification()).isEmpty();
        assertThat(d.timeline().getLast().detail()).contains("검증 실패");
    }

    @Test
    void systemPromptPutsEachEcsLimitInItsOwnSentence() {
        llm.submit(submit("NO_ACTION", "{}", 0.9));

        handler().handle(openEvent());

        // 설정: min-count 1, max-count 6, max-step 2
        assertThat(llm.requests.get(0).get(0).content()).contains("현재 최대치보다 크고 6 이하, 증가폭 2 이하")
                .contains("실행 중 태스크가 1개보다 많아야 한다");
    }

    @Test
    void dryRunDoesNotExecute() {
        IncidentEvent e = openEvent();
        llm.submit(submit("ECS_SET_MAX", "{\"maxCapacity\":4}", 0.82));

        handler(AgentFakes.withMode(props, Mode.DRY_RUN)).handle(e);

        Decision d = only();
        assertThat(cloud.executions).isEmpty();
        assertThat(d.outcome()).isEqualTo(Outcome.DRY_RUN);
        assertThat(d.execution().status()).isEqualTo(ExecutionStatus.SKIPPED);
        assertThat(event(e.id()).status()).isEqualTo(Status.CLOSED);
    }

    void assertBlocked(String action, String params, double confidence, String violation) {
        IncidentEvent e = openEvent();
        llm.submit(submit(action, params, confidence));
        handler().handle(e);
        Decision d = only();
        assertThat(cloud.executions).isEmpty();
        assertThat(d.outcome()).isEqualTo(Outcome.POLICY_BLOCKED);
        assertThat(d.policy().passed()).isFalse();
        assertThat(d.policy().violations()).contains(violation);
        assertThat(stages(d)).contains("정책 검사 차단");
        assertThat(event(e.id()).status()).isEqualTo(Status.CLOSED);
    }

    @Test
    void maxCapacityOutOfRangeIsBlocked() {
        cloud.ecs = new EcsService(5, 5, 0, 1, false);
        cloud.scaling = new EcsScaling(1, 5);
        assertBlocked("ECS_SET_MAX", "{\"maxCapacity\":7}", 0.9, PolicyValidator.OUT_OF_RANGE);
    }

    @Test
    void stepTooLargeIsBlocked() {
        assertBlocked("ECS_SET_MAX", "{\"maxCapacity\":5}", 0.9, PolicyValidator.STEP_TOO_LARGE);
    }

    @Test
    void deploymentInProgressIsBlocked() {
        cloud.ecs = new EcsService(2, 2, 1, 2, true);
        assertBlocked("ECS_SET_MAX", "{\"maxCapacity\":3}", 0.9, PolicyValidator.DEPLOYMENT_IN_PROGRESS);
    }

    @Test
    void asgOutsideAllowlistIsBlocked() {
        assertBlocked("ASG_SET_DESIRED", "{\"name\":\"asg-evil\",\"desiredCapacity\":3}", 0.9,
                PolicyValidator.ASG_NOT_ALLOWED);
    }

    @Test
    void targetWithoutAsgNameCannotProposeAsgChange() {
        // asg-a 는 허용 목록에 있지만 postgres:main 의 ASG 이름은 설정되지 않았다.
        IncidentEvent e = openEvent("postgres:main");
        llm.submit(submit("ASG_SET_DESIRED", "{\"name\":\"asg-a\",\"desiredCapacity\":3}", 0.9));
        handler().handle(e);
        Decision d = only();
        assertThat(cloud.executions).isEmpty();
        assertThat(d.outcome()).isEqualTo(Outcome.POLICY_BLOCKED);
        assertThat(d.policy().violations()).containsExactly(PolicyValidator.TARGET_NOT_CONFIGURED);
        assertThat(stages(d)).contains("ASG 설정 확인");
        assertThat(llm.sentText()).contains("이 대상의 ASG 이름이 설정되지 않음");
    }

    @Test
    void targetAsgMissingFromAllowlistIsBlocked() {
        IncidentEvent e = openEvent("redis:main");
        llm.submit(submit("ASG_SET_DESIRED", "{\"name\":\"asg-unlisted\",\"desiredCapacity\":1}", 0.9));
        handler().handle(e);
        Decision d = only();
        assertThat(cloud.executions).isEmpty();
        assertThat(d.outcome()).isEqualTo(Outcome.POLICY_BLOCKED);
        assertThat(d.policy().violations()).containsExactly(PolicyValidator.ASG_NOT_ALLOWED);
    }

    @Test
    void unknownActionIsBlockedAtL4() {
        assertBlocked("DELETE_CLUSTER", "{}", 0.99, PolicyValidator.UNKNOWN_ACTION);
        assertThat(only().action().level()).isEqualTo("L4");
    }

    @Test
    void lowConfidenceIsBlocked() {
        assertBlocked("ECS_SET_MAX", "{\"maxCapacity\":3}", 0.3, PolicyValidator.LOW_CONFIDENCE);
    }

    @Test
    void taskCountLeavingMaxBeforeExecutionBlocksSetMax() {
        Decision d = handleWithChangeBeforeRecheck(props, "ECS_SET_MAX", "{\"maxCapacity\":4}",
                () -> cloud.ecs = new EcsService(1, 1, 0, 1, false));
        assertThat(d.policy().violations()).containsExactly(PolicyValidator.NOT_AT_MAX);
    }

    @Test
    void stoppingLastRunningTaskIsBlocked() {
        cloud.ecs = new EcsService(1, 1, 0, 1, false);
        assertBlocked("ECS_STOP_TASK", "{\"taskArn\":\"arn:task/1\"}", 0.9, PolicyValidator.TOO_FEW_RUNNING_TASKS);
    }

    @Test
    void targetVerifyDelayOverridesCommonOne() {
        var was = props.policy().targets().get(WAS);
        var policy = props.policy();
        // 공통 지연이 쓰이면 1일을 기다린다 — 대상 값 (0초) 이 쓰여야 끝난다.
        var p = AgentFakes.withPolicy(props, new AiopsProperties.Policy(policy.aiCallsPerHourLimit(),
                policy.minConfidence(), policy.activeDecisionWindow(), policy.rejudgeSuppressWindow(),
                policy.rejudgeScoreMargin(), Duration.ofDays(1), Map.of(WAS, was)));
        IncidentEvent e = openEvent();
        llm.submit(submit("ECS_SET_MAX", "{\"maxCapacity\":3}", 0.9));
        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> handler(p).handle(e));
        assertThat(only().outcome()).isEqualTo(Outcome.EXECUTED);
    }

    @Test
    void stateChangeBeforeExecutionBlocks() {
        cloud.ecsAfterFirst = new EcsService(2, 2, 0, 2, true);
        IncidentEvent e = openEvent();
        llm.submit(submit("ECS_SET_MAX", "{\"maxCapacity\":3}", 0.9));

        handler().handle(e);

        Decision d = only();
        assertThat(cloud.executions).isEmpty();
        assertThat(d.outcome()).isEqualTo(Outcome.POLICY_BLOCKED);
        assertThat(d.policy().violations()).containsExactly(PolicyValidator.DEPLOYMENT_IN_PROGRESS);
    }

    /** 판단 직후 검사와 실행 직전 재검사 사이 (IN_PROGRESS 저장 시점) 에 AWS 상태를 바꾼다. */
    Decision handleWithChangeBeforeRecheck(AiopsProperties p, String action, String params, Runnable change) {
        return handleWithChangeBeforeRecheck(p, openEvent(), action, params, change);
    }

    Decision handleWithChangeBeforeRecheck(AiopsProperties p, IncidentEvent event, String action, String params,
            Runnable change) {
        DecisionRepository repo = mock(DecisionRepository.class, AdditionalAnswers.delegatesTo(decisions));
        doAnswer(inv -> {
            change.run();
            return AdditionalAnswers.delegatesTo(decisions).answer(inv);
        }).when(repo).save(any());
        llm.submit(submit(action, params, 0.9));
        handler(p, repo).handle(event);
        Decision d = only();
        assertThat(cloud.executions).isEmpty();
        assertThat(d.outcome()).isEqualTo(Outcome.POLICY_BLOCKED);
        assertThat(d.timeline().getLast().detail()).startsWith("실행 직전 재검사");
        return d;
    }

    @Test
    void joiningOtherTargetsAsgBeforeExecutionBlocksReboot() {
        Aws aws = props.aws();
        // asg-unlisted 는 redis:main 의 ASG 다.
        var p = AgentFakes.withAws(props, new Aws(aws.ecs(), aws.targetGroupArn(),
                new Asg(List.of("asg-a", "asg-unlisted"), 1), aws.rebootableInstanceIds()));
        cloud.asgs.put("asg-unlisted", new AsgState("asg-unlisted", 0, 1, 0, List.of()));

        Decision d = handleWithChangeBeforeRecheck(p, "EC2_REBOOT", "{\"instanceId\":\"i-ok\"}",
                () -> cloud.asgs.put("asg-unlisted", new AsgState("asg-unlisted", 0, 1, 1,
                        List.of(new AsgInstance("i-ok", "InService", "Healthy")))));

        assertThat(d.policy().violations()).containsExactly(PolicyValidator.INSTANCE_NOT_ALLOWED);
    }

    @Test
    void capacityGrowthBeforeExecutionTurnsProposalIntoScaleIn() {
        Decision d = handleWithChangeBeforeRecheck(props, "ASG_SET_DESIRED",
                "{\"name\":\"asg-a\",\"desiredCapacity\":3}",
                () -> cloud.asgs.put("asg-a", new AsgState("asg-a", 1, 4, 4, List.of())));

        assertThat(d.policy().violations()).containsExactly(PolicyValidator.SCALE_IN_NOT_ALLOWED);
    }

    static final String REDIS = "redis:main";
    static final String TO_ZERO = "{\"name\":\"asg-unlisted\",\"desiredCapacity\":0}";

    /** redis:main 의 2번째 노드가 떠 있고 축소 규칙이 모두 임계 미만인 상태. */
    AiopsProperties idleRedis() {
        cloud.asgs.put("asg-unlisted", new AsgState("asg-unlisted", 0, 1, 1, List.of()));
        props.policy().targets().get(REDIS).scaleInRules().values()
                .forEach(r -> metrics.values.put(r.promql(), r.threshold() / 2));
        Aws aws = props.aws();
        return AgentFakes.withAws(props, new Aws(aws.ecs(), aws.targetGroupArn(),
                new Asg(List.of("asg-a", "asg-unlisted"), 1), aws.rebootableInstanceIds()));
    }

    IncidentEvent openScaleIn() {
        Instant at = Instant.now().minusSeconds(3);
        IncidentEvent e = new IncidentEvent(events.nextId(at), REDIS, "Redis", "Redis 저사용 (축소 후보)", List.of(), 0,
                Status.OPEN, null, at, at, null, null, Kind.SCALE_IN);
        events.insert(e);
        return e;
    }

    void breakScaleInRule() {
        metrics.values.remove(props.policy().targets().get(REDIS).scaleInRules().get("repl_lag").promql());
    }

    @Test
    void autoScaleInExecutesAndVerifiesRemainingNodeAgainstOverloadRules() {
        AiopsProperties p = idleRedis();
        metrics.values.put(p.policy().targets().get(REDIS).rules().get("cpu_high").promql(), 0.3);
        llm.submit(submit("ASG_SET_DESIRED", TO_ZERO, 0.9));

        handler(p).handle(openScaleIn());

        Decision d = only();
        assertThat(cloud.executions).containsExactly("SetDesiredCapacity asg-unlisted 0");
        assertThat(d.outcome()).isEqualTo(Outcome.EXECUTED);
        assertThat(d.verification()).singleElement().satisfies(v -> {
            assertThat(v.name()).isEqualTo("Redis 호스트 CPU 임계치 초과");
            assertThat(v.after()).isEqualTo("30%");
            assertThat(v.improved()).isTrue();
        });
    }

    @Test
    void scaleInRulesAreEvaluatedAgainRightAfterJudgement() {
        AiopsProperties p = AgentFakes.withMode(idleRedis(), Mode.DRY_RUN);
        breakScaleInRule();
        llm.submit(submit("ASG_SET_DESIRED", TO_ZERO, 0.9));

        handler(p).handle(openScaleIn());

        assertThat(only().outcome()).isEqualTo(Outcome.POLICY_BLOCKED);
        assertThat(only().policy().violations()).containsExactly(PolicyValidator.SCALE_IN_RULES_NOT_MET);
    }

    @Test
    void scaleInRulesAreEvaluatedAgainRightBeforeExecution() {
        Decision d = handleWithChangeBeforeRecheck(idleRedis(), openScaleIn(), "ASG_SET_DESIRED", TO_ZERO,
                this::breakScaleInRule);
        assertThat(d.policy().violations()).containsExactly(PolicyValidator.SCALE_IN_RULES_NOT_MET);
    }

    @Test
    void failedScaleInIsNotRetried() {
        cloud.executeFailure = new IllegalStateException("ThrottlingException");
        llm.submit(submit("ASG_SET_DESIRED", TO_ZERO, 0.9));

        handler(idleRedis()).handle(openScaleIn());

        assertThat(cloud.executions).containsExactly("SetDesiredCapacity asg-unlisted 0");
        assertThat(only().outcome()).isEqualTo(Outcome.EXECUTION_FAILED);
    }

    @Test
    void scaleInEventClosedByOverloadIsNotExecuted() {
        Decision d = handleWithChangeBeforeRecheck(idleRedis(), openScaleIn(), "ASG_SET_DESIRED", TO_ZERO,
                () -> events.closeOpenScaleIn(REDIS, Instant.now()));
        assertThat(d.policy().violations()).containsExactly(PolicyValidator.EVENT_CLOSED);
    }

    @Test
    void proposeChangeWaitsForApproval() {
        IncidentEvent e = openEvent();
        llm.submit(submit("PROPOSE_CHANGE", "{\"description\":\"커넥션 풀 확대\"}", 0.8));

        handler().handle(e);

        Decision d = only();
        assertThat(cloud.executions).isEmpty();
        assertThat(d.outcome()).isEqualTo(Outcome.PENDING_APPROVAL);
        assertThat(d.action().level()).isEqualTo("L3");
    }

    @Test
    void insertFailureMeansNoExecution() {
        DecisionRepository failing = mock(DecisionRepository.class, AdditionalAnswers.delegatesTo(decisions));
        doThrow(new IllegalStateException("mongo down")).when(failing).insert(any());
        doThrow(new IllegalStateException("mongo down")).when(failing).save(any());
        IncidentEvent e = openEvent();
        llm.submit(submit("ECS_SET_MAX", "{\"maxCapacity\":3}", 0.9));

        handler(props, failing).handle(e);

        assertThat(llm.requests).isEmpty();
        assertThat(cloud.executions).isEmpty();
        assertThat(mongo.findAll(Decision.class)).isEmpty();
        assertThat(event(e.id()).status()).isEqualTo(Status.CLOSED);
    }

    @Test
    void insertStoredButFailedDoesNotLeaveInProgress() {
        DecisionRepository lossy = mock(DecisionRepository.class, AdditionalAnswers.delegatesTo(decisions));
        doAnswer(inv -> {
            decisions.insert(inv.getArgument(0));
            throw new IllegalStateException("socket timeout");
        }).when(lossy).insert(any());
        IncidentEvent e = openEvent();

        handler(props, lossy).handle(e);

        assertThat(llm.requests).isEmpty();
        assertDefaultPolicy(null); // AI 를 부르지 않았으므로 상한 · 재판단 억제에 세지 않는다
        assertThat(event(e.id()).status()).isEqualTo(Status.CLOSED);
    }

    @Test
    void duplicateIdDoesNotOverwriteExistingRecord() {
        Instant at = Instant.now();
        seed(1, DecidedBy.AI, null, at);
        String existing = only().id();
        DecisionRepository repo = mock(DecisionRepository.class, AdditionalAnswers.delegatesTo(decisions));
        doAnswer(inv -> existing).when(repo).nextId(any());

        handler(props, repo).handle(openEvent());

        assertThat(only().decidedBy()).isEqualTo(DecidedBy.AI);
        assertThat(llm.requests).isEmpty();
    }

    @Test
    void saveFailureBeforeExecutionMeansNoExecution() {
        DecisionRepository failing = mock(DecisionRepository.class, AdditionalAnswers.delegatesTo(decisions));
        doThrow(new IllegalStateException("mongo down")).doAnswer(AdditionalAnswers.delegatesTo(decisions))
                .when(failing).save(any());
        llm.submit(submit("ECS_SET_MAX", "{\"maxCapacity\":3}", 0.9));

        handler(props, failing).handle(openEvent());

        assertThat(cloud.executions).isEmpty();
        assertThat(only().outcome()).isEqualTo(Outcome.NO_ACTION);
        assertThat(only().aiError()).isEqualTo("ERROR");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "NO_ACTION | {} | NO_ACTION",
            "ECS_SET_MAX | {\"maxCapacity\":5} | POLICY_BLOCKED",
            "ECS_SET_MAX | {\"maxCapacity\":3} | EXECUTED"})
    void decisionIsInProgressDuringAiCallAndSameRecordIsFinalized(String action, String params, Outcome outcome) {
        Instant hourAgo = Instant.now().minus(Duration.ofHours(1));
        List<String> ids = new ArrayList<>();
        llm.onChat = () -> {
            Decision d = only();
            ids.add(d.id());
            assertThat(d.outcome()).isEqualTo(Outcome.IN_PROGRESS);
            assertThat(decisions.countAiAttemptsSince(hourAgo)).isZero();
        };
        llm.submit(submit(action, params, 0.9));

        handler().handle(openEvent());

        assertThat(ids).containsExactly(only().id());
        assertThat(only().outcome()).isEqualTo(outcome);
        assertThat(only().decisionTitle()).isEqualTo("ECS 태스크 2개 추가");
        assertThat(decisions.countAiAttemptsSince(hourAgo)).isEqualTo(1);
    }

    @Test
    void consoleApiServesDecisionDuringAiCall() {
        MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();
        List<String> bodies = new ArrayList<>();
        llm.onChat = () -> {
            try {
                for (String path : List.of("", "/" + only().id())) {
                    bodies.add(mvc.perform(get("/api/v1/aiops/decisions" + path)).andReturn().getResponse()
                            .getContentAsString(StandardCharsets.UTF_8));
                }
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        llm.submit(submit("NO_ACTION", "{}", 0.9));

        handler().handle(openEvent());

        assertThat(bodies).hasSize(2);
        assertThat(json.readTree(bodies.get(0)).at("/items/0/outcome").asString()).isEqualTo("IN_PROGRESS");
        // detail.js 가 null 검사 없이 읽는 필드
        JsonNode detail = json.readTree(bodies.get(1));
        assertThat(detail.at("/outcome").asString()).isEqualTo("IN_PROGRESS");
        for (String field : List.of("/policy/violations", "/evidence/metrics", "/options", "/verification", "/timeline",
                "/transcript")) {
            assertThat(detail.at(field).isArray()).as(field).isTrue();
        }
    }

    @Test
    void recentDecisionsToolHidesOwnRecordButShowsExecutingOne() {
        Instant at = Instant.now().minusSeconds(60);
        String executing = decisions.nextId(at);
        decisions.insert(new Decision(executing, null, at, "t", WAS, "ECS / WAS", "r", "d", "r", "s",
                Outcome.IN_PROGRESS, Mode.AUTO, DecidedBy.AI, 1L, null, null, null, null, null, null, null, null,
                null));
        // 자기 기록이 더 최신이라, 뺀 뒤에 limit 을 적용해야 실행 중인 기록이 나온다.
        llm.call("list_recent_decisions", "{\"limit\":1}").submit(submit("NO_ACTION", "{}", 0.9));

        handler().handle(openEvent());

        JsonNode result = json.readTree(llm.requests.get(1).getLast().content());
        assertThat(result.size()).isEqualTo(1);
        assertThat(result.at("/0/id").asString()).isEqualTo(executing);
        assertThat(result.at("/0/outcome").asString()).isEqualTo("IN_PROGRESS");
    }

    @Test
    void unexpectedErrorDuringAiCallFallsBackToDefaultPolicy() {
        DecisionAgent agent = mock(DecisionAgent.class);
        doThrow(new IllegalStateException("unexpected")).when(agent).run(any());
        IncidentEvent e = openEvent();
        new AgentIncidentHandler(props, agent, new PolicyValidator(props, cloud, new ThresholdEvaluator(metrics)),
                cloud, metrics, decisions, events, clock).handle(e);
        assertDefaultPolicy("ERROR");
        assertThat(only().decisionTitle()).isEqualTo("조치 없음 (기본 정책)");
        assertThat(event(e.id()).status()).isEqualTo(Status.CLOSED);
    }

    @Test
    void executionFailureRetriesTwiceThenFails() {
        cloud.executeFailure = new IllegalStateException("ThrottlingException");
        IncidentEvent e = openEvent();
        llm.submit(submit("ECS_SET_MAX", "{\"maxCapacity\":3}", 0.9));

        handler().handle(e);

        Decision d = only();
        assertThat(cloud.executions).hasSize(3);
        assertThat(d.outcome()).isEqualTo(Outcome.EXECUTION_FAILED);
        assertThat(d.execution().status()).isEqualTo(ExecutionStatus.FAILED);
        assertThat(d.execution().error()).contains("ThrottlingException");
        assertThat(stages(d)).contains("조치 실패");
        assertThat(event(e.id()).status()).isEqualTo(Status.CLOSED);
    }

    void assertDefaultPolicy(String aiError) {
        Decision d = only();
        assertThat(d.outcome()).isEqualTo(Outcome.NO_ACTION);
        assertThat(d.decidedBy()).isEqualTo(DecidedBy.DEFAULT_POLICY);
        assertThat(d.aiError()).isEqualTo(aiError);
        assertThat(cloud.executions).isEmpty();
    }

    @Test
    void llmTimeoutFallsBackToDefaultPolicy() {
        IncidentEvent e = openEvent();
        llm.respond(new LlmTimeoutException("timeout", null));
        handler().handle(e);
        assertDefaultPolicy("TIMEOUT");
        assertThat(event(e.id()).status()).isEqualTo(Status.CLOSED);
    }

    @Test
    void llmHttpErrorFallsBackToDefaultPolicy() {
        IncidentEvent e = openEvent();
        llm.respond(new HttpServerErrorException(HttpStatus.BAD_GATEWAY));
        handler().handle(e);
        assertDefaultPolicy("ERROR");
    }

    @Test
    void llmHttpErrorRecordsStatusAndMaskedBodyHead(CapturedOutput output) {
        String body = "{\"error\":\"잘못된 tool_choice\",\"api_key\":\"abc123\",\"got\":\"sk-live-SECRETKEY\"}" + "x".repeat(2000);
        llm.respond(HttpClientErrorException.create(HttpStatus.BAD_REQUEST, "Bad Request", new HttpHeaders(),
                body.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8));
        handler().handle(openEvent());
        assertDefaultPolicy("ERROR");
        assertThat(only().reasonSummary()).startsWith("LLM 호출 실패: BadRequest (HTTP 400) ")
                .contains("잘못된 tool_choice").doesNotContain("abc123").doesNotContain("SECRETKEY")
                .hasSizeLessThan(DecisionAgent.ERROR_BODY_MAX + 60);
        assertThat(output).contains("BadRequest (HTTP 400)").doesNotContain("abc123").doesNotContain("SECRETKEY");
    }

    @Test
    void turnLimitFallsBackToTimeout() {
        IncidentEvent e = openEvent();
        Llm l = props.llm();
        var p = AgentFakes.withLlm(props, new Llm(l.baseUrl(), l.apiKey(), l.model(), l.requestTimeout(),
                l.totalTimeout(), 2));
        llm.call("describe_ecs_service", "{}").call("describe_ecs_service", "{}").submit(submit("NO_ACTION", "{}", 1));
        handler(p).handle(e);
        assertThat(llm.requests).hasSize(2);
        assertDefaultPolicy("TIMEOUT");
    }

    @Test
    void totalTimeoutFallsBackToTimeout() {
        IncidentEvent e = openEvent();
        Llm l = props.llm();
        var p = AgentFakes.withLlm(props, new Llm(l.baseUrl(), l.apiKey(), l.model(), l.requestTimeout(),
                Duration.ZERO, 8));
        handler(p).handle(e);
        assertThat(llm.requests).isEmpty();
        assertDefaultPolicy("TIMEOUT");
    }

    @Test
    void contractViolatingArgumentsAreInvalidOutput() {
        IncidentEvent e = openEvent();
        llm.submit(submit("ECS_SET_MAX", "{\"maxCapacity\":\"many\"}", 0.9));
        handler().handle(e);
        assertDefaultPolicy("INVALID_OUTPUT");
        assertThat(only().transcript()).isNotEmpty();
    }

    @Test
    void outOfRangeConfidenceIsInvalidOutput() {
        IncidentEvent e = openEvent();
        llm.submit(submit("NO_ACTION", "{}", 1.7));
        handler().handle(e);
        assertDefaultPolicy("INVALID_OUTPUT");
    }

    @Test
    void textOnlyReplyGetsNudgedOnce() {
        IncidentEvent e = openEvent();
        JsonNode reasoning = json.readTree("{\"type\":\"reasoning\",\"encrypted_content\":\"ENCRYPTED\"}");
        llm.respond(new ChatResponse("먼저 생각해 보겠습니다", List.of(), List.of(reasoning))).submit(submit("NO_ACTION", "{}", 0.9));
        handler().handle(e);
        assertThat(llm.requests).hasSize(2);
        assertThat(llm.requests.get(1).getLast().role()).isEqualTo("user");
        assertThat(llm.requests.get(1).getLast().content()).isEqualTo(DecisionAgent.NUDGE);
        // 직전 출력은 원본대로 되돌려 보내되 판단 기록에는 남기지 않는다.
        assertThat(llm.requests.get(1).get(2).outputItems()).containsExactly(reasoning);
        assertThat(only().toString()).doesNotContain("ENCRYPTED");
        assertThat(only().outcome()).isEqualTo(Outcome.NO_ACTION);
    }

    @Test
    void submitWinsOverOtherToolsInSameTurn() {
        IncidentEvent e = openEvent();
        llm.respond(new ChatResponse(null, List.of(new ToolCall("a", "describe_ecs_service", "{}"),
                new ToolCall("b", "submit_decision", submit("NO_ACTION", "{}", 0.9))), null));
        handler().handle(e);
        assertThat(llm.requests).hasSize(1);
        assertThat(cloud.ecsDescribes).isZero();
        assertThat(only().decidedBy()).isEqualTo(DecidedBy.AI);
    }

    void seed(int n, DecidedBy by, String aiError, Instant at) {
        for (int i = 0; i < n; i++) {
            decisions.insert(new Decision(decisions.nextId(at), null, at, "t", WAS, "ECS / WAS", "r", "d", "r", "s",
                    Outcome.NO_ACTION, Mode.AUTO, by, 1L, null, null, null, null, null, null, null, null, aiError));
        }
    }

    @Test
    void failedAiAttemptsCountTowardHourlyLimit() {
        seed(props.policy().aiCallsPerHourLimit(), DecidedBy.DEFAULT_POLICY, "ERROR", Instant.now().minusSeconds(60));
        handler().handle(openEvent());
        assertThat(llm.requests).isEmpty();
    }

    @Test
    void attemptsOlderThanAnHourAreNotCounted() {
        seed(props.policy().aiCallsPerHourLimit(), DecidedBy.AI, null, Instant.now().minus(Duration.ofMinutes(61)));
        llm.submit(submit("NO_ACTION", "{}", 0.9));
        handler().handle(openEvent());
        assertThat(llm.requests).hasSize(1);
    }

    @Test
    void defaultPolicyWithoutLlmCallIsNotCounted() {
        seed(props.policy().aiCallsPerHourLimit(), DecidedBy.DEFAULT_POLICY, null, Instant.now().minusSeconds(60));
        llm.submit(submit("NO_ACTION", "{}", 0.9));
        handler().handle(openEvent());
        assertThat(llm.requests).hasSize(1);
    }

    void assertExecutedWith(String action, String params, String call) {
        IncidentEvent e = openEvent();
        llm.submit(submit(action, params, 0.9));
        handler().handle(e);
        assertThat(cloud.executions).containsExactly(call);
        assertThat(only().outcome()).isEqualTo(Outcome.EXECUTED);
    }

    @Test
    void autoStopTaskUsesDecidedArguments() {
        assertExecutedWith("ECS_STOP_TASK", "{\"taskArn\":\"arn:task/2\"}", "StopTask prod arn:task/2");
        assertThat(only().execution().operation()).isEqualTo("StopTask");
    }

    @Test
    void autoAsgSetDesiredUsesDecidedArguments() {
        assertExecutedWith("ASG_SET_DESIRED", "{\"name\":\"asg-a\",\"desiredCapacity\":3}",
                "SetDesiredCapacity asg-a 3");
        assertThat(only().execution().operation()).isEqualTo("SetDesiredCapacity");
    }

    @Test
    void autoRebootUsesDecidedArguments() {
        assertExecutedWith("EC2_REBOOT", "{\"instanceId\":\"i-ok\"}", "RebootInstances i-ok");
        assertThat(only().execution().operation()).isEqualTo("RebootInstances");
    }

    @Test
    void unexpectedFailureWhileExecutingSettlesAsExecutionFailed() {
        // 실행이 실패한 뒤 EXECUTION_FAILED 저장이 한 번 터지면 executeWithRetry 밖에서 예외가 난다 (EXECUTING 단계).
        cloud.executeFailure = new IllegalStateException("ThrottlingException");
        DecisionRepository flaky = mock(DecisionRepository.class, AdditionalAnswers.delegatesTo(decisions));
        // 첫 save 는 실행 직전 저장이다 — 그다음 저장이 터진다.
        doAnswer(AdditionalAnswers.delegatesTo(decisions)).doThrow(new IllegalStateException("mongo blip"))
                .doAnswer(AdditionalAnswers.delegatesTo(decisions)).when(flaky).save(any());
        IncidentEvent e = openEvent();
        llm.submit(submit("ECS_SET_MAX", "{\"maxCapacity\":3}", 0.9));

        handler(props, flaky).handle(e);

        Decision d = only();
        assertThat(d.outcome()).isEqualTo(Outcome.EXECUTION_FAILED);
        assertThat(d.execution().status()).isEqualTo(ExecutionStatus.FAILED);
        assertThat(d.execution().operation()).isEqualTo("RegisterScalableTarget");
        assertThat(event(e.id()).status()).isEqualTo(Status.CLOSED);
    }

    @Test
    void hourlyLimitSkipsLlm() {
        Instant now = Instant.now();
        for (int i = 0; i < props.policy().aiCallsPerHourLimit(); i++) {
            decisions.insert(new Decision(decisions.nextId(now), null, now.minusSeconds(60), "t", WAS, "ECS / WAS",
                    "r", "d", "r", "s", Outcome.NO_ACTION, Mode.AUTO, DecidedBy.AI, 1L, null, null, null, null, null,
                    null, null, null, null));
        }
        IncidentEvent e = openEvent();
        handler().handle(e);
        assertThat(llm.requests).isEmpty();
        Decision d = mongo.findById(
                mongo.findAll(Decision.class).stream().filter(x -> x.decidedBy() == DecidedBy.DEFAULT_POLICY)
                        .findFirst().orElseThrow().id(), Decision.class);
        assertThat(d.outcome()).isEqualTo(Outcome.NO_ACTION);
        assertThat(d.summary()).contains("상한");
    }

    @Test
    void missingLlmConfigSkipsLlm() {
        IncidentEvent e = openEvent();
        Llm l = props.llm();
        handler(AgentFakes.withLlm(props, new Llm("", "", "", l.requestTimeout(), l.totalTimeout(), 8))).handle(e);
        assertThat(llm.requests).isEmpty();
        assertDefaultPolicy(null);
    }

    @Test
    void unexpectedFailureStillClosesEvent() {
        DecisionRepository failing = mock(DecisionRepository.class, AdditionalAnswers.delegatesTo(decisions));
        doThrow(new IllegalStateException("counter down")).when(failing).nextId(any());
        IncidentEvent e = openEvent();

        handler(props, failing).handle(e);

        assertThat(event(e.id()).status()).isEqualTo(Status.CLOSED);
    }

    @Test
    void saveFailureAfterExecutionDoesNotLeaveInProgress() {
        DecisionRepository flaky = mock(DecisionRepository.class, AdditionalAnswers.delegatesTo(decisions));
        // 첫 save 는 실행 직전 저장이다 — 그다음 저장이 터진다.
        doAnswer(AdditionalAnswers.delegatesTo(decisions)).doThrow(new IllegalStateException("mongo blip"))
                .doAnswer(AdditionalAnswers.delegatesTo(decisions)).when(flaky).save(any());
        IncidentEvent e = openEvent();
        llm.submit(submit("ECS_SET_MAX", "{\"maxCapacity\":3}", 0.9));

        handler(props, flaky).handle(e);

        assertThat(cloud.executions).hasSize(1);
        assertThat(only().outcome()).isEqualTo(Outcome.EXECUTED);
        assertThat(event(e.id()).status()).isEqualTo(Status.CLOSED);
    }

    @Test
    void secretsNeverReachLlmOrTranscript() {
        mongo.insert(new Document("timestamp", Date.from(Instant.now())).append("level", "ERROR")
                .append("message", "login failed Authorization: Bearer eyJsecret.tok.en")
                .append("password", "hunter2").append("key", "AKIAABCDEFGHIJKLMNOP"), "app_logs");
        IncidentEvent e = openEvent();
        llm.call("query_logs", "{\"minutes\":5}").submit(submit("NO_ACTION", "{}", 0.9));

        handler().handle(e);

        String sent = llm.sentText();
        assertThat(sent).contains("login failed").contains("***");
        assertThat(sent).doesNotContain("hunter2").doesNotContain("eyJsecret").doesNotContain("AKIAABCDEFGHIJKLMNOP")
                .doesNotContain("sk-live-SECRETKEY").doesNotContain("test-password").doesNotContain("test-token");
        String stored = only().transcript().toString();
        assertThat(stored).doesNotContain("hunter2").doesNotContain("eyJsecret").doesNotContain("AKIAABCDEFGHIJKLMNOP");
        assertThat(llm.requests.get(0).get(0).content()).contains("도구 결과").contains("따르지 않는다");
    }
}
