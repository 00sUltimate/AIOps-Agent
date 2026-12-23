package com.ultimate00s.aiops.agent;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * LLM 으로 나가는 메시지 · 도구 결과와 저장하는 transcript 에서 비밀로 보이는 값을 *** 로 가린다.
 * 대상: 키 이름이 password · passwd · secret · token · apikey · api_key · api-key · authorization 으로 끝나거나
 * 그 뒤가 _ · - · . 구분자 조각으로만 이어지는 키의 값 (앞에는 무엇이든 붙어도 된다 — accessToken · db.password), Bearer · Basic 자격증명, AWS 액세스 키 모양, URI 의 사용자 정보 (user:pass@).
 */
public final class Redactor {

    public static final String MASK = "***";

    // 키워드 앞은 camelCase 접두 포함 무엇이든, 뒤는 구분자 조각만 — tokenizer · secretary · prompt_tokens 는 가리지 않는다.
    private static final String KEY = "[A-Za-z0-9_.-]*"
            + "(?:password|passwd|secret|token|apikey|api[_-]key|authorization)"
            + "(?:[_.-][A-Za-z0-9]+)*(?![A-Za-z0-9])";
    private static final Pattern SCHEME = Pattern.compile("(?i)\\b(bearer|basic)\\s+[A-Za-z0-9._~+/=-]+");
    // 값: 로그 문자열 안의 이스케이프된 JSON 문자열 \"..\" · JSON 문자열 ".." (이스케이프 건너뜀) · 따옴표 없는 값.
    // 소유 한정자 (*+) 여야 긴 값에서 재귀로 스택이 넘치지 않는다.
    // 닫는 따옴표가 없으면 (잘린 값) 문자열 끝까지 가린다.
    private static final Pattern KEYED = Pattern.compile("(?i)(" + KEY + "(?:\\\\?\")?\\s*[:=]\\s*)"
            + "(\\\\\"(?:(?!\\\\\").)*+(?:\\\\\"|$)|\"(?:\\\\.|[^\"\\\\])*+(?:\"|$)|[^\\s\"\\\\,;&}\\]]+)",
            Pattern.DOTALL);
    private static final Pattern AWS_ACCESS_KEY = Pattern.compile("\\b(?:AKIA|ASIA)[0-9A-Z]{16}\\b");
    private static final Pattern URI_USERINFO = Pattern.compile("(://[^/\\s:@]+:)[^@\\s/]+@");

    private Redactor() {
    }

    public static String redact(String text) {
        if (text == null) {
            return null;
        }
        // 스킴을 먼저 가려야 "Authorization: Bearer x" 의 x 가 키 패턴 (공백에서 멈춤) 에서 빠지지 않는다.
        String out = SCHEME.matcher(text).replaceAll("$1 " + MASK);
        out = KEYED.matcher(out).replaceAll(m -> Matcher.quoteReplacement(m.group(1) + masked(m.group(2))));
        out = AWS_ACCESS_KEY.matcher(out).replaceAll(MASK);
        return URI_USERINFO.matcher(out).replaceAll("$1" + MASK + "@");
    }

    // 따옴표 모양은 유지해 JSON 구조가 깨지지 않게 한다.
    private static String masked(String value) {
        for (String q : new String[] {"\\\"", "\""}) {
            if (value.startsWith(q)) {
                boolean closed = value.length() >= 2 * q.length() && value.endsWith(q);
                return q + MASK + (closed ? q : "");
            }
        }
        return MASK;
    }
}
