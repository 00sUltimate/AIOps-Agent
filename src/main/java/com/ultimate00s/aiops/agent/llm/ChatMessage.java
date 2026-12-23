package com.ultimate00s.aiops.agent.llm;

import java.util.List;
import tools.jackson.databind.JsonNode;

/** 대화 한 항목. role 은 system · user · assistant · tool. outputItems 는 {@link ChatResponse#outputItems()} (assistant 만). */
public record ChatMessage(String role, String content, List<ToolCall> toolCalls, String toolCallId,
        List<JsonNode> outputItems) {

    public ChatMessage {
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
        outputItems = outputItems == null ? List.of() : List.copyOf(outputItems);
    }

    public static ChatMessage system(String content) {
        return new ChatMessage("system", content, null, null, null);
    }

    public static ChatMessage user(String content) {
        return new ChatMessage("user", content, null, null, null);
    }

    public static ChatMessage assistant(ChatResponse res) {
        return new ChatMessage("assistant", res.content(), res.toolCalls(), null, res.outputItems());
    }

    public static ChatMessage tool(String toolCallId, String content) {
        return new ChatMessage("tool", content, null, toolCallId, null);
    }
}
