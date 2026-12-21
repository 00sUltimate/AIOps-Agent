package com.ultimate00s.aiops.config;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ClockConfig {

    // 기간 계산의 현재 시각을 테스트에서 고정할 수 있게 빈으로 둔다.
    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
