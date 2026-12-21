package com.ultimate00s.aiops.agent.cloud;

import java.util.List;

/** AWS 조회 · 조치 실행. 실행 메서드는 판단 기록이 저장되고 정책 검사를 통과한 뒤에만 불린다. */
public interface CloudGateway {

    record EcsService(int desiredCount, int runningCount, int pendingCount, int deployments,
            boolean deploymentInProgress) {
    }

    record AsgInstance(String instanceId, String lifecycleState, String healthStatus) {
    }

    record AsgState(String name, int minSize, int maxSize, int desiredCapacity, List<AsgInstance> instances) {
    }

    record TargetHealth(String id, Integer port, String state, String reason) {
    }

    EcsService describeEcsService(String cluster, String service);

    List<String> listServiceTasks(String cluster, String service);

    /** 그룹이 없으면 예외. */
    AsgState describeAsg(String name);

    List<TargetHealth> describeTargetHealth(String targetGroupArn);

    void updateDesiredCount(String cluster, String service, int desiredCount);

    void stopTask(String cluster, String taskArn, String reason);

    void setDesiredCapacity(String asgName, int desiredCapacity);

    void rebootInstance(String instanceId);
}
