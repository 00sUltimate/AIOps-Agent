package com.ultimate00s.aiops.agent.application;

import com.ultimate00s.aiops.agent.Redactor;
import com.ultimate00s.aiops.agent.cloud.CloudGateway;
import com.ultimate00s.aiops.agent.cloud.CloudGateway.EcsService;
import com.ultimate00s.aiops.agent.policy.ActionType;
import com.ultimate00s.aiops.agent.policy.PolicyValidator;
import com.ultimate00s.aiops.agent.policy.PolicyValidator.Verdict;
import com.ultimate00s.aiops.config.AiopsProperties;
import com.ultimate00s.aiops.decision.domain.Decision;
import com.ultimate00s.aiops.decision.domain.Decision.Action;
import com.ultimate00s.aiops.decision.domain.Decision.DecidedBy;
import com.ultimate00s.aiops.decision.domain.Decision.Evidence;
import com.ultimate00s.aiops.decision.domain.Decision.Execution;
import com.ultimate00s.aiops.decision.domain.Decision.ExecutionStatus;
import com.ultimate00s.aiops.decision.domain.Decision.Metric;
import com.ultimate00s.aiops.decision.domain.Decision.Mode;
import com.ultimate00s.aiops.decision.domain.Decision.Option;
import com.ultimate00s.aiops.decision.domain.Decision.Policy;
import com.ultimate00s.aiops.decision.domain.Decision.TimelineEntry;
import com.ultimate00s.aiops.decision.domain.DecisionRepository;
import com.ultimate00s.aiops.decision.domain.DecisionRepository.Search;
import com.ultimate00s.aiops.decision.domain.Outcome;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 코어가 올린 WAS 최대 태스크 수를 부하가 끝난 뒤 기본값으로 되돌린다. 규칙만으로 정하고 LLM 을 부르지 않는다. */
@Component
@EnableScheduling
class DefaultMaxRestorer {

    private static final Logger log = LoggerFactory.getLogger(DefaultMaxRestorer.class);
    private static final int INTERVAL_MINUTES = 5;
    private static final String TARGET = "ecs:was-api";
    private static final ActionType ACTION = ActionType.ECS_SET_MAX;
    // shortcut: 마지막 최대치 조정 뒤 다른 실행이 100건을 넘으면 기록을 못 찾아 복원하지 않는다, 그런 양이 보이면 조치별 조회로 바꾼다
    private static final int RECENT_EXECUTIONS = 100;

    private final AiopsProperties props;
    private final PolicyValidator policy;
    private final CloudGateway cloud;
    private final DecisionRepository decisions;
    private final Clock clock;

    DefaultMaxRestorer(AiopsProperties props, PolicyValidator policy, CloudGateway cloud,
            DecisionRepository decisions, Clock clock) {
        this.props = props;
        this.policy = policy;
        this.cloud = cloud;
        this.decisions = decisions;
        this.clock = clock;
    }

    @Scheduled(initialDelay = INTERVAL_MINUTES, fixedDelay = INTERVAL_MINUTES, timeUnit = TimeUnit.MINUTES)
    void restore() {
        var ecs = props.aws().ecs();
        if (props.mode() != Mode.AUTO || !ecs.configured()) {
            return;
        }
        int defaultMax = ecs.defaultMaxCount();
        int currentMax = cloud.describeEcsScaling(ecs.cluster(), ecs.service()).maxCapacity();
        if (currentMax <= defaultMax) {
            return;
        }
        EcsService service = cloud.describeEcsService(ecs.cluster(), ecs.service());
        if (service.desiredCount() >= defaultMax || service.runningCount() >= defaultMax) {
            return;
        }
        // 사람이 바꾼 최대치는 건드리지 않는다.
        if (!setByCore(currentMax)) {
            log.info("코어가 설정한 최대치가 아니라 복원하지 않음: currentMax={}", currentMax);
            return;
        }
        Verdict verdict = policy.checkRestoreMax(defaultMax);
        if (!verdict.passed()) {
            log.warn("최대치 복원이 정책 검사에서 막힘: violations={}", verdict.violations());
            return;
        }
        execute(currentMax, defaultMax, service);
    }

