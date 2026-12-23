package com.ultimate00s.aiops.agent.policy;

import com.ultimate00s.aiops.agent.cloud.CloudGateway;
import com.ultimate00s.aiops.agent.cloud.CloudGateway.AsgState;
import com.ultimate00s.aiops.agent.cloud.CloudGateway.EcsService;
import com.ultimate00s.aiops.agent.tool.SubmittedDecision;
import com.ultimate00s.aiops.config.AiopsProperties;
import com.ultimate00s.aiops.config.AiopsProperties.Aws;
import com.ultimate00s.aiops.trigger.application.ThresholdEvaluator;
import com.ultimate00s.aiops.trigger.domain.IncidentEvent.Kind;
import com.ultimate00s.aiops.trigger.domain.WasCapacity;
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
public class PolicyValidator implements WasCapacity {

    public static final String UNKNOWN_ACTION = "UNKNOWN_ACTION";
    public static final String LOW_CONFIDENCE = "LOW_CONFIDENCE";
    public static final String TARGET_NOT_CONFIGURED = "TARGET_NOT_CONFIGURED";
    public static final String DEPLOYMENT_IN_PROGRESS = "DEPLOYMENT_IN_PROGRESS";
    public static final String NOT_SCALE_OUT = "NOT_SCALE_OUT";
    public static final String SCALE_IN_NOT_ALLOWED = "SCALE_IN_NOT_ALLOWED";
    public static final String NOT_SCALE_IN = "NOT_SCALE_IN";
    public static final String SCALE_IN_RULES_NOT_MET = "SCALE_IN_RULES_NOT_MET";
    public static final String EVENT_CLOSED = "EVENT_CLOSED";
    public static final String OUT_OF_RANGE = "OUT_OF_RANGE";
    public static final String STEP_TOO_LARGE = "STEP_TOO_LARGE";
    public static final String NOT_AT_MAX = "NOT_AT_MAX";
    public static final String TASKS_PENDING = "TASKS_PENDING";
    public static final String TOO_FEW_RUNNING_TASKS = "TOO_FEW_RUNNING_TASKS";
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
    private final ThresholdEvaluator evaluator;

    public PolicyValidator(AiopsProperties props, CloudGateway cloud, ThresholdEvaluator evaluator) {
        this.props = props;
        this.cloud = cloud;
        this.evaluator = evaluator;
    }

    /**
     * target 은 이벤트 대상 — ASG 조정 · 재부팅은 그 ASG 를 다룰 수 있는 대상에게만 허용한다.
     * kind 는 이벤트 종류 — 과부하는 늘리기만, 축소는 그 대상 ASG 의 1 → 0 만 허용한다.
     */
    public Verdict check(String target, Kind kind, SubmittedDecision d) {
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
        // 승인 대기 (PROPOSE_CHANGE) 도 막는다 — 활성 판단으로 남아 그동안 이 대상의 축소 알림을 억제한다.
        // 과부하 알림은 축소 판단에 억제되지 않는다.
        if (kind == Kind.SCALE_IN && action != ActionType.ASG_SET_DESIRED) {
            violations.add(NOT_SCALE_IN);
            return new Verdict(action.level(), List.copyOf(violations));
        }
        try {
            switch (action) {
                case ECS_SET_MAX -> checkSetMax(d.intParam("maxCapacity"), violations);
                case ECS_STOP_TASK -> checkStopTask(d.stringParam("taskArn"), violations);
                case ASG_SET_DESIRED ->
                        checkAsg(target, kind, d.stringParam("name"), d.intParam("desiredCapacity"), violations);
                case EC2_REBOOT -> checkReboot(target, d.stringParam("instanceId"), violations);
                case NO_ACTION, PROPOSE_CHANGE -> {
                }
            }
        } catch (RuntimeException e) {
            log.warn("정책 검사용 상태 조회 실패 — 차단: action={}", action, e);
            violations.add(STATE_UNAVAILABLE);
        }
        return new Verdict(action.level(), List.copyOf(violations));
    }

    private void checkSetMax(int max, List<String> violations) {
        var ecs = props.aws().ecs();
        if (!ecs.configured()) {
            violations.add(TARGET_NOT_CONFIGURED);
            return;
        }
        EcsService current = cloud.describeEcsService(ecs.cluster(), ecs.service());
        int currentMax = cloud.describeEcsScaling(ecs.cluster(), ecs.service()).maxCapacity();
        if (max <= currentMax) {
            violations.add(NOT_SCALE_OUT);
        }
        if (max > ecs.maxCount()) {
            violations.add(OUT_OF_RANGE);
        }
        if (max - currentMax > ecs.maxStep()) {
            violations.add(STEP_TOO_LARGE);
        }
        checkAtMax(current, currentMax, violations);
    }

