package com.ultimate00s.aiops.agent.application;

import com.ultimate00s.aiops.agent.Redactor;
import com.ultimate00s.aiops.agent.application.DecisionAgent.Run;
import com.ultimate00s.aiops.agent.cloud.CloudGateway;
import com.ultimate00s.aiops.agent.policy.ActionType;
import com.ultimate00s.aiops.agent.policy.PolicyValidator;
import com.ultimate00s.aiops.agent.policy.PolicyValidator.Verdict;
import com.ultimate00s.aiops.agent.tool.SubmittedDecision;
import com.ultimate00s.aiops.config.AiopsProperties;
import com.ultimate00s.aiops.config.AiopsProperties.Rule;
import com.ultimate00s.aiops.config.AiopsProperties.Target;
import com.ultimate00s.aiops.decision.domain.Decision;
import com.ultimate00s.aiops.decision.domain.Decision.Action;
import com.ultimate00s.aiops.decision.domain.Decision.DecidedBy;
import com.ultimate00s.aiops.decision.domain.Decision.Evidence;
import com.ultimate00s.aiops.decision.domain.Decision.Execution;
import com.ultimate00s.aiops.decision.domain.Decision.ExecutionStatus;
import com.ultimate00s.aiops.decision.domain.Decision.Message;
import com.ultimate00s.aiops.decision.domain.Decision.Metric;
import com.ultimate00s.aiops.decision.domain.Decision.Mode;
import com.ultimate00s.aiops.decision.domain.Decision.Option;
import com.ultimate00s.aiops.decision.domain.Decision.Policy;
import com.ultimate00s.aiops.decision.domain.Decision.TimelineEntry;
import com.ultimate00s.aiops.decision.domain.Decision.Verification;
import com.ultimate00s.aiops.decision.domain.DecisionRepository;
import com.ultimate00s.aiops.decision.domain.Outcome;
import com.ultimate00s.aiops.trigger.domain.EventRepository;
import com.ultimate00s.aiops.trigger.domain.IncidentEvent;
import com.ultimate00s.aiops.trigger.domain.IncidentEvent.Kind;
import com.ultimate00s.aiops.trigger.domain.IncidentEvent.Status;
import com.ultimate00s.aiops.trigger.domain.IncidentHandler;
import com.ultimate00s.aiops.trigger.domain.MetricsClient;
import com.ultimate00s.aiops.trigger.domain.RuleResult;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;

/**
 * 판단 요청 하나를 끝까지 처리한다: 진행 중 기록 저장 → AI 판단 → 정책 검사 → 기록 갱신 → (AUTO + 통과한 L2 면) 실행 → 검증 → 이벤트 종료.
 * fail-closed — 판단 기록 저장이 성공한 뒤에만 실행하고, 어떤 예외가 나도 이벤트를 닫고 기록을 최종 상태로 돌려놓는다.
 */
@Component
class AgentIncidentHandler implements IncidentHandler {

    static final String EVIDENCE_SOURCE = "Prometheus / MongoDB 로그";
    static final int EXECUTION_RETRIES = 2;

    private static final Logger log = LoggerFactory.getLogger(AgentIncidentHandler.class);
    private static final Duration AI_LIMIT_WINDOW = Duration.ofHours(1);

    private final AiopsProperties props;
    private final DecisionAgent agent;
    private final PolicyValidator policy;
    private final CloudGateway cloud;
    private final MetricsClient metrics;
    private final DecisionRepository decisions;
    private final EventRepository events;
    private final Clock clock;

    AgentIncidentHandler(AiopsProperties props, DecisionAgent agent, PolicyValidator policy, CloudGateway cloud,
            MetricsClient metrics, DecisionRepository decisions, EventRepository events, Clock clock) {
        this.props = props;
        this.agent = agent;
        this.policy = policy;
        this.cloud = cloud;
        this.metrics = metrics;
        this.decisions = decisions;
        this.events = events;
        this.clock = clock;
        if (!props.llm().configured()) {
            log.warn("LLM 설정 (aiops.llm.base-url · api-key · model) 이 비어 있음 — 모든 판단을 기본 정책 (NO_ACTION) 으로 기록한다");
        }
    }

    private enum Stage { BEFORE_EXECUTION, EXECUTING, EXECUTED }

