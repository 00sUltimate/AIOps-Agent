package com.ultimate00s.aiops.agent.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import com.ultimate00s.aiops.config.AiopsProperties;
import com.ultimate00s.aiops.config.AiopsProperties.Llm;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class OpenAiCompatibleLlmClientTests {

    final JsonMapper json = JsonMapper.builder().build();
    HttpServer server;
    final AtomicReference<String> response = new AtomicReference<>();
    final AtomicInteger status = new AtomicInteger(200);
    final AtomicInteger delayMs = new AtomicInteger();
    final AtomicReference<String> path = new AtomicReference<>();
    final AtomicReference<String> auth = new AtomicReference<>();
    final AtomicReference<String> body = new AtomicReference<>();

    LlmClient client(Duration timeout) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            path.set(ex.getRequestURI().getPath());
            auth.set(ex.getRequestHeaders().getFirst("Authorization"));
            body.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            try {
                Thread.sleep(delayMs.get());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] out = response.get().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status.get(), out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
        var llm = new Llm("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/", "sk-test", "gpt-x", timeout,
                Duration.ofSeconds(10), 8);
        var props = new AiopsProperties(null, null, null, null, null, llm, null, null);
        return new OpenAiCompatibleLlmClient(props, json);
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    static final List<ToolSpec> TOOLS = List.of(new ToolSpec("query_metrics", "d",
            Map.of("type", "object", "properties", Map.of())));

    @Test
    void sendsChatCompletionsRequestAndParsesToolCalls() throws Exception {
        response.set("""
                {"choices":[{"message":{"role":"assistant","content":null,"tool_calls":[
                  {"id":"call_1","type":"function","function":{"name":"query_metrics","arguments":"{\\"promql\\":\\"up\\"}"}}]}}]}
                """);
        LlmClient c = client(Duration.ofSeconds(5));
        List<ChatMessage> messages = List.of(ChatMessage.system("sys"), ChatMessage.user("hi"),
                ChatMessage.assistant(null, List.of(new ToolCall("call_0", "describe_ecs_service", "{}"))),
                ChatMessage.tool("call_0", "{\"desiredCount\":2}"));

        ChatResponse res = c.chat(messages, TOOLS);

        assertThat(path.get()).isEqualTo("/v1/chat/completions");
        assertThat(auth.get()).isEqualTo("Bearer sk-test");
        JsonNode sent = json.readTree(body.get());
        assertThat(sent.path("model").stringValue()).isEqualTo("gpt-x");
        assertThat(sent.path("tool_choice").stringValue()).isEqualTo("auto");
        assertThat(sent.path("tools").path(0).path("type").stringValue()).isEqualTo("function");
        assertThat(sent.path("tools").path(0).path("function").path("name").stringValue()).isEqualTo("query_metrics");
        JsonNode assistant = sent.path("messages").path(2);
        assertThat(assistant.path("tool_calls").path(0).path("function").path("name").stringValue())
                .isEqualTo("describe_ecs_service");
        assertThat(sent.path("messages").path(3).path("role").stringValue()).isEqualTo("tool");
        assertThat(sent.path("messages").path(3).path("tool_call_id").stringValue()).isEqualTo("call_0");

        assertThat(res.content()).isNull();
        assertThat(res.toolCalls()).containsExactly(new ToolCall("call_1", "query_metrics", "{\"promql\":\"up\"}"));
    }

    @Test
    void parsesTextOnlyResponse() throws Exception {
        response.set("{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"생각 중\"}}]}");
        ChatResponse res = client(Duration.ofSeconds(5)).chat(List.of(ChatMessage.user("hi")), TOOLS);
        assertThat(res.content()).isEqualTo("생각 중");
        assertThat(res.toolCalls()).isEmpty();
    }

    @Test
    void httpErrorIsNotTimeout() throws Exception {
        status.set(500);
        response.set("{\"error\":\"boom\"}");
        LlmClient c = client(Duration.ofSeconds(5));
        assertThatThrownBy(() -> c.chat(List.of(ChatMessage.user("hi")), TOOLS))
                .isInstanceOf(RuntimeException.class)
                .isNotInstanceOf(LlmTimeoutException.class)
                .message().doesNotContain("sk-test");
    }

    @Test
    void slowResponseIsTimeout() throws Exception {
        delayMs.set(1_000);
        response.set("{}");
        LlmClient c = client(Duration.ofMillis(200));
        assertThatThrownBy(() -> c.chat(List.of(ChatMessage.user("hi")), TOOLS))
                .isInstanceOf(LlmTimeoutException.class);
    }

    @Test
    void missingChoicesIsError() throws Exception {
        response.set("{\"object\":\"error\"}");
        LlmClient c = client(Duration.ofSeconds(5));
        assertThatThrownBy(() -> c.chat(List.of(ChatMessage.user("hi")), TOOLS))
                .isInstanceOf(IllegalStateException.class);
    }
}
