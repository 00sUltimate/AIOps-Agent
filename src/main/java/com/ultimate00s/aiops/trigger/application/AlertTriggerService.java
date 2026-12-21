package com.ultimate00s.aiops.trigger.application;

import com.ultimate00s.aiops.config.AiopsProperties;
import com.ultimate00s.aiops.config.AiopsProperties.Target;
import com.ultimate00s.aiops.decision.domain.Decision.Mode;
import com.ultimate00s.aiops.decision.domain.DecisionRepository;
import com.ultimate00s.aiops.trigger.application.ThresholdEvaluator.Evaluation;
import com.ultimate00s.aiops.trigger.domain.EventRepository;
import com.ultimate00s.aiops.trigger.domain.IncidentEvent;
import com.ultimate00s.aiops.trigger.domain.IncidentEvent.Status;
import com.ultimate00s.aiops.trigger.domain.IncidentEvent.SuppressReason;
import com.ultimate00s.aiops.trigger.domain.IncidentHandler;
import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.Executor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

@Service
public class AlertTriggerService {

    private static final Logger log = LoggerFactory.getLogger(AlertTriggerService.class);

    private final AiopsProperties props;
    private final ThresholdEvaluator evaluator;
    private final EventRepository events;
    private final DecisionRepository decisions;
    private final IncidentHandler handler;
    private final Executor incidentExecutor;
    private final Clock clock;

    AlertTriggerService(AiopsProperties props, ThresholdEvaluator evaluator, EventRepository events,
            DecisionRepository decisions, IncidentHandler handler, Executor incidentExecutor, Clock clock) {
        this.props = props;
        this.evaluator = evaluator;
        this.events = events;
        this.decisions = decisions;
        this.handler = handler;
        this.incidentExecutor = incidentExecutor;
        this.clock = clock;
    }

    public boolean knows(String target) {
        return props.policy().targets().containsKey(target);
    }

    /** firing 알림 한 대상을 판정 · 억제 · 저장하고, 새 OPEN 이벤트면 판단 요청을 비동기로 넘긴다. */
    public void onFiring(String target) {
        if (props.mode() == Mode.OFF) {
            log.info("모드 OFF — 알림 무시: target={}", target);
            return;
        }
        Target policy = props.policy().targets().get(target);
        if (policy.alertOnly()) {
            log.info("alert-only 대상 — 이벤트 없이 로그만 남김: target={}", target);
            return;
        }
        Evaluation eval = evaluator.evaluate(policy.rules());
        if (eval.allEmpty()) {
            log.warn("지표가 모두 비어 있어 이벤트를 만들지 않음: target={}", target);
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
        if (events.mergeOpen(target, eval.results(), eval.score(), now)) {
            log.info("진행 중 이벤트에 병합: target={}", target);
            return;
        }
        SuppressReason reason = suppressReason(target, policy, now);
        IncidentEvent event = new IncidentEvent(events.nextId(now), target, policy.resource(), eval.title(),
                eval.results(), eval.score(), reason == null ? Status.OPEN : Status.SUPPRESSED, reason, now, now, null);
        try {
            events.insert(event);
        } catch (DuplicateKeyException e) {
            // 동시 웹훅이 먼저 OPEN 을 만들었다 — 병합으로 처리한다.
            if (events.mergeOpen(target, eval.results(), eval.score(), now)) {
                log.info("동시 발화 — 진행 중 이벤트에 병합: target={}", target);
            } else {
                log.warn("동시 발화 직후 진행 중 이벤트가 이미 닫혀 병합하지 못함: target={}", target);
            }
            return;
        }
        if (reason != null) {
            log.info("억제됨: target={}, reason={}", target, reason);
            return;
        }
        log.info("이벤트 생성: id={}, target={}, score={}", event.id(), target, eval.score());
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

    private SuppressReason suppressReason(String target, Target policy, Instant now) {
        if (decisions.existsActiveSince(target, now.minus(props.policy().activeDecisionWindow()))) {
            return SuppressReason.ACTIVE_DECISION;
        }
        if (decisions.existsExecutedSince(target, now.minus(policy.cooldown()))) {
            return SuppressReason.COOLDOWN;
        }
        return null;
    }
}
