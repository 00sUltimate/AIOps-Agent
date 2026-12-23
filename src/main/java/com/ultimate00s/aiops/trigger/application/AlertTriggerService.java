package com.ultimate00s.aiops.trigger.application;

import com.ultimate00s.aiops.config.AiopsProperties;
import com.ultimate00s.aiops.config.AiopsProperties.Rule;
import com.ultimate00s.aiops.config.AiopsProperties.Target;
import com.ultimate00s.aiops.decision.domain.Decision;
import com.ultimate00s.aiops.decision.domain.Decision.DecidedBy;
import com.ultimate00s.aiops.decision.domain.Decision.Mode;
import com.ultimate00s.aiops.decision.domain.DecisionRepository;
import com.ultimate00s.aiops.decision.domain.DecisionRepository.Search;
import com.ultimate00s.aiops.decision.domain.Outcome;
import com.ultimate00s.aiops.trigger.application.ThresholdEvaluator.Evaluation;
import com.ultimate00s.aiops.trigger.domain.EventRepository;
import com.ultimate00s.aiops.trigger.domain.IncidentEvent;
import com.ultimate00s.aiops.trigger.domain.IncidentEvent.BreachedRule;
import com.ultimate00s.aiops.trigger.domain.IncidentEvent.Judged;
import com.ultimate00s.aiops.trigger.domain.IncidentEvent.Kind;
import com.ultimate00s.aiops.trigger.domain.IncidentEvent.Status;
import com.ultimate00s.aiops.trigger.domain.IncidentEvent.SuppressReason;
import com.ultimate00s.aiops.trigger.domain.IncidentHandler;
import com.ultimate00s.aiops.trigger.domain.RuleResult;
import com.ultimate00s.aiops.trigger.domain.WasCapacity;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Service
public class AlertTriggerService {

    private static final Logger log = LoggerFactory.getLogger(AlertTriggerService.class);
    private static final Set<Outcome> UNACTED = Set.of(Outcome.NO_ACTION, Outcome.DRY_RUN, Outcome.POLICY_BLOCKED,
            Outcome.EXECUTION_FAILED);
    private static final Set<Outcome> ACTIVE = Set.of(Outcome.IN_PROGRESS, Outcome.PENDING_APPROVAL);
    // shortcut: 억제 시간 (30분) 안에 판단 기록이 100건을 넘으면 직전 판단을 못 찾아 한 번 더 판단한다, 그런 양이 실제로 보이면 대상별 조회로 바꾼다
    private static final int RECENT_DECISIONS = 100;

    private final AiopsProperties props;
    private final ThresholdEvaluator evaluator;
    private final EventRepository events;
    private final DecisionRepository decisions;
    private final IncidentHandler handler;
    private final WasCapacity wasCapacity;
    private final Executor incidentExecutor;
    private final Clock clock;

    AlertTriggerService(AiopsProperties props, ThresholdEvaluator evaluator, EventRepository events,
            DecisionRepository decisions, IncidentHandler handler, WasCapacity wasCapacity, Executor incidentExecutor,
            Clock clock) {
        this.props = props;
        this.evaluator = evaluator;
        this.events = events;
        this.decisions = decisions;
        this.handler = handler;
        this.wasCapacity = wasCapacity;
        this.incidentExecutor = incidentExecutor;
        this.clock = clock;
    }

    public boolean knows(String target) {
        return props.policy().targets().containsKey(target);
    }

