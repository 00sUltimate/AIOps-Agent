package com.ultimate00s.aiops.trigger.domain;

/**
 * OPEN 이벤트 하나당 한 번 호출되는 판단 요청. 별도 실행기에서 불린다.
 * 구현은 판단이 끝나면 이벤트 상태를 {@link EventRepository} 로 닫아야 한다.
 */
public interface IncidentHandler {

    void handle(IncidentEvent event);
}
