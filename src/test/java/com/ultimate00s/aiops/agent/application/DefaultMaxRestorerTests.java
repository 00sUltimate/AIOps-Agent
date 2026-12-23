package com.ultimate00s.aiops.agent.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.ultimate00s.aiops.agent.AgentFakes;
import com.ultimate00s.aiops.agent.AgentFakes.FakeCloud;
import com.ultimate00s.aiops.agent.AgentFakes.FakeMetrics;
import com.ultimate00s.aiops.agent.cloud.CloudGateway.EcsScaling;
import com.ultimate00s.aiops.agent.cloud.CloudGateway.EcsService;
import com.ultimate00s.aiops.agent.llm.LlmClient;
import com.ultimate00s.aiops.config.AiopsProperties;
import com.ultimate00s.aiops.decision.domain.Decision;
import com.ultimate00s.aiops.decision.domain.Decision.Action;
import com.ultimate00s.aiops.decision.domain.Decision.DecidedBy;
import com.ultimate00s.aiops.decision.domain.Decision.Execution;
import com.ultimate00s.aiops.decision.domain.Decision.ExecutionStatus;
import com.ultimate00s.aiops.decision.domain.Decision.Mode;
import com.ultimate00s.aiops.decision.domain.DecisionRepository;
import com.ultimate00s.aiops.decision.domain.Outcome;
import com.ultimate00s.aiops.agent.policy.PolicyValidator;
import com.ultimate00s.aiops.trigger.application.ThresholdEvaluator;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;

@Testcontainers
@SpringBootTest(properties = {"aiops.console.password=test-password", "aiops.webhook.token=test-token",
        "aiops.mode=AUTO", "aiops.aws.ecs.cluster=prod", "aiops.aws.ecs.service=was"})
class DefaultMaxRestorerTests {

    @Container
    @ServiceConnection
    static final MongoDBContainer MONGO = new MongoDBContainer("mongo:7");

    @Autowired AiopsProperties props;
    @Autowired MongoTemplate mongo;
    @Autowired DecisionRepository decisions;
    @Autowired Clock clock;
    @MockitoBean LlmClient llm;

    FakeCloud cloud;

    @BeforeEach
    void setUp() {
        mongo.remove(new Query(), Decision.class);
        cloud = new FakeCloud();
        cloud.ecs = new EcsService(1, 1, 0, 1, false);
        cloud.scaling = new EcsScaling(1, 6);
        raisedTo(6);
    }

    void raisedTo(int max) {
        Instant at = Instant.now().minus(1, ChronoUnit.HOURS);
        decisions.insert(new Decision("DEC-RAISE", null, at, "t", "ecs:was-api", "ECS / WAS", "r", "d", "r", "s",
                Outcome.EXECUTED, Mode.AUTO, DecidedBy.AI, 1L, null, null,
                new Action("ECS_SET_MAX", Map.of("maxCapacity", max), "L2", 0.9), null,
                new Execution("ECS / WAS", "RegisterScalableTarget", ExecutionStatus.SUCCESS, null), null, null, null,
                null));
    }

    void restore(Mode mode) {
        AiopsProperties p = AgentFakes.withMode(props, mode);
        new DefaultMaxRestorer(p, new PolicyValidator(p, cloud, new ThresholdEvaluator(new FakeMetrics())), cloud,
                decisions, clock).restore();
    }

    void assertUntouched() {
        assertThat(cloud.executions).isEmpty();
        assertThat(mongo.findAll(Decision.class)).extracting(Decision::id).containsExactly("DEC-RAISE");
    }

    @Test
    void restoresDefaultAfterLoadEndsWithoutLlm() {
        restore(Mode.AUTO);

        assertThat(cloud.executions).containsExactly("RegisterScalableTarget prod/was 4");
        verifyNoInteractions(llm);
        List<Decision> all = mongo.findAll(Decision.class);
        assertThat(all).hasSize(2);
        assertThat(all.getLast().outcome()).isEqualTo(Outcome.EXECUTED);
        assertThat(all.getLast().action().params()).containsEntry("maxCapacity", 4);
    }

    @Test
    void doesNothingAtDefaultMax() {
        cloud.scaling = new EcsScaling(1, 4);
        restore(Mode.AUTO);
        assertUntouched();
    }

    @Test
    void keepsManuallyChangedMax() {
        cloud.scaling = new EcsScaling(1, 5);
        restore(Mode.AUTO);
        assertUntouched();
    }

    @Test
    void keepsMaxWhileDesiredIsNotBelowDefault() {
        cloud.ecs = new EcsService(4, 1, 0, 1, false);
        restore(Mode.AUTO);
        assertUntouched();
    }

    @Test
    void doesNothingUnlessAuto() {
        restore(Mode.DRY_RUN);
        assertUntouched();
    }
}