    /** firing 알림 한 대상을 판정 · 억제 · 저장하고, 새 OPEN 이벤트면 판단 요청을 비동기로 넘긴다. */
    public void onFiring(String target, Kind kind) {
        if (props.mode() == Mode.OFF) {
            log.info("모드 OFF — 알림 무시: target={}", target);
            return;
        }
        Target policy = props.policy().targets().get(target);
        if (policy.alertOnly()) {
            log.info("alert-only 대상 — 이벤트 없이 로그만 남김: target={}", target);
            return;
        }
        boolean scaleIn = kind == Kind.SCALE_IN;
        if (scaleIn && (policy.scaleInRules().isEmpty() || !StringUtils.hasText(policy.asg()))) {
            log.warn("축소 규칙이나 ASG 이름이 없는 대상 — 축소 알림 무시: target={}", target);
            return;
        }
        Evaluation eval = scaleIn ? evaluator.evaluateScaleIn(policy.scaleInRules())
                : evaluator.evaluate(policy.rules());
        if (eval.allEmpty()) {
            log.warn("지표가 모두 비어 있어 이벤트를 만들지 않음: target={}, kind={}", target, kind);
            return;
        }
        if (scaleIn && !eval.passed()) {
            log.info("축소 규칙 미충족 — 이벤트 없음: target={}, rules={}", target, eval.results());
            return;
        }
        if (!eval.passed()) {
            log.info("점수 미달 — 이벤트 없음: target={}, score={}", target, eval.score());
            return;
        }
        Instant now = clock.instant();
        // 처리 중이던 작업이 재시작으로 사라졌다면 OPEN 이 영구히 남는다 — window 보다 오래된 것은 닫고 새로 연다.
        long stale = events.closeStaleOpen(target, now.minus(props.policy().activeDecisionWindow()), now);
        if (stale > 0) {
            log.warn("오래된 OPEN 이벤트를 닫음: target={}, count={}", target, stale);
        }
        if (events.mergeOpen(target, kind, eval.results(), eval.score(), now)) {
            log.info("진행 중 이벤트에 병합: target={}, kind={}", target, kind);
            return;
        }
        // 대상당 OPEN 은 하나다 — 과부하가 축소 판단에 막히지 않게 축소 이벤트를 닫는다 (닫힌 축소 이벤트는 실행되지 않는다).
        if (!scaleIn && events.closeOpenScaleIn(target, now) > 0) {
            log.warn("과부하 발화 — 진행 중 축소 이벤트를 닫음: target={}", target);
        }
        // 억제 판정과 저장이 같은 값을 쓰도록 한 번만 읽는다.
        Judged current = judged(eval.score(), eval.results(), policy.rulesFor(kind),
                scaleIn ? null : wasCapacity.atMax(target));
        SuppressReason reason = suppressReason(target, kind, policy, current, now);
        String title = scaleIn ? policy.resource() + " 저사용 (축소 후보)" : eval.title();
        IncidentEvent event = new IncidentEvent(events.nextId(now), target, policy.resource(), title,
                eval.results(), eval.score(), reason == null ? Status.OPEN : Status.SUPPRESSED, reason, now, now, null,
                reason == null ? current : null, kind);
        try {
            events.insert(event);
        } catch (DuplicateKeyException e) {
            // 동시 웹훅이 먼저 OPEN 을 만들었다 — 병합으로 처리한다.
            if (events.mergeOpen(target, kind, eval.results(), eval.score(), now)) {
                log.info("동시 발화 — 진행 중 이벤트에 병합: target={}, kind={}", target, kind);
                return;
            }
            if (scaleIn) {
                log.warn("동시 발화 직후 병합할 같은 종류의 진행 중 이벤트가 없어 버림: target={}, kind={}", target, kind);
                return;
            }
            // 겹친 이벤트가 그새 스스로 닫혔어도 (닫은 개수 0) 과부하는 버리지 않고 다시 넣는다.
            // 또 겹치면 예외가 5xx 로 나가 Alertmanager 가 재시도한다.
            events.closeOpenScaleIn(target, now);
            events.insert(event);
        }
        if (reason != null) {
            log.info("억제됨: target={}, reason={}", target, reason);
            return;
        }
        log.info("이벤트 생성: id={}, target={}, kind={}, score={}", event.id(), target, kind, eval.score());
        incidentExecutor.execute(() -> {
            try {
                handler.handle(event);
            } catch (RuntimeException e) {
                log.error("판단 요청 처리 실패: eventId={}", event.id(), e);
                // 닫지 않으면 이 대상의 이후 발화가 모두 병합만 돼 판단 요청이 다시 나가지 않는다.
                try {
                    events.close(event.id(), clock.instant());
                } catch (RuntimeException closeError) {
                    log.error("실패한 이벤트를 닫지 못함: eventId={}", event.id(), closeError);
                }
            }
        });
    }

    private SuppressReason suppressReason(String target, Kind kind, Target policy, Judged current, Instant now) {
        // 축소는 급하지 않다 — 과부하 이벤트가 열려 있으면 판단이 진행 중인 것으로 보고 버린다.
        if (kind == Kind.SCALE_IN && events.existsOpen(target)) {
            return SuppressReason.ACTIVE_DECISION;
        }
        Instant activeSince = now.minus(props.policy().activeDecisionWindow());
        if (decisions.existsActiveSince(target, activeSince)
                && (kind == Kind.SCALE_IN || overloadDecidedSince(target, ACTIVE, activeSince))) {
            return SuppressReason.ACTIVE_DECISION;
        }
        Instant cooldownSince = now.minus(policy.cooldown());
        if (decisions.existsExecutedSince(target, cooldownSince)
                && (kind == Kind.SCALE_IN || overloadDecidedSince(target, Set.of(Outcome.EXECUTED), cooldownSince))) {
            return SuppressReason.COOLDOWN;
        }
        if (unchangedSinceUnactedDecision(target, kind, policy, current, now)) {
            return SuppressReason.UNCHANGED_SITUATION;
        }
        return null;
    }

