package com.ultimate00s.aiops.decision.application;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.ultimate00s.aiops.config.AiopsProperties;
import com.ultimate00s.aiops.config.AiopsProperties.Rule;
import com.ultimate00s.aiops.config.AiopsProperties.Target;
import com.ultimate00s.aiops.config.BusinessException;
import com.ultimate00s.aiops.config.ErrorCode;
import com.ultimate00s.aiops.decision.domain.Decision;
import com.ultimate00s.aiops.decision.domain.DecisionRepository;
import com.ultimate00s.aiops.decision.domain.DecisionRepository.Search;
import com.ultimate00s.aiops.decision.domain.DecisionRepository.Facets;
import com.ultimate00s.aiops.decision.domain.DecisionRepository.OutcomeCounts;
import com.ultimate00s.aiops.decision.domain.DecisionRepository.SearchResult;
import com.ultimate00s.aiops.decision.domain.Outcome;
import com.ultimate00s.aiops.trigger.domain.EventRepository;
import com.ultimate00s.aiops.trigger.domain.IncidentEvent;
import com.ultimate00s.aiops.trigger.domain.IncidentEvent.Kind;
import com.ultimate00s.aiops.trigger.domain.MetricsClient;
import com.ultimate00s.aiops.trigger.domain.RuleResult;
import com.ultimate00s.aiops.trigger.domain.Unit;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class DecisionQueryService {

    static final String NEEDS_CHECK = "NEEDS_CHECK";

    private static final Logger log = LoggerFactory.getLogger(DecisionQueryService.class);

    // 판단 전후 지표 창: 판단 30분 전부터 15분 뒤까지 1분 간격 (콘솔 차트 계약).
    private static final Duration METRICS_BEFORE = Duration.ofMinutes(30);
    private static final Duration METRICS_AFTER = Duration.ofMinutes(15);
    private static final Duration METRICS_STEP = Duration.ofSeconds(60);

    private final DecisionRepository repository;
    private final EventRepository events;
    private final MetricsClient metrics;
    private final AiopsProperties props;
    private final Clock clock;

    DecisionQueryService(DecisionRepository repository, EventRepository events, MetricsClient metrics,
            AiopsProperties props, Clock clock) {
        this.repository = repository;
        this.events = events;
        this.metrics = metrics;
        this.props = props;
        this.clock = clock;
    }

    public DecisionList list(int hours, String outcome, String resource, String event, String q, int page, int size) {
        Instant from = clock.instant().minus(Duration.ofHours(hours));
        SearchResult result = repository.search(new Search(from, parseOutcomes(outcome),
                blankToNull(resource), blankToNull(event), blankToNull(q), page, size));
        List<Item> items = result.items().stream().map(Item::of).toList();
        return new DecisionList(items, page, size, result.total(), repository.counts(from), repository.facets(from));
    }

    public Decision get(String id) {
        return repository.findById(id).orElseThrow(() ->
                new BusinessException(ErrorCode.ERR_DECISION_NOT_FOUND, "판단 기록을 찾을 수 없습니다: " + id));
    }

    /** 판단 기록 + 그 판단을 부른 이벤트 (없으면 trigger 가 null). */
    public DecisionDetail detail(String id) {
        Decision decision = get(id);
        Trigger trigger = decision.eventId() == null ? null
                : events.findById(decision.eventId()).map(Trigger::of).orElse(null);
        return new DecisionDetail(decision, trigger);
    }

    /** 판단 대상의 정책 규칙을 판단 전후 창으로 range 조회한다. 조회는 읽기만 하고 저장소를 건드리지 않는다. */
    public MetricsRange metrics(String id) throws InterruptedException {
        Decision decision = get(id);
        // Prometheus 인자가 초 단위라 응답의 창도 초로 잘라 둘을 맞춘다.
        Instant from = decision.decidedAt().minus(METRICS_BEFORE).truncatedTo(ChronoUnit.SECONDS);
        Instant after = decision.decidedAt().plus(METRICS_AFTER);
        Instant now = clock.instant();
        Instant to = (after.isAfter(now) ? now : after).truncatedTo(ChronoUnit.SECONDS);
        Target target = decision.target() == null ? null : props.policy().targets().get(decision.target());
        Kind kind = decision.eventId() == null ? Kind.OVERLOAD
                : events.findById(decision.eventId()).map(IncidentEvent::kind).orElse(Kind.OVERLOAD);
        List<Map.Entry<String, Rule>> rules = target == null ? List.of()
                : List.copyOf(target.rulesFor(kind).entrySet());
        // 판단 시각이 미래라 창이 비면 조회할 구간이 없다.
        if (!to.isAfter(from)) {
            return new MetricsRange(from, to, METRICS_STEP.toSeconds(), rules.stream()
                    .map(e -> new Series(e.getKey(), e.getValue().title(), e.getValue().unit(),
                            e.getValue().threshold(), List.of()))
                    .toList());
        }
        List<Series> series = new ArrayList<>();
        // Prometheus 가 멈추면 규칙마다 타임아웃을 기다린다 — 동시에 조회해 최악 시간을 규칙 하나 수준으로 둔다.
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<List<List<Number>>>> futures = rules.stream()
                    .map(e -> executor.submit(() -> points(e.getKey(),
                            metrics.range(e.getValue().promql(), from, to, METRICS_STEP))))
                    .toList();
            for (int i = 0; i < rules.size(); i++) {
                String name = rules.get(i).getKey();
                Rule rule = rules.get(i).getValue();
                List<List<Number>> points;
                try {
                    points = futures.get(i).get();
                } catch (ExecutionException e) {
                    log.error("판단 지표 range 조회 실패: decisionId={}, rule={}", id, name, e.getCause());
                    // 상세 메시지에 Prometheus 주소가 섞일 수 있어 고정 문구로 내린다.
                    throw new BusinessException(ErrorCode.ERR_METRICS_UNAVAILABLE, "지표를 조회하지 못했습니다: " + name);
                }
                series.add(new Series(name, rule.title(), rule.unit(), rule.threshold(), points));
            }
        }
        return new MetricsRange(from, to, METRICS_STEP.toSeconds(), series);
    }

    // shortcut: 첫 시계열만 쓴다 — 정책 규칙은 집계식이라 시계열이 하나다. 라벨별 시계열이 필요해지면 series 를 라벨로 나눈다.
    private static List<List<Number>> points(String rule, List<?> result) {
        if (result.isEmpty()) {
            return List.of();
        }
        if (result.size() > 1) {
            log.warn("range 결과가 여러 시계열이라 첫 시계열만 씀: rule={}, count={}", rule, result.size());
        }
        if (!(result.get(0) instanceof Map<?, ?> first) || !(first.get("values") instanceof List<?> values)) {
            throw new IllegalStateException("Prometheus range 응답 형식이 올바르지 않습니다");
        }
        List<List<Number>> points = new ArrayList<>(values.size());
        for (Object v : values) {
            if (!(v instanceof List<?> pair) || pair.size() < 2 || !(pair.get(0) instanceof Number ts)) {
                throw new IllegalStateException("Prometheus range 샘플 형식이 올바르지 않습니다");
            }
            points.add(Arrays.asList(ts.longValue(), sample(String.valueOf(pair.get(1)))));
        }
        return points;
    }

    // NaN · ±Inf 는 JSON 숫자로 쓸 수 없어 값 없음 (null) 으로 내린다.
    private static Double sample(String raw) {
        return switch (raw) {
            case "NaN", "+Inf", "Inf", "-Inf" -> null;
            default -> Double.parseDouble(raw);
        };
    }

    private static Set<Outcome> parseOutcomes(String outcome) {
        String value = blankToNull(outcome);
        if (value == null) {
            return null;
        }
        if (NEEDS_CHECK.equals(value)) {
            return Set.of(Outcome.POLICY_BLOCKED, Outcome.EXECUTION_FAILED, Outcome.PENDING_APPROVAL);
        }
        try {
            return Set.of(Outcome.valueOf(value));
        } catch (IllegalArgumentException e) {
            throw new BusinessException(ErrorCode.ERR_VALIDATION, "알 수 없는 outcome 입니다: " + value);
        }
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    public record Item(String id, Instant decidedAt, String eventTitle, String resource, String decisionTitle,
            String reasonSummary, Outcome outcome, Long durationMs) {
        static Item of(Decision d) {
            return new Item(d.id(), d.decidedAt(), d.eventTitle(), d.resource(), d.decisionTitle(),
                    d.reasonSummary(), d.outcome(), d.durationMs());
        }
    }

    public record DecisionList(List<Item> items, int page, int size, long total, OutcomeCounts summary,
            Facets facets) {
    }

    // 기존 상세 응답 필드를 그대로 두고 trigger 만 덧붙인다.
    public record DecisionDetail(@JsonUnwrapped Decision decision, Trigger trigger) {
    }

    // 저장값의 NaN · ±Inf 는 JSON 숫자로 쓸 수 없어 응답에서만 null 로 바꾼다.
    public record Trigger(String eventId, Kind kind, Double score, IncidentEvent.Status status, Instant openedAt,
            List<RuleResult> rules) {
        static Trigger of(IncidentEvent e) {
            return new Trigger(e.id(), e.kind(), Double.isFinite(e.score()) ? e.score() : null, e.status(), e.openedAt(),
                    e.rules() == null ? null : e.rules().stream().map(RuleResult::withFiniteValue).toList());
        }
    }

    /** points 는 [epochSec, value|null] 쌍. */
    public record MetricsRange(Instant from, Instant to, long stepSec, List<Series> series) {
    }

    public record Series(String name, String title, Unit unit, double threshold, List<List<Number>> points) {
    }
}