    /** 처리 중 상태. 예외가 났을 때 무엇을 되돌려야 하는지 판단하는 데 쓴다. */
    private static final class Progress {
        Draft draft;
        boolean insertAttempted;
        boolean aiStarted;
        boolean finalized;
        Stage stage = Stage.BEFORE_EXECUTION;
        String operation;
    }

    @Override
    public void handle(IncidentEvent event) {
        Progress p = new Progress();
        try {
            process(event, p);
        } catch (RuntimeException e) {
            log.error("판단 처리 중 오류: eventId={}", event.id(), e);
            settle(p, e);
        } finally {
            // 이벤트가 OPEN 으로 남으면 같은 대상의 새 알림이 병합만 되어 대상이 영구히 막힌다.
            events.close(event.id(), clock.instant());
        }
    }

    private void process(IncidentEvent event, Progress p) {
        Draft d = new Draft();
        p.draft = d;
        d.id = decisions.nextId(event.openedAt());
        d.eventId = event.id();
        d.decidedAt = event.openedAt();
        d.eventTitle = event.title();
        d.target = event.target();
        d.resource = event.resource();
        d.region = props.region();
        d.mode = props.mode();
        d.evidence = new Evidence(EVIDENCE_SOURCE, ruleMetrics(event), null);
        d.timeline.add(new TimelineEntry(event.openedAt(), "이벤트 감지",
                "%s · 점수 %.2f".formatted(event.title(), event.score())));

        if ("".equals(targetAsg(event))) {
            log.warn("ASG name is not configured, scaling proposals are blocked: eventId={}, target={}", event.id(),
                    event.target());
            timeline(d, "ASG 설정 확인", "이 대상의 ASG 이름이 설정되지 않아 조정을 제안하지 않음");
        }

        String skip = skipReason();
        if (skip != null) {
            log.info("AI 를 부르지 않음 — 기본 정책: eventId={}, reason={}", event.id(), skip);
            defaultPolicy(d, skip, null);
            insertFinal(d, p, Outcome.NO_ACTION);
            return;
        }
        // 판단하는 동안에도 콘솔에 보이게 먼저 저장한다. decidedBy · aiError 는 비워 둬야 시간당 상한에 세어지지 않는다.
        d.outcome = Outcome.IN_PROGRESS;
        d.decisionTitle = "AI 판단 중";
        d.policy = new Policy(false, List.of());
        // insert 는 저장된 뒤에도 예외로 끝날 수 있다 (응답 유실) — 시도 전에 표시해 settle 이 정리하게 한다.
        p.insertAttempted = true;
        decisions.insert(d.build());
        p.aiStarted = true;
        Run run = agent.run(event);
        d.transcript = run.transcript();
        if (run.aiError() != null) {
            defaultPolicy(d, run.detail(), run.aiError());
            saveFinal(d, p, Outcome.NO_ACTION);
            return;
        }
        SubmittedDecision s = run.decision();
        applyAi(d, s);
        Verdict verdict = check(event, s);
        ActionType type = s.actionType().orElse(null);
        d.action = new Action(s.action(), s.params(), verdict.level(), s.confidence());
        d.policy = new Policy(verdict.passed(), verdict.violations());
        if (!verdict.passed()) {
            blocked(d, type, verdict, "");
            saveFinal(d, p, Outcome.POLICY_BLOCKED);
            return;
        }
        switch (type) {
            case NO_ACTION -> {
                timeline(d, "정책 검사 통과", "L1 · 조치 없음");
                saveFinal(d, p, Outcome.NO_ACTION);
            }
            case PROPOSE_CHANGE -> {
                timeline(d, "정책 검사 통과", "L3 · 사람의 승인이 필요해 실행하지 않음");
                saveFinal(d, p, Outcome.PENDING_APPROVAL);
            }
            default -> {
                if (props.mode() != Mode.AUTO) {
                    timeline(d, "정책 검사 통과", "L2 · " + props.mode() + " 모드라 실행하지 않음");
                    d.execution = new Execution(d.resource, type.operation(), ExecutionStatus.SKIPPED, null);
                    saveFinal(d, p, Outcome.DRY_RUN);
                } else {
                    timeline(d, "정책 검사 통과", "L2 · 자동 실행");
                    execute(event, d, p, s, type);
                }
            }
        }
    }

