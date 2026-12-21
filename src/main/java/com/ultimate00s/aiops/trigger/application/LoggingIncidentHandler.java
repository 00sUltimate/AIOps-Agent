package com.ultimate00s.aiops.trigger.application;

import com.ultimate00s.aiops.trigger.domain.EventRepository;
import com.ultimate00s.aiops.trigger.domain.IncidentEvent;
import com.ultimate00s.aiops.trigger.domain.IncidentHandler;
import java.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

// 임시 구현 — 에이전트 코어가 이 클래스를 실제 구현으로 대체한다.
@Component
class LoggingIncidentHandler implements IncidentHandler {

    private static final Logger log = LoggerFactory.getLogger(LoggingIncidentHandler.class);

    private final EventRepository events;
    private final Clock clock;

    LoggingIncidentHandler(EventRepository events, Clock clock) {
        this.events = events;
        this.clock = clock;
    }

    @Override
    public void handle(IncidentEvent event) {
        log.info("판단 요청 수신 (임시 구현, 이벤트만 닫음): id={}, target={}, title={}", event.id(), event.target(),
                event.title());
        events.close(event.id(), clock.instant());
    }
}
