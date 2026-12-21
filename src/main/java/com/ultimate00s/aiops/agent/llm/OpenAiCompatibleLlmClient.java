package com.ultimate00s.aiops.agent.llm;

import com.ultimate00s.aiops.config.AiopsProperties;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** OpenAI 호환 게이트웨이의 {@code POST /chat/completions} (tool calling). */
@Component
class OpenAiCompatibleLlmClient implements LlmClient {

    private final AiopsProperties.Llm llm;
    private final JsonMapper json;
    private final RestClient client;

    OpenAiCompatibleLlmClient(AiopsProperties props, JsonMapper json) {
        this.llm = props.llm();
        this.json = json;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(5));
        factory.setReadTimeout(llm.requestTimeout());
        this.client = RestClient.builder().requestFactory(factory).build();
    }

    @Override
    public ChatResponse chat(List<ChatMessage> messages, List<ToolSpec> tools) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", llm.model());
        body.put("messages", messages.stream().map(OpenAiCompatibleLlmClient::message).toList());
        body.put("tools", tools.stream().map(t -> Map.of("type", "function", "function",
                Map.of("name", t.name(), "description", t.description(), "parameters", t.parameters()))).toList());
        body.put("tool_choice", "auto");
        String response;
        try {
            response = client.post()
                    .uri(llm.baseUrl().replaceAll("/+$", "") + "/chat/completions")
                    .header("Authorization", "Bearer " + llm.apiKey())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(json.writeValueAsString(body))
                    .retrieve()
                    .body(String.class);
        } catch (RestClientException e) {
            // 읽기 타임아웃은 연결 단계 (ResourceAccessException) 와 본문 읽기 단계 양쪽에서 원인으로 감싸여 온다.
            for (Throwable c = e; c != null; c = c.getCause()) {
                if (c instanceof SocketTimeoutException) {
                    throw new LlmTimeoutException("LLM 요청 타임아웃 (" + llm.requestTimeout() + ")", e);
                }
            }
            throw e;
        }
        return parse(response);
    }

    private static Map<String, Object> message(ChatMessage m) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("role", m.role());
        out.put("content", m.content());
        if (!m.toolCalls().isEmpty()) {
            out.put("tool_calls", m.toolCalls().stream().map(c -> Map.of("id", c.id(), "type", "function",
                    "function", Map.of("name", c.name(), "arguments", c.arguments()))).toList());
        }
        if (m.toolCallId() != null) {
            out.put("tool_call_id", m.toolCallId());
        }
        return out;
    }

    private ChatResponse parse(String response) {
        JsonNode message = json.readTree(response == null ? "" : response).path("choices").path(0).path("message");
        if (!message.isObject()) {
            throw new IllegalStateException("LLM 응답에 choices[0].message 가 없습니다");
        }
        List<ToolCall> calls = new ArrayList<>();
        for (JsonNode c : message.path("tool_calls")) {
            JsonNode fn = c.path("function");
            calls.add(new ToolCall(c.path("id").asString(""), fn.path("name").asString(""),
                    fn.path("arguments").asString("")));
        }
        JsonNode content = message.path("content");
        return new ChatResponse(content.isString() ? content.stringValue() : null, calls);
    }
}
