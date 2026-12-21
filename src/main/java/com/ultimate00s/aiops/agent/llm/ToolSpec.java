package com.ultimate00s.aiops.agent.llm;

import java.util.Map;

/** parameters 는 JSON Schema 객체. */
public record ToolSpec(String name, String description, Map<String, Object> parameters) {
}
