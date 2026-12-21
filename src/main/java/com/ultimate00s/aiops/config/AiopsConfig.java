package com.ultimate00s.aiops.config;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(AiopsProperties.class)
public class AiopsConfig {

    // 판단 요청은 LLM · AWS 호출로 오래 막힐 수 있어 요청마다 가상 스레드로 돌린다. 종료 시 컨테이너가 close 한다.
    @Bean
    ExecutorService incidentExecutor() {
        return Executors.newVirtualThreadPerTaskExecutor();
    }
}
