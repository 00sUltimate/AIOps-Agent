package com.ultimate00s.aiops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sun.net.httpserver.HttpServer;
import com.ultimate00s.aiops.config.AiopsProperties;
import com.ultimate00s.aiops.decision.domain.Decision;
import com.ultimate00s.aiops.decision.domain.Decision.DecidedBy;
import com.ultimate00s.aiops.decision.domain.Decision.Mode;
import com.ultimate00s.aiops.decision.domain.DecisionRepository;
import com.ultimate00s.aiops.decision.domain.Outcome;
import com.ultimate00s.aiops.trigger.domain.IncidentEvent;
import com.ultimate00s.aiops.trigger.domain.RuleResult;
import com.ultimate00s.aiops.trigger.domain.Severity;
import com.ultimate00s.aiops.trigger.domain.Unit;
import jakarta.servlet.Filter;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;

// 실제 PrometheusMetricsClient 가 스텁 HTTP 서버를 부르게 해 query · query_range 의 요청 인자와 응답 파싱을 함께 검증한다.
@Testcontainers
@SpringBootTest(properties = {"aiops.console.password=test-password", "aiops.webhook.token=test-token",
        "aiops.llm.base-url=http://llm-gateway.invalid/v1", "aiops.llm.api-key=test-llm-api-key",
        "aiops.llm.model=test-model",
        // 기본 정책에는 alert-only 대상이 없어 테스트용으로 하나 둔다.
        "aiops.policy.targets[nginx\\:db-proxy].resource=Nginx",
        "aiops.policy.targets[nginx\\:db-proxy].alert-only=true"})
class ConsoleApiTests {

    @Container
    @ServiceConnection
    static final MongoDBContainer MONGO = new MongoDBContainer("mongo:7");

    static final String BASIC = "Basic " + java.util.Base64.getEncoder().encodeToString("admin:test-password".getBytes());
    static final String WAS = "ecs:was-api";

    static final StubPrometheus PROMETHEUS = new StubPrometheus();

    @DynamicPropertySource
    static void prometheus(DynamicPropertyRegistry registry) {
        registry.add("aiops.prometheus.base-url", PROMETHEUS::baseUrl);
    }

    @AfterAll
    static void stopPrometheus() {
        PROMETHEUS.server.stop(0);
    }

    @Autowired WebApplicationContext context;
    @Autowired @Qualifier("springSecurityFilterChain") Filter securityFilterChain;
    @Autowired DecisionRepository decisions;
    @Autowired MongoTemplate mongo;
    @Autowired AiopsProperties props;

    MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(securityFilterChain).build();
        mongo.remove(new Query(), Decision.class);
        mongo.remove(new Query(), IncidentEvent.class);
        mongo.remove(new Query(), "aiops_counters");
        PROMETHEUS.reset();
    }

    String promql(String target, String rule) {
        return props.policy().targets().get(target).rules().get(rule).promql();
    }

    ResultActions call(String url) throws Exception {
        return mvc.perform(get(url).header("Authorization", BASIC));
    }

    Decision saveDecision(String id, String eventId, String target, Instant at) {
        return decisions.insert(new Decision(id, eventId, at, "e", target, "ECS / WAS", "ap-northeast-2", "t",
                "근거", "요약", Outcome.NO_ACTION, Mode.DRY_RUN, DecidedBy.AI, 1000L, null, null, null, null, null,
                null, null, null, null));
    }

    long stored() {
        return mongo.count(new Query(), Decision.class) + mongo.count(new Query(), IncidentEvent.class)
                + mongo.count(new Query(), "aiops_counters");
    }

    // --- status ---

    @Test
    void statusReadsEveryRuleNowAndMarksOnlyFailedTargetStale() throws Exception {
        PROMETHEUS.vector(promql(WAS, "cpu_high"), "0.89");
        PROMETHEUS.fail(promql(WAS, "error_5xx"));
        PROMETHEUS.vector(promql("postgres:main", "conn_high"), "0.5");

        String was = "$.targets[?(@.target == 'ecs:was-api')]";
        String pg = "$.targets[?(@.target == 'postgres:main')]";
        call("/api/v1/aiops/status").andExpect(status().isOk())
                .andExpect(jsonPath("$.mode").value("DRY_RUN"))
                .andExpect(jsonPath("$.checkedAt").isNotEmpty())
                .andExpect(jsonPath("$.targets", hasSize(5)))
                .andExpect(jsonPath(was + ".resource", contains("ECS / WAS")))
                .andExpect(jsonPath(was + ".stale", contains(true)))
                .andExpect(jsonPath(was + ".rules[?(@.name == 'cpu_high')].value", contains(0.89)))
                .andExpect(jsonPath(was + ".rules[?(@.name == 'cpu_high')].breached", contains(true)))
                .andExpect(jsonPath(was + ".rules[?(@.name == 'cpu_high')].title", contains("WAS CPU 임계치 초과")))
                .andExpect(jsonPath(was + ".rules[?(@.name == 'cpu_high')].threshold", contains(0.2)))
                .andExpect(jsonPath(was + ".rules[?(@.name == 'cpu_high')].unit", contains("PERCENT")))
                .andExpect(jsonPath(was + ".rules[?(@.name == 'error_5xx')].value", contains(nullValue())))
                .andExpect(jsonPath(was + ".rules[?(@.name == 'error_5xx')].severity", contains("CRITICAL")))
                .andExpect(jsonPath(was + ".rules[?(@.name == 'p95_high')].value", contains(nullValue())))
                .andExpect(jsonPath(pg + ".stale", contains(false)))
                .andExpect(jsonPath(pg + ".rules[0].value", contains(0.5)))
                .andExpect(jsonPath(pg + ".rules[0].breached", contains(false)))
                .andExpect(jsonPath("$.targets[?(@.target == 'nginx:db-proxy')].alertOnly", contains(true)))
                .andExpect(jsonPath("$.targets[?(@.target == 'nginx:db-proxy')].rules[*]", hasSize(0)));
        assertThat(PROMETHEUS.paths).containsOnly("/api/v1/query").hasSize(7);
    }

    @Test
    void statusDoesNotCreateEventsOrDecisions() throws Exception {
        // 모든 규칙이 크게 넘어도 status 는 조회만 한다 — 웹훅 경로라면 이벤트 · 판단이 생겼을 값이다.
        props.policy().targets().forEach((t, target) -> target.rules().values()
                .forEach(r -> PROMETHEUS.vector(r.promql(), "100")));
        call("/api/v1/aiops/status").andExpect(status().isOk());
        assertThat(stored()).isZero();
    }

    @Test
    void statusRendersNonFiniteValueAsNullAndKeepsBreached() throws Exception {
        PROMETHEUS.vector(promql(WAS, "cpu_high"), "+Inf");
        PROMETHEUS.vector(promql(WAS, "p95_high"), "-Inf");
        String was = "$.targets[?(@.target == 'ecs:was-api')]";
        String body = call("/api/v1/aiops/status").andExpect(status().isOk())
                .andExpect(jsonPath(was + ".stale", contains(false)))
                .andExpect(jsonPath(was + ".rules[?(@.name == 'cpu_high')].value", contains(nullValue())))
                .andExpect(jsonPath(was + ".rules[?(@.name == 'cpu_high')].breached", contains(true)))
                .andExpect(jsonPath(was + ".rules[?(@.name == 'p95_high')].value", contains(nullValue())))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body).doesNotContain("Infinity", "NaN");
    }

    // --- policy ---

    @Test
    void policyReturnsSettingsWithoutConnectionInfoOrSecrets() throws Exception {
        String body = call("/api/v1/aiops/policy").andExpect(status().isOk())
                .andExpect(jsonPath("$.aiCallsPerHourLimit").value(20))
                .andExpect(jsonPath("$.minConfidence").value(0.6))
                .andExpect(jsonPath("$.activeDecisionWindow").value("PT15M"))
                .andExpect(jsonPath("$.rejudgeSuppressWindow").value("PT30M"))
                .andExpect(jsonPath("$.rejudgeScoreMargin").value(0.1))
                .andExpect(jsonPath("$.verifyDelay").value("PT2M"))
                .andExpect(jsonPath("$.targets['ecs:was-api'].resource").value("ECS / WAS"))
                .andExpect(jsonPath("$.targets['ecs:was-api'].alertOnly").value(false))
                .andExpect(jsonPath("$.targets['ecs:was-api'].cooldown").value("PT5M"))
                .andExpect(jsonPath("$.targets['ecs:was-api'].verifyDelay").value("PT8M"))
                .andExpect(jsonPath("$.targets['ecs:was-api'].rules.cpu_high.title").value("WAS CPU 임계치 초과"))
                .andExpect(jsonPath("$.targets['ecs:was-api'].rules.cpu_high.threshold").value(0.2))
                .andExpect(jsonPath("$.targets['ecs:was-api'].rules.cpu_high.weight").value(1.0))
                .andExpect(jsonPath("$.targets['ecs:was-api'].rules.cpu_high.severity").value("CRITICAL"))
                .andExpect(jsonPath("$.targets['ecs:was-api'].rules.cpu_high.unit").value("PERCENT"))
                .andExpect(jsonPath("$.targets['nginx:db-proxy'].alertOnly").value(true))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body).doesNotContain("test-token", "test-password", "test-llm-api-key", "llm-gateway.invalid",
                PROMETHEUS.baseUrl(), "127.0.0.1", "baseUrl", "apiKey", "password", "token");
    }

    // --- detail trigger ---

    @Test
    void detailAddsTriggerFromStoredEventAndKeepsExistingFields() throws Exception {
        Instant opened = Instant.parse("2026-12-21T05:30:00Z");
        mongo.insert(new IncidentEvent("EVT-1", WAS, "ECS / WAS", "WAS CPU 임계치 초과",
                List.of(new RuleResult("cpu_high", "WAS CPU 임계치 초과", 0.91, 0.7, Severity.WARNING, Unit.PERCENT, true),
                        new RuleResult("p95_high", "WAS 응답 지연 상승", null, 0.8, Severity.WARNING, Unit.SECONDS, false)),
                1.3, IncidentEvent.Status.CLOSED, null, opened, opened, opened.plusSeconds(60), null,
                null));
        saveDecision("DEC-T", "EVT-1", WAS, opened.plusSeconds(5));

        call("/api/v1/aiops/decisions/DEC-T").andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("DEC-T"))
                .andExpect(jsonPath("$.eventId").value("EVT-1"))
                .andExpect(jsonPath("$.outcome").value("NO_ACTION"))
                .andExpect(jsonPath("$.decision").doesNotExist())
                .andExpect(jsonPath("$.trigger.eventId").value("EVT-1"))
                .andExpect(jsonPath("$.trigger.score").value(1.3))
                .andExpect(jsonPath("$.trigger.status").value("CLOSED"))
                .andExpect(jsonPath("$.trigger.openedAt").value("2026-12-21T05:30:00Z"))
                .andExpect(jsonPath("$.trigger.rules[0].name").value("cpu_high"))
                .andExpect(jsonPath("$.trigger.rules[0].value").value(0.91))
                .andExpect(jsonPath("$.trigger.rules[0].threshold").value(0.7))
                .andExpect(jsonPath("$.trigger.rules[0].breached").value(true))
                .andExpect(jsonPath("$.trigger.rules[1].value").value(nullValue()));
    }

    @Test
    void scaleInDecisionShowsKindAndScaleInRuleSeries() throws Exception {
        Instant opened = Instant.now().minus(2, ChronoUnit.HOURS);
        mongo.insert(new IncidentEvent("EVT-IN", "redis:main", "Redis / Sentinel", "저사용", List.of(), 0,
                IncidentEvent.Status.CLOSED, null, opened, opened, opened, null, IncidentEvent.Kind.SCALE_IN));
        saveDecision("DEC-IN", "EVT-IN", "redis:main", opened);
        call("/api/v1/aiops/decisions/DEC-IN").andExpect(status().isOk())
                .andExpect(jsonPath("$.trigger.kind").value("SCALE_IN"));
        call("/api/v1/aiops/decisions/DEC-IN/metrics").andExpect(status().isOk())
                .andExpect(jsonPath("$.series[*].name", contains("cpu_sum", "repl_lag")));
        call("/api/v1/aiops/policy").andExpect(status().isOk())
                .andExpect(jsonPath("$.targets['redis:main'].scaleInRules.cpu_sum.threshold").value(0.4));
    }

    @Test
    void detailTriggerRendersNonFiniteScoreAndValuesAsNull() throws Exception {
        Instant opened = Instant.parse("2026-12-21T05:30:00Z");
        mongo.insert(new IncidentEvent("EVT-INF", WAS, "ECS / WAS", "WAS CPU 임계치 초과",
                List.of(new RuleResult("cpu_high", "WAS CPU 임계치 초과", Double.POSITIVE_INFINITY, 0.7,
                        Severity.WARNING, Unit.PERCENT, true)),
                Double.POSITIVE_INFINITY, IncidentEvent.Status.CLOSED, null, opened, opened, opened, null, null));
        saveDecision("DEC-INF", "EVT-INF", WAS, opened.plusSeconds(5));
        String body = call("/api/v1/aiops/decisions/DEC-INF").andExpect(status().isOk())
                .andExpect(jsonPath("$.trigger.eventId").value("EVT-INF"))
                .andExpect(jsonPath("$.trigger.score").value(nullValue()))
                .andExpect(jsonPath("$.trigger.rules[0].value").value(nullValue()))
                .andExpect(jsonPath("$.trigger.rules[0].breached").value(true))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body).doesNotContain("Infinity");
        // 저장값은 그대로다.
        assertThat(mongo.findById("EVT-INF", IncidentEvent.class).score()).isEqualTo(Double.POSITIVE_INFINITY);
    }

    @Test
    void detailTriggerIsNullWithoutEventIdOrEvent() throws Exception {
        saveDecision("DEC-NOEVT", null, WAS, Instant.now());
        saveDecision("DEC-GONE", "EVT-MISSING", WAS, Instant.now());
        call("/api/v1/aiops/decisions/DEC-NOEVT").andExpect(status().isOk())
                .andExpect(jsonPath("$.trigger").value(nullValue()));
        call("/api/v1/aiops/decisions/DEC-GONE").andExpect(status().isOk())
                .andExpect(jsonPath("$.trigger").value(nullValue()));
    }

    // --- metrics ---

    @Test
    void metricsQueriesRangeAroundDecisionAndParsesPoints() throws Exception {
        Instant at = Instant.now().minus(2, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);
        long from = at.minusSeconds(1800).getEpochSecond();
        long to = at.plusSeconds(900).getEpochSecond();
        saveDecision("DEC-M", null, WAS, at);
        PROMETHEUS.matrix(promql(WAS, "cpu_high"), "[[" + from + ",\"0.5\"],[" + (from + 60) + ",\"NaN\"],["
                + (from + 120) + ",\"+Inf\"]]");
        long before = stored();

        call("/api/v1/aiops/decisions/DEC-M/metrics").andExpect(status().isOk())
                .andExpect(jsonPath("$.from").value(Instant.ofEpochSecond(from).toString()))
                .andExpect(jsonPath("$.to").value(Instant.ofEpochSecond(to).toString()))
                .andExpect(jsonPath("$.stepSec").value(60))
                .andExpect(jsonPath("$.series", hasSize(3)))
                .andExpect(jsonPath("$.series[?(@.name == 'cpu_high')].title", contains("WAS CPU 임계치 초과")))
                .andExpect(jsonPath("$.series[?(@.name == 'cpu_high')].unit", contains("PERCENT")))
                .andExpect(jsonPath("$.series[?(@.name == 'cpu_high')].threshold", contains(0.2)))
                .andExpect(jsonPath("$.series[?(@.name == 'cpu_high')].points[0][0]", contains((int) from)))
                .andExpect(jsonPath("$.series[?(@.name == 'cpu_high')].points[0][1]", contains(0.5)))
                .andExpect(jsonPath("$.series[?(@.name == 'cpu_high')].points[1][1]", contains(nullValue())))
                .andExpect(jsonPath("$.series[?(@.name == 'cpu_high')].points[2][1]", contains(nullValue())))
                .andExpect(jsonPath("$.series[?(@.name == 'p95_high')].points[*]", hasSize(0)));

        assertThat(PROMETHEUS.paths).containsOnly("/api/v1/query_range").hasSize(3);
        Map<String, String> cpu = PROMETHEUS.requests.stream()
                .filter(r -> promql(WAS, "cpu_high").equals(r.get("query"))).findFirst().orElseThrow();
        assertThat(cpu).containsEntry("start", String.valueOf(from)).containsEntry("end", String.valueOf(to))
                .containsEntry("step", "60");
        assertThat(stored()).isEqualTo(before);
    }

    @Test
    void metricsWindowEndsAtNowForRecentDecision() throws Exception {
        Instant at = Instant.now().minus(5, ChronoUnit.MINUTES);
        saveDecision("DEC-RECENT", null, WAS, at);
        call("/api/v1/aiops/decisions/DEC-RECENT/metrics").andExpect(status().isOk());
        Map<String, String> request = PROMETHEUS.requests.get(0);
        long start = Long.parseLong(request.get("start"));
        long end = Long.parseLong(request.get("end"));
        assertThat(start).isEqualTo(at.getEpochSecond() - 1800);
        assertThat(end).isLessThanOrEqualTo(Instant.now().getEpochSecond())
                .isLessThan(at.plusSeconds(900).getEpochSecond());
        // 응답의 창도 조회 인자와 같은 초 단위 값이다.
        call("/api/v1/aiops/decisions/DEC-RECENT/metrics")
                .andExpect(jsonPath("$.from").value(Instant.ofEpochSecond(start).toString()));
    }

    @Test
    void metricsWindowTruncatesToSecondsInResponseAndQuery() throws Exception {
        Instant at = Instant.now().minus(2, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS).plusMillis(789);
        saveDecision("DEC-MS", null, WAS, at);
        call("/api/v1/aiops/decisions/DEC-MS/metrics").andExpect(status().isOk())
                .andExpect(jsonPath("$.from").value(Instant.ofEpochSecond(at.getEpochSecond() - 1800).toString()))
                .andExpect(jsonPath("$.to").value(Instant.ofEpochSecond(at.getEpochSecond() + 900).toString()));
        assertThat(PROMETHEUS.requests.get(0)).containsEntry("start", String.valueOf(at.getEpochSecond() - 1800))
                .containsEntry("end", String.valueOf(at.getEpochSecond() + 900));
    }

    @Test
    void metricsOfFutureDecisionSkipsPrometheusWithEmptyPoints() throws Exception {
        saveDecision("DEC-FUTURE", null, WAS, Instant.now().plus(1, ChronoUnit.HOURS));
        call("/api/v1/aiops/decisions/DEC-FUTURE/metrics").andExpect(status().isOk())
                .andExpect(jsonPath("$.series", hasSize(3)))
                .andExpect(jsonPath("$.series[*].points[*]", hasSize(0)));
        assertThat(PROMETHEUS.paths).isEmpty();
    }

    @Test
    void metricsUsesFirstSeriesWhenSeveralReturned() throws Exception {
        Instant at = Instant.now().minus(2, ChronoUnit.HOURS);
        saveDecision("DEC-MULTI", null, WAS, at);
        PROMETHEUS.raw(promql(WAS, "cpu_high"), "{\"status\":\"success\",\"data\":{\"resultType\":\"matrix\","
                + "\"result\":[{\"metric\":{\"pod\":\"a\"},\"values\":[[1000,\"0.1\"]]},"
                + "{\"metric\":{\"pod\":\"b\"},\"values\":[[1000,\"0.9\"],[1060,\"0.8\"]]}]}}");
        call("/api/v1/aiops/decisions/DEC-MULTI/metrics").andExpect(status().isOk())
                .andExpect(jsonPath("$.series[?(@.name == 'cpu_high')].points[*]", hasSize(1)))
                .andExpect(jsonPath("$.series[?(@.name == 'cpu_high')].points[0][1]", contains(0.1)));
    }

    @Test
    void rulesAreQueriedConcurrentlyWithinOneRequest() throws Exception {
        PROMETHEUS.delayMs = 1500;
        saveDecision("DEC-SLOW", null, WAS, Instant.now().minus(1, ChronoUnit.HOURS));
        // 차례로 조회하면 status 는 7 × 1.5초, metrics 는 3 × 1.5초가 걸린다.
        long started = System.nanoTime();
        call("/api/v1/aiops/status").andExpect(status().isOk());
        assertThat(java.time.Duration.ofNanos(System.nanoTime() - started)).isLessThan(java.time.Duration.ofMillis(3000));
        started = System.nanoTime();
        call("/api/v1/aiops/decisions/DEC-SLOW/metrics").andExpect(status().isOk());
        assertThat(java.time.Duration.ofNanos(System.nanoTime() - started)).isLessThan(java.time.Duration.ofMillis(3000));
    }

    @Test
    void metricsHasNoSeriesForTargetWithoutRules() throws Exception {
        saveDecision("DEC-NGINX", null, "nginx:db-proxy", Instant.now());
        saveDecision("DEC-UNKNOWN", null, "unknown:x", Instant.now());
        call("/api/v1/aiops/decisions/DEC-NGINX/metrics").andExpect(status().isOk())
                .andExpect(jsonPath("$.series", hasSize(0)));
        call("/api/v1/aiops/decisions/DEC-UNKNOWN/metrics").andExpect(status().isOk())
                .andExpect(jsonPath("$.series", hasSize(0)));
        assertThat(PROMETHEUS.paths).isEmpty();
    }

    @Test
    void metricsPrometheusFailureIs502WithoutAddress() throws Exception {
        saveDecision("DEC-F", null, WAS, Instant.now().minus(1, ChronoUnit.HOURS));
        PROMETHEUS.fail(promql(WAS, "p95_high"));
        String body = call("/api/v1/aiops/decisions/DEC-F/metrics").andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.status").value(502))
                .andExpect(jsonPath("$.code").value("ERR_METRICS_UNAVAILABLE"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body).doesNotContain(PROMETHEUS.baseUrl(), "127.0.0.1");
    }

    @Test
    void metricsOfUnknownDecisionIs404() throws Exception {
        call("/api/v1/aiops/decisions/DEC-NONE/metrics").andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ERR_DECISION_NOT_FOUND"));
        assertThat(PROMETHEUS.paths).isEmpty();
    }

    // --- auth ---

    @Test
    void newEndpointsRequireBasicAuth() throws Exception {
        saveDecision("DEC-A", null, WAS, Instant.now());
        for (String url : List.of("/api/v1/aiops/status", "/api/v1/aiops/policy",
                "/api/v1/aiops/decisions/DEC-A/metrics")) {
            mvc.perform(get(url)).andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value("ERR_UNAUTHORIZED"));
        }
        assertThat(PROMETHEUS.paths).isEmpty();
    }

    /** promql 별로 정한 응답을 돌려주고, 받은 요청의 경로 · 쿼리 인자를 기록한다. 정하지 않은 promql 은 빈 결과. */
    static final class StubPrometheus {
        final HttpServer server;
        final Map<String, String> bodies = new ConcurrentHashMap<>();
        final List<String> paths = new CopyOnWriteArrayList<>();
        final List<Map<String, String>> requests = new CopyOnWriteArrayList<>();
        volatile long delayMs;

        StubPrometheus() {
            try {
                server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            server.createContext("/api/v1/", ex -> {
                Map<String, String> params = new HashMap<>();
                for (String pair : ex.getRequestURI().getRawQuery().split("&")) {
                    String[] kv = pair.split("=", 2);
                    params.put(kv[0], URLDecoder.decode(kv[1], StandardCharsets.UTF_8));
                }
                paths.add(ex.getRequestURI().getPath());
                requests.add(params);
                if (delayMs > 0) {
                    try {
                        Thread.sleep(delayMs);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException(e);
                    }
                }
                String body = bodies.get(params.get("query"));
                int code = 200;
                if (body == null) {
                    body = "{\"status\":\"success\",\"data\":{\"result\":[]}}";
                } else if (body.equals("FAIL")) {
                    code = 500;
                    body = "{\"status\":\"error\",\"error\":\"boom\"}";
                }
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(code, bytes.length);
                ex.getResponseBody().write(bytes);
                ex.close();
            });
            // 기본 실행기는 요청을 하나씩 처리해 클라이언트의 동시 조회를 직렬로 만든다.
            server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
            server.start();
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        void reset() {
            delayMs = 0;
            bodies.clear();
            paths.clear();
            requests.clear();
        }

        void vector(String promql, String value) {
            bodies.put(promql, "{\"status\":\"success\",\"data\":{\"resultType\":\"vector\",\"result\":"
                    + "[{\"metric\":{},\"value\":[1700000000.0,\"" + value + "\"]}]}}");
        }

        void raw(String promql, String body) {
            bodies.put(promql, body);
        }

        void matrix(String promql, String values) {
            bodies.put(promql, "{\"status\":\"success\",\"data\":{\"resultType\":\"matrix\",\"result\":"
                    + "[{\"metric\":{},\"values\":" + values + "}]}}");
        }

        void fail(String promql) {
            bodies.put(promql, "FAIL");
        }
    }
}
