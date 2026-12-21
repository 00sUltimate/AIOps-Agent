package com.ultimate00s.aiops.trigger;

import static org.assertj.core.api.Assertions.assertThat;

import com.ultimate00s.aiops.trigger.TriggerFakes.FakeMetrics;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;

// MockMvc 는 /error 재디스패치를 거치지 않아 5xx 가 401 로 바뀌는 결함을 재현하지 못한다 — 실제 포트로 띄운다.
@Testcontainers
@Import(TriggerFakes.class)
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT,
        properties = {"aiops.console.password=test-password", "aiops.webhook.token=test-token"})
class AlertWebhookServerErrorTests {

    @Container
    @ServiceConnection
    static final MongoDBContainer MONGO = new MongoDBContainer("mongo:7");

    @LocalServerPort int port;
    @Autowired FakeMetrics metrics;

    @Test
    void unhandledFailureIs500AndUnauthenticatedPathIsStill401() {
        metrics.failure = new IllegalStateException("Prometheus 조회 실패");
        RestClient client = RestClient.create("http://localhost:" + port);

        int webhook = client.post().uri("/internal/v1/alerts")
                .header("Authorization", "Bearer test-token").contentType(MediaType.APPLICATION_JSON)
                .body("{\"alerts\":[{\"status\":\"firing\",\"labels\":{\"aiops_target\":\"ecs:was-api\"}}]}")
                .exchange((req, res) -> res.getStatusCode().value());
        int anonymous = client.get().uri("/api/anything").exchange((req, res) -> res.getStatusCode().value());

        assertThat(webhook).isEqualTo(500);
        assertThat(anonymous).isEqualTo(401);
    }
}
