package com.ultimate00s.aiops.agent.tool;

import static org.springframework.data.mongodb.core.query.Criteria.where;

import com.ultimate00s.aiops.agent.Redactor;
import com.ultimate00s.aiops.agent.cloud.CloudGateway;
import com.ultimate00s.aiops.agent.llm.ToolSpec;
import com.ultimate00s.aiops.agent.policy.ActionType;
import com.ultimate00s.aiops.config.AiopsProperties;
import com.ultimate00s.aiops.decision.domain.Decision;
import com.ultimate00s.aiops.decision.domain.DecisionRepository;
import com.ultimate00s.aiops.decision.domain.Outcome;
import com.ultimate00s.aiops.trigger.domain.MetricsClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 모델이 부를 수 있는 읽기 전용 도구 (L1) 와 그 실행. 인자는 모델 출력이라 모두 검증한다.
 * 결과는 JSON 문자열이며 비밀 가림을 거친 뒤 {@value #RESULT_MAX} 자에서 자른다. 오류는 삼키지 않고 로그를 남긴 뒤 {"error": ...} 로 돌려준다.
 */
@Component
public class AgentTools {

    public static final String SUBMIT_DECISION = "submit_decision";
    static final int RESULT_MAX = 4_000;
    static final int PROMQL_MAX = 1_000;
    static final String NOT_CONFIGURED = "설정되지 않음";

    private static final Logger log = LoggerFactory.getLogger(AgentTools.class);
    private static final Duration STEP = Duration.ofSeconds(60);
    // shortcut: 최근 기록에 AI 판단 중인 것이 20건을 넘게 섞이면 limit 보다 적게 돌려준다, 그런 양이 보이면 조회 조건으로 거른다
    private static final int PENDING_AI_SPARE = 20;

    private final AiopsProperties props;
    private final MetricsClient metrics;
    private final CloudGateway cloud;
    private final MongoTemplate mongo;
    private final DecisionRepository decisions;
    private final JsonMapper json;
    private final Clock clock;

    public AgentTools(AiopsProperties props, MetricsClient metrics, CloudGateway cloud, MongoTemplate mongo,
            DecisionRepository decisions, JsonMapper json, Clock clock) {
        this.props = props;
        this.metrics = metrics;
        this.cloud = cloud;
        this.mongo = mongo;
        this.decisions = decisions;
        this.json = json;
        this.clock = clock;
    }

    /** 모델 입력이 잘못된 경우 — 모델에 그대로 알려 다시 고르게 한다. */
    private static final class BadInput extends RuntimeException {
        BadInput(String message) {
            super(message);
        }
    }

    public List<ToolSpec> specs() {
        return SPECS;
    }

    public String execute(String name, String arguments) {
        try {
            JsonNode args = StringUtils.hasText(arguments) ? json.readTree(arguments) : json.createObjectNode();
            if (!args.isObject()) {
                throw new BadInput("인자는 JSON 객체여야 합니다");
            }
            String raw = switch (name) {
                case "query_metrics" -> queryMetrics(args);
                case "query_logs" -> queryLogs(args);
                case "describe_ecs_service" -> describeEcsService();
                case "describe_ecs_scaling" -> describeEcsScaling();
                case "describe_asg" -> describeAsg(args);
                case "describe_target_health" -> describeTargetHealth();
                case "list_recent_decisions" -> listRecentDecisions(args);
                default -> throw new BadInput("알 수 없는 도구: " + name);
            };
            // 자르기 전에 가린다 — 잘려 닫는 따옴표를 잃은 값도 키 패턴이 잡도록.
            String result = Redactor.redact(raw);
            return result.length() <= RESULT_MAX ? result : result.substring(0, RESULT_MAX);
        } catch (BadInput e) {
            log.info("도구 입력 거부: tool={}, reason={}", name, e.getMessage());
            return error(e.getMessage());
        } catch (JacksonException e) {
            log.info("도구 인자 JSON 파싱 실패: tool={}", name);
            return error("인자가 올바른 JSON 이 아닙니다");
        } catch (RuntimeException e) {
            log.warn("도구 실행 실패: tool={}", name, e);
            return error(e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    private String queryMetrics(JsonNode args) {
        String promql = requiredString(args, "promql");
        if (promql.length() > PROMQL_MAX) {
            throw new BadInput("promql 은 " + PROMQL_MAX + "자 이하여야 합니다");
        }
        Integer minutes = optionalInt(args, "minutes", 1, 120);
        if (minutes == null) {
            return write(metrics.instant(promql));
        }
        Instant end = clock.instant();
        return write(metrics.range(promql, end.minus(Duration.ofMinutes(minutes)), end, STEP));
    }

    private String queryLogs(JsonNode args) {
        Integer minutes = optionalInt(args, "minutes", 1, 120);
        if (minutes == null) {
            throw new BadInput("minutes 는 필수입니다");
        }
        Integer limit = optionalInt(args, "limit", 1, 50);
        String timeField = props.logs().timeField();
        Criteria c = where(timeField).gte(Date.from(clock.instant().minus(Duration.ofMinutes(minutes))));
        String level = optionalString(args, "level");
        if (level != null) {
            c = c.and("level").is(level);
        }
        String contains = optionalString(args, "contains");
        if (contains != null) {
            // 모델이 준 문자열은 정규식이 아니라 리터럴로 찾는다.
            c = c.and("message").regex(Pattern.compile(Pattern.quote(contains)));
        }
        Query q = Query.query(c).with(Sort.by(Sort.Direction.DESC, timeField)).limit(limit == null ? 20 : limit);
        // 스택은 한두 건만으로 결과 상한을 다 쓴다.
        q.fields().exclude("_id", "stack_trace");
        // 컬렉션 이름은 설정값만 쓴다 — 모델이 고르지 못한다.
        return mongo.find(q, Document.class, props.logs().collection()).stream().map(Document::toJson)
                .collect(Collectors.joining(",", "[", "]"));
    }

    private String describeEcsService() {
        var ecs = props.aws().ecs();
        if (!ecs.configured()) {
            return error(NOT_CONFIGURED);
        }
        return write(cloud.describeEcsService(ecs.cluster(), ecs.service()));
    }

    private String describeEcsScaling() {
        var ecs = props.aws().ecs();
        if (!ecs.configured()) {
            return error(NOT_CONFIGURED);
        }
        return write(cloud.describeEcsScaling(ecs.cluster(), ecs.service()));
    }

    private String describeAsg(JsonNode args) {
        List<String> allowed = props.aws().asg().names();
        if (allowed.isEmpty()) {
            return error(NOT_CONFIGURED);
        }
        String name = requiredString(args, "name");
        if (!allowed.contains(name)) {
            throw new BadInput("허용 목록에 없는 ASG 입니다. 허용: " + allowed);
        }
        return write(cloud.describeAsg(name));
    }

    private String describeTargetHealth() {
        String arn = props.aws().targetGroupArn();
        if (!StringUtils.hasText(arn)) {
            return error(NOT_CONFIGURED);
        }
        return write(cloud.describeTargetHealth(arn));
    }

    private String listRecentDecisions(JsonNode args) {
        Integer requested = optionalInt(args, "limit", 1, 10);
        int limit = requested == null ? 5 : requested;
        List<Decision> items = decisions.search(new DecisionRepository.Search(Instant.EPOCH, null, null, null, null,
                1, limit + PENDING_AI_SPARE)).items();
        // AI 가 판단 중인 기록 (자기 자신 포함) 을 조치가 진행 중인 것으로 읽지 않게 뺀다.
        return write(items.stream().filter(d -> d.outcome() != Outcome.IN_PROGRESS || d.decidedBy() != null)
                .limit(limit).map(d -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", d.id());
            m.put("decidedAt", d.decidedAt().toString());
            m.put("target", d.target());
            m.put("eventTitle", d.eventTitle());
            m.put("decisionTitle", d.decisionTitle());
            m.put("action", d.action() == null ? null : d.action().type());
            m.put("outcome", d.outcome());
            return m;
        }).toList());
    }

    private String write(Object value) {
        return json.writeValueAsString(value);
    }

    private String error(String message) {
        return write(Map.of("error", message));
    }

    private static String requiredString(JsonNode args, String key) {
        String v = optionalString(args, key);
        if (v == null) {
            throw new BadInput(key + " 는 필수 문자열입니다");
        }
        return v;
    }

    private static String optionalString(JsonNode args, String key) {
        JsonNode v = args.path(key);
        if (v.isMissingNode() || v.isNull()) {
            return null;
        }
        if (!v.isString() || v.stringValue().isBlank() || v.stringValue().length() > PROMQL_MAX) {
            throw new BadInput(key + " 는 1~" + PROMQL_MAX + "자 문자열이어야 합니다");
        }
        return v.stringValue();
    }

    private static Integer optionalInt(JsonNode args, String key, int min, int max) {
        JsonNode v = args.path(key);
        if (v.isMissingNode() || v.isNull()) {
            return null;
        }
        if (!v.isInt() || v.intValue() < min || v.intValue() > max) {
            throw new BadInput(key + " 는 " + min + "~" + max + " 정수여야 합니다");
        }
        return v.intValue();
    }

    private static Map<String, Object> schema(Map<String, Object> properties, List<String> required) {
        return Map.of("type", "object", "properties", properties, "required", required);
    }

    private static Map<String, Object> prop(String type, String description) {
        return Map.of("type", type, "description", description);
    }

    private static final List<ToolSpec> SPECS = List.of(
            new ToolSpec("query_metrics", "Prometheus 에 PromQL 을 조회한다. minutes 가 없으면 instant, 있으면 최근 N분 range (step 60s).",
                    schema(Map.of("promql", prop("string", "PromQL (1,000자 이하)"),
                            "minutes", prop("integer", "1~120, 생략하면 instant")), List.of("promql"))),
            new ToolSpec("query_logs", "애플리케이션 로그 (MongoDB) 에서 최근 N분 로그를 최신순으로 읽는다. 예외 요약은 message 에 들어 있다.",
                    schema(Map.of("minutes", prop("integer", "1~120"),
                            "level", prop("string", "로그 레벨 일치 (예 ERROR)"),
                            "contains", prop("string", "message 부분 일치 (리터럴)"),
                            "limit", prop("integer", "1~50, 기본 20")), List.of("minutes"))),
            new ToolSpec("describe_ecs_service", "설정된 ECS 서비스의 desired · running · pending 수와 진행 중 배포 여부.",
                    schema(Map.of(), List.of())),
            new ToolSpec("describe_ecs_scaling", "설정된 ECS 서비스 오토 스케일링의 최소 · 최대 태스크 수.",
                    schema(Map.of(), List.of())),
            new ToolSpec("describe_asg", "허용 목록 안 Auto Scaling 그룹의 min · max · desired 와 인스턴스 상태.",
                    schema(Map.of("name", prop("string", "ASG 이름 (허용 목록 안)")), List.of("name"))),
            new ToolSpec("describe_target_health", "설정된 ALB 대상 그룹의 대상별 상태.", schema(Map.of(), List.of())),
            new ToolSpec("list_recent_decisions", "최근 판단 기록 요약 (최신순).",
                    schema(Map.of("limit", prop("integer", "1~10, 기본 5")), List.of())),
            new ToolSpec(SUBMIT_DECISION, "최종 판단을 제출하고 대화를 끝낸다. 반드시 마지막에 한 번 호출한다.",
                    schema(Map.of(
                            "diagnosis", Map.of("type", "string", "enum", SubmittedDecision.DIAGNOSES),
                            "action", Map.of("type", "string", "enum", Arrays.stream(ActionType.values())
                                    .map(ActionType::name).toList()),
                            "params", Map.of("type", "object", "description",
                                    "ECS_SET_MAX {maxCapacity} · ECS_STOP_TASK {taskArn} · ASG_SET_DESIRED "
                                            + "{name, desiredCapacity} · EC2_REBOOT {instanceId} · PROPOSE_CHANGE "
                                            + "{description} · NO_ACTION {}"),
                            "decisionTitle", prop("string", "판단 한 줄 (한국어, 200자 이하)"),
                            "reasonSummary", prop("string", "근거 요약 (한국어, 200자 이하)"),
                            "summary", prop("string", "판단 요약 문장 (한국어, 2,000자 이하)"),
                            "confidence", prop("number", "0~1"),
                            "evidence", Map.of("type", "array", "maxItems", 10, "items", schema(Map.of(
                                    "name", prop("string", "지표 이름"), "value", prop("string", "표시용 값 (예 89%)"),
                                    "note", prop("string", "비고 (예 임계치 70%)"),
                                    "breached", prop("boolean", "임계치 초과 여부")), List.of("name", "value"))),
                            "evidenceNote", prop("string", "근거 보충 설명"),
                            "alternatives", Map.of("type", "array", "maxItems", 5, "items", schema(Map.of(
                                    "title", prop("string", "대안"), "description", prop("string", "설명")),
                                    List.of("title")))),
                            List.of("diagnosis", "action", "params", "decisionTitle", "reasonSummary", "summary",
                                    "confidence"))));
}