    /** 마지막으로 실행에 성공한 최대치 조정 (복원 포함) 의 값이 지금 최대치인가. 검증을 기다리는 IN_PROGRESS 도 실행은 끝났다. */
    private boolean setByCore(int currentMax) {
        return decisions.search(new Search(Instant.EPOCH, Set.of(Outcome.EXECUTED, Outcome.IN_PROGRESS), null, null,
                        null, 1, RECENT_EXECUTIONS)).items().stream()
                .filter(d -> d.action() != null && ACTION.name().equals(d.action().type())
                        && d.execution() != null && d.execution().status() == ExecutionStatus.SUCCESS)
                .findFirst()
                .filter(d -> Integer.valueOf(currentMax).equals(d.action().params().get("maxCapacity")))
                .isPresent();
    }

    private void execute(int currentMax, int defaultMax, EcsService service) {
        var ecs = props.aws().ecs();
        String resource = props.policy().targets().get(TARGET).resource();
        Instant at = clock.instant();
        String id = decisions.nextId(at);
        String change = "최대치 %d → %d".formatted(currentMax, defaultMax);
        Evidence evidence = new Evidence("ECS", List.of(
                new Metric("원하는 태스크 수", String.valueOf(service.desiredCount()), "기본 최대치 " + defaultMax, false),
                new Metric("실행 중 태스크 수", String.valueOf(service.runningCount()), "기본 최대치 " + defaultMax, false)),
                null);
        TimelineEntry passed = new TimelineEntry(at, "정책 검사 통과", ACTION.level() + " · 자동 실행 · " + change);
        // fail-closed: 기록이 저장되지 않으면 여기서 예외로 빠져 실행하지 않는다.
        decisions.insert(record(id, at, resource, change, defaultMax, evidence, Outcome.IN_PROGRESS, null,
                List.of(passed)));
        Outcome outcome = Outcome.EXECUTED;
        Execution execution = new Execution(resource, ACTION.operation(), ExecutionStatus.SUCCESS, null);
        String stage = "조치 실행";
        String detail = ACTION.operation() + " · " + change;
        try {
            cloud.setEcsMaxCapacity(ecs.cluster(), ecs.service(), defaultMax);
            log.info("최대치를 기본값으로 복원: decisionId={}, from={}, to={}", id, currentMax, defaultMax);
        } catch (RuntimeException e) {
            // 재시도하지 않는다 — 다음 주기가 상태를 다시 보고 시도한다.
            log.warn("최대치 복원 실패: decisionId={}", id, e);
            String error = Redactor.redact(e.getClass().getSimpleName() + ": " + e.getMessage());
            outcome = Outcome.EXECUTION_FAILED;
            execution = new Execution(resource, ACTION.operation(), ExecutionStatus.FAILED, error);
            stage = "조치 실패";
            detail = ACTION.operation() + " · " + error;
        }
        decisions.save(record(id, at, resource, change, defaultMax, evidence, outcome, execution,
                List.of(passed, new TimelineEntry(clock.instant(), stage, detail))));
    }

    private Decision record(String id, Instant at, String resource, String change, int defaultMax, Evidence evidence,
            Outcome outcome, Execution execution, List<TimelineEntry> timeline) {
        String title = "WAS 최대치 기본값 복원";
        String reason = "부하가 끝나 태스크 수가 기본 최대치보다 적음 · " + change;
        return new Decision(id, null, at, title, TARGET, resource, props.region(), title, reason,
                "AI 판단 없이 규칙에 따라 코어가 올린 최대치를 기본값으로 되돌립니다. " + change, outcome, props.mode(),
                DecidedBy.DEFAULT_POLICY, Duration.between(at, clock.instant()).toMillis(), evidence,
                List.of(new Option(title, change, true)),
                new Action(ACTION.name(), Map.of("maxCapacity", defaultMax), ACTION.level(), 1.0),
                new Policy(true, List.of()), execution, List.of(), timeline, List.of(), null);
    }
}
