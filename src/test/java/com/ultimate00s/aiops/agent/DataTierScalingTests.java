package com.ultimate00s.aiops.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ultimate00s.aiops.agent.AgentFakes.FakeCloud;
import com.ultimate00s.aiops.agent.AgentFakes.FakeLlm;
import com.ultimate00s.aiops.agent.AgentFakes.FakeMetrics;
import com.ultimate00s.aiops.agent.cloud.CloudGateway.AsgState;
import com.ultimate00s.aiops.agent.policy.PolicyValidator;
import com.ultimate00s.aiops.config.AiopsProperties;
import com.ultimate00s.aiops.decision.domain.Decision;
import com.ultimate00s.aiops.decision.domain.Decision.ExecutionStatus;
import com.ultimate00s.aiops.decision.domain.Outcome;
import com.ultimate00s.aiops.trigger.domain.IncidentEvent;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;

// 웹훅 → 임계값 → 판단 → 정책 → 기록을 실제 배선으로 잇는다. LLM · AWS · Prometheus 만 가짜다.
@Testcontainers
@SpringBootTest(properties = {"aiops.console.password=test-password", "aiops.webhook.token=test-token",
        "aiops.mode=DRY_RUN", "aiops.llm.base-url=http://127.0.0.1:9/v1", "aiops.llm.api-key=k", "aiops.llm.model=m",
        "AIOPS_ASG_NAMES=asg-pg,asg-redis,asg-mongo", "AIOPS_POSTGRES_ASG_NAME=asg-pg",
        "AIOPS_REDIS_ASG_NAME=asg-redis", "AIOPS_MONGODB_ASG_NAME=asg-mongo"})
class DataTierScalingTests {

    @TestConfiguration
    static class Fakes {
        @Bean
        @Primary
        FakeLlm fakeLlm() {
            return new FakeLlm();
        }

        @Bean
        @Primary
        FakeCloud fakeCloud() {
            return new FakeCloud();
        }

        @Bean
        @Primary
        FakeMetrics fakeMetrics() {
            return new FakeMetrics();
        }

        @Bean
        @Primary
        Executor directExecutor() {
            return Runnable::run;
        }
    }

    @Container
    @ServiceConnection
    static final MongoDBContainer MONGO = new MongoDBContainer("mongo:7");

    @Autowired WebApplicationContext context;
    @Autowired MongoTemplate mongo;
    @Autowired AiopsProperties props;
    @Autowired FakeLlm llm;
    @Autowired FakeCloud cloud;
    @Autowired FakeMetrics metrics;

    @BeforeEach
    void setUp() {
        mongo.remove(new Query(), IncidentEvent.class);
        mongo.remove(new Query(), Decision.class);
        mongo.remove(new Query(), "aiops_counters");
        llm.script.clear();
        llm.requests.clear();
        cloud.executions.clear();
        metrics.values.clear();
        for (String name : props.aws().asg().names()) {
            cloud.asgs.put(name, new AsgState(name, 0, 1, 0, List.of()));
        }
    }

    void fire(String target, String rule, double value) throws Exception {
        metrics.values.put(props.policy().targets().get(target).rules().get(rule).promql(), value);
        MockMvcBuilders.webAppContextSetup(context).build().perform(post("/internal/v1/alerts")
                .header("Authorization", "Bearer test-token").contentType(MediaType.APPLICATION_JSON)
                .content("{\"alerts\":[{\"status\":\"firing\",\"labels\":{\"target\":\"" + target + "\"}}]}"))
                .andExpect(status().isAccepted());
    }

    void propose(String asg, int desired) {
        llm.submit("""
                {"diagnosis":"DB_BOTTLENECK","action":"ASG_SET_DESIRED",
                 "params":{"name":"%s","desiredCapacity":%d},"decisionTitle":"2번째 노드 추가",
                 "reasonSummary":"포화","summary":"2번째 노드를 추가한다","confidence":0.9}
                """.formatted(asg, desired));
    }

    Decision onlyDecision() {
        List<Decision> all = mongo.findAll(Decision.class);
        assertThat(all).hasSize(1);
        return all.get(0);
    }

    @ParameterizedTest
    @CsvSource({"postgres:main, conn_high, 0.85, asg-pg", "postgres:main, cpu_high, 0.80, asg-pg",
            "redis:main, mem_high, 0.85, asg-redis", "mongodb:main, cpu_high, 0.80, asg-mongo"})
    void alertRecordsSecondNodeProposalInDryRun(String target, String rule, double value, String asg)
            throws Exception {
        propose(asg, 1);
        fire(target, rule, value);

        assertThat(mongo.findAll(IncidentEvent.class)).singleElement().extracting(IncidentEvent::target)
                .isEqualTo(target);
        Decision d = onlyDecision();
        assertThat(d.target()).isEqualTo(target);
        assertThat(d.outcome()).isEqualTo(Outcome.DRY_RUN);
        assertThat(d.action().type()).isEqualTo("ASG_SET_DESIRED");
        assertThat(d.action().params()).isEqualTo(Map.of("name", asg, "desiredCapacity", 1));
        assertThat(d.execution().status()).isEqualTo(ExecutionStatus.SKIPPED);
        assertThat(cloud.executions).isEmpty();
        assertThat(llm.sentText()).contains("허용 ASG: " + asg + " (");
    }

    @ParameterizedTest
    @CsvSource({"postgres:main, conn_high, asg-evil", "redis:main, mem_high, asg-evil",
            "mongodb:main, cpu_high, asg-evil", "redis:main, mem_high, asg-pg"}) // 마지막은 다른 계층의 ASG
    void otherAsgIsRejected(String target, String rule, String asg) throws Exception {
        propose(asg, 1);
        fire(target, rule, 0.95);

        Decision d = onlyDecision();
        assertThat(d.outcome()).isEqualTo(Outcome.POLICY_BLOCKED);
        assertThat(d.policy().violations()).containsExactly(PolicyValidator.ASG_NOT_ALLOWED);
        assertThat(cloud.executions).isEmpty();
    }

    @Test
    void candidateBelowPolicyThresholdMakesNoEvent() throws Exception {
        fire("redis:main", "mem_high", 0.75); // 후보 알림 (70%) 은 넘고 정책 (80%) 은 못 넘은 값
        assertThat(mongo.findAll(IncidentEvent.class)).isEmpty();
        assertThat(llm.requests).isEmpty();
    }
}
