package com.ultimate00s.aiops.agent.tool;

import static org.assertj.core.api.Assertions.assertThat;

import com.ultimate00s.aiops.agent.AgentFakes;
import com.ultimate00s.aiops.agent.AgentFakes.FakeCloud;
import com.ultimate00s.aiops.agent.AgentFakes.FakeMetrics;
import com.ultimate00s.aiops.agent.cloud.CloudGateway.AsgState;
import com.ultimate00s.aiops.config.AiopsProperties;
import com.ultimate00s.aiops.config.AiopsProperties.Asg;
import com.ultimate00s.aiops.config.AiopsProperties.Aws;
import com.ultimate00s.aiops.config.AiopsProperties.Ecs;
import com.ultimate00s.aiops.decision.domain.DecisionRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;
import tools.jackson.databind.json.JsonMapper;

@Testcontainers
@SpringBootTest(properties = {"aiops.console.password=test-password", "aiops.webhook.token=test-token",
        "aiops.aws.ecs.cluster=prod", "aiops.aws.ecs.service=was", "aiops.aws.asg.names=asg-a, asg-b",
        "aiops.aws.target-group-arn=arn:tg", "aiops.aws.rebootable-instance-ids=i-ok",
        "AIOPS_ECS_MAX_COUNT=5"})
class AgentToolsTests {

    @Container
    @ServiceConnection
    static final MongoDBContainer MONGO = new MongoDBContainer("mongo:7");

    @Autowired AiopsProperties props;
    @Autowired MongoTemplate mongo;
    @Autowired DecisionRepository decisions;
    @Autowired JsonMapper json;
    @Autowired Clock clock;

    FakeMetrics metrics;
    FakeCloud cloud;
    AgentTools tools;

    @BeforeEach
    void setUp() {
        mongo.remove(new Query(), "app_logs");
        mongo.remove(new Query(), "other_logs");
        metrics = new FakeMetrics();
        cloud = new FakeCloud();
        cloud.asgs.put("asg-a", new AsgState("asg-a", 1, 4, 2, List.of()));
        tools = new AgentTools(props, metrics, cloud, mongo, decisions, json, clock);
    }

    void log(String collection, String level, String message, int minutesAgo) {
        mongo.insert(new Document("timestamp", Date.from(Instant.now().minusSeconds(60L * minutesAgo)))
                .append("level", level).append("message", message), collection);
    }

    @Test
    void bindsCommaSeparatedAllowlists() {
        assertThat(props.aws().asg().names()).containsExactly("asg-a", "asg-b");
        assertThat(props.aws().rebootableInstanceIds()).containsExactly("i-ok");
        assertThat(props.region()).isEqualTo("ap-northeast-2");
        assertThat(props.logs().collection()).isEqualTo("app_logs");
    }

    @Test
    void ecsMaxCountComesFromEnvironmentVariable() {
        assertThat(props.aws().ecs().maxCount()).isEqualTo(5);
    }

    @Test
    void queryLogsFiltersByTimeLevelAndLiteralText() {
        log("app_logs", "ERROR", "pool a.c exhausted", 1);
        log("app_logs", "ERROR", "pool abc exhausted", 1);
        log("app_logs", "INFO", "pool a.c ok", 1);
        log("app_logs", "ERROR", "pool a.c old", 30);
        log("other_logs", "ERROR", "pool a.c elsewhere", 1);

        String out = tools.execute("query_logs", "{\"minutes\":10,\"level\":\"ERROR\",\"contains\":\"a.c\"}");

        assertThat(out).contains("pool a.c exhausted")
                .doesNotContain("abc").doesNotContain("ok").doesNotContain("old").doesNotContain("elsewhere")
                .doesNotContain("_id");
    }

    @Test
    void queryLogsOmitsStackTraceSoEveryMessageFits() {
        for (int i = 0; i < 5; i++) {
            mongo.insert(new Document("timestamp", Date.from(Instant.now())).append("level", "ERROR")
                    .append("message", "request failed #" + i).append("stack_trace", "at Frame.run ".repeat(1000)
                            .substring(0, 8000)), "app_logs");
        }
        String out = tools.execute("query_logs", "{\"minutes\":5}");
        assertThat(out).contains("request failed #0", "request failed #1", "request failed #2",
                "request failed #3", "request failed #4").doesNotContain("stack_trace").doesNotContain("Frame.run");
    }

