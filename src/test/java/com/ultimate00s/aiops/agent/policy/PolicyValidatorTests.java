package com.ultimate00s.aiops.agent.policy;

import static com.ultimate00s.aiops.agent.policy.PolicyValidator.*;
import static org.assertj.core.api.Assertions.assertThat;

import com.ultimate00s.aiops.agent.AgentFakes;
import com.ultimate00s.aiops.agent.AgentFakes.FakeCloud;
import com.ultimate00s.aiops.agent.cloud.CloudGateway.AsgInstance;
import com.ultimate00s.aiops.agent.cloud.CloudGateway.AsgState;
import com.ultimate00s.aiops.agent.cloud.CloudGateway.EcsService;
import com.ultimate00s.aiops.agent.tool.SubmittedDecision;
import com.ultimate00s.aiops.config.AiopsProperties;
import com.ultimate00s.aiops.config.AiopsProperties.Asg;
import com.ultimate00s.aiops.config.AiopsProperties.Aws;
import com.ultimate00s.aiops.config.AiopsProperties.Ecs;
import com.ultimate00s.aiops.config.AiopsProperties.Policy;
import com.ultimate00s.aiops.config.AiopsProperties.Target;
import com.ultimate00s.aiops.decision.domain.Decision.Mode;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PolicyValidatorTests {

    static final String TARGET = "ecs:was-api";
    static final String UNSET_TARGET = "postgres:main";

    FakeCloud cloud;
    AiopsProperties props;

    @BeforeEach
    void setUp() {
        cloud = new FakeCloud();
        cloud.asgs.put("asg-a", new AsgState("asg-a", 1, 4, 2, List.of(new AsgInstance("i-member", "InService",
                "Healthy"))));
        props = AgentFakes.unitProps(Mode.AUTO);
        var policy = props.policy();
        props = AgentFakes.withPolicy(props, new Policy(policy.aiCallsPerHourLimit(), policy.minConfidence(),
                policy.activeDecisionWindow(), policy.rejudgeSuppressWindow(), policy.rejudgeScoreMargin(),
                policy.verifyDelay(),
                Map.of(TARGET, new Target("r", false, null, null, Map.of()),
                        UNSET_TARGET, new Target("r", false, null, "", Map.of()))));
    }

    static SubmittedDecision decision(String action, Map<String, Object> params, double confidence) {
        return new SubmittedDecision("UNKNOWN", action, params, "t", "r", "s", confidence, List.of(), null, List.of());
    }

    PolicyValidator.Verdict check(String action, Map<String, Object> params) {
        return new PolicyValidator(props, cloud).check(TARGET, decision(action, params, 0.9));
    }

    @Test
    void noActionPassesAtL1() {
        assertThat(new PolicyValidator(props, cloud).check(TARGET, decision("NO_ACTION", Map.of(), 0.1)))
                .satisfies(v -> {
                    assertThat(v.passed()).isTrue();
                    assertThat(v.level()).isEqualTo("L1");
                });
    }

    @Test
    void unknownActionIsL4Blocked() {
        var v = check("DROP_DATABASE", Map.of());
        assertThat(v.level()).isEqualTo("L4");
        assertThat(v.violations()).containsExactly(UNKNOWN_ACTION);
    }

    @Test
    void lowConfidenceBlocksAndEnoughPasses() {
        var p = new PolicyValidator(props, cloud);
        assertThat(p.check(TARGET, decision("PROPOSE_CHANGE", Map.of("description", "x"), 0.59)).violations())
                .containsExactly(LOW_CONFIDENCE);
        var ok = p.check(TARGET, decision("PROPOSE_CHANGE", Map.of("description", "x"), 0.6));
        assertThat(ok.passed()).isTrue();
        assertThat(ok.level()).isEqualTo("L3");
    }

    @Test
    void scaleOutPassesInsideLimits() {
        var v = check("ECS_SCALE_OUT", Map.of("desiredCount", 4));
        assertThat(v.passed()).isTrue();
        assertThat(v.level()).isEqualTo("L2");
    }

    @Test
    void scaleOutRules() {
        assertThat(check("ECS_SCALE_OUT", Map.of("desiredCount", 2)).violations()).containsExactly(NOT_SCALE_OUT);
        cloud.ecs = new EcsService(5, 5, 0, 1, false);
        assertThat(check("ECS_SCALE_OUT", Map.of("desiredCount", 7)).violations()).containsExactly(OUT_OF_RANGE);
        cloud.ecs = new EcsService(2, 2, 0, 1, false);
        assertThat(check("ECS_SCALE_OUT", Map.of("desiredCount", 5)).violations()).containsExactly(STEP_TOO_LARGE);
        cloud.ecs = new EcsService(2, 2, 0, 2, true);
        assertThat(check("ECS_SCALE_OUT", Map.of("desiredCount", 3)).violations())
                .containsExactly(DEPLOYMENT_IN_PROGRESS);
    }

    @Test
    void unreadableStateBlocks() {
        cloud.readFailure = new IllegalStateException("AWS down");
        assertThat(check("ECS_SCALE_OUT", Map.of("desiredCount", 3)).violations()).containsExactly(STATE_UNAVAILABLE);
    }

    // 고정 목록의 인스턴스도 어느 ASG 의 구성원인지 모르면 통과시키지 않는다.
    @Test
    void unreadableAsgBlocksReboot() {
        cloud.readFailure = new IllegalStateException("AWS down");
        assertThat(check("EC2_REBOOT", Map.of("instanceId", "i-ok")).violations()).containsExactly(STATE_UNAVAILABLE);
        assertThat(check("EC2_REBOOT", Map.of("instanceId", "i-member")).violations())
                .containsExactly(STATE_UNAVAILABLE);
    }

    @Test
    void unsetAsgTargetCannotRebootUnownedMember() {
        var v = new PolicyValidator(props, cloud)
                .check(UNSET_TARGET, decision("EC2_REBOOT", Map.of("instanceId", "i-member"), 0.9));
        assertThat(v.violations()).containsExactly(INSTANCE_NOT_ALLOWED);
    }

    @Test
    void unconfiguredTargetsBlock() {
        props = AgentFakes.withAws(props, new Aws(new Ecs("", "", 1, 6, 2), "", new Asg(List.of(), 1), List.of()));
        assertThat(check("ECS_SCALE_OUT", Map.of("desiredCount", 3)).violations())
                .containsExactly(TARGET_NOT_CONFIGURED);
        assertThat(check("ECS_STOP_TASK", Map.of("taskArn", "arn:task/1")).violations())
                .containsExactly(TARGET_NOT_CONFIGURED);
        assertThat(check("ASG_SET_DESIRED", Map.of("name", "asg-a", "desiredCapacity", 3)).violations())
                .containsExactly(TARGET_NOT_CONFIGURED);
        assertThat(check("EC2_REBOOT", Map.of("instanceId", "i-ok")).violations())
                .containsExactly(TARGET_NOT_CONFIGURED);
    }

    @Test
    void stopTaskOnlyServiceTasks() {
        assertThat(check("ECS_STOP_TASK", Map.of("taskArn", "arn:task/1")).passed()).isTrue();
        assertThat(check("ECS_STOP_TASK", Map.of("taskArn", "arn:task/other")).violations())
                .containsExactly(TASK_NOT_IN_SERVICE);
    }

    @Test
    void asgRules() {
        assertThat(check("ASG_SET_DESIRED", Map.of("name", "asg-a", "desiredCapacity", 3)).passed()).isTrue();
        assertThat(check("ASG_SET_DESIRED", Map.of("name", "asg-a", "desiredCapacity", 1)).violations())
                .containsExactly(SCALE_IN_NOT_ALLOWED);
        assertThat(check("ASG_SET_DESIRED", Map.of("name", "asg-a", "desiredCapacity", 2)).violations()).isEmpty();
        assertThat(check("ASG_SET_DESIRED", Map.of("name", "asg-x", "desiredCapacity", 3)).violations())
                .containsExactly(ASG_NOT_ALLOWED);
        cloud.asgs.put("asg-a", new AsgState("asg-a", 1, 4, 4, List.of()));
        assertThat(check("ASG_SET_DESIRED", Map.of("name", "asg-a", "desiredCapacity", 5)).violations())
                .containsExactly(OUT_OF_RANGE);
        cloud.asgs.put("asg-a", new AsgState("asg-a", 1, 4, 1, List.of()));
        assertThat(check("ASG_SET_DESIRED", Map.of("name", "asg-a", "desiredCapacity", 3)).violations())
                .containsExactly(STEP_TOO_LARGE);
    }

    @Test
    void rebootOnlyAllowedOrMemberInstances() {
        assertThat(check("EC2_REBOOT", Map.of("instanceId", "i-ok")).passed()).isTrue();
        assertThat(check("EC2_REBOOT", Map.of("instanceId", "i-member")).passed()).isTrue();
        assertThat(check("EC2_REBOOT", Map.of("instanceId", "i-stranger")).violations())
                .containsExactly(INSTANCE_NOT_ALLOWED);
    }
}
