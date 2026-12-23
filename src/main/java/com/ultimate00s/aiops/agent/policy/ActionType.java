package com.ultimate00s.aiops.agent.policy;

import java.util.Arrays;
import java.util.Optional;

/** 허용 조치와 권한 등급. operation 은 실행하는 AWS API 이름 (실행이 없는 조치는 null). */
public enum ActionType {
    NO_ACTION("L1", null),
    ECS_SET_MAX("L2", "RegisterScalableTarget"),
    ECS_STOP_TASK("L2", "StopTask"),
    ASG_SET_DESIRED("L2", "SetDesiredCapacity"),
    EC2_REBOOT("L2", "RebootInstances"),
    PROPOSE_CHANGE("L3", null);

    /** 목록에 없는 조치의 등급. */
    public static final String UNKNOWN_LEVEL = "L4";

    private final String level;
    private final String operation;

    ActionType(String level, String operation) {
        this.level = level;
        this.operation = operation;
    }

    public String level() {
        return level;
    }

    public String operation() {
        return operation;
    }

    public boolean executable() {
        return operation != null;
    }

    public static Optional<ActionType> of(String name) {
        return Arrays.stream(values()).filter(a -> a.name().equals(name)).findFirst();
    }
}