    private Verdict check(IncidentEvent event, SubmittedDecision s) {
        Verdict verdict = policy.check(event.target(), event.kind(), s);
        // 판단하는 사이 과부하 알림이 이 축소 이벤트를 닫았으면 줄이지 않는다.
        if (event.kind() == Kind.SCALE_IN && verdict.passed() && s.actionType().get() != ActionType.NO_ACTION
                && events.findById(event.id()).filter(e -> e.status() == Status.OPEN).isEmpty()) {
            return new Verdict(verdict.level(), List.of(PolicyValidator.EVENT_CLOSED));
        }
        return verdict;
    }

    private String targetAsg(IncidentEvent event) {
        return props.policy().targets().get(event.target()).asg();
    }

    private void execute(IncidentEvent event, Draft d, Progress p, SubmittedDecision s, ActionType type) {
        // fail-closed: 기록이 저장되지 않으면 여기서 예외로 빠져 실행하지 않는다.
        decisions.save(d.build());
        // 판단 · 저장 사이에 상태가 바뀌었을 수 있다 — 실행 직전에 다시 검사한다.
        Verdict again = check(event, s);
        if (!again.passed()) {
            d.policy = new Policy(false, again.violations());
            blocked(d, type, again, "실행 직전 재검사 · ");
            saveFinal(d, p, Outcome.POLICY_BLOCKED);
            return;
        }
        p.stage = Stage.EXECUTING;
        p.operation = type.operation();
        // 재시도 사이에는 정책을 다시 검사하지 않는다 — 그새 과부하가 와도 줄이는 일이 없게 축소는 한 번만 시도한다.
        String error = executeWithRetry(d, s, type, event.kind() == Kind.SCALE_IN ? 1 : 1 + EXECUTION_RETRIES);
        if (error != null) {
            d.execution = new Execution(d.resource, type.operation(), ExecutionStatus.FAILED, error);
            timeline(d, "조치 실패", type.operation() + " · " + error);
            saveFinal(d, p, Outcome.EXECUTION_FAILED);
            return;
        }
        p.stage = Stage.EXECUTED;
        d.execution = new Execution(d.resource, type.operation(), ExecutionStatus.SUCCESS, null);
        timeline(d, "조치 실행", type.operation() + " · " + s.params());
        // 검증을 기다리는 동안은 IN_PROGRESS 로 보인다 (트리거의 활성 판단 억제에도 쓰인다).
        decisions.save(d.build());
        verify(event, d);
        saveFinal(d, p, Outcome.EXECUTED);
    }

    private String executeWithRetry(Draft d, SubmittedDecision s, ActionType type, int attempts) {
        RuntimeException last = null;
        for (int attempt = 1; attempt <= attempts; attempt++) {
            try {
                perform(d, s, type);
                return null;
            } catch (RuntimeException e) {
                last = e;
                log.warn("조치 실행 실패: decisionId={}, operation={}, attempt={}/{}", d.id, type.operation(), attempt,
                        attempts, e);
            }
        }
        return Redactor.redact(last.getClass().getSimpleName() + ": " + last.getMessage());
    }

    private void perform(Draft d, SubmittedDecision s, ActionType type) {
        var ecs = props.aws().ecs();
        switch (type) {
            case ECS_SET_MAX -> cloud.setEcsMaxCapacity(ecs.cluster(), ecs.service(), s.intParam("maxCapacity"));
            case ECS_STOP_TASK -> cloud.stopTask(ecs.cluster(), s.stringParam("taskArn"), "AIOps 판단 " + d.id);
            case ASG_SET_DESIRED -> cloud.setDesiredCapacity(s.stringParam("name"), s.intParam("desiredCapacity"));
            case EC2_REBOOT -> cloud.rebootInstance(s.stringParam("instanceId"));
            case NO_ACTION, PROPOSE_CHANGE -> throw new IllegalStateException("실행할 수 없는 조치: " + type);
        }
    }

