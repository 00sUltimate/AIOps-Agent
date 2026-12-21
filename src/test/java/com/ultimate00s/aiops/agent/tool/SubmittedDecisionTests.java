package com.ultimate00s.aiops.agent.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class SubmittedDecisionTests {

    final JsonMapper json = JsonMapper.builder().build();

    static String base(String action, String params, String extra) {
        return "{\"diagnosis\":\"WAS_SATURATION\",\"action\":\"" + action + "\",\"params\":" + params
                + ",\"decisionTitle\":\"t\",\"reasonSummary\":\"r\",\"summary\":\"s\",\"confidence\":0.8" + extra + "}";
    }

    SubmittedDecision parse(String s) {
        return SubmittedDecision.parse(json, s);
    }

    @Test
    void parsesKnownActionParamsWithTypes() {
        SubmittedDecision d = parse(base("ASG_SET_DESIRED", "{\"name\":\"asg-a\",\"desiredCapacity\":3,\"x\":1}", ""));
        assertThat(d.params()).containsExactly(java.util.Map.entry("name", "asg-a"),
                java.util.Map.entry("desiredCapacity", 3));
        assertThat(d.confidence()).isEqualTo(0.8);
    }

    @Test
    void unknownActionKeepsNoParams() {
        SubmittedDecision d = parse(base("DROP_ALL", "{\"x\":1}", ""));
        assertThat(d.action()).isEqualTo("DROP_ALL");
        assertThat(d.actionType()).isEmpty();
        assertThat(d.params()).isEmpty();
    }

    @Test
    void rejectsContractViolations() {
        assertThatThrownBy(() -> parse("not json")).isInstanceOf(InvalidOutputException.class);
        assertThatThrownBy(() -> parse(base("ECS_SCALE_OUT", "{}", ""))).isInstanceOf(InvalidOutputException.class);
        assertThatThrownBy(() -> parse(base("ECS_SCALE_OUT", "{\"desiredCount\":\"3\"}", "")))
                .isInstanceOf(InvalidOutputException.class);
        assertThatThrownBy(() -> parse(base("ECS_SCALE_OUT", "{\"desiredCount\":2.5}", "")))
                .isInstanceOf(InvalidOutputException.class);
        assertThatThrownBy(() -> parse(base("NO_ACTION", "{}", "").replace("0.8", "1.5")))
                .isInstanceOf(InvalidOutputException.class);
        assertThatThrownBy(() -> parse(base("NO_ACTION", "{}", "").replace("WAS_SATURATION", "BOGUS")))
                .isInstanceOf(InvalidOutputException.class);
        assertThatThrownBy(() -> parse(base("NO_ACTION", "{}", "").replace("\"t\"", "\"\"")))
                .isInstanceOf(InvalidOutputException.class);
        assertThatThrownBy(() -> parse(base("EC2_REBOOT", "{\"instanceId\":\"" + "i".repeat(301) + "\"}", "")))
                .isInstanceOf(InvalidOutputException.class);
    }

    @Test
    void truncatesTextAndLists() {
        String evidence = ",\"evidence\":[" + "{\"name\":\"n\",\"value\":\"v\"},".repeat(12) + "{\"name\":\"n\"}]";
        String alternatives = ",\"alternatives\":[" + "{\"title\":\"a\"},".repeat(6) + "{\"title\":\"a\"}]";
        String s = base("NO_ACTION", "{}", evidence + alternatives)
                .replace("\"decisionTitle\":\"t\"", "\"decisionTitle\":\"" + "가".repeat(300) + "\"")
                .replace("\"summary\":\"s\"", "\"summary\":\"" + "나".repeat(3000) + "\"");
        SubmittedDecision d = parse(s);
        assertThat(d.decisionTitle()).hasSize(200);
        assertThat(d.summary()).hasSize(2000);
        assertThat(d.evidence()).hasSize(10);
        assertThat(d.alternatives()).hasSize(5);
    }
}
