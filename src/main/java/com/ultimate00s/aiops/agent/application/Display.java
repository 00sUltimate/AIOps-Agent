package com.ultimate00s.aiops.agent.application;

import com.ultimate00s.aiops.trigger.domain.Unit;

/** 판단 기록 · 프롬프트에 쓰는 지표 표시 문자열. PERCENT 0.89 → "89%", SECONDS "1.8 s", COUNT 숫자. */
final class Display {

    private Display() {
    }

    static String format(Unit unit, Double value) {
        if (value == null) {
            return "-";
        }
        return switch (unit) {
            case PERCENT -> Math.round(value * 100) + "%";
            case SECONDS -> "%.1f s".formatted(value);
            case COUNT -> value == Math.rint(value) ? Long.toString(value.longValue()) : "%.2f".formatted(value);
        };
    }
}
