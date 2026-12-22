package com.ultimate00s.aiops.trigger.presentation;

import com.ultimate00s.aiops.config.AiopsProperties;
import com.ultimate00s.aiops.trigger.application.TriggerStatusService;
import com.ultimate00s.aiops.trigger.application.TriggerStatusService.Status;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/aiops")
class TriggerStatusController {

    private final TriggerStatusService service;
    private final AiopsProperties props;

    TriggerStatusController(TriggerStatusService service, AiopsProperties props) {
        this.service = service;
        this.props = props;
    }

    @GetMapping("/status")
    Status status() throws InterruptedException {
        return service.status();
    }

    // policy 절만 내린다 — 접속 정보 · 비밀값 (prometheus · llm · webhook · aws) 은 다른 절에 있다.
    @GetMapping("/policy")
    AiopsProperties.Policy policy() {
        return props.policy();
    }
}
