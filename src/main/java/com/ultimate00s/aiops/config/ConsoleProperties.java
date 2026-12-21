package com.ultimate00s.aiops.config;

import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

// 비밀번호는 기본값이 없다 — 비어 있으면 바인딩 검증에서 기동이 실패한다.
@Validated
@ConfigurationProperties("aiops.console")
public record ConsoleProperties(@NotBlank String username, @NotBlank String password) {

    // 기본 toString 은 비밀번호를 그대로 찍는다.
    @Override
    public String toString() {
        return "ConsoleProperties[username=%s, password=***]".formatted(username);
    }
}