    @Test
    void queryLogsFindsExceptionSummaryMergedIntoMessage() {
        mongo.insert(new Document("timestamp", Date.from(Instant.now())).append("level", "ERROR")
                .append("message", "request failed | java.net.SocketTimeoutException: Read timed out")
                .append("stack_trace", "at Frame.run"), "app_logs");
        log("app_logs", "ERROR", "unrelated", 1);

        String out = tools.execute("query_logs", "{\"minutes\":5,\"contains\":\"SocketTimeoutException\"}");

        assertThat(out).contains("request failed | java.net.SocketTimeoutException")
                .doesNotContain("unrelated").doesNotContain("Frame.run");
    }

    @Test
    void queryLogsRegexMetacharactersAreLiteral() {
        log("app_logs", "ERROR", "anything", 1);
        assertThat(tools.execute("query_logs", "{\"minutes\":10,\"contains\":\".*\"}")).isEqualTo("[]");
    }

    @Test
    void rejectsOutOfRangeInputs() {
        assertThat(tools.execute("query_logs", "{\"minutes\":0}")).contains("error");
        assertThat(tools.execute("query_logs", "{\"minutes\":121}")).contains("error");
        assertThat(tools.execute("query_logs", "{}")).contains("error");
        assertThat(tools.execute("query_logs", "{\"minutes\":5,\"limit\":51}")).contains("error");
        assertThat(tools.execute("query_metrics", "{\"promql\":\"" + "x".repeat(1001) + "\"}")).contains("error");
        assertThat(tools.execute("query_metrics", "{\"promql\":\"up\",\"minutes\":\"5\"}")).contains("error");
        assertThat(tools.execute("list_recent_decisions", "{\"limit\":11}")).contains("error");
        assertThat(tools.execute("drop_everything", "{}")).contains("알 수 없는 도구");
        assertThat(tools.execute("query_logs", "not json")).contains("error");
    }

    @Test
    void queryMetricsInstantAndRange() {
        metrics.values.put("up", 1.0);
        assertThat(tools.execute("query_metrics", "{\"promql\":\"up\"}")).contains("\"job\":\"was\"");
        tools.execute("query_metrics", "{\"promql\":\"up\",\"minutes\":15}");
        assertThat(metrics.ranges).containsExactly("up PT15M PT1M");
    }

    @Test
    void describeAsgOnlyInsideAllowlist() {
        assertThat(tools.execute("describe_asg", "{\"name\":\"asg-a\"}")).contains("\"desiredCapacity\":2");
        assertThat(tools.execute("describe_asg", "{\"name\":\"asg-evil\"}")).contains("허용 목록");
    }

    @Test
    void describesConfiguredTargets() {
        assertThat(tools.execute("describe_ecs_service", "")).contains("\"desiredCount\":2");
        assertThat(tools.execute("describe_ecs_scaling", "{}")).isEqualTo("{\"minCapacity\":1,\"maxCapacity\":2}");
        assertThat(tools.execute("describe_target_health", "{}")).contains("healthy");
        assertThat(tools.execute("list_recent_decisions", "{}")).isEqualTo("[]");
    }

    @Test
    void unconfiguredTargetsReturnNotConfigured() {
        var bare = AgentFakes.withAws(props, new Aws(new Ecs("", "", 1, 6, 4, 2), "", new Asg(List.of(), 1), List.of()));
        AgentTools t = new AgentTools(bare, metrics, cloud, mongo, decisions, json, clock);
        String notConfigured = "{\"error\":\"설정되지 않음\"}";
        assertThat(t.execute("describe_ecs_service", "{}")).isEqualTo(notConfigured);
        assertThat(t.execute("describe_ecs_scaling", "{}")).isEqualTo(notConfigured);
        assertThat(t.execute("describe_asg", "{\"name\":\"asg-a\"}")).isEqualTo(notConfigured);
        assertThat(t.execute("describe_target_health", "{}")).isEqualTo(notConfigured);
    }

    @Test
    void secretCrossingCutPointIsMaskedBeforeCut() {
        // 비밀 값이 4,000자 경계를 넘어 잘리는 경우 — 자른 뒤 가리면 닫는 따옴표가 없어 남았다.
        mongo.insert(new Document("timestamp", Date.from(Instant.now())).append("message", "m".repeat(3900))
                .append("password", "S3CRET".repeat(100)), "app_logs");
        assertThat(tools.execute("query_logs", "{\"minutes\":5}")).doesNotContain("S3CRET").contains("***");
    }

    @Test
    void toolFailureBecomesErrorResultAndLongResultIsCut() {
        cloud.readFailure = new IllegalStateException("AWS down");
        assertThat(tools.execute("describe_ecs_service", "{}")).contains("error").contains("AWS down");
        for (int i = 0; i < 50; i++) {
            log("app_logs", "ERROR", "x".repeat(200), 1);
        }
        assertThat(tools.execute("query_logs", "{\"minutes\":10,\"limit\":50}")).hasSize(4000);
    }
}
