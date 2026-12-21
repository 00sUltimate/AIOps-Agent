package com.ultimate00s.aiops.agent.llm;

import java.util.List;

public interface LlmClient {

    /**
     * 한 턴을 요청한다. 요청 타임아웃은 {@link LlmTimeoutException}, 그 밖의 HTTP · 형식 오류는 다른 런타임 예외로 낸다.
     */
    ChatResponse chat(List<ChatMessage> messages, List<ToolSpec> tools);
}
