package com.ultimate00s.aiops.agent.tool;

import com.ultimate00s.aiops.agent.policy.ActionType;
import com.ultimate00s.aiops.decision.domain.Decision.Metric;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 검증을 마친 submit_decision 인자. action 은 모르는 값일 수 있다 (정책 검사가 UNKNOWN_ACTION 으로 막는다).
 * params 는 아는 조치면 필수 키만 정해진 타입으로 담고, 모르는 조치면 비어 있다.
 */
public record SubmittedDecision(String diagnosis, String action, Map<String, Object> params, String decisionTitle,
        String reasonSummary, String summary, double confidence, List<Metric> evidence, String evidenceNote,
        List<Alternative> alternatives) {

    public record Alternative(String title, String description) {
    }

    static final List<String> DIAGNOSES = List.of("WAS_SATURATION", "DB_BOTTLENECK", "CACHE_PRESSURE",
            "UNHEALTHY_TASK", "UNDERUTILIZED", "TRANSIENT", "UNKNOWN");
    static final int TITLE_MAX = 200;
    static final int TEXT_MAX = 2_000;
    static final int EVIDENCE_MAX = 10;
    static final int ALTERNATIVES_MAX = 5;
    private static final int PARAM_MAX = 300;

    public Optional<ActionType> actionType() {
        return ActionType.of(action);
    }

    public Integer intParam(String key) {
        return (Integer) params.get(key);
    }

    public String stringParam(String key) {
        return (String) params.get(key);
    }

    /** 모델 출력은 신뢰하지 않는다 — 타입 · 범위 · 필수 항목을 모두 확인하고 문자열 길이를 자른다. */
    public static SubmittedDecision parse(JsonMapper json, String arguments) {
        JsonNode root;
        try {
            root = json.readTree(arguments == null ? "" : arguments);
        } catch (JacksonException e) {
            throw new InvalidOutputException("인자가 JSON 이 아닙니다");
        }
        if (root == null || !root.isObject()) {
            throw new InvalidOutputException("인자가 객체가 아닙니다");
        }
        String diagnosis = requiredString(root, "diagnosis", TITLE_MAX);
        if (!DIAGNOSES.contains(diagnosis)) {
            throw new InvalidOutputException("모르는 diagnosis: " + diagnosis);
        }
        String action = requiredString(root, "action", TITLE_MAX);
        JsonNode confidence = root.path("confidence");
        if (!confidence.isNumber() || confidence.doubleValue() < 0 || confidence.doubleValue() > 1) {
            throw new InvalidOutputException("confidence 는 0~1 숫자여야 합니다");
        }
        Map<String, Object> params = ActionType.of(action).map(a -> params(a, root.path("params")))
                .orElse(Map.of());
        List<Metric> evidence = new ArrayList<>();
        for (JsonNode e : limited(root, "evidence", EVIDENCE_MAX)) {
            evidence.add(new Metric(optionalString(e, "name", TITLE_MAX), optionalString(e, "value", TITLE_MAX),
                    optionalString(e, "note", TITLE_MAX), e.path("breached").asBoolean(false)));
        }
        List<Alternative> alternatives = new ArrayList<>();
        for (JsonNode a : limited(root, "alternatives", ALTERNATIVES_MAX)) {
            alternatives.add(new Alternative(optionalString(a, "title", TITLE_MAX),
                    optionalString(a, "description", TEXT_MAX)));
        }
        return new SubmittedDecision(diagnosis, action, params, requiredString(root, "decisionTitle", TITLE_MAX),
                requiredString(root, "reasonSummary", TITLE_MAX), requiredString(root, "summary", TEXT_MAX),
                confidence.doubleValue(), List.copyOf(evidence), optionalString(root, "evidenceNote", TEXT_MAX),
                List.copyOf(alternatives));
    }

    private static Map<String, Object> params(ActionType action, JsonNode params) {
        Map<String, Object> out = new LinkedHashMap<>();
        switch (action) {
            case NO_ACTION -> {
            }
            case ECS_SCALE_OUT -> out.put("desiredCount", requiredInt(params, "desiredCount"));
            case ECS_STOP_TASK -> out.put("taskArn", requiredParam(params, "taskArn"));
            case ASG_SET_DESIRED -> {
                out.put("name", requiredParam(params, "name"));
                out.put("desiredCapacity", requiredInt(params, "desiredCapacity"));
            }
            case EC2_REBOOT -> out.put("instanceId", requiredParam(params, "instanceId"));
            case PROPOSE_CHANGE -> out.put("description", requiredString(params, "description", TEXT_MAX));
        }
        return out;
    }

    private static int requiredInt(JsonNode node, String key) {
        JsonNode v = node.path(key);
        if (!v.isInt()) {
            throw new InvalidOutputException("params." + key + " 는 정수여야 합니다");
        }
        return v.intValue();
    }

    // 조치 대상 식별자는 자르면 다른 값이 되므로 길면 거부한다.
    private static String requiredParam(JsonNode node, String key) {
        String v = requiredString(node, key, Integer.MAX_VALUE);
        if (v.length() > PARAM_MAX) {
            throw new InvalidOutputException("params." + key + " 가 너무 깁니다");
        }
        return v;
    }

    private static String requiredString(JsonNode node, String key, int max) {
        JsonNode v = node.path(key);
        if (!v.isString() || v.stringValue().isBlank()) {
            throw new InvalidOutputException(key + " 는 비어 있지 않은 문자열이어야 합니다");
        }
        return cut(v.stringValue(), max);
    }

    private static String optionalString(JsonNode node, String key, int max) {
        JsonNode v = node.path(key);
        if (v.isMissingNode() || v.isNull()) {
            return null;
        }
        if (!v.isString()) {
            throw new InvalidOutputException(key + " 는 문자열이어야 합니다");
        }
        return cut(v.stringValue(), max);
    }

    private static List<JsonNode> limited(JsonNode root, String key, int max) {
        JsonNode v = root.path(key);
        if (v.isMissingNode() || v.isNull()) {
            return List.of();
        }
        if (!v.isArray()) {
            throw new InvalidOutputException(key + " 는 배열이어야 합니다");
        }
        List<JsonNode> out = new ArrayList<>();
        for (JsonNode item : v) {
            if (!item.isObject()) {
                throw new InvalidOutputException(key + " 의 항목은 객체여야 합니다");
            }
            if (out.size() < max) {
                out.add(item);
            }
        }
        return out;
    }

    static String cut(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
