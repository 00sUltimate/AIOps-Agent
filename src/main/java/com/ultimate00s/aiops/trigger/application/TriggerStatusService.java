package com.ultimate00s.aiops.trigger.application;

import com.ultimate00s.aiops.config.AiopsProperties;
import com.ultimate00s.aiops.config.AiopsProperties.Rule;
import com.ultimate00s.aiops.config.AiopsProperties.Target;
import com.ultimate00s.aiops.decision.domain.Decision.Mode;
import com.ultimate00s.aiops.trigger.domain.RuleResult;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 콘솔용 현재 규칙 상태. 지표 조회만 하고 이벤트 · 판단 저장소와 판단 요청에는 닿지 않는다
 * (의존성이 정책 설정 · 평가기 · 시계뿐이다).
 */
@Service
public class TriggerStatusService {

    private static final Logger log = LoggerFactory.getLogger(TriggerStatusService.class);

    private final AiopsProperties props;
    private final ThresholdEvaluator evaluator;
    private final Clock clock;

    TriggerStatusService(AiopsProperties props, ThresholdEvaluator evaluator, Clock clock) {
        this.props = props;
        this.evaluator = evaluator;
        this.clock = clock;
    }

    public Status status() throws InterruptedException {
        Instant checkedAt = clock.instant();
        List<TargetStatus> targets = new ArrayList<>();
        // Prometheus 가 멈추면 규칙마다 타임아웃을 기다린다 — 모든 규칙을 먼저 동시에 띄워 최악 시간을 규칙 하나 수준으로 둔다.
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<PendingTarget> pending = new ArrayList<>();
            for (Map.Entry<String, Target> entry : props.policy().targets().entrySet()) {
                List<PendingRule> rules = new ArrayList<>();
                for (Map.Entry<String, Rule> rule : entry.getValue().rules().entrySet()) {
                    rules.add(new PendingRule(rule.getKey(), rule.getValue(),
                            executor.submit(() -> evaluator.evaluate(rule.getKey(), rule.getValue()))));
                }
                pending.add(new PendingTarget(entry.getKey(), entry.getValue(), rules));
            }
            for (PendingTarget p : pending) {
                targets.add(collect(p));
            }
        }
        return new Status(props.mode(), checkedAt, targets);
    }

    private static TargetStatus collect(PendingTarget p) throws InterruptedException {
        List<RuleResult> rules = new ArrayList<>();
        boolean stale = false;
        for (PendingRule rule : p.rules()) {
            try {
                rules.add(rule.result().get().withFiniteValue());
            } catch (ExecutionException e) {
                // 한 규칙의 조회 실패로 화면 전체가 비지 않게 그 규칙만 값 없음 · 대상 stale 로 표시한다.
                log.warn("상태 조회 중 규칙 조회 실패: target={}, rule={}", p.name(), rule.name(), e.getCause());
                Rule r = rule.rule();
                rules.add(new RuleResult(rule.name(), r.title(), null, r.threshold(), r.severity(), r.unit(), false));
                stale = true;
            }
        }
        return new TargetStatus(p.name(), p.target().resource(), p.target().alertOnly(), stale, rules);
    }

    private record PendingRule(String name, Rule rule, Future<RuleResult> result) {
    }

    private record PendingTarget(String name, Target target, List<PendingRule> rules) {
    }

    public record Status(Mode mode, Instant checkedAt, List<TargetStatus> targets) {
    }

    public record TargetStatus(String target, String resource, boolean alertOnly, boolean stale,
            List<RuleResult> rules) {
    }
}
