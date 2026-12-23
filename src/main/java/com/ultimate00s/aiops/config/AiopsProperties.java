package com.ultimate00s.aiops.config;

import com.ultimate00s.aiops.decision.domain.Decision.Mode;
import com.ultimate00s.aiops.trigger.domain.IncidentEvent.Kind;
import com.ultimate00s.aiops.trigger.domain.Severity;
import com.ultimate00s.aiops.trigger.domain.Unit;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.StringUtils;
import org.springframework.validation.annotation.Validated;

// 이 record 는 aiops.* 중 트리거 · 에이전트가 쓰는 부분만 받는다 (console 은 ConsoleProperties). 모르는 enum 값은 바인딩에서 거부된다.
@Validated
@ConfigurationProperties("aiops")
public record AiopsProperties(
        @NotNull Mode mode,
        @NotBlank String region,
        @Valid @NotNull Webhook webhook,
        @Valid @NotNull Prometheus prometheus,
        @Valid @NotNull Logs logs,
        @Valid @NotNull Llm llm,
        @Valid @NotNull Policy policy,
        @Valid @NotNull Aws aws) {

    // 토큰은 기본값이 없다 — 비어 있으면 기동이 실패한다.
    public record Webhook(@NotBlank String token) {

        // 기본 toString 은 토큰을 그대로 찍는다.
        @Override
        public String toString() {
            return "Webhook[token=***]";
        }
    }

    public record Prometheus(@NotBlank String baseUrl) {
    }

    public record Logs(@NotBlank String collection, @NotBlank String timeField) {
    }

    // base-url · api-key · model 은 비어 있어도 기동한다 — 그때는 모든 판단이 기본 정책으로 기록된다.
    // 타임아웃 0 은 read timeout 무제한이 되므로 양수만 받는다.
    public record Llm(String baseUrl, String apiKey, String model,
            @NotNull @DurationMin(nanos = 1) Duration requestTimeout,
            @NotNull @DurationMin(nanos = 1) Duration totalTimeout, @Positive int maxTurns) {

        public boolean configured() {
            return StringUtils.hasText(baseUrl) && StringUtils.hasText(apiKey) && StringUtils.hasText(model);
        }

        // 기본 toString 은 api-key 를 그대로 찍는다 — 로그 · 예외 메시지로 새지 않게 가린다.
        @Override
        public String toString() {
            return "Llm[baseUrl=%s, model=%s, apiKey=***]".formatted(baseUrl, model);
        }
    }

    // 비어 있는 항목은 해당 도구 · 조치를 "설정되지 않음" 으로 막는다 (기동은 된다).
    public record Aws(@Valid @NotNull Ecs ecs, String targetGroupArn, @Valid @NotNull Asg asg,
            List<String> rebootableInstanceIds) {

        public Aws {
            rebootableInstanceIds = nonBlank(rebootableInstanceIds);
        }
    }

    // minCount 는 태스크 중지 뒤에도 남아야 하는 실행 중 태스크 수, maxCount · maxStep 은 오토 스케일링 최대치의 절대 상한과 증가폭,
    // defaultMaxCount 는 부하가 끝난 뒤 되돌릴 평시 최대치다.
    public record Ecs(String cluster, String service, @Positive int minCount, @Positive int maxCount,
            @Positive int defaultMaxCount, @Positive int maxStep) {

        public Ecs {
            if (defaultMaxCount > maxCount) {
                throw new IllegalArgumentException("aiops.aws.ecs.default-max-count (" + defaultMaxCount
                        + ") must not exceed max-count (" + maxCount + ")");
            }
        }

        public boolean configured() {
            return StringUtils.hasText(cluster) && StringUtils.hasText(service);
        }
    }

    public record Asg(List<String> names, @Positive int maxStep) {

        public Asg {
            names = nonBlank(names);
        }
    }

    // 쉼표 목록의 빈 항목 (예 "a,,b" · ",") 은 버린다.
    static List<String> nonBlank(List<String> values) {
        return values == null ? List.of() : values.stream().filter(StringUtils::hasText).map(String::trim).toList();
    }

    public record Policy(
            @NotNull @Positive Integer aiCallsPerHourLimit,
            @NotNull @DecimalMin("0.0") @DecimalMax("1.0") Double minConfidence,
            @NotNull Duration activeDecisionWindow,
            @NotNull @DurationMin Duration rejudgeSuppressWindow,
            @NotNull @PositiveOrZero Double rejudgeScoreMargin,
            @NotNull Duration verifyDelay,
            @NotNull Map<String, @Valid Target> targets) {

        private static final Duration DEFAULT_REJUDGE_SUPPRESS_WINDOW = Duration.ofMinutes(30);
        private static final double DEFAULT_REJUDGE_SCORE_MARGIN = 0.1;

        // 한 ASG 의 주인이 둘이면 어느 대상도 조정할 수 없으므로 기동을 거부한다.
        // 검증이 활성 판단 창보다 길면 진행 중인 판단이 오래된 것으로 처리돼 겹쳐 판단하므로 기동을 거부한다.
        public Policy {
            rejudgeSuppressWindow = rejudgeSuppressWindow == null ? DEFAULT_REJUDGE_SUPPRESS_WINDOW
                    : rejudgeSuppressWindow;
            rejudgeScoreMargin = rejudgeScoreMargin == null ? DEFAULT_REJUDGE_SCORE_MARGIN : rejudgeScoreMargin;
            Set<String> owned = new HashSet<>();
            for (Target t : targets == null ? List.<Target>of() : targets.values()) {
                if (StringUtils.hasText(t.asg()) && !owned.add(t.asg())) {
                    throw new IllegalArgumentException("Duplicate ASG name in aiops.policy.targets: " + t.asg());
                }
                if (t.verifyDelay() != null && activeDecisionWindow != null
                        && t.verifyDelay().compareTo(activeDecisionWindow) >= 0) {
                    throw new IllegalArgumentException("aiops.policy.targets verify-delay (" + t.verifyDelay()
                            + ") must be shorter than active-decision-window (" + activeDecisionWindow + ")");
                }
            }
        }

        /** 다른 대상이 asg 로 가진 이름인지. 그런 ASG 는 주인 대상만 조정하고 그 구성원을 재부팅한다. */
        public boolean asgOwnedByOther(String target, String asgName) {
            return targets.entrySet().stream()
                    .anyMatch(e -> !e.getKey().equals(target) && asgName.equals(e.getValue().asg()));
        }
    }

    // asg 는 이 대상만 조정 · 구성원 재부팅할 수 있는 ASG 이름이다. 키가 없으면 (null) 주인 없는 허용 목록 ASG 만 다루고,
    // 키는 있는데 비면 ("") 미설정이라 조정과 ASG 구성원 재부팅을 막는다.
    // scaleInRules 가 없는 대상은 축소 이벤트를 만들지 않는다. 축소 규칙의 weight · severity 는 판정에 쓰지 않는다.
    // verifyDelay 가 없으면 (null) 공통 policy.verifyDelay 를 쓴다.
    public record Target(@NotBlank String resource, boolean alertOnly, Duration cooldown,
            @DurationMin Duration verifyDelay, String asg, Map<String, @Valid Rule> rules,
            Map<String, @Valid Rule> scaleInRules) {

        private static final Duration DEFAULT_COOLDOWN = Duration.ofMinutes(5);

        public Target {
            cooldown = cooldown == null ? DEFAULT_COOLDOWN : cooldown;
            asg = asg == null ? null : asg.trim();
            // 빈 맵 (rules: {}) 은 바인딩되지 않고 null 로 온다.
            rules = rules == null ? Map.of() : rules;
            scaleInRules = scaleInRules == null ? Map.of() : scaleInRules;
        }

        public Map<String, Rule> rulesFor(Kind kind) {
            return kind == Kind.SCALE_IN ? scaleInRules : rules;
        }
    }

    public record Rule(@NotBlank String title, @NotBlank String promql, @NotNull @PositiveOrZero Double threshold,
            @NotNull @PositiveOrZero Double weight, @NotNull Severity severity, @NotNull Unit unit) {
    }
}
