package com.ultimate00s.aiops.config;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

    @ExceptionHandler(BusinessException.class)
    public ProblemDetail handleBusiness(BusinessException e) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(e.errorCode().status(), e.getMessage());
        problem.setProperty("code", e.errorCode().name());
        return problem;
    }

    // 표준 MVC 의 400 (타입 불일치 · 범위 검증 등) 은 상위 클래스의 ProblemDetail 에 code 만 덧붙인다.
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(
            Exception ex, Object body, HttpHeaders headers, HttpStatusCode statusCode, WebRequest request) {
        ResponseEntity<Object> response = super.handleExceptionInternal(ex, body, headers, statusCode, request);
        if (statusCode.value() == 400 && response != null && response.getBody() instanceof ProblemDetail problem) {
            problem.setProperty("code", ErrorCode.ERR_VALIDATION.name());
        }
        return response;
    }
}
