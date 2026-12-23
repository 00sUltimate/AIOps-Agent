package com.ultimate00s.aiops.agent.cloud;

import java.util.List;

/** AWS 조회 · 조치 실행. 실행 메서드는 판단 기록이 저장되고 정책 검사를 통과한 뒤에만 불린다. */
public interface CloudGateway {

    record EcsService(int desiredCount, int runningCount, int pendingCount, int deployments,
            boolean deploymentInProgress) {
    }

    /** ECS 서비스 오토 스케일링의 태스크 수 범위. */
    record EcsScaling(int minCapacity, int maxCapacity) {
    }

    record AsgInstance(String instanceId, String lifecycleState, String healthStatus) {
    }

    record AsgState(String name, int minSize, int maxSize, int desiredCapacity, List<AsgInstance> instances) {
    }

    record TargetHealth(String id, Integer port, String state, String reason) {
    }

    EcsService describeEcsService(String cluster, String service);

    /** 오토 스케일링 대상으로 등록돼 있지 않으면 예외. */
    EcsScaling describeEcsScaling(String cluster, String service);

    List<String> listServiceTasks(String cluster, String service);

    /** 그룹이 없으면 예외. */
    AsgState describeAsg(String name);

    List<TargetHealth> describeTargetHealth(String targetGroupArn);

    /** 최대 태스크 수만 바꾼다 (최소는 그대로). */
    void setEcsMaxCapacity(String cluster, String service, int maxCapacity);

    void stopTask(String cluster, String taskArn, String reason);

    void setDesiredCapacity(String asgName, int desiredCapacity);

    void rebootInstance(String instanceId);
}
