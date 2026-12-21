package com.ultimate00s.aiops.agent.application;

import java.util.regex.Pattern;

/**
 * LLM 으로 나가는 메시지와 저장하는 transcript 에서 비밀로 보이는 값을 *** 로 가린다.
 * 키 이름 (password · passwd · secret · token · api key · authorization) 의 값, Bearer 토큰, AWS 액세스 키 모양,
 * URI 의 사용자 정보 (user:pass@) 가 대상이다.
 */
final class Redactor {

    static final String MASK = "***";

    private static final String KEY = "[\\w.-]*(?:password|passwd|secret|token|api[_-]?key|authorization)[\\w.-]*";
    private static final Pattern BEARER = Pattern.compile("(?i)(bearer\\s+)[A-Za-z0-9._~+/=-]+");
    // "key": "value" · \"key\":\"value\" (로그 문자열 안의 이스케이프된 JSON) · key="value"
    private static final Pattern QUOTED = Pattern.compile("(?i)(" + KEY + "\\\\?\"?\\s*[:=]\\s*)(\\\\?\")(.*?)(\\2)");
    // key: value · key=value (따옴표 없는 값)
    private static final Pattern BARE = Pattern.compile("(?i)(" + KEY + "\\s*[:=]\\s*)([^\\s\"\\\\,;&}\\]]+)");
    private static final Pattern AWS_ACCESS_KEY = Pattern.compile("\\b(?:AKIA|ASIA)[0-9A-Z]{16}\\b");
    private static final Pattern URI_USERINFO = Pattern.compile("(://[^/\\s:@]+:)[^@\\s/]+@");

    private Redactor() {
    }

    static String redact(String text) {
        if (text == null) {
            return null;
        }
        // Bearer 를 먼저 가려야 "Authorization: Bearer x" 의 x 가 키 패턴에서 빠지지 않는다.
        String out = BEARER.matcher(text).replaceAll("$1" + MASK);
        out = QUOTED.matcher(out).replaceAll("$1$2" + MASK + "$4");
        out = BARE.matcher(out).replaceAll("$1" + MASK);
        out = AWS_ACCESS_KEY.matcher(out).replaceAll(MASK);
        return URI_USERINFO.matcher(out).replaceAll("$1" + MASK + "@");
    }
}