    /**
     * 과부하 알림은 축소 판단 때문에 억제하지 않는다 — 축소가 진행 중이거나 막 끝났어도 노드를 다시 늘릴 수 있어야 한다.
     * 최대치 복원도 같다 (기본 정책이 실행하는 조치는 복원뿐이다).
     */
    private boolean overloadDecidedSince(String target, Set<Outcome> outcomes, Instant since) {
        return decisions.search(new Search(since, outcomes, null, null, null, 1, RECENT_DECISIONS)).items().stream()
                .anyMatch(d -> target.equals(d.target()) && d.decidedBy() != DecidedBy.DEFAULT_POLICY
                        && eventKind(d) == Kind.OVERLOAD);
    }

    /** 억제 시간 안의 직전 AI 판단이 조치로 이어지지 않았고, 그때보다 나빠지지 않았는가. */
    private boolean unchangedSinceUnactedDecision(String target, Kind kind, Target policy, Judged current,
            Instant now) {
        Instant since = now.minus(props.policy().rejudgeSuppressWindow());
        Map<String, Rule> rules = policy.rulesFor(kind);
        return decisions.search(new Search(since, null, policy.resource(), null, null, 1, RECENT_DECISIONS))
                .items().stream()
                // LLM 을 부르지 않은 기본 정책 기록 (상한 도달 등) 은 상황을 판단한 적이 없으므로 기준이 되지 못한다.
                // 실행된 최대치 복원은 남긴다 — 최대치가 달라졌으니 그 전의 판단은 기준이 되지 못한다.
                .filter(d -> target.equals(d.target()) && (d.decidedBy() == DecidedBy.AI || d.aiError() != null
                        || d.outcome() == Outcome.EXECUTED))
                // 조치 없이 끝난 다른 종류의 판단은 이 종류의 상황을 본 것이 아니므로 건너뛴다.
                .filter(d -> !UNACTED.contains(d.outcome()) || eventKind(d) == kind)
                .findFirst()
                .filter(d -> UNACTED.contains(d.outcome()))
                .map(Decision::eventId)
                .flatMap(events::findById)
                // judged 필드가 생기기 전에 저장된 이벤트는 저장된 점수 · 규칙 값으로 대신한다.
                .map(e -> e.judged() != null ? e.judged() : judged(e.score(), e.rules(), rules, null))
                .filter(base -> !worsened(base, current))
                .isPresent();
    }

    // 이벤트를 찾지 못한 기록은 과부하로 본다 (종류가 생기기 전의 동작).
    private Kind eventKind(Decision d) {
        return Optional.ofNullable(d.eventId()).flatMap(events::findById).map(IncidentEvent::kind)
                .orElse(Kind.OVERLOAD);
    }

    private static Judged judged(double score, List<RuleResult> results, Map<String, Rule> rules,
            Boolean atMax) {
        return new Judged(score, results.stream().filter(r -> r.breached() && rules.containsKey(r.name()))
                .map(r -> new BreachedRule(r.name(),
                        ThresholdEvaluator.contribution(r, rules.get(r.name()).weight())))
                .toList(), atMax);
    }

    /**
     * 합산 점수가 올랐거나, 새로 넘은 규칙이 있거나, 이미 넘었던 규칙 하나가 더 나빠졌는가 (다른 규칙의 회복이 이를 가리지 않게 따로 본다).
     * WAS 태스크가 그 뒤 최대치에 닿았으면 점수가 그대로여도 나빠진 것이다 — 그때부터 최대치 조정이 가능하다.
     */
    private boolean worsened(Judged base, Judged current) {
        if (Boolean.TRUE.equals(current.atMax()) && !Boolean.TRUE.equals(base.atMax())) {
            return true;
        }
        Map<String, Double> before = base.breachedRules().stream()
                .collect(Collectors.toMap(BreachedRule::name, BreachedRule::score));
        return exceedsMargin(base.score(), current.score()) || current.breachedRules().stream()
                .anyMatch(r -> !before.containsKey(r.name()) || exceedsMargin(before.get(r.name()), r.score()));
    }

    private boolean exceedsMargin(double before, double after) {
        // 지표는 늘 흔들리므로 허용 폭을 넘는 상승만 악화로 본다. 임계 근처 (점수 1 미만) 는 배수가 쉽게 커져 절대 폭을 쓴다.
        return after > before + props.policy().rejudgeScoreMargin() * Math.max(1, before);
    }
}
