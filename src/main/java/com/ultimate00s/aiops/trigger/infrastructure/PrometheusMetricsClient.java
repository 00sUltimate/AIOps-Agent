package com.ultimate00s.aiops.trigger.infrastructure;

import com.ultimate00s.aiops.config.AiopsProperties;
import com.ultimate00s.aiops.trigger.domain.MetricsClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
class PrometheusMetricsClient implements MetricsClient {

    private final RestClient client;

    PrometheusMetricsClient(AiopsProperties props) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(3));
        factory.setReadTimeout(Duration.ofSeconds(10));
        this.client = RestClient.builder().baseUrl(props.prometheus().baseUrl()).requestFactory(factory).build();
    }

    @Override
    public OptionalDouble query(String promql) {
        // 오류 응답 · 연결 실패는 예외로 전파한다 — 웹훅이 5xx 를 돌려주면 Alertmanager 가 재시도한다.
        Map<String, Object> body = client.get()
                .uri(b -> b.path("/api/v1/query").queryParam("query", "{q}").build(promql))
                .retrieve()
                .body(new ParameterizedTypeReference<>() {
                });
        if (body == null || !"success".equals(body.get("status"))) {
            throw new IllegalStateException("Prometheus 조회 실패: " + (body == null ? "빈 응답" : body.get("error")));
        }
        if (!(body.get("data") instanceof Map<?, ?> data) || !(data.get("result") instanceof List<?> result)
                || result.isEmpty()) {
            return OptionalDouble.empty();
        }
        // result[0].value 는 [타임스탬프, "값"]
        if (!(result.get(0) instanceof Map<?, ?> sample) || !(sample.get("value") instanceof List<?> value)
                || value.size() < 2) {
            throw new IllegalStateException("Prometheus 응답 형식이 올바르지 않습니다");
        }
        // Prometheus 는 무한대를 "+Inf" · "-Inf" 로 준다 (Double.parseDouble 은 "Infinity" 만 읽는다).
        String raw = String.valueOf(value.get(1));
        double parsed = switch (raw) {
            case "+Inf", "Inf" -> Double.POSITIVE_INFINITY;
            case "-Inf" -> Double.NEGATIVE_INFINITY;
            default -> Double.parseDouble(raw);
        };
        return Double.isNaN(parsed) ? OptionalDouble.empty() : OptionalDouble.of(parsed);
    }
}
