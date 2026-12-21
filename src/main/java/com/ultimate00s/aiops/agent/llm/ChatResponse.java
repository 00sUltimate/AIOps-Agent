package com.ultimate00s.aiops.agent.llm;

import java.util.List;

public record ChatResponse(String content, List<ToolCall> toolCalls) {

    public ChatResponse {
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
    }
}
