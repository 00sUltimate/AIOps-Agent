package com.ultimate00s.aiops.config;

import org.springframework.http.HttpStatus;

public enum ErrorCode {
    ERR_DECISION_NOT_FOUND(HttpStatus.NOT_FOUND),
    ERR_VALIDATION(HttpStatus.BAD_REQUEST),
    ERR_UNAUTHORIZED(HttpStatus.UNAUTHORIZED),
    ERR_METRICS_UNAVAILABLE(HttpStatus.BAD_GATEWAY);

    private final HttpStatus status;

    ErrorCode(HttpStatus status) {
        this.status = status;
    }

    public HttpStatus status() {
        return status;
    }
}
