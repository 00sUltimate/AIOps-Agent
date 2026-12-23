package com.ultimate00s.aiops.agent;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class RedactorTests {

    static String r(String s) {
        return Redactor.redact(s);
    }

    @Test
    void masksKeyedValuesInJsonAndText() {
        assertThat(r("{\"password\": \"hunter2 x\", \"user\":\"kim\"}"))
                .isEqualTo("{\"password\": \"***\", \"user\":\"kim\"}");
        assertThat(r("db_passwd=abc123 next")).isEqualTo("db_passwd=*** next");
        assertThat(r("client_secret: s3cr3t")).isEqualTo("client_secret: ***");
        assertThat(r("{\"access_token\":\"t0k\"}")).isEqualTo("{\"access_token\":\"***\"}");
        assertThat(r("db.password=pw")).isEqualTo("db.password=***");
        assertThat(r("api_key=k1 apiKey=k2 api-key=k3")).isEqualTo("api_key=*** apiKey=*** api-key=***");
    }

    @Test
    void masksCamelCaseKeys() {
        assertThat(r("{\"accessToken\":\"a1\"}")).isEqualTo("{\"accessToken\":\"***\"}");
        assertThat(r("{\"refreshToken\":\"r1\"}")).isEqualTo("{\"refreshToken\":\"***\"}");
        assertThat(r("{\"clientSecret\":\"c1\"}")).isEqualTo("{\"clientSecret\":\"***\"}");
        assertThat(r("dbPassword=p1")).isEqualTo("dbPassword=***");
    }

    @Test
    void masksNumericUnclosedAndEscapedQuoteValues() {
        assertThat(r("{\"token\": 123456}")).isEqualTo("{\"token\": ***}");
        // 잘려서 닫는 따옴표가 없는 값은 끝까지 가린다
        assertThat(r("{\"password\":\"abcdefTRUNC")).isEqualTo("{\"password\":\"***");
        // 값 안의 이스케이프된 따옴표를 건너뛰어 끝까지 가린다
        assertThat(r("{\"password\":\"a\\\"bc_rest\"}")).isEqualTo("{\"password\":\"***\"}");
    }

    @Test
    void masksEscapedJsonInsideLogMessage() {
        assertThat(r("{\"message\":\"body {\\\"password\\\":\\\"pw1\\\"}\"}"))
                .isEqualTo("{\"message\":\"body {\\\"password\\\":\\\"***\\\"}\"}");
    }

    @Test
    void leavesKeysWhereSecretWordIsOnlyPartOfASegment() {
        assertThat(r("tokenizer: bpe")).isEqualTo("tokenizer: bpe");
        assertThat(r("secretary=Kim")).isEqualTo("secretary=Kim");
        assertThat(r("{\"prompt_tokens\":\"12\"}")).isEqualTo("{\"prompt_tokens\":\"12\"}");
        // 조각이 정확히 token 이면 가린다 (안전 쪽)
        assertThat(r("token_bucket_size=500")).isEqualTo("token_bucket_size=***");
    }

    @Test
    void masksBearerAndBasicCredentials() {
        assertThat(r("Authorization: Bearer eyJhbGciOi.payload.sig"))
                .doesNotContain("eyJhbGciOi").doesNotContain("payload");
        assertThat(r("Authorization: Basic dXNlcjpwYXNzd29yZA==")).doesNotContain("dXNlcjpwYXNzd29yZA");
        assertThat(r("{\"authorization\":\"Basic dXNlcjpwYXNzd29yZA==\"}")).isEqualTo("{\"authorization\":\"***\"}");
        assertThat(r("sent bearer abc.def")).isEqualTo("sent bearer ***");
    }

    @Test
    void masksAwsAccessKeyAndUriCredentials() {
        assertThat(r("key AKIAABCDEFGHIJKLMNOP used")).isEqualTo("key *** used");
        assertThat(r("mongodb://admin:pa55@db:27017/aiops")).isEqualTo("mongodb://admin:***@db:27017/aiops");
    }

    @Test
    void masksVeryLongQuotedValues() {
        String value = "x".repeat(50_000);
        assertThat(r("{\"password\":\"" + value + "\",\"a\":1}")).isEqualTo("{\"password\":\"***\",\"a\":1}");
        // 로그 문자열 안의 이스케이프된 JSON
        assertThat(r("{\\\"password\\\":\\\"" + value + "\\\",\\\"a\\\":1}"))
                .isEqualTo("{\\\"password\\\":\\\"***\\\",\\\"a\\\":1}");
    }

    @Test
    void leavesOrdinaryTextAndNull() {
        assertThat(r("CPU 89% · p95 1.8 s")).isEqualTo("CPU 89% · p95 1.8 s");
        assertThat(r(null)).isNull();
    }
}
