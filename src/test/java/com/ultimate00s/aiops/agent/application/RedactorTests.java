package com.ultimate00s.aiops.agent.application;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class RedactorTests {

    @Test
    void masksKeyedValuesInJsonAndText() {
        assertThat(Redactor.redact("{\"password\": \"hunter2 x\", \"user\":\"kim\"}"))
                .isEqualTo("{\"password\": \"***\", \"user\":\"kim\"}");
        assertThat(Redactor.redact("db_passwd=abc123 next")).isEqualTo("db_passwd=*** next");
        assertThat(Redactor.redact("client_secret: s3cr3t")).isEqualTo("client_secret: ***");
        assertThat(Redactor.redact("{\"accessToken\":\"t0k\"}")).isEqualTo("{\"accessToken\":\"***\"}");
        assertThat(Redactor.redact("api_key=k1 apiKey=k2 api-key=k3"))
                .isEqualTo("api_key=*** apiKey=*** api-key=***");
    }

    @Test
    void masksEscapedJsonInsideLogMessage() {
        assertThat(Redactor.redact("{\"message\":\"body {\\\"password\\\":\\\"pw1\\\"}\"}"))
                .doesNotContain("pw1");
    }

    @Test
    void masksBearerAndAuthorizationHeader() {
        String out = Redactor.redact("Authorization: Bearer eyJhbGciOi.payload.sig");
        assertThat(out).doesNotContain("eyJhbGciOi").doesNotContain("payload");
        assertThat(Redactor.redact("sent bearer abc.def")).isEqualTo("sent bearer ***");
    }

    @Test
    void masksAwsAccessKeyAndUriCredentials() {
        assertThat(Redactor.redact("key AKIAABCDEFGHIJKLMNOP used")).isEqualTo("key *** used");
        assertThat(Redactor.redact("mongodb://admin:pa55@db:27017/aiops"))
                .isEqualTo("mongodb://admin:***@db:27017/aiops");
    }

    @Test
    void leavesOrdinaryTextAndNull() {
        assertThat(Redactor.redact("CPU 89% · p95 1.8 s")).isEqualTo("CPU 89% · p95 1.8 s");
        assertThat(Redactor.redact(null)).isNull();
    }
}
