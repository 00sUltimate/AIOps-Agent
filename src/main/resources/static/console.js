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

// 사전에 없는 값은 원문 그대로 보인다
export const label = (dict, v) => dict[v] ?? v;

export const MODE = { OFF: "OFF · 알림 무시", DRY_RUN: "DRY_RUN · 기록만, 실행 안 함", AUTO: "AUTO · 자동 실행" };
export const DECIDED_BY = { AI: "AI 판단", DEFAULT_POLICY: "기본 정책 판단" };
export const AI_ERROR = { TIMEOUT: "응답 시간 초과", ERROR: "처리 중 오류", INVALID_OUTPUT: "판단 출력 형식 위반" };
export const VIOLATION = {
  UNKNOWN_ACTION: "알 수 없는 조치",
  LOW_CONFIDENCE: "신뢰도가 기준보다 낮음",
  TARGET_NOT_CONFIGURED: "조치 대상이 설정되지 않음",
  DEPLOYMENT_IN_PROGRESS: "배포 진행 중",
  NOT_SCALE_OUT: "현재보다 늘리는 조치가 아님",
  SCALE_IN_NOT_ALLOWED: "현재보다 줄이는 조치는 허용되지 않음",
  NOT_SCALE_IN: "축소 이벤트에서는 2번째 노드를 줄이는 조치만 허용",
  SCALE_IN_RULES_NOT_MET: "축소 규칙을 만족하지 않음 (임계 이상이거나 값 없음)",
  EVENT_CLOSED: "판단 중 축소 이벤트가 닫힘 (과부하 발생 등)",
  OUT_OF_RANGE: "허용 범위를 벗어남",
  STEP_TOO_LARGE: "한 번에 바꾸는 폭이 큼",
  NOT_AT_MAX: "원하는 태스크 수나 실행 중 태스크 수가 현재 최대치와 다름",
  TASKS_PENDING: "대기 중인 태스크가 있음",
  TOO_FEW_RUNNING_TASKS: "중지하면 실행 중인 태스크가 부족함",
  TASK_NOT_IN_SERVICE: "서비스에 속하지 않은 태스크",
  ASG_NOT_ALLOWED: "허용되지 않은 오토스케일링 그룹",
  INSTANCE_NOT_ALLOWED: "허용되지 않은 인스턴스",
  STATE_UNAVAILABLE: "현재 상태를 읽지 못함",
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

const CONN = { checking: "확인 중", ok: "연결됨", fail: "연결 실패" };

// 헤더의 연결 상태는 마지막 조회 결과를 따른다. 글자와 점 색을 함께 바꾼다.
function setConn(state) {
  const el = document.getElementById("conn");
  if (!el || el.dataset.state === state) return;
  el.dataset.state = state;
  el.textContent = CONN[state];
}

export const now = () => kst(new Date()).time;

export const REFRESH_MS = 30000;

// 탭이 보이지 않으면 건너뛴다. tick 이 진행 중 요청 여부를 스스로 판단한다.
export function every(ms, tick) {
  setInterval(() => { if (!document.hidden) tick(); }, ms);
}

// 갱신 실패 경고. 화면의 이전 값은 그대로 둔다.
export function staleNotice() {
  return h("div", "notice warning", "새로 받지 못했습니다. 마지막으로 받은 값을 표시하고 있습니다.", { role: "alert" });
}

// 다시 그린 뒤 같은 대상으로 포커스를 되돌린다. 자기 id 가 있으면 id (누르면 글자가 바뀌는 버튼),
// 링크는 href, summary 는 종류, 그 밖의 버튼은 글자로 같은 대상을 찾는다.
const focusKey = (e) => (e.id ? `#${e.id}` : [e.closest("[id]")?.id, e.tagName,
  e.getAttribute("href") ?? (e.tagName === "SUMMARY" ? "" : e.getAttribute("aria-label") ?? e.textContent)].join("|"));

export function keepFocus(root, redraw) {
  const a = document.activeElement;
  const key = a && a !== document.body && root.contains(a) ? focusKey(a) : null;
  redraw();
  if (!key || root.contains(document.activeElement) && document.activeElement !== document.body) return;
  [...root.querySelectorAll("a, button, summary")].find((e) => focusKey(e) === key)?.focus({ preventScroll: true });
}

const TIMEOUT_MS = 10000;

// conn: 본 조회만 헤더 연결 상태를 바꾼다. 응답한 4xx 는 연결된 것, 5xx · 네트워크 오류 · 시간 초과는 연결 실패.
// 시간 초과는 호출자의 취소 (AbortError) 와 구분해 name "TimeoutError" 로 던진다.
export async function fetchJson(url, signal, conn = true) {
  const own = new AbortController();
  let timedOut = false;
  const timer = setTimeout(() => { timedOut = true; own.abort(); }, TIMEOUT_MS);
  const cancel = () => own.abort();
  signal?.addEventListener("abort", cancel);
  if (signal?.aborted) own.abort();
  try {
    return await request(url, own.signal, conn);
  } catch (e) {
    if (timedOut) {
      if (conn) setConn("fail");
      const err = new Error("응답이 없어 받지 못했습니다 (10초 초과)");
      err.name = "TimeoutError";
      throw err;
    }
    throw e;
  } finally {
    clearTimeout(timer);
    signal?.removeEventListener("abort", cancel);
  }
}

async function request(url, signal, conn) {
  let res;
  try {
    res = await fetch(url, { credentials: "same-origin", headers: { Accept: "application/json" }, signal });
  } catch (e) {
    if (conn && e.name !== "AbortError") setConn("fail");
    throw e;
  }
  if (conn) setConn(res.status < 500 ? "ok" : "fail");
  if (!res.ok) {
    // 본문이 JSON 이 아닐 수 있다 (프록시 오류 등) — 그때는 상태 코드로 설명한다
    const body = await res.json().catch(() => ({}));
    const err = new Error(body.detail || body.title || `요청에 실패했습니다 (${res.status})`);
    err.status = res.status;
    throw err;
  }
  return res.json();
}

// --- 지표 · 규칙 표기 (상태 요약 · 트리거 · 차트 · 정책 화면 공통) ---

// 심각도는 규칙의 고정 속성이라 색을 쓰지 않는다 (색은 현재 초과 여부에만)
export const SEVERITY = { WARNING: "경고", CRITICAL: "심각" };
export const EVENT_KIND = { OVERLOAD: "과부하", SCALE_IN: "축소 후보" };
export const EVENT_STATUS = { OPEN: "열림", DECIDED: "판단됨", CLOSED: "닫힘", SUPPRESSED: "억제됨" };

export function severityTag(s) {
  return h("span", "tag sm neutral", `심각도 ${label(SEVERITY, s) ?? "—"}`);
}

const num = (v, digits) => String(Number(v.toFixed(digits)));

// PERCENT 는 비율 (0.89 = 89%), SECONDS 는 1초 미만이면 ms. 모르는 단위는 숫자 뒤에 원문을 붙인다.
export function fmtValue(v, unit) {
  if (v == null || !Number.isFinite(v)) return "—";
  switch (unit) {
    case "PERCENT": return `${num(v * 100, 1)}%`;
    // 반올림해 1000ms 가 되는 값 (0.9996) 은 초로 쓴다
    case "SECONDS": return Math.abs(Math.round(v * 1000)) < 1000 ? `${num(v * 1000, 0)}ms` : `${num(v, 2)}초`;
    case "COUNT": return num(v, 2);
    default: return unit ? `${num(v, 3)} ${unit}` : num(v, 3);
  }
}

// 규칙 결과 한 줄: 이름 · 현재 값 · 임계 · 심각도 · 초과 여부 (색 + 글자)
export function ruleRow(r) {
  const row = h("div", r.breached ? "rule hot" : "rule");
  const name = h("div", "r-name");
  name.append(h("span", "r-title", r.title ?? r.name), h("span", "r-code", r.name));
  const val = h("div", "r-val");
  val.append(h("span", "r-v", fmtValue(r.value, r.unit)), h("span", "r-th", `임계 ${fmtValue(r.threshold, r.unit)}`));
  const tags = h("div", "r-tags");
  // 값을 모르면 정상이라고 하지 않는다 (값이 없어도 초과로 판정된 경우는 초과로 보인다)
  const state = r.breached ? "임계 초과" : r.value == null ? "값 없음" : "정상";
  tags.append(severityTag(r.severity), h("span", `tag sm ${r.breached ? "danger" : "neutral"}`, state));
  row.append(name, val, tags);
  return row;
}

// ISO-8601 기간 (PT15M · P1DT2H) 을 "15분" 처럼. 읽지 못하면 원문.
export function durationIso(s) {
  const m = /^P(?:(\d+)D)?(?:T(?:(\d+)H)?(?:(\d+)M)?(?:(\d+(?:\.\d+)?)S)?)?$/.exec(s ?? "");
  if (!m || s === "P" || s.endsWith("T")) return s ?? "—";
  const parts = [[m[1], "일"], [m[2], "시간"], [m[3], "분"], [m[4], "초"]].filter(([v]) => v && Number(v)).map(([v, u]) => `${Number(v)}${u}`);
  return parts.length ? parts.join(" ") : "0초";
}

// 헤더의 실행 모드. failed 면 "확인 실패".
export function setMode(mode, failed = false) {
  const el = document.getElementById("mode");
  if (el) el.textContent = failed ? "모드 확인 실패" : `모드 ${label(MODE, mode) ?? "—"}`;
}

// 상태 요약이 없는 화면은 모드만 위해 한 번 부른다. 연결 상태는 본 조회만 따른다.
export async function loadMode() {
  try {
    setMode((await fetchJson("/api/v1/aiops/status", undefined, false)).mode);
  } catch {
    setMode(null, true);
  }
}

// Prometheus 는 값이 없는 시점을 응답에서 빼므로, 이웃한 점의 간격이 step 보다 크면 그 사이를 공백 한 점으로 채운다.
// 1.5 배 기준: 샘플 시각이 조금 흔들려도 공백으로 보지 않게 한다.
export function withGaps(points, step) {
  const out = [];
  for (const [i, p] of points.entries()) {
    const prev = points[i - 1];
    if (prev && step > 0 && p[0] - prev[0] > step * 1.5) {
      const count = Math.round((p[0] - prev[0]) / step) - 1;
      out.push([prev[0] + step, null, { to: p[0] - step, count }]);
    }
    out.push(p);
  }
  return out;
}
