package com.ultimate00s.aiops.agent.policy;

import com.ultimate00s.aiops.agent.cloud.CloudGateway;
import com.ultimate00s.aiops.agent.cloud.CloudGateway.AsgState;
import com.ultimate00s.aiops.agent.cloud.CloudGateway.EcsService;
import com.ultimate00s.aiops.agent.tool.SubmittedDecision;
import com.ultimate00s.aiops.config.AiopsProperties;
import com.ultimate00s.aiops.config.AiopsProperties.Aws;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 결정적 정책 검사. AI 출력보다 우선하며, 모델이 무엇을 내든 allowlist · 범위 · 등급을 넘지 못하게 한다.
 * 현재 상태가 필요한 검사는 {@link CloudGateway} 로 읽고, 읽지 못하면 차단한다 (fail-closed).
 */
@Component
public class PolicyValidator {

    public static final String UNKNOWN_ACTION = "UNKNOWN_ACTION";
    public static final String LOW_CONFIDENCE = "LOW_CONFIDENCE";
    public static final String TARGET_NOT_CONFIGURED = "TARGET_NOT_CONFIGURED";
    public static final String DEPLOYMENT_IN_PROGRESS = "DEPLOYMENT_IN_PROGRESS";
    public static final String NOT_SCALE_OUT = "NOT_SCALE_OUT";
    public static final String OUT_OF_RANGE = "OUT_OF_RANGE";
    public static final String STEP_TOO_LARGE = "STEP_TOO_LARGE";
    public static final String TASK_NOT_IN_SERVICE = "TASK_NOT_IN_SERVICE";
    public static final String ASG_NOT_ALLOWED = "ASG_NOT_ALLOWED";
    public static final String INSTANCE_NOT_ALLOWED = "INSTANCE_NOT_ALLOWED";
    public static final String STATE_UNAVAILABLE = "STATE_UNAVAILABLE";

    private static final Logger log = LoggerFactory.getLogger(PolicyValidator.class);

    public record Verdict(String level, List<String> violations) {

        public boolean passed() {
            return violations.isEmpty();
        }
    }

    private final AiopsProperties props;
    private final CloudGateway cloud;

    public PolicyValidator(AiopsProperties props, CloudGateway cloud) {
        this.props = props;
        this.cloud = cloud;
    }

    public Verdict check(SubmittedDecision d) {
        ActionType action = d.actionType().orElse(null);
        if (action == null) {
            return new Verdict(ActionType.UNKNOWN_LEVEL, List.of(UNKNOWN_ACTION));
        }
        if (action == ActionType.NO_ACTION) {
            return new Verdict(action.level(), List.of());
        }
        List<String> violations = new ArrayList<>();
        if (d.confidence() < props.policy().minConfidence()) {
            violations.add(LOW_CONFIDENCE);
        }
        try {
            switch (action) {
                case ECS_SCALE_OUT -> checkScaleOut(d.intParam("desiredCount"), violations);
                case ECS_STOP_TASK -> checkStopTask(d.stringParam("taskArn"), violations);
                case ASG_SET_DESIRED -> checkAsg(d.stringParam("name"), d.intParam("desiredCapacity"), violations);
                case EC2_REBOOT -> checkReboot(d.stringParam("instanceId"), violations);
                case NO_ACTION, PROPOSE_CHANGE -> {
                }
            }
        } catch (RuntimeException e) {
            log.warn("정책 검사용 상태 조회 실패 — 차단: action={}", action, e);
            violations.add(STATE_UNAVAILABLE);
        }
        return new Verdict(action.level(), List.copyOf(violations));
    }

    private void checkScaleOut(int desired, List<String> violations) {
        var ecs = props.aws().ecs();
        if (!ecs.configured()) {
            violations.add(TARGET_NOT_CONFIGURED);
            return;
        }
        EcsService current = cloud.describeEcsService(ecs.cluster(), ecs.service());
        if (desired <= current.desiredCount()) {
            violations.add(NOT_SCALE_OUT);
        }
        if (desired < ecs.minCount() || desired > ecs.maxCount()) {
            violations.add(OUT_OF_RANGE);
        }
        if (desired - current.desiredCount() > ecs.maxStep()) {
            violations.add(STEP_TOO_LARGE);
        }
        if (current.deploymentInProgress()) {
            violations.add(DEPLOYMENT_IN_PROGRESS);
        }
    }

    private void checkStopTask(String taskArn, List<String> violations) {
        var ecs = props.aws().ecs();
        if (!ecs.configured()) {
            violations.add(TARGET_NOT_CONFIGURED);
            return;
        }
        if (!cloud.listServiceTasks(ecs.cluster(), ecs.service()).contains(taskArn)) {
            violations.add(TASK_NOT_IN_SERVICE);
        }
    }

    private void checkAsg(String name, int desired, List<String> violations) {
        var asg = props.aws().asg();
        if (asg.names().isEmpty()) {
            violations.add(TARGET_NOT_CONFIGURED);
            return;
        }
        if (!asg.names().contains(name)) {
            violations.add(ASG_NOT_ALLOWED);
            return;
        }
        AsgState current = cloud.describeAsg(name);
        // 범위는 ASG 의 기존 min~max — 이 조치로 min/max 를 넓히지 않는다.
        if (desired < current.minSize() || desired > current.maxSize()) {
            violations.add(OUT_OF_RANGE);
        }
        if (Math.abs(desired - current.desiredCapacity()) > asg.maxStep()) {
            violations.add(STEP_TOO_LARGE);
        }
    }

    private void checkReboot(String instanceId, List<String> violations) {
        Aws aws = props.aws();
        if (aws.rebootableInstanceIds().isEmpty() && aws.asg().names().isEmpty()) {
            violations.add(TARGET_NOT_CONFIGURED);
            return;
        }
        if (aws.rebootableInstanceIds().contains(instanceId)) {
            return;
        }
        boolean member = aws.asg().names().stream().anyMatch(n -> cloud.describeAsg(n).instances().stream()
                .anyMatch(i -> i.instanceId().equals(instanceId)));
        if (!member) {
            violations.add(INSTANCE_NOT_ALLOWED);
        }
    }
}
