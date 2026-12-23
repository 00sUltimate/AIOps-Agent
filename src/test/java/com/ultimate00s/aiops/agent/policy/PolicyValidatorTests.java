package com.ultimate00s.aiops.agent.policy;

import static com.ultimate00s.aiops.agent.policy.PolicyValidator.*;
import static org.assertj.core.api.Assertions.assertThat;

import com.ultimate00s.aiops.agent.AgentFakes;
import com.ultimate00s.aiops.agent.AgentFakes.FakeCloud;
import com.ultimate00s.aiops.agent.AgentFakes.FakeMetrics;
import com.ultimate00s.aiops.agent.cloud.CloudGateway.AsgInstance;
import com.ultimate00s.aiops.agent.cloud.CloudGateway.AsgState;
import com.ultimate00s.aiops.agent.cloud.CloudGateway.EcsScaling;
import com.ultimate00s.aiops.agent.cloud.CloudGateway.EcsService;
import com.ultimate00s.aiops.agent.tool.SubmittedDecision;
import com.ultimate00s.aiops.config.AiopsProperties;
import com.ultimate00s.aiops.config.AiopsProperties.Asg;
import com.ultimate00s.aiops.config.AiopsProperties.Aws;
import com.ultimate00s.aiops.config.AiopsProperties.Ecs;
import com.ultimate00s.aiops.config.AiopsProperties.Policy;
import com.ultimate00s.aiops.config.AiopsProperties.Target;
import com.ultimate00s.aiops.decision.domain.Decision.Mode;
import com.ultimate00s.aiops.config.AiopsProperties.Rule;
import com.ultimate00s.aiops.trigger.application.ThresholdEvaluator;
import com.ultimate00s.aiops.trigger.domain.IncidentEvent.Kind;
import com.ultimate00s.aiops.trigger.domain.Severity;
import com.ultimate00s.aiops.trigger.domain.Unit;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PolicyValidatorTests {

    static final String TARGET = "ecs:was-api";
    static final String UNSET_TARGET = "postgres:main";
    static final String DATA_TARGET = "redis:main";

    FakeCloud cloud;
    FakeMetrics metrics;
    AiopsProperties props;

    @BeforeEach
    void setUp() {
        cloud = new FakeCloud();
        metrics = new FakeMetrics();
        metrics.values.putAll(Map.of("a", 0.3, "b", 0.4));
        cloud.asgs.put("asg-a", new AsgState("asg-a", 1, 4, 2, List.of(new AsgInstance("i-member", "InService",
                "Healthy"))));
        props = AgentFakes.unitProps(Mode.AUTO);
        var policy = props.policy();
        props = AgentFakes.withPolicy(props, new Policy(policy.aiCallsPerHourLimit(), policy.minConfidence(),
                policy.activeDecisionWindow(), policy.rejudgeSuppressWindow(), policy.rejudgeScoreMargin(),
                policy.verifyDelay(),
                Map.of(TARGET, new Target("r", false, null, null, null, Map.of(), Map.of()),
                        UNSET_TARGET, new Target("r", false, null, null, "", Map.of(), Map.of()),
                        DATA_TARGET, new Target("r", false, null, null, "asg-data", Map.of(), Map.of("a", rule("a"), "b", rule("b"))))));
    }

    static Rule rule(String promql) {
        return new Rule(promql, promql, 0.5, 1.0, Severity.WARNING, Unit.PERCENT);
    }

    PolicyValidator validator() {
        return new PolicyValidator(props, cloud, new ThresholdEvaluator(metrics));
    }

    List<String> checkData(Kind kind, int current, String action, Map<String, Object> params) {
        props = AgentFakes.withAws(props, new Aws(props.aws().ecs(), "", new Asg(List.of("asg-a", "asg-data"), 1),
                List.of("i-ok")));
        cloud.asgs.put("asg-data", new AsgState("asg-data", 0, 1, current, List.of()));
        return validator().check(DATA_TARGET, kind, decision(action, params, 0.9)).violations();
    }

    List<String> checkScaleIn(int current, int desired) {
        return checkData(Kind.SCALE_IN, current, "ASG_SET_DESIRED",
                Map.of("name", "asg-data", "desiredCapacity", desired));
    }

    static SubmittedDecision decision(String action, Map<String, Object> params, double confidence) {
        return new SubmittedDecision("UNKNOWN", action, params, "t", "r", "s", confidence, List.of(), null, List.of());
    }

    PolicyValidator.Verdict check(String action, Map<String, Object> params) {
        return validator().check(TARGET, Kind.OVERLOAD, decision(action, params, 0.9));
    }

    @Test
    void noActionPassesAtL1() {
        assertThat(validator().check(TARGET, Kind.OVERLOAD, decision("NO_ACTION", Map.of(), 0.1)))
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
        var p = validator();
        assertThat(p.check(TARGET, Kind.OVERLOAD, decision("PROPOSE_CHANGE", Map.of("description", "x"), 0.59)).violations())
                .containsExactly(LOW_CONFIDENCE);
        var ok = p.check(TARGET, Kind.OVERLOAD, decision("PROPOSE_CHANGE", Map.of("description", "x"), 0.6));
        assertThat(ok.passed()).isTrue();
        assertThat(ok.level()).isEqualTo("L3");
    }

    @Test
    void setMaxPassesInsideLimits() {
        var v = check("ECS_SET_MAX", Map.of("maxCapacity", 4));
        assertThat(v.passed()).isTrue();
        assertThat(v.level()).isEqualTo("L2");
    }

    @Test
    void setMaxRules() {
        assertThat(check("ECS_SET_MAX", Map.of("maxCapacity", 2)).violations()).containsExactly(NOT_SCALE_OUT);
        cloud.ecs = new EcsService(5, 5, 0, 1, false);
        cloud.scaling = new EcsScaling(1, 5);
        assertThat(check("ECS_SET_MAX", Map.of("maxCapacity", 7)).violations()).containsExactly(OUT_OF_RANGE);
        cloud.ecs = new EcsService(2, 2, 0, 1, false);
        cloud.scaling = new EcsScaling(1, 2);
        assertThat(check("ECS_SET_MAX", Map.of("maxCapacity", 5)).violations()).containsExactly(STEP_TOO_LARGE);
        cloud.ecs = new EcsService(2, 2, 0, 2, true);
        assertThat(check("ECS_SET_MAX", Map.of("maxCapacity", 3)).violations())
                .containsExactly(DEPLOYMENT_IN_PROGRESS);
    }

    @Test
    void setMaxNeedsDesiredAndRunningTasksExactlyAtCurrentMax() {
        cloud.scaling = new EcsScaling(1, 4);
        for (int running : new int[] {3, 5}) {
            cloud.ecs = new EcsService(4, running, 0, 1, false);
            assertThat(check("ECS_SET_MAX", Map.of("maxCapacity", 6)).violations()).containsExactly(NOT_AT_MAX);
        }
        // 줄이는 중: 원하는 수가 이미 최대치 아래다.
        cloud.ecs = new EcsService(3, 4, 0, 1, false);
        assertThat(check("ECS_SET_MAX", Map.of("maxCapacity", 6)).violations()).containsExactly(NOT_AT_MAX);
        cloud.ecs = new EcsService(4, 4, 0, 1, false);
        assertThat(check("ECS_SET_MAX", Map.of("maxCapacity", 6)).passed()).isTrue();
    }

    @Test
    void setMaxRejectsPendingTasks() {
        cloud.ecs = new EcsService(2, 2, 1, 1, false);
        assertThat(check("ECS_SET_MAX", Map.of("maxCapacity", 4)).violations()).containsExactly(TASKS_PENDING);
    }

    @Test
    void setMaxWithoutRegisteredScalingTargetIsBlocked() {
        cloud.scaling = null;
        assertThat(check("ECS_SET_MAX", Map.of("maxCapacity", 4)).violations()).containsExactly(STATE_UNAVAILABLE);
    }

    @Test
    void atMaxOnlyWhenReadableAndAtCurrentMax() {
        assertThat(validator().atMax(TARGET)).isTrue();
        cloud.scaling = new EcsScaling(1, 4);
        assertThat(validator().atMax(TARGET)).isFalse();
        cloud.readFailure = new IllegalStateException("AWS down");
        assertThat(validator().atMax(TARGET)).isFalse();
    }

    @Test
    void stopTaskNeedsMoreThanOneRunningTask() {
        for (int running : new int[] {0, 1}) {
            cloud.ecs = new EcsService(2, running, 1, 1, false);
            assertThat(check("ECS_STOP_TASK", Map.of("taskArn", "arn:task/1")).violations())
                    .containsExactly(TOO_FEW_RUNNING_TASKS);
        }
    }

    @Test
    void unreadableStateBlocks() {
        cloud.readFailure = new IllegalStateException("AWS down");
        assertThat(check("ECS_SET_MAX", Map.of("maxCapacity", 3)).violations()).containsExactly(STATE_UNAVAILABLE);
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
        var v = validator()
                .check(UNSET_TARGET, Kind.OVERLOAD, decision("EC2_REBOOT", Map.of("instanceId", "i-member"), 0.9));
        assertThat(v.violations()).containsExactly(INSTANCE_NOT_ALLOWED);
    }

    @Test
    void unconfiguredTargetsBlock() {
        props = AgentFakes.withAws(props, new Aws(new Ecs("", "", 1, 6, 4, 2), "", new Asg(List.of(), 1), List.of()));
        assertThat(check("ECS_SET_MAX", Map.of("maxCapacity", 3)).violations())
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

    @Test
    void scaleInEventAllowsOnlyOneToZeroOfOwnAsg() {
        assertThat(checkScaleIn(1, 0)).isEmpty();
        assertThat(checkScaleIn(0, 1)).containsExactly(NOT_SCALE_IN);
        assertThat(checkScaleIn(1, 1)).containsExactly(NOT_SCALE_IN);
        assertThat(checkScaleIn(0, 0)).containsExactly(NOT_SCALE_IN);
        assertThat(checkData(Kind.SCALE_IN, 1, "ASG_SET_DESIRED", Map.of("name", "asg-a", "desiredCapacity", 0)))
                .containsExactly(ASG_NOT_ALLOWED);
    }

    @Test
    void overloadEventRejectsScaleInEvenWhenScaleInRulesPass() {
        assertThat(checkData(Kind.OVERLOAD, 1, "ASG_SET_DESIRED", Map.of("name", "asg-data", "desiredCapacity", 0)))
                .containsExactly(SCALE_IN_NOT_ALLOWED);
    }

    @Test
    void scaleInEventRejectsEveryOtherAction() {
        assertThat(checkData(Kind.SCALE_IN, 1, "ECS_SET_MAX", Map.of("maxCapacity", 3)))
                .containsExactly(NOT_SCALE_IN);
        assertThat(checkData(Kind.SCALE_IN, 1, "ECS_STOP_TASK", Map.of("taskArn", "arn:task/1")))
                .containsExactly(NOT_SCALE_IN);
        assertThat(checkData(Kind.SCALE_IN, 1, "EC2_REBOOT", Map.of("instanceId", "i-ok")))
                .containsExactly(NOT_SCALE_IN);
        assertThat(checkData(Kind.SCALE_IN, 1, "PROPOSE_CHANGE", Map.of("description", "x")))
                .containsExactly(NOT_SCALE_IN);
        assertThat(checkData(Kind.SCALE_IN, 1, "NO_ACTION", Map.of())).isEmpty();
    }

    @Test
    void scaleInNeedsEveryRuleBelowThresholdNow() {
        metrics.values.put("b", 0.5); // 임계와 같으면 미만이 아니다
        assertThat(checkScaleIn(1, 0)).containsExactly(SCALE_IN_RULES_NOT_MET);
        metrics.values.remove("b");
        assertThat(checkScaleIn(1, 0)).containsExactly(SCALE_IN_RULES_NOT_MET);
        metrics.failure = () -> new IllegalStateException("prometheus down");
        assertThat(checkScaleIn(1, 0)).containsExactly(STATE_UNAVAILABLE);
    }

    @Test
    void scaleInOfTargetWithoutOwnAsgIsNotAllowed() {
        cloud.asgs.put("asg-a", new AsgState("asg-a", 0, 1, 1, List.of()));
        assertThat(validator().check(TARGET, Kind.SCALE_IN,
                decision("ASG_SET_DESIRED", Map.of("name", "asg-a", "desiredCapacity", 0), 0.9)).violations())
                .containsExactly(SCALE_IN_NOT_ALLOWED);
    }
}
