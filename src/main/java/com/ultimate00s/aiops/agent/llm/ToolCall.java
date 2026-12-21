package com.ultimate00s.aiops.agent.llm;

/** arguments 는 모델이 만든 JSON 문자열 원문이다 — 신뢰하지 않고 도구 쪽에서 검증한다. */
public record ToolCall(String id, String name, String arguments) {
}
