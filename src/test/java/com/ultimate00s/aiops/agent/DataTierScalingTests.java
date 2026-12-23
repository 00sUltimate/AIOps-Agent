package com.ultimate00s.aiops.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ultimate00s.aiops.agent.AgentFakes.FakeCloud;
import com.ultimate00s.aiops.agent.AgentFakes.FakeLlm;
import com.ultimate00s.aiops.agent.AgentFakes.FakeMetrics;
import com.ultimate00s.aiops.agent.cloud.CloudGateway.AsgInstance;
import com.ultimate00s.aiops.agent.cloud.CloudGateway.AsgState;
import com.ultimate00s.aiops.agent.policy.PolicyValidator;
import com.ultimate00s.aiops.config.AiopsProperties;
import com.ultimate00s.aiops.decision.domain.Decision;
import com.ultimate00s.aiops.decision.domain.Decision.ExecutionStatus;
import com.ultimate00s.aiops.decision.domain.Outcome;
import com.ultimate00s.aiops.trigger.domain.IncidentEvent;
import com.ultimate00s.aiops.trigger.domain.IncidentEvent.Kind;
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
        "AIOPS_ASG_NAMES=asg-pg,asg-redis,asg-mongo,asg-free", "AIOPS_POSTGRES_ASG_NAME=asg-pg",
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
        send(target, "");
    }

    /** 2번째 노드가 떠 있고 축소 규칙이 모두 임계 미만인 상태로 축소 후보 알림을 보낸다. */
    void fireScaleIn(String target, String asg) throws Exception {
        cloud.asgs.put(asg, new AsgState(asg, 0, 1, 1, List.of()));
        props.policy().targets().get(target).scaleInRules().values()
                .forEach(r -> metrics.values.put(r.promql(), r.threshold() / 2));
        send(target, ",\"scale_in\":\"true\"");
    }

    void send(String target, String labels) throws Exception {
        MockMvcBuilders.webAppContextSetup(context).build().perform(post("/internal/v1/alerts")
                .header("Authorization", "Bearer test-token").contentType(MediaType.APPLICATION_JSON)
                .content("{\"alerts\":[{\"status\":\"firing\",\"labels\":{\"target\":\"" + target + "\"" + labels + "}}]}"))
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
            "redis:main, cpu_high, 0.80, asg-redis", "mongodb:main, cpu_high, 0.80, asg-mongo"})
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
        assertThat(props.aws().asg().names()).filteredOn(n -> !n.equals(asg)).hasSize(3)
                .allSatisfy(n -> assertThat(llm.sentText()).doesNotContain(n));
    }

    @ParameterizedTest
    @CsvSource({"postgres:main, conn_high, asg-evil", "redis:main, cpu_high, asg-evil",
            "mongodb:main, cpu_high, asg-evil",
            // 아래는 모두 허용 목록에 있지만 다른 대상이 가진 ASG 다.
            "postgres:main, conn_high, asg-redis", "postgres:main, conn_high, asg-mongo",
            "redis:main, cpu_high, asg-pg", "redis:main, cpu_high, asg-mongo",
            "mongodb:main, cpu_high, asg-pg", "mongodb:main, cpu_high, asg-redis",
            "ecs:was-api, error_5xx, asg-pg", "ecs:was-api, error_5xx, asg-redis",
            "ecs:was-api, error_5xx, asg-mongo"})
    void otherAsgIsRejected(String target, String rule, String asg) throws Exception {
        propose(asg, 1);
        fire(target, rule, 0.95);

        Decision d = onlyDecision();
        assertThat(d.outcome()).isEqualTo(Outcome.POLICY_BLOCKED);
        assertThat(d.policy().violations()).containsExactly(PolicyValidator.ASG_NOT_ALLOWED);
        assertThat(cloud.executions).isEmpty();
    }

    @Test
    void scaleInUnderOverloadIsRejected() throws Exception {
        cloud.asgs.put("asg-pg", new AsgState("asg-pg", 0, 1, 1, List.of()));
        propose("asg-pg", 0);
        fire("postgres:main", "conn_high", 0.95);

        Decision d = onlyDecision();
        assertThat(d.outcome()).isEqualTo(Outcome.POLICY_BLOCKED);
        assertThat(d.policy().violations()).containsExactly(PolicyValidator.SCALE_IN_NOT_ALLOWED);
        assertThat(cloud.executions).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"postgres:main, asg-pg, 3", "redis:main, asg-redis, 2", "mongodb:main, asg-mongo, 2"})
    void scaleInAlertRecordsOneToZeroProposalInDryRun(String target, String asg, int ruleCount) throws Exception {
        propose(asg, 0);
        fireScaleIn(target, asg);

        assertThat(mongo.findAll(IncidentEvent.class)).singleElement().satisfies(e -> {
            assertThat(e.kind()).isEqualTo(Kind.SCALE_IN);
            assertThat(e.title()).endsWith("저사용 (축소 후보)");
            assertThat(e.rules()).hasSize(ruleCount);
        });
        Decision d = onlyDecision();
        assertThat(d.outcome()).isEqualTo(Outcome.DRY_RUN);
        assertThat(d.action().params()).isEqualTo(Map.of("name", asg, "desiredCapacity", 0));
        assertThat(d.execution().status()).isEqualTo(ExecutionStatus.SKIPPED);
        assertThat(cloud.executions).isEmpty();
        assertThat(llm.sentText()).contains("축소 후보가 감지됐다").contains("허용 ASG: " + asg + " (");
    }

    @Test
    void scaleOutUnderScaleInEventIsRejected() throws Exception {
        propose("asg-pg", 1);
        cloud.asgs.put("asg-pg", new AsgState("asg-pg", 0, 1, 0, List.of()));
        props.policy().targets().get("postgres:main").scaleInRules().values()
                .forEach(r -> metrics.values.put(r.promql(), r.threshold() / 2));
        send("postgres:main", ",\"scale_in\":\"true\"");

        Decision d = onlyDecision();
        assertThat(d.outcome()).isEqualTo(Outcome.POLICY_BLOCKED);
        assertThat(d.policy().violations()).containsExactly(PolicyValidator.NOT_SCALE_IN);
        assertThat(cloud.executions).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"ecs:was-api, error_5xx, asg-pg, POLICY_BLOCKED", "ecs:was-api, error_5xx, asg-free, DRY_RUN",
            "redis:main, cpu_high, asg-pg, POLICY_BLOCKED", "redis:main, cpu_high, asg-redis, DRY_RUN"})
    void asgMemberRebootOnlyByOwner(String target, String rule, String asg, Outcome outcome) throws Exception {
        cloud.asgs.put(asg, new AsgState(asg, 0, 1, 1, List.of(new AsgInstance("i-node", "InService", "Healthy"))));
        llm.submit("""
                {"diagnosis":"DB_BOTTLENECK","action":"EC2_REBOOT","params":{"instanceId":"i-node"},
                 "decisionTitle":"t","reasonSummary":"r","summary":"s","confidence":0.9}
                """);
        fire(target, rule, 0.95);

        Decision d = onlyDecision();
        assertThat(d.outcome()).isEqualTo(outcome);
        assertThat(d.policy().violations()).isEqualTo(outcome == Outcome.DRY_RUN ? List.of()
                : List.of(PolicyValidator.INSTANCE_NOT_ALLOWED));
        assertThat(cloud.executions).isEmpty();
    }

    // 이름이 없거나 문자열이 아닌 제안은 ASG 주인 검사에 닿기 전에 인자 검증에서 끝난다.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "ecs:was-api|error_5xx|{\"desiredCapacity\":1}", "ecs:was-api|error_5xx|{\"name\":null,\"desiredCapacity\":1}",
            "ecs:was-api|error_5xx|{\"name\":7,\"desiredCapacity\":1}",
            "redis:main|cpu_high|{\"desiredCapacity\":1}", "redis:main|cpu_high|{\"name\":null,\"desiredCapacity\":1}",
            "redis:main|cpu_high|{\"name\":7,\"desiredCapacity\":1}"})
    void asgProposalWithoutStringNameIsInvalidOutput(String target, String rule, String params) throws Exception {
        llm.submit("""
                {"diagnosis":"DB_BOTTLENECK","action":"ASG_SET_DESIRED","params":%s,"decisionTitle":"t",
                 "reasonSummary":"r","summary":"s","confidence":0.9}
                """.formatted(params));
        fire(target, rule, 0.95);

        Decision d = onlyDecision();
        assertThat(d.aiError()).isEqualTo("INVALID_OUTPUT");
        assertThat(d.outcome()).isEqualTo(Outcome.NO_ACTION);
        assertThat(d.action()).isNull();
        assertThat(d.timeline()).anySatisfy(t -> assertThat(t.detail()).contains("name 는 비어 있지 않은 문자열"));
        assertThat(cloud.executions).isEmpty();
    }

    @Test
    void wasPromptListsOnlyAsgsNoTargetOwns() throws Exception {
        propose("asg-free", 1);
        fire("ecs:was-api", "error_5xx", 0.5);

        assertThat(onlyDecision().outcome()).isEqualTo(Outcome.DRY_RUN);
        assertThat(llm.sentText()).contains("허용 ASG: asg-free\n")
                .doesNotContain("asg-pg", "asg-redis", "asg-mongo");
    }

    @ParameterizedTest
    @CsvSource({"postgres:main, postgres", "redis:main, redis", "mongodb:main, mongodb"})
    void hostCpuRuleReadsOwnRole(String target, String role) {
        assertThat(props.policy().targets().get(target).rules().get("cpu_high").promql())
                .contains("role=\"" + role + "\"");
    }

    // 한 노드의 수집이 끊기면 합이 작아 보이므로, 두 노드가 모두 보일 때만 값이 있어야 한다.
    @ParameterizedTest
    @CsvSource({"postgres:main, cpu_sum", "postgres:main, conn_sum", "redis:main, cpu_sum", "mongodb:main, cpu_sum"})
    void scaleInSumRuleHasValueOnlyWithTwoNodes(String target, String rule) {
        assertThat(props.policy().targets().get(target).scaleInRules().get(rule).promql())
                .contains(" and count(").endsWith(" >= 2");
    }

    @Test
    void valueBelowPolicyThresholdMakesNoEvent() throws Exception {
        fire("redis:main", "cpu_high", 0.70);
        assertThat(mongo.findAll(IncidentEvent.class)).isEmpty();
        assertThat(llm.requests).isEmpty();
    }
}
