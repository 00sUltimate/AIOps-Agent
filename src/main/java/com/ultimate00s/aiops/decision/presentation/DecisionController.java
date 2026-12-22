package com.ultimate00s.aiops.decision.presentation;

import com.ultimate00s.aiops.decision.application.DecisionQueryService;
import com.ultimate00s.aiops.decision.application.DecisionQueryService.DecisionDetail;
import com.ultimate00s.aiops.decision.application.DecisionQueryService.DecisionList;
import com.ultimate00s.aiops.decision.application.DecisionQueryService.MetricsRange;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/aiops/decisions")
class DecisionController {

    private final DecisionQueryService service;

    DecisionController(DecisionQueryService service) {
        this.service = service;
    }

    @GetMapping
    DecisionList list(
            @RequestParam(defaultValue = "24") @Min(1) @Max(720) int hours,
            @RequestParam(required = false) String outcome,
            @RequestParam(required = false) String resource,
            @RequestParam(required = false) String event,
            @RequestParam(required = false) String q,
            // 상한이 없으면 skip 계산이 int 로 잘려 엉뚱한 페이지가 200 으로 나간다.
            @RequestParam(defaultValue = "1") @Min(1) @Max(100000) int page,
            @RequestParam(defaultValue = "8") @Min(1) @Max(100) int size) {
        return service.list(hours, outcome, resource, event, q, page, size);
    }

    @GetMapping("/{id}")
    DecisionDetail get(@PathVariable String id) {
        return service.detail(id);
    }

    @GetMapping("/{id}/metrics")
    MetricsRange metrics(@PathVariable String id) throws InterruptedException {
        return service.metrics(id);
    }
}
