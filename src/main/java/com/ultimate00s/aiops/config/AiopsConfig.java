package com.ultimate00s.aiops.config;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.BindHandler;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.handler.NoUnboundElementsBindHandler;
import org.springframework.boot.context.properties.source.UnboundElementsSourceFilter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

@Configuration
@EnableConfigurationProperties(AiopsProperties.class)
public class AiopsConfig {

    // 정책의 키 오타 (예 asg-name) 는 조용히 무시되면 ASG 제한이 풀린다 — 모르는 키가 있으면 기동을 거부한다.
    // aiops 전체에 ignoreUnknownFields=false 를 걸면 다른 클래스가 읽는 aiops.console 등이 거부돼 정책 절만 검사한다.
    AiopsConfig(Environment environment) {
        Binder.get(environment).bind("aiops.policy", Bindable.of(AiopsProperties.Policy.class),
                new NoUnboundElementsBindHandler(BindHandler.DEFAULT, new UnboundElementsSourceFilter()));
    }

    // 판단 요청은 LLM · AWS 호출로 오래 막힐 수 있어 요청마다 가상 스레드로 돌린다. 종료 시 컨테이너가 close 한다.
    @Bean
    ExecutorService incidentExecutor() {
        return Executors.newVirtualThreadPerTaskExecutor();
    }
}
