// 두 화면 공통: DOM 헬퍼, 값 표기, API 호출. API 값은 항상 textContent 로만 넣는다.
export function h(tag, cls, text, attrs) {
  const e = document.createElement(tag);
  if (cls) e.className = cls;
  if (text != null) e.textContent = text;
  if (attrs) for (const [k, v] of Object.entries(attrs)) e.setAttribute(k, v);
  return e;
}

export const OUTCOME = {
  EXECUTED: ["실행 성공", "positive"],
  NO_ACTION: ["조치 없음", "neutral"],
  POLICY_BLOCKED: ["정책 차단", "warning"],
  EXECUTION_FAILED: ["실행 실패", "danger"],
  PENDING_APPROVAL: ["승인 필요", "warning"],
  DRY_RUN: ["기록만", "neutral"],
  IN_PROGRESS: ["진행 중", "neutral"],
};

export function outcomeTag(outcome) {
  const [label, scheme] = OUTCOME[outcome] ?? [outcome, "neutral"];
  return h("span", `tag ${scheme}`, label);
}

const kstFmt = new Intl.DateTimeFormat("en-CA", {
  timeZone: "Asia/Seoul", hourCycle: "h23",
  year: "numeric", month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit", second: "2-digit",
});

export function kst(iso) {
  const p = Object.fromEntries(kstFmt.formatToParts(new Date(iso)).map((x) => [x.type, x.value]));
  return { date: `${p.year}.${p.month}.${p.day}`, time: `${p.hour}:${p.minute}:${p.second}` };
}

export const durationText = (ms) => (ms == null ? "—" : `${(ms / 1000).toFixed(1)} s`);

export async function fetchJson(url, signal) {
  const res = await fetch(url, { credentials: "same-origin", headers: { Accept: "application/json" }, signal });
  if (!res.ok) {
    // 본문이 JSON 이 아닐 수 있다 (프록시 오류 등) — 그때는 상태 코드로 설명한다
    const body = await res.json().catch(() => ({}));
    const err = new Error(body.detail || body.title || `요청에 실패했습니다 (${res.status})`);
    err.status = res.status;
    throw err;
  }
  return res.json();
}
