package com.ultimate00s.aiops.trigger.domain;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.OptionalDouble;

public interface MetricsClient {

    /** PromQL instant 조회의 첫 샘플 값. 결과가 없거나 NaN 이면 empty. */
    OptionalDouble query(String promql);

    /** instant 조회의 {@code data.result} 원문 (라벨 포함). 에이전트 도구가 그대로 모델에 보여 준다. */
    List<?> instant(String promql);

    /** range 조회 ({@code /api/v1/query_range}) 의 {@code data.result} 원문. */
    List<?> range(String promql, Instant start, Instant end, Duration step);
}
