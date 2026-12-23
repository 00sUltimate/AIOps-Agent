package com.ultimate00s.aiops.agent;

import com.ultimate00s.aiops.agent.cloud.CloudGateway;
import com.ultimate00s.aiops.agent.llm.ChatMessage;
import com.ultimate00s.aiops.agent.llm.ChatResponse;
import com.ultimate00s.aiops.agent.llm.LlmClient;
import com.ultimate00s.aiops.agent.llm.ToolCall;
import com.ultimate00s.aiops.agent.llm.ToolSpec;
import com.ultimate00s.aiops.config.AiopsProperties;
import com.ultimate00s.aiops.config.AiopsProperties.Asg;
import com.ultimate00s.aiops.config.AiopsProperties.Aws;
import com.ultimate00s.aiops.config.AiopsProperties.Ecs;
import com.ultimate00s.aiops.config.AiopsProperties.Llm;
import com.ultimate00s.aiops.config.AiopsProperties.Policy;
import com.ultimate00s.aiops.decision.domain.Decision.Mode;
import com.ultimate00s.aiops.trigger.domain.MetricsClient;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/** 에이전트 테스트용 가짜 LLM · AWS · 지표와 설정 변형 도우미. 실제 AWS · LLM 은 부르지 않는다. */
public final class AgentFakes {

    private AgentFakes() {
    }

    /** 스크립트된 응답 (ChatResponse) 또는 예외 (RuntimeException) 를 순서대로 돌려준다. */
    public static final class FakeLlm implements LlmClient {
        public final Deque<Object> script = new ArrayDeque<>();
        public final List<List<ChatMessage>> requests = new ArrayList<>();
        private final AtomicInteger ids = new AtomicInteger();
        /** LLM 호출이 진행 중인 시점에 실행된다. */
        public Runnable onChat = () -> { };

        @Override
        public ChatResponse chat(List<ChatMessage> messages, List<ToolSpec> tools) {
            requests.add(messages);
            onChat.run();
            Object next = script.poll();
            if (next == null) {
                throw new IllegalStateException("스크립트가 비었다");
            }
            if (next instanceof RuntimeException e) {
                throw e;
            }
            return (ChatResponse) next;
        }

        public FakeLlm call(String tool, String args) {
            script.add(new ChatResponse(null, List.of(new ToolCall("call-" + ids.incrementAndGet(), tool, args)), null));
            return this;
        }

        public FakeLlm submit(String args) {
            return call("submit_decision", args);
        }

        public FakeLlm respond(Object response) {
            script.add(response);
            return this;
        }

        /** LLM 으로 나간 모든 메시지 내용 (content · tool call 인자). */
        public String sentText() {
            StringBuilder sb = new StringBuilder();
            requests.forEach(req -> req.forEach(m -> {
                sb.append(m.content()).append('\n');
                m.toolCalls().forEach(c -> sb.append(c.arguments()).append('\n'));
            }));
            return sb.toString();
        }
    }

    public static final class FakeCloud implements CloudGateway {
        public EcsService ecs = new EcsService(2, 2, 0, 1, false);
        /** null 이면 오토 스케일링 대상이 등록되지 않은 상태. */
        public EcsScaling scaling = new EcsScaling(1, 2);
        /** 두 번째 이후 describeEcsService 가 돌려줄 상태 (실행 직전 재검사 시나리오). null 이면 ecs. */
        public EcsService ecsAfterFirst;
        public List<String> tasks = List.of("arn:task/1", "arn:task/2");
        public final Map<String, AsgState> asgs = new HashMap<>();
        public final List<String> executions = new ArrayList<>();
        public int ecsDescribes;
        public RuntimeException executeFailure;
        public RuntimeException readFailure;

        @Override
        public EcsService describeEcsService(String cluster, String service) {
            read();
            ecsDescribes++;
            return ecsDescribes > 1 && ecsAfterFirst != null ? ecsAfterFirst : ecs;
        }

