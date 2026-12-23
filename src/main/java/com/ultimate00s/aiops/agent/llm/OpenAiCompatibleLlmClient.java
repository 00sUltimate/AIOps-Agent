package com.ultimate00s.aiops.agent.llm;

import com.ultimate00s.aiops.config.AiopsProperties;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** OpenAI 호환 게이트웨이의 {@code POST /responses} (Responses API, tool calling). */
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
        body.put("input", messages.stream().flatMap(OpenAiCompatibleLlmClient::inputItems).toList());
        // strict 를 생략하면 서버가 선택 인자까지 필수로 바꿀 수 있다.
        body.put("tools", tools.stream().map(t -> Map.of("type", "function", "name", t.name(),
                "description", t.description(), "parameters", t.parameters(), "strict", false)).toList());
        body.put("tool_choice", "auto");
        // 판단 내용을 게이트웨이에 남기지 않는다. 저장하지 않으면 추론 항목은 암호화된 내용이 있어야 되돌려 보낼 수 있다.
        body.put("store", false);
        body.put("include", List.of("reasoning.encrypted_content"));
        String response;
        try {
            response = client.post()
                    .uri(llm.baseUrl().replaceAll("/+$", "") + "/responses")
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

    private static Stream<Object> inputItems(ChatMessage m) {
        return switch (m.role()) {
            case "assistant" -> m.outputItems().stream().map(Object.class::cast);
            case "tool" -> Stream.of(Map.of("type", "function_call_output", "call_id", m.toolCallId(),
                    "output", m.content()));
            default -> Stream.of(Map.of("role", m.role(), "content", m.content()));
        };
    }

    private ChatResponse parse(String response) {
        JsonNode output = json.readTree(response == null ? "" : response).path("output");
        if (!output.isArray()) {
            throw new IllegalStateException("LLM 응답에 output 배열이 없습니다");
        }
        List<JsonNode> items = new ArrayList<>();
        List<ToolCall> calls = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        for (JsonNode item : output) {
            items.add(item);
            switch (item.path("type").asString("")) {
                // 도구 결과는 항목 id 가 아니라 call_id 로 짝을 맞춘다.
                case "function_call" -> calls.add(new ToolCall(item.path("call_id").asString(""),
                        item.path("name").asString(""), item.path("arguments").asString("")));
                case "message" -> item.path("content").forEach(c -> text.append(c.path("text").asString("")));
                default -> { } // reasoning 등은 되돌려 보내기만 한다
            }
        }
        return new ChatResponse(text.isEmpty() ? null : text.toString(), calls, items);
    }
}
