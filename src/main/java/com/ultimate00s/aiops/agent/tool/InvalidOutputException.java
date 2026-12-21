package com.ultimate00s.aiops.agent.tool;

/** submit_decision 인자가 계약을 어겼다 (aiError INVALID_OUTPUT). */
public class InvalidOutputException extends RuntimeException {

    public InvalidOutputException(String message) {
        super(message);
    }
}