    /** 코어가 올린 최대치를 기본값으로 되돌리는 규칙 조치의 검사. 상태를 읽지 못하면 차단한다. */
    public Verdict checkRestoreMax(int max) {
        var ecs = props.aws().ecs();
        List<String> violations = new ArrayList<>();
        try {
            if (max != ecs.defaultMaxCount()
                    || max < cloud.describeEcsService(ecs.cluster(), ecs.service()).desiredCount()) {
                violations.add(OUT_OF_RANGE);
            }
        } catch (RuntimeException e) {
            log.warn("정책 검사용 상태 조회 실패 — 차단: 최대치 복원", e);
            violations.add(STATE_UNAVAILABLE);
        }
        return new Verdict(ActionType.ECS_SET_MAX.level(), List.copyOf(violations));
    }

    private static void checkAtMax(EcsService current, int currentMax, List<String> violations) {
        // 최대치에 닿지 않았거나, 줄이려는 중이거나, 뜨는 중인 태스크가 있으면 오토 스케일링이 아직 일하는 중이다.
        if (current.desiredCount() != currentMax || current.runningCount() != currentMax) {
            violations.add(NOT_AT_MAX);
        }
        if (current.pendingCount() > 0) {
            violations.add(TASKS_PENDING);
        }
        if (current.deploymentInProgress()) {
            violations.add(DEPLOYMENT_IN_PROGRESS);
        }
    }

    @Override
    public boolean atMax(String target) {
        var ecs = props.aws().ecs();
        // asg 키가 없는 대상이 WAS 다 — 데이터 계층은 비어 있어도 키가 있다.
        if (!ecs.configured() || props.policy().targets().get(target).asg() != null) {
            return false;
        }
        try {
            List<String> violations = new ArrayList<>();
            checkAtMax(cloud.describeEcsService(ecs.cluster(), ecs.service()),
                    cloud.describeEcsScaling(ecs.cluster(), ecs.service()).maxCapacity(), violations);
            return violations.isEmpty();
        } catch (RuntimeException e) {
            log.warn("최대치 도달 여부 조회 실패 — 미도달로 본다: target={}", target, e);
            return false;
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
        if (cloud.describeEcsService(ecs.cluster(), ecs.service()).runningCount() <= ecs.minCount()) {
            violations.add(TOO_FEW_RUNNING_TASKS);
        }
    }

    /** 자기 ASG 가 정해진 대상은 그것만, 나머지 대상은 주인 없는 ASG 만 다룬다. */
    private boolean ownsAsg(String target, String name) {
        String asg = props.policy().targets().get(target).asg();
        return asg == null ? !props.policy().asgOwnedByOther(target, name) : asg.equals(name);
    }

    private void checkAsg(String target, Kind kind, String name, int desired, List<String> violations) {
        var asg = props.aws().asg();
        if ("".equals(props.policy().targets().get(target).asg()) || asg.names().isEmpty()) {
            violations.add(TARGET_NOT_CONFIGURED);
            return;
        }
        if (!asg.names().contains(name) || !ownsAsg(target, name)) {
            violations.add(ASG_NOT_ALLOWED);
            return;
        }
        AsgState current = cloud.describeAsg(name);
        // 범위는 ASG 의 기존 min~max — 이 조치로 min/max 를 넓히지 않는다.
        if (desired < current.minSize() || desired > current.maxSize()) {
            violations.add(OUT_OF_RANGE);
        }
        if (kind == Kind.SCALE_IN) {
            checkScaleIn(target, current.desiredCapacity(), desired, violations);
        } else if (desired < current.desiredCapacity()) {
            violations.add(SCALE_IN_NOT_ALLOWED);
        }
        if (Math.abs(desired - current.desiredCapacity()) > asg.maxStep()) {
            violations.add(STEP_TOO_LARGE);
        }
    }

    private void checkScaleIn(String target, int current, int desired, List<String> violations) {
        var policy = props.policy().targets().get(target);
        // 자기 ASG 가 정해지지 않은 대상 (WAS) 은 줄이지 않는다.
        if (policy.asg() == null) {
            violations.add(SCALE_IN_NOT_ALLOWED);
            return;
        }
        if (current != 1 || desired != 0) {
            violations.add(NOT_SCALE_IN);
        }
        // 판단하는 동안 상황이 바뀌었을 수 있어 이벤트에 저장된 값이 아니라 지금 값을 다시 읽는다.
        if (!evaluator.evaluateScaleIn(policy.scaleInRules()).passed()) {
            violations.add(SCALE_IN_RULES_NOT_MET);
        }
    }

    private void checkReboot(String target, String instanceId, List<String> violations) {
        Aws aws = props.aws();
        if (aws.rebootableInstanceIds().isEmpty() && aws.asg().names().isEmpty()) {
            violations.add(TARGET_NOT_CONFIGURED);
            return;
        }
        // 고정 목록에 있어도 ASG 구성원이면 그 ASG 의 주인 검사가 우선한다.
        boolean allowed = aws.asg().names().stream()
                .filter(n -> cloud.describeAsg(n).instances().stream()
                        .anyMatch(i -> i.instanceId().equals(instanceId)))
                .findFirst()
                .map(n -> ownsAsg(target, n))
                .orElseGet(() -> aws.rebootableInstanceIds().contains(instanceId));
        if (!allowed) {
            violations.add(INSTANCE_NOT_ALLOWED);
        }
    }
}
