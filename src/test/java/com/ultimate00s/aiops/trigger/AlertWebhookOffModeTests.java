package com.ultimate00s.aiops.trigger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ultimate00s.aiops.trigger.TriggerFakes.FakeMetrics;
import com.ultimate00s.aiops.trigger.TriggerFakes.RecordingHandler;
import com.ultimate00s.aiops.trigger.domain.IncidentEvent;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.data.mongodb.core.MongoTemplate;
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
        "aiops.mode=OFF"})
class AlertWebhookOffModeTests {

    @Container
    @ServiceConnection
    static final MongoDBContainer MONGO = new MongoDBContainer("mongo:7");

    @Autowired WebApplicationContext context;
    @Autowired @Qualifier("springSecurityFilterChain") Filter securityFilterChain;
    @Autowired MongoTemplate mongo;
    @Autowired FakeMetrics metrics;
    @Autowired RecordingHandler handler;

    @Test
    void offModeDoesNothing() throws Exception {
        MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(securityFilterChain).build();
        mvc.perform(post("/internal/v1/alerts").header("Authorization", "Bearer test-token")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"alerts\":[{\"status\":\"firing\",\"labels\":{\"aiops_target\":\"ecs:was-api\"}}]}"))
                .andExpect(status().isAccepted());
        assertThat(metrics.queried).isEmpty();
        assertThat(mongo.findAll(IncidentEvent.class)).isEmpty();
        assertThat(handler.handled).isEmpty();
    }
}
