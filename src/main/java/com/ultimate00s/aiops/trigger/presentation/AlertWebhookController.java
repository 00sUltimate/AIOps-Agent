package com.ultimate00s.aiops.trigger.presentation;

import com.ultimate00s.aiops.config.AiopsProperties;
import com.ultimate00s.aiops.config.BusinessException;
import com.ultimate00s.aiops.config.ErrorCode;
import com.ultimate00s.aiops.trigger.application.AlertTriggerService;
import com.ultimate00s.aiops.trigger.domain.IncidentEvent.Kind;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
class AlertWebhookController {

    private static final Logger log = LoggerFactory.getLogger(AlertWebhookController.class);

    private final byte[] expected;
    private final AlertTriggerService service;

    AlertWebhookController(AiopsProperties props, AlertTriggerService service) {
        this.expected = ("Bearer " + props.webhook().token()).getBytes(StandardCharsets.UTF_8);
        this.service = service;
    }

    // Alertmanager 본문에서 쓰는 필드만 받는다 (나머지는 무시).
    record Payload(List<Alert> alerts) {
    }

    record Alert(String status, Map<String, String> labels) {
    }

    @PostMapping("/internal/v1/alerts")
    @ResponseStatus(HttpStatus.ACCEPTED)
    void receive(@RequestHeader(name = "Authorization", required = false) String authorization,
            @RequestBody Payload payload) {
        // 상수 시간 비교. 토큰은 로그에 남기지 않는다.
        if (authorization == null
                || !MessageDigest.isEqual(authorization.getBytes(StandardCharsets.UTF_8), expected)) {
            throw new BusinessException(ErrorCode.ERR_UNAUTHORIZED, "웹훅 토큰이 올바르지 않습니다.");
        }
        Set<String> overloads = new LinkedHashSet<>();
        Set<String> scaleIns = new LinkedHashSet<>();
        for (Alert alert : payload.alerts() == null ? List.<Alert>of() : payload.alerts()) {
            String target = alert.labels() == null ? null : alert.labels().get("target");
            // notify_only 알림은 사람 알림 전용이라 판단 경로에 넣지 않는다.
            boolean notifyOnly = alert.labels() != null && "true".equals(alert.labels().get("notify_only"));
            if ("firing".equals(alert.status()) && !notifyOnly && target != null && service.knows(target)) {
                ("true".equals(alert.labels().get("scale_in")) ? scaleIns : overloads).add(target);
            } else {
                log.info("처리 대상이 아닌 알림 무시: status={}, target={}", alert.status(), target);
            }
        }
        // 한 본문에 둘이 섞이면 과부하를 먼저 처리해 축소가 물러나게 한다.
        overloads.forEach(t -> service.onFiring(t, Kind.OVERLOAD));
        scaleIns.forEach(t -> service.onFiring(t, Kind.SCALE_IN));
    }
}
