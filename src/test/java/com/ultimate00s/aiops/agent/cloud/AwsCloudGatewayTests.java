package com.ultimate00s.aiops.agent.cloud;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import com.ultimate00s.aiops.agent.AgentFakes;
import com.ultimate00s.aiops.agent.cloud.CloudGateway.EcsScaling;
import com.ultimate00s.aiops.decision.domain.Decision.Mode;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** SDK 가 실제로 내보내는 요청을 로컬 서버로 받아 확인한다. AWS 는 부르지 않는다. */
class AwsCloudGatewayTests {

    static final List<String> SYSTEM_KEYS = List.of("aws.endpointUrl", "aws.accessKeyId", "aws.secretAccessKey");

    final List<String> operations = new ArrayList<>();
    final List<Map<?, ?>> bodies = new ArrayList<>();
    String response = "{}";
    HttpServer server;
    AwsCloudGateway gateway;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            operations.add(ex.getRequestHeaders().getFirst("X-Amz-Target"));
            bodies.add(new JsonMapper().readValue(ex.getRequestBody().readAllBytes(), Map.class));
            byte[] body = response.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/x-amz-json-1.1");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        System.setProperty("aws.endpointUrl", "http://127.0.0.1:" + server.getAddress().getPort());
        System.setProperty("aws.accessKeyId", "test");
        System.setProperty("aws.secretAccessKey", "test");
        gateway = new AwsCloudGateway(AgentFakes.unitProps(Mode.AUTO));
    }

    @AfterEach
    void stop() {
        gateway.close();
        server.stop(0);
        SYSTEM_KEYS.forEach(System::clearProperty);
    }

    @Test
    void setMaxRegistersOnlyTheMaximum() {
        gateway.setEcsMaxCapacity("prod", "was", 6);

        assertThat(operations).containsExactly("AnyScaleFrontendService.RegisterScalableTarget");
        // MinCapacity 가 없어야 현재 최소치가 유지된다.
        assertThat(bodies).containsExactly(Map.of("ServiceNamespace", "ecs", "ResourceId", "service/prod/was",
                "ScalableDimension", "ecs:service:DesiredCount", "MaxCapacity", 6));
    }

    @Test
    void readsScalingRange() {
        response = """
                {"ScalableTargets":[{"ServiceNamespace":"ecs","ResourceId":"service/prod/was",
                 "ScalableDimension":"ecs:service:DesiredCount","MinCapacity":1,"MaxCapacity":4}]}""";

        assertThat(gateway.describeEcsScaling("prod", "was")).isEqualTo(new EcsScaling(1, 4));
        assertThat(operations).containsExactly("AnyScaleFrontendService.DescribeScalableTargets");
        assertThat(bodies).containsExactly(Map.of("ServiceNamespace", "ecs", "ResourceIds",
                List.of("service/prod/was"), "ScalableDimension", "ecs:service:DesiredCount"));
    }

    @Test
    void unregisteredServiceIsAnError() {
        response = "{\"ScalableTargets\":[]}";
        assertThatThrownBy(() -> gateway.describeEcsScaling("prod", "was"))
                .isInstanceOf(IllegalStateException.class);
    }
}