        @Override
        public EcsScaling describeEcsScaling(String cluster, String service) {
            read();
            if (scaling == null) {
                throw new IllegalStateException("오토 스케일링 대상 없음: " + service);
            }
            return scaling;
        }

        @Override
        public List<String> listServiceTasks(String cluster, String service) {
            read();
            return tasks;
        }

        @Override
        public AsgState describeAsg(String name) {
            read();
            AsgState s = asgs.get(name);
            if (s == null) {
                throw new IllegalStateException("ASG 없음: " + name);
            }
            return s;
        }

        @Override
        public List<TargetHealth> describeTargetHealth(String targetGroupArn) {
            read();
            return List.of(new TargetHealth("i-1", 8080, "healthy", null));
        }

        @Override
        public void setEcsMaxCapacity(String cluster, String service, int maxCapacity) {
            execute("RegisterScalableTarget " + cluster + "/" + service + " " + maxCapacity);
        }

        @Override
        public void stopTask(String cluster, String taskArn, String reason) {
            execute("StopTask " + cluster + " " + taskArn);
        }

        @Override
        public void setDesiredCapacity(String asgName, int desiredCapacity) {
            execute("SetDesiredCapacity " + asgName + " " + desiredCapacity);
        }

        @Override
        public void rebootInstance(String instanceId) {
            execute("RebootInstances " + instanceId);
        }

        private void read() {
            if (readFailure != null) {
                throw readFailure;
            }
        }

        private void execute(String call) {
            executions.add(call);
            if (executeFailure != null) {
                throw executeFailure;
            }
        }
    }

    public static final class FakeMetrics implements MetricsClient {
        public final Map<String, Double> values = new HashMap<>();
        public Supplier<RuntimeException> failure;
        public final List<String> ranges = new ArrayList<>();

        @Override
        public OptionalDouble query(String promql) {
            if (failure != null) {
                throw failure.get();
            }
            Double v = values.get(promql);
            return v == null ? OptionalDouble.empty() : OptionalDouble.of(v);
        }

        @Override
        public List<?> instant(String promql) {
            return List.of(Map.of("metric", Map.of("job", "was"), "value", List.of(1, String.valueOf(values.get(promql)))));
        }

        @Override
        public List<?> range(String promql, Instant start, Instant end, Duration step) {
            ranges.add(promql + " " + Duration.between(start, end) + " " + step);
            return List.of();
        }
    }

    public static AiopsProperties withMode(AiopsProperties p, Mode mode) {
        return new AiopsProperties(mode, p.region(), p.webhook(), p.prometheus(), p.logs(), p.llm(), p.policy(),
                p.aws());
    }

    public static AiopsProperties withLlm(AiopsProperties p, Llm llm) {
        return new AiopsProperties(p.mode(), p.region(), p.webhook(), p.prometheus(), p.logs(), llm, p.policy(),
                p.aws());
    }

    public static AiopsProperties withAws(AiopsProperties p, Aws aws) {
        return new AiopsProperties(p.mode(), p.region(), p.webhook(), p.prometheus(), p.logs(), p.llm(), p.policy(),
                aws);
    }

    public static AiopsProperties withPolicy(AiopsProperties p, Policy policy) {
        return new AiopsProperties(p.mode(), p.region(), p.webhook(), p.prometheus(), p.logs(), p.llm(), policy,
                p.aws());
    }

    /** 단위 테스트용 최소 설정: ECS c/s (1~6, step 2), ASG asg-a (step 1), 재부팅 허용 i-ok, 신뢰도 0.6. */
    public static AiopsProperties unitProps(Mode mode) {
        return new AiopsProperties(mode, "ap-northeast-2", null, null, null,
                new Llm("http://llm", "k", "m", Duration.ofSeconds(1), Duration.ofSeconds(10), 8),
                new Policy(20, 0.6, Duration.ofMinutes(15), null, null, Duration.ZERO, Map.of()),
                new Aws(new Ecs("c", "s", 1, 6, 4, 2), "arn:tg", new Asg(List.of("asg-a"), 1), List.of("i-ok")));
    }
}
