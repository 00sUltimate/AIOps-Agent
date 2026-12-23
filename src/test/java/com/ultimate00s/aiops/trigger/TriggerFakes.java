package com.ultimate00s.aiops.trigger;

import com.ultimate00s.aiops.trigger.domain.IncidentEvent;
import com.ultimate00s.aiops.trigger.domain.IncidentHandler;
import com.ultimate00s.aiops.trigger.domain.MetricsClient;
import com.ultimate00s.aiops.trigger.domain.WasCapacity;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

// 지표 · 핸들러를 가짜로 바꾸고, 판단 요청을 호출 스레드에서 실행해 검증이 결정적이게 한다.
@TestConfiguration
class TriggerFakes {

    static class FakeMetrics implements MetricsClient {
        final Map<String, Double> values = new ConcurrentHashMap<>();
        final List<String> queried = new CopyOnWriteArrayList<>();
        volatile RuntimeException failure;

        @Override
        public OptionalDouble query(String promql) {
            queried.add(promql);
            if (failure != null) {
                throw failure;
            }
            Double v = values.get(promql);
            return v == null ? OptionalDouble.empty() : OptionalDouble.of(v);
        }

        @Override
        public List<?> instant(String promql) {
            throw new UnsupportedOperationException("트리거 테스트는 쓰지 않는다");
        }

        @Override
        public List<?> range(String promql, Instant start, Instant end, Duration step) {
            throw new UnsupportedOperationException("트리거 테스트는 쓰지 않는다");
        }
    }

    static class RecordingHandler implements IncidentHandler {
        final List<IncidentEvent> handled = new CopyOnWriteArrayList<>();
        volatile RuntimeException failure;

        @Override
        public void handle(IncidentEvent event) {
            handled.add(event);
            if (failure != null) {
                throw failure;
            }
        }
    }

    static class FakeWasCapacity implements WasCapacity {
        volatile boolean atMax;

        @Override
        public boolean atMax(String target) {
            return atMax;
        }
    }

    @Bean
    @Primary
    FakeWasCapacity fakeWasCapacity() {
        return new FakeWasCapacity();
    }

    @Bean
    @Primary
    FakeMetrics fakeMetrics() {
        return new FakeMetrics();
    }

    @Bean
    @Primary
    RecordingHandler recordingHandler() {
        return new RecordingHandler();
    }

    @Bean
    @Primary
    Executor directExecutor() {
        return Runnable::run;
    }
}
