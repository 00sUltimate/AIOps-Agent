package com.ultimate00s.aiops.trigger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ultimate00s.aiops.config.AiopsProperties;
import com.ultimate00s.aiops.decision.domain.Decision;
import com.ultimate00s.aiops.decision.domain.Decision.DecidedBy;
import com.ultimate00s.aiops.decision.domain.Decision.Mode;
import com.ultimate00s.aiops.decision.domain.DecisionRepository;
import com.ultimate00s.aiops.decision.domain.Outcome;
import com.ultimate00s.aiops.trigger.TriggerFakes.FakeMetrics;
import com.ultimate00s.aiops.trigger.TriggerFakes.RecordingHandler;
import com.ultimate00s.aiops.trigger.domain.EventRepository;
import jakarta.servlet.Filter;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;

@Testcontainers
@Import(TriggerFakes.class)
@SpringBootTest(properties = {"aiops.console.password=test-password", "aiops.webhook.token=test-token",
        "aiops.policy.rejudge-suppress-window=0s"})
class RejudgeSuppressOffTests {

    static final String WAS = "ecs:was-api";

    @Container
    @ServiceConnection
    static final MongoDBContainer MONGO = new MongoDBContainer("mongo:7");

    @Autowired WebApplicationContext context;
    @Autowired @Qualifier("springSecurityFilterChain") Filter securityFilterChain;
    @Autowired AiopsProperties props;
    @Autowired DecisionRepository decisions;
    @Autowired EventRepository events;
    @Autowired FakeMetrics metrics;
    @Autowired RecordingHandler handler;

    @Test
    void zeroWindowNeverSuppressesUnactedDecision() throws Exception {
        MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(securityFilterChain).build();
        metrics.values.put(props.policy().targets().get(WAS).rules().get("cpu_high").promql(), 1.5);
        fire(mvc);
        String eventId = handler.handled.getFirst().id();
        Instant at = Instant.now().minusSeconds(1);
        decisions.insert(new Decision("DEC-1", eventId, at, "t", WAS, "ECS / WAS", "r", "d", "r", "s",
                Outcome.NO_ACTION, Mode.AUTO, DecidedBy.AI, 1L, null, null, null, null, null, null, null, null, null));
        events.close(eventId, at);
        fire(mvc);
        assertThat(handler.handled).hasSize(2);
    }

    static void fire(MockMvc mvc) throws Exception {
        mvc.perform(post("/internal/v1/alerts").header("Authorization", "Bearer test-token")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"alerts\":[{\"status\":\"firing\",\"labels\":{\"target\":\"" + WAS + "\"}}]}"))
                .andExpect(status().isAccepted());
    }
}
