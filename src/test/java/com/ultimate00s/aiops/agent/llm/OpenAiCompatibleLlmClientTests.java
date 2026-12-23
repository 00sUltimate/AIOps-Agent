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

    static final String REASONING = "{\"type\":\"reasoning\",\"id\":\"rs_1\",\"summary\":[],\"encrypted_content\":\"gAAA\"}";
    static final String CALL = """
            {"type":"function_call","id":"fc_1","call_id":"call_1","name":"query_metrics",
             "arguments":"{\\"promql\\":\\"up\\"}","status":"completed"}""";
    static final String TEXT = """
            {"type":"message","id":"msg_1","role":"assistant","status":"completed",
             "content":[{"type":"output_text","text":"생각 ","annotations":[]},{"type":"output_text","text":"중"}]}""";

    @Test
    void sendsResponsesRequestAndParsesToolCalls() throws Exception {
        response.set("{\"output\":[" + REASONING + "," + CALL + "]}");

        ChatResponse res = client(Duration.ofSeconds(5))
                .chat(List.of(ChatMessage.system("sys"), ChatMessage.user("hi")), TOOLS);

        assertThat(path.get()).isEqualTo("/v1/responses");
        assertThat(auth.get()).isEqualTo("Bearer sk-test");
        assertThat(json.readTree(body.get())).isEqualTo(json.readTree("""
                {"model":"gpt-x","input":[{"role":"system","content":"sys"},{"role":"user","content":"hi"}],
                 "tools":[{"type":"function","name":"query_metrics","description":"d",
                   "parameters":{"type":"object","properties":{}},"strict":false}],
                 "tool_choice":"auto","store":false,"include":["reasoning.encrypted_content"]}
                """));
        assertThat(res.content()).isNull();
        assertThat(res.toolCalls()).containsExactly(new ToolCall("call_1", "query_metrics", "{\"promql\":\"up\"}"));
    }

    @Test
    void nextTurnEchoesOutputItemsUnchangedWithToolResult() throws Exception {
        response.set("{\"output\":[" + REASONING + "," + CALL + "]}");
        LlmClient c = client(Duration.ofSeconds(5));
        ChatResponse first = c.chat(List.of(ChatMessage.user("hi")), TOOLS);

        c.chat(List.of(ChatMessage.user("hi"), ChatMessage.assistant(first),
                ChatMessage.tool(first.toolCalls().get(0).id(), "[1]")), TOOLS);

        assertThat(json.readTree(body.get()).path("input")).isEqualTo(json.readTree(
                "[{\"role\":\"user\",\"content\":\"hi\"}," + REASONING + "," + CALL
                        + ",{\"type\":\"function_call_output\",\"call_id\":\"call_1\",\"output\":\"[1]\"}]"));
    }

    @Test
    void parsesTextOnlyResponseAndEchoesItBeforeNextUserMessage() throws Exception {
        response.set("{\"output\":[" + TEXT + "]}");
        LlmClient c = client(Duration.ofSeconds(5));
        ChatResponse res = c.chat(List.of(ChatMessage.user("hi")), TOOLS);
        assertThat(res.content()).isEqualTo("생각 중");
        assertThat(res.toolCalls()).isEmpty();

        c.chat(List.of(ChatMessage.assistant(res), ChatMessage.user("go")), TOOLS);
        assertThat(json.readTree(body.get()).path("input")).isEqualTo(json.readTree(
                "[" + TEXT + ",{\"role\":\"user\",\"content\":\"go\"}]"));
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
    void missingOutputIsError() throws Exception {
        response.set("{\"object\":\"error\"}");
        LlmClient c = client(Duration.ofSeconds(5));
        assertThatThrownBy(() -> c.chat(List.of(ChatMessage.user("hi")), TOOLS))
                .isInstanceOf(IllegalStateException.class);
    }
}