    /** 조치가 성공한 뒤의 확인. 실패해도 조치 자체는 성공이므로 예외를 올리지 않고 타임라인에 남긴다. */
    private void verify(IncidentEvent event, Draft d) {
        try {
            Target target = props.policy().targets().get(event.target());
            Thread.sleep(target.verifyDelay() == null ? props.policy().verifyDelay() : target.verifyDelay());
            Map<String, Rule> rules = target.rules();
            if (event.kind() == Kind.SCALE_IN) {
                verifyScaleIn(d, rules);
                return;
            }
            List<Verification> out = new ArrayList<>();
            for (RuleResult r : event.rules()) {
                Rule rule = rules.get(r.name());
                if (rule == null) {
                    continue;
                }
                OptionalDouble after = metrics.query(rule.promql());
                Double afterValue = after.isPresent() ? after.getAsDouble() : null;
                boolean improved = afterValue != null && r.value() != null && afterValue < r.value();
                out.add(new Verification(r.title(), Display.format(r.unit(), r.value()),
                        Display.format(r.unit(), afterValue), improved));
            }
            d.verification = out;
            timeline(d, "조치 검증 완료", "지표 %d개 중 %d개 개선".formatted(out.size(),
                    out.stream().filter(Verification::improved).count()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("조치 검증 대기 중 중단됨: decisionId={}", d.id);
            timeline(d, "조치 검증 완료", "검증 실패 · 대기 중 중단됨");
        } catch (RuntimeException e) {
            log.warn("조치 검증 조회 실패: decisionId={}", d.id, e);
            timeline(d, "조치 검증 완료", "검증 실패 · " + e.getClass().getSimpleName());
        }
    }

    /** 노드가 빠지면 축소 규칙의 지표 (두 노드 합 · 복제 지연) 는 사라진다 — 남은 노드가 과부하 임계 안인지를 본다. */
    private void verifyScaleIn(Draft d, Map<String, Rule> rules) {
        List<Verification> out = new ArrayList<>();
        for (Rule rule : rules.values()) {
            OptionalDouble after = metrics.query(rule.promql());
            Double value = after.isPresent() ? after.getAsDouble() : null;
            out.add(new Verification(rule.title(), Display.format(rule.unit(), null),
                    Display.format(rule.unit(), value), value != null && value <= rule.threshold()));
        }
        d.verification = out;
        timeline(d, "조치 검증 완료", "과부하 지표 %d개 중 %d개 임계 이내".formatted(out.size(),
                out.stream().filter(Verification::improved).count()));
    }

    /** 예외로 빠져나온 경우 — 이미 저장된 기록이 IN_PROGRESS 로 남지 않게 최종 상태로 갱신을 시도한다. */
    private void settle(Progress p, RuntimeException cause) {
        Draft d = p.draft;
        if (d == null || !p.insertAttempted || p.finalized) {
            return;
        }
        if (!p.aiStarted && cause instanceof DuplicateKeyException) {
            return; // 같은 ID 의 다른 기록이다 — 덮어쓰지 않는다.
        }
        Outcome outcome = switch (p.stage) {
            case EXECUTED -> Outcome.EXECUTED;
            case EXECUTING -> Outcome.EXECUTION_FAILED;
            case BEFORE_EXECUTION -> Outcome.NO_ACTION;
        };
        String error = Redactor.redact(cause.getClass().getSimpleName() + ": " + cause.getMessage());
        if (outcome == Outcome.EXECUTION_FAILED) {
            d.execution = new Execution(d.resource, p.operation, ExecutionStatus.FAILED, error);
            timeline(d, "조치 실패", error);
        } else if (d.decidedBy == null) {
            // AI 를 부르기 전이면 aiError 를 비운다 — 시간당 상한 · 재판단 억제가 판단한 것으로 세지 않게.
            defaultPolicy(d, "처리 중 오류 · " + error, p.aiStarted ? DecisionAgent.ERROR : null);
        } else if (outcome == Outcome.NO_ACTION) {
            d.aiError = DecisionAgent.ERROR;
            timeline(d, "정책 검사 차단", "처리 중 오류로 실행하지 않음 · " + error);
        } else {
            timeline(d, "조치 검증 완료", "검증 실패 · " + error);
        }
        try {
            saveFinal(d, p, outcome);
        } catch (RuntimeException e) {
            log.error("판단 기록을 최종 상태로 갱신하지 못함: decisionId={}", d.id, e);
        }
    }

    private String skipReason() {
        if (!props.llm().configured()) {
            return "LLM 설정이 비어 있어 AI 판단을 사용하지 않음";
        }
        int limit = props.policy().aiCallsPerHourLimit();
        // shortcut: 동시 사건은 판단이 끝나야 세어져 상한을 조금 넘길 수 있다, 엄격한 상한이 필요하면 호출 전에 카운터를 원자적으로 올린다
        long used = decisions.countAiAttemptsSince(clock.instant().minus(AI_LIMIT_WINDOW));
        return used >= limit ? "시간당 AI 판단 상한 (" + limit + "회) 도달" : null;
    }

    private void defaultPolicy(Draft d, String reason, String aiError) {
        d.decidedBy = DecidedBy.DEFAULT_POLICY;
        d.aiError = aiError;
        d.decisionTitle = "조치 없음 (기본 정책)";
        d.reasonSummary = reason;
        d.summary = "AI 판단 없이 기본 정책에 따라 조치하지 않았습니다. 사유: " + reason;
        d.options = List.of(new Option("조치 없음", "기본 정책", true));
        d.policy = new Policy(true, List.of());
        timeline(d, "AI 판단 완료", "기본 정책 적용 · " + reason);
    }

    private void applyAi(Draft d, SubmittedDecision s) {
        d.decidedBy = DecidedBy.AI;
        d.decisionTitle = s.decisionTitle();
        d.reasonSummary = s.reasonSummary();
        d.summary = s.summary();
        if (!s.evidence().isEmpty()) {
            d.evidence = new Evidence(EVIDENCE_SOURCE, s.evidence(), s.evidenceNote());
        } else {
            d.evidence = new Evidence(EVIDENCE_SOURCE, d.evidence.metrics(), s.evidenceNote());
        }
        List<Option> options = new ArrayList<>();
        options.add(new Option(s.decisionTitle(), s.reasonSummary(), true));
        s.alternatives().forEach(a -> options.add(new Option(a.title(), a.description(), false)));
        d.options = options;
        timeline(d, "AI 판단 완료", "진단 %s · 조치 %s · 신뢰도 %.2f".formatted(s.diagnosis(), s.action(),
                s.confidence()));
    }

    private void blocked(Draft d, ActionType type, Verdict verdict, String prefix) {
        timeline(d, "정책 검사 차단", prefix + String.join(", ", verdict.violations()));
        d.execution = type != null && type.executable()
                ? new Execution(d.resource, type.operation(), ExecutionStatus.SKIPPED, null)
                : null;
    }

    private static List<Metric> ruleMetrics(IncidentEvent event) {
        return event.rules().stream().map(r -> new Metric(r.title(), Display.format(r.unit(), r.value()),
                "임계치 " + Display.format(r.unit(), r.threshold()), r.breached())).toList();
    }

    private void timeline(Draft d, String stage, String detail) {
        d.timeline.add(new TimelineEntry(clock.instant(), stage, detail));
    }

    private void insertFinal(Draft d, Progress p, Outcome outcome) {
        d.outcome = outcome;
        d.durationMs = Duration.between(d.decidedAt, clock.instant()).toMillis();
        decisions.insert(d.build());
        p.finalized = true;
    }

    private void saveFinal(Draft d, Progress p, Outcome outcome) {
        d.outcome = outcome;
        d.durationMs = Duration.between(d.decidedAt, clock.instant()).toMillis();
        decisions.save(d.build());
        p.finalized = true;
    }

    /** 처리 중 채워 가는 판단 기록. 저장할 때마다 불변 {@link Decision} 으로 만든다. */
    private static final class Draft {
        String id;
        String eventId;
        Instant decidedAt;
        String eventTitle;
        String target;
        String resource;
        String region;
        String decisionTitle;
        String reasonSummary;
        String summary;
        Outcome outcome;
        Mode mode;
        DecidedBy decidedBy;
        Long durationMs;
        Evidence evidence;
        List<Option> options = List.of();
        Action action;
        Policy policy;
        Execution execution;
        List<Verification> verification = List.of();
        final List<TimelineEntry> timeline = new ArrayList<>();
        List<Message> transcript = List.of();
        String aiError;

        Decision build() {
            return new Decision(id, eventId, decidedAt, eventTitle, target, resource, region, decisionTitle,
                    reasonSummary, summary, outcome, mode, decidedBy, durationMs, evidence, List.copyOf(options),
                    action, policy, execution, List.copyOf(verification), List.copyOf(timeline),
                    List.copyOf(transcript), aiError);
        }
    }
}
