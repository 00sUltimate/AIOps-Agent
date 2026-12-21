package com.ultimate00s.aiops.decision.application;

import com.ultimate00s.aiops.config.BusinessException;
import com.ultimate00s.aiops.config.ErrorCode;
import com.ultimate00s.aiops.decision.domain.Decision;
import com.ultimate00s.aiops.decision.domain.DecisionRepository;
import com.ultimate00s.aiops.decision.domain.DecisionRepository.Search;
import com.ultimate00s.aiops.decision.domain.DecisionRepository.Facets;
import com.ultimate00s.aiops.decision.domain.DecisionRepository.OutcomeCounts;
import com.ultimate00s.aiops.decision.domain.DecisionRepository.SearchResult;
import com.ultimate00s.aiops.decision.domain.Outcome;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Service;

@Service
public class DecisionQueryService {

    static final String NEEDS_CHECK = "NEEDS_CHECK";

    private final DecisionRepository repository;
    private final Clock clock;

    DecisionQueryService(DecisionRepository repository, Clock clock) {
        this.repository = repository;
        this.clock = clock;
    }

    public DecisionList list(int hours, String outcome, String resource, String event, String q, int page, int size) {
        Instant from = clock.instant().minus(Duration.ofHours(hours));
        SearchResult result = repository.search(new Search(from, parseOutcomes(outcome),
                blankToNull(resource), blankToNull(event), blankToNull(q), page, size));
        List<Item> items = result.items().stream().map(Item::of).toList();
        return new DecisionList(items, page, size, result.total(), repository.counts(from), repository.facets(from));
    }

    public Decision get(String id) {
        return repository.findById(id).orElseThrow(() ->
                new BusinessException(ErrorCode.ERR_DECISION_NOT_FOUND, "판단 기록을 찾을 수 없습니다: " + id));
    }

    private static Set<Outcome> parseOutcomes(String outcome) {
        String value = blankToNull(outcome);
        if (value == null) {
            return null;
        }
        if (NEEDS_CHECK.equals(value)) {
            return Set.of(Outcome.POLICY_BLOCKED, Outcome.EXECUTION_FAILED, Outcome.PENDING_APPROVAL);
        }
        try {
            return Set.of(Outcome.valueOf(value));
        } catch (IllegalArgumentException e) {
            throw new BusinessException(ErrorCode.ERR_VALIDATION, "알 수 없는 outcome 입니다: " + value);
        }
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    public record Item(String id, Instant decidedAt, String eventTitle, String resource, String decisionTitle,
            String reasonSummary, Outcome outcome, Long durationMs) {
        static Item of(Decision d) {
            return new Item(d.id(), d.decidedAt(), d.eventTitle(), d.resource(), d.decisionTitle(),
                    d.reasonSummary(), d.outcome(), d.durationMs());
        }
    }

    public record DecisionList(List<Item> items, int page, int size, long total, OutcomeCounts summary,
            Facets facets) {
    }
}
