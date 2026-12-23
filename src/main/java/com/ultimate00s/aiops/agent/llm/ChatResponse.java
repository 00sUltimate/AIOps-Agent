package com.ultimate00s.aiops.agent.llm;

import java.util.List;
import tools.jackson.databind.JsonNode;

/** outputItems 는 응답 output 의 원본 항목 (추론 포함) — 다음 턴에 그대로 되돌려 보내야 모델이 이어서 판단한다. */
public record ChatResponse(String content, List<ToolCall> toolCalls, List<JsonNode> outputItems) {

    public ChatResponse {
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
        outputItems = outputItems == null ? List.of() : List.copyOf(outputItems);
    }
}
