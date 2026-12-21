package com.ultimate00s.aiops.trigger.domain;

import java.util.OptionalDouble;

/** PromQL instant 조회의 첫 샘플 값. 결과가 없거나 NaN 이면 empty. */
public interface MetricsClient {

    OptionalDouble query(String promql);
}
