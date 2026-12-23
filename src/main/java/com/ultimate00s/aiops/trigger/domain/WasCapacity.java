package com.ultimate00s.aiops.trigger.domain;

/** WAS 태스크가 오토 스케일링 최대치에 닿아 최대치를 올릴 수 있는 상태인지 알려 준다. */
public interface WasCapacity {

    /** WAS 가 아닌 대상이거나 상태를 읽지 못하면 false. 예외를 내지 않는다. */
    boolean atMax(String target);
}
