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
    void startupFailsWithoutPassword() {
        // 환경변수에 값이 있어도 빈 값으로 덮어 검증한다.
        assertThatThrownBy(() -> new SpringApplicationBuilder(AiopsAgentApplication.class)
                .properties("aiops.console.password=", "server.port=0")
                // 기본 속성은 application.yaml 보다 약해서, 토큰은 명령행 인자로 넣어야 비밀번호만 비는 상황이 된다.
                .run("--aiops.webhook.token=test-token"))
                .hasStackTraceContaining("password");
    }
}
