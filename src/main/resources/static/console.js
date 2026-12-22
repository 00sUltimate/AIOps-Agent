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
  OUT_OF_RANGE: "허용 범위를 벗어남",
  STEP_TOO_LARGE: "한 번에 바꾸는 폭이 큼",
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

// 다시 그린 뒤 같은 대상으로 포커스를 되돌린다. 링크는 href, summary 는 종류, 버튼은 글자로 같은 대상을 찾는다.
const focusKey = (e) => [e.closest("[id]")?.id, e.tagName,
  e.getAttribute("href") ?? (e.tagName === "SUMMARY" ? "" : e.getAttribute("aria-label") ?? e.textContent)].join("|");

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
