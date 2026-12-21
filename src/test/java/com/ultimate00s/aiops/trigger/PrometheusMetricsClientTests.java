package com.ultimate00s.aiops.trigger;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import com.ultimate00s.aiops.config.AiopsProperties;
import com.ultimate00s.aiops.config.AiopsProperties.Prometheus;
import com.ultimate00s.aiops.trigger.domain.MetricsClient;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.BeanUtils;

class PrometheusMetricsClientTests {

    HttpServer server;
    final AtomicReference<String> response = new AtomicReference<>();
    final AtomicReference<String> rawQuery = new AtomicReference<>();
    final AtomicReference<String> path = new AtomicReference<>();

    MetricsClient client() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/", ex -> {
            path.set(ex.getRequestURI().getPath());
            rawQuery.set(ex.getRequestURI().getRawQuery());
            byte[] body = response.get().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        var props = new AiopsProperties(null, null, null,
                new Prometheus("http://127.0.0.1:" + server.getAddress().getPort()), null, null, null, null);
        var ctor = Class.forName("com.ultimate00s.aiops.trigger.infrastructure.PrometheusMetricsClient")
                .getDeclaredConstructors()[0];
        ctor.setAccessible(true);
        return (MetricsClient) BeanUtils.instantiateClass(ctor, props);
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void parsesFirstSampleAndEncodesQuery() throws Exception {
        response.set("{\"status\":\"success\",\"data\":{\"resultType\":\"vector\",\"result\":"
                + "[{\"metric\":{},\"value\":[1700000000.0,\"0.89\"]}]}}");
        assertThat(client().query("sum(rate(a{b=~\"5..\"}[2m]))").getAsDouble()).isEqualTo(0.89);
        assertThat(rawQuery.get()).startsWith("query=").doesNotContain("{").doesNotContain("\"");
    }

    @Test
    void rangeSendsWindowAndReturnsRawResult() throws Exception {
        response.set("{\"status\":\"success\",\"data\":{\"resultType\":\"matrix\",\"result\":"
                + "[{\"metric\":{\"pod\":\"a\"},\"values\":[[1700000000,\"1\"]]}]}}");
        List<?> result = client().range("up", Instant.ofEpochSecond(1000), Instant.ofEpochSecond(1600),
                Duration.ofSeconds(60));
        assertThat(path.get()).isEqualTo("/api/v1/query_range");
        assertThat(rawQuery.get()).contains("start=1000").contains("end=1600").contains("step=60");
        assertThat(result).singleElement().asString().contains("pod");
    }

    @Test
    void readsPrometheusInfinity() throws Exception {
        MetricsClient c = client();
        response.set("{\"status\":\"success\",\"data\":{\"result\":[{\"metric\":{},\"value\":[1,\"+Inf\"]}]}}");
        assertThat(c.query("x").getAsDouble()).isEqualTo(Double.POSITIVE_INFINITY);
        response.set("{\"status\":\"success\",\"data\":{\"result\":[{\"metric\":{},\"value\":[1,\"-Inf\"]}]}}");
        assertThat(c.query("x").getAsDouble()).isEqualTo(Double.NEGATIVE_INFINITY);
    }

    @Test
    void emptyResultAndNaNAreEmpty() throws Exception {
        MetricsClient c = client();
        response.set("{\"status\":\"success\",\"data\":{\"resultType\":\"vector\",\"result\":[]}}");
        assertThat(c.query("x")).isEmpty();
        response.set("{\"status\":\"success\",\"data\":{\"result\":[{\"metric\":{},\"value\":[1,\"NaN\"]}]}}");
        assertThat(c.query("x")).isEmpty();
    }
}
