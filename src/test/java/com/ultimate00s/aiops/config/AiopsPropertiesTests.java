package com.ultimate00s.aiops.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ultimate00s.aiops.config.AiopsProperties.Asg;
import com.ultimate00s.aiops.config.AiopsProperties.Aws;
import com.ultimate00s.aiops.config.AiopsProperties.Ecs;
import jakarta.validation.Validation;
import java.time.Duration;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

class AiopsPropertiesTests {

    @Test
    void blankListItemsAreDropped() {
        // AIOPS_ASG_NAMES="," · "a, ,b" 처럼 빈 항목이 섞여 바인딩되는 경우
        Asg asg = new Asg(Arrays.asList("", " asg-a ", "  "), 1);
        Aws aws = new Aws(new Ecs("", "", 1, 6, 4, 2), "", asg, Arrays.asList("", "i-1"));
        assertThat(asg.names()).containsExactly("asg-a");
        assertThat(aws.rebootableInstanceIds()).containsExactly("i-1");
        assertThat(new Asg(null, 1).names()).isEmpty();
    }

    @Test
    void defaultMaxAboveMaxIsRejected() {
        assertThatThrownBy(() -> new Ecs("c", "s", 1, 6, 7, 2)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("default-max-count");
    }

    @Test
    void targetAsgNameIsTrimmedLikeTheAllowlist() {
        assertThat(new AiopsProperties.Target("R", false, null, null, " asg-a ", null, null).asg()).isEqualTo("asg-a");
    }

    @Test
    void omittedRejudgeSettingsUseDefaults() {
        var policy = new AiopsProperties.Policy(20, 0.6, Duration.ofMinutes(15), null, null, Duration.ZERO, null);
        assertThat(policy.rejudgeSuppressWindow()).isEqualTo(Duration.ofMinutes(30));
        assertThat(policy.rejudgeScoreMargin()).isEqualTo(0.1);
    }

    @Test
    void negativeRejudgeSettingsAreRejected() {
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            var validator = factory.getValidator();
            assertThat(validator.validateValue(AiopsProperties.Policy.class, "rejudgeScoreMargin", -0.1)).hasSize(1);
            assertThat(validator.validateValue(AiopsProperties.Policy.class, "rejudgeSuppressWindow",
                    Duration.ofMinutes(-1))).hasSize(1);
        }
    }

    @Test
    void secretsAreMaskedInToString() {
        assertThat(new AiopsProperties.Webhook("tok-123").toString()).doesNotContain("tok-123");
        assertThat(new ConsoleProperties("admin", "pw-123").toString()).doesNotContain("pw-123").contains("admin");
    }
}
