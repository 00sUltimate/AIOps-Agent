package com.ultimate00s.aiops;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.Filter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

// 테스트용 더미 비밀번호 (실제 비밀 아님). Mongo 는 지연 연결이라 인덱스 생성만 끄면 기동에 필요 없고, health 만 mongo 지표를 꺼서 200 을 본다.
@SpringBootTest(properties = {
        "aiops.console.password=test-password",
        "aiops.webhook.token=test-token",
        "aiops.trigger.ensure-index=false",
        "management.health.mongodb.enabled=false",
        "aiops.decision.ensure-index=false"})
class SecurityTests {

    @Autowired
    WebApplicationContext context;

    @Autowired
    @Qualifier("springSecurityFilterChain")
    Filter securityFilterChain;

    MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(securityFilterChain).build();
    }

    @Test
    void healthIsOpen() throws Exception {
        mvc.perform(get("/actuator/health")).andExpect(status().isOk());
    }

    @Test
    void otherPathsRequireAuth() throws Exception {
        mvc.perform(get("/api/anything")).andExpect(status().isUnauthorized());
    }

    @Test
    void startupFailsWithoutWebhookToken() {
        assertThatThrownBy(() -> new SpringApplicationBuilder(AiopsAgentApplication.class)
                .properties("server.port=0")
                .run("--aiops.console.password=test-password", "--aiops.webhook.token="))
                .hasStackTraceContaining("aiops.webhook.token");
    }

    @Test
    void startupFailsWhenRuleThresholdIsMissing() {
        String rule = "--aiops.policy.targets[t1].rules.r1.";
        assertThatThrownBy(() -> new SpringApplicationBuilder(AiopsAgentApplication.class)
                .properties("server.port=0")
                .run("--aiops.console.password=test-password", "--aiops.webhook.token=test-token",
                        "--aiops.policy.targets[t1].resource=R", rule + "title=T", rule + "promql=p",
                        rule + "weight=1", rule + "severity=warning", rule + "unit=percent"))
                .hasStackTraceContaining("threshold");
    }

    @Test
    void startupFailsOnUnknownPolicyTargetKey() {
        assertThatThrownBy(() -> new SpringApplicationBuilder(AiopsAgentApplication.class)
                .properties("server.port=0")
                .run("--aiops.console.password=test-password", "--aiops.webhook.token=test-token",
                        "--aiops.policy.targets[redis:main].asg-name=asg-a"))
                .hasStackTraceContaining("UnboundConfigurationPropertiesException")
                .hasStackTraceContaining("asg-name");
    }

    @Test
    void startupFailsWhenTwoTargetsShareAsg() {
        assertThatThrownBy(() -> new SpringApplicationBuilder(AiopsAgentApplication.class)
                .properties("server.port=0")
                .run("--aiops.console.password=test-password", "--aiops.webhook.token=test-token",
                        "--AIOPS_REDIS_ASG_NAME=asg-same", "--AIOPS_MONGODB_ASG_NAME=asg-same"))
                .hasStackTraceContaining("Duplicate ASG name in aiops.policy.targets: asg-same");
    }

    @Test
    void startupFailsWhenTargetVerifyDelayReachesActiveDecisionWindow() {
        assertThatThrownBy(() -> new SpringApplicationBuilder(AiopsAgentApplication.class)
                .properties("server.port=0")
                .run("--aiops.console.password=test-password", "--aiops.webhook.token=test-token",
                        "--aiops.policy.targets[ecs:was-api].verify-delay=15m"))
                .hasStackTraceContaining("verify-delay (PT15M) must be shorter than active-decision-window (PT15M)");
    }

    @Test
    void startupFailsWhenLlmRequestTimeoutIsNotPositive() {
        assertThatThrownBy(() -> new SpringApplicationBuilder(AiopsAgentApplication.class)
                .properties("server.port=0")
                .run("--aiops.console.password=test-password", "--aiops.webhook.token=test-token",
                        "--aiops.llm.request-timeout=0s"))
                .hasStackTraceContaining("requestTimeout");
    }

    @Test
    void startupFailsWithoutPassword() {
        // 명령행 인자는 환경변수보다 우선순위가 높아 AIOPS_CONSOLE_PASSWORD 가 설정된 셸에서도 빈 값이 적용된다.
        assertThatThrownBy(() -> new SpringApplicationBuilder(AiopsAgentApplication.class)
                .run("--aiops.console.password=", "--aiops.webhook.token=test-token", "--server.port=0",
                        "--aiops.decision.ensure-index=false", "--aiops.trigger.ensure-index=false",
                        "--management.health.mongodb.enabled=false"))
                // 비밀번호 바인딩 검증 때문에 실패했는지 (다른 기동 실패가 아닌지) 구별한다.
                .hasStackTraceContaining("aiops.console")
                .hasStackTraceContaining("password");
    }
}
