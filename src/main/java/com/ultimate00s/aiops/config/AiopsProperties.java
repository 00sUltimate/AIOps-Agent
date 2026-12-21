package com.ultimate00s.aiops.config;

import com.ultimate00s.aiops.decision.domain.Decision.Mode;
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
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

// 이 record 는 aiops.* 중 트리거가 쓰는 부분만 받는다 (console 등 나머지는 무시). 모르는 enum 값은 바인딩에서 거부된다.
@Validated
@ConfigurationProperties("aiops")
public record AiopsProperties(
        @NotNull Mode mode,
        @Valid @NotNull Webhook webhook,
        @Valid @NotNull Prometheus prometheus,
        @Valid @NotNull Policy policy) {

    // 토큰은 기본값이 없다 — 비어 있으면 기동이 실패한다.
    public record Webhook(@NotBlank String token) {
    }

    public record Prometheus(@NotBlank String baseUrl) {
    }

    public record Policy(
            @NotNull @Positive Integer aiCallsPerHourLimit,
            @NotNull @DecimalMin("0.0") @DecimalMax("1.0") Double minConfidence,
            @NotNull Duration activeDecisionWindow,
            @NotNull Duration verifyDelay,
            @NotNull Map<String, @Valid Target> targets) {
    }

    public record Target(@NotBlank String resource, boolean alertOnly, Duration cooldown,
            Map<String, @Valid Rule> rules) {

        private static final Duration DEFAULT_COOLDOWN = Duration.ofMinutes(5);

        public Target {
            cooldown = cooldown == null ? DEFAULT_COOLDOWN : cooldown;
            // 빈 맵 (rules: {}) 은 바인딩되지 않고 null 로 온다.
            rules = rules == null ? Map.of() : rules;
        }
    }

    public record Rule(@NotBlank String title, @NotBlank String promql, @NotNull @PositiveOrZero Double threshold,
            @NotNull @PositiveOrZero Double weight, @NotNull Severity severity, @NotNull Unit unit) {
    }
}
