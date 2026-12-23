import {
  h, kst, outcomeTag, durationText, fetchJson, label, now, every, staleNotice, keepFocus, REFRESH_MS,
  MODE, DECIDED_BY, AI_ERROR, VIOLATION, EVENT_KIND, EVENT_STATUS, fmtValue, ruleRow, loadMode, withGaps,
} from "./console.js";

const app = document.getElementById("app");
const id = new URLSearchParams(location.search).get("id");
// 결과가 아직 바뀔 수 있는 판단만 자동 갱신한다
const LIVE = new Set(["IN_PROGRESS", "PENDING_APPROVAL"]);
let live = false;
let busy = false;
let decidedSec = null; // 차트의 판단 시각 마커

function message(text, role) {
  const p = h("div", "empty-page", text, { role });
  p.append(document.createElement("br"), h("a", null, "‹ 판단 내역", { href: "index.html" }));
  app.replaceChildren(p);
}

function card(title, ...kids) {
  return cardOf("card", title, ...kids);
}

function cardOf(cls, title, ...kids) {
  const c = h("section", cls);
  c.append(h("h2", null, title), ...kids);
  return c;
}

const none = () => h("p", "none", "기록 없음");

function kv(pairs) {
  const dl = h("dl", "kv");
  for (const [k, v] of pairs) {
    const row = h("div");
    row.append(h("dt", null, k), h("dd", null, v));
    dl.append(row);
  }
  return dl;
}

function evidenceCard(ev) {
  const kids = [h("p", "hint", `관측 지표   ·   ${ev.source}`)];
  if (ev.metrics.length) {
    const tiles = h("div", "tiles");
    for (const m of ev.metrics) {
      const t = h("div", "tile");
      t.append(h("span", "n", m.name), h("span", m.breached ? "v hot" : "v", m.value), h("span", "d", m.note));
      tiles.append(t);
    }
    kids.push(tiles);
  } else kids.push(none());
  if (ev.note) kids.push(h("p", "note", ev.note));
  return card("판단 근거", ...kids);
}

function optionsCard(options) {
  const rows = options.map((o) => {
    const r = h("div", o.selected ? "opt sel-on" : "opt");
    const body = h("div");
    body.append(h("div", "ot", o.title), h("div", "od", o.description));
    r.append(h("span", "badge", o.selected ? "선택" : "미선택"), body);
    return r;
  });
  return card("조치 결정 및 검토", ...(rows.length ? rows : [none()]));
}

function verificationCard(list) {
  const rows = list.map((v) => {
    const r = h("div", "vrow");
    const vals = h("div", "vals");
    vals.append(h("span", "before", v.before), h("span", "arr", "→"), h("span", v.improved ? "after" : "after flat", v.after));
    r.append(h("span", "vn", v.name), vals);
    return r;
  });
  return card("조치 후 검증", h("p", "hint", "변경 전후 비교"), ...(rows.length ? rows : [none()]));
}

function timelineCard(list) {
  const ol = h("ol", "tl");
  for (const s of list) {
    const li = h("li");
    const left = h("div");
    left.append(h("div", "st", s.stage), h("div", "dt", s.detail));
    li.append(left, h("span", "at", kst(s.at).time));
    ol.append(li);
  }
  return cardOf("card tight", "실행 타임라인", list.length ? ol : none());
}

function policyCard(d) {
  const a = d.action;
  const pct = a ? `${Math.round((a.confidence <= 1 ? a.confidence * 100 : a.confidence))}%` : "—";
  const v = d.policy.violations;
  const viol = v.length ? h("ul", "viol") : h("p", "none", "위반 없음");
  for (const code of v) {
    const li = h("li", null, label(VIOLATION, code));
    if (VIOLATION[code]) li.append(h("span", "code", code));
    viol.append(li);
  }
  const kids = [kv([["조치 수준", a?.level ?? "—"], ["조치 유형", a?.type ?? "—"], ["신뢰도", pct]])];
  const params = Object.entries(a?.params ?? {});
  if (params.length) {
    const sec = h("div", "params");
    sec.append(h("p", "hint", "조치 인자"), kv(params.map(([k, x]) => [k, x == null ? "—" : typeof x === "object" ? JSON.stringify(x) : String(x)])));
    kids.push(sec);
  }
  return card("정책 검사", ...kids, viol);
}

function transcriptCard(list) {
  if (!list.length) return card("AI 대화 기록", none());
  const det = h("details");
  det.append(h("summary", null, `대화 ${list.length}건 보기`));
  for (const t of list) {
    const turn = h("div", "turn");
    turn.append(h("div", "role", t.toolName ? `${t.role} · ${t.toolName}` : t.role));
    if (t.content) turn.append(h("pre", null, t.content));
    if (t.toolArguments) turn.append(h("pre", null, t.toolArguments));
    det.append(turn);
  }
  return card("AI 대화 기록", det);
}

function triggerCard(t) {
  const kids = [kv([
    ["이벤트 종류", label(EVENT_KIND, t.kind) ?? "—"],
    ["점수", t.score == null ? "—" : String(Number(t.score.toFixed(2)))],
    ["이벤트 상태", label(EVENT_STATUS, t.status) ?? "—"],
    ["감지 시각", t.openedAt ? `${kst(t.openedAt).date} ${kst(t.openedAt).time}` : "—"],
    ["이벤트 ID", t.eventId ?? "—"],
  ])];
  const rules = t.rules ?? [];
  kids.push(h("p", "hint", "규칙별 값 (같은 대상 알림이 병합될 때마다 갱신된 마지막 값)"), ...(rules.length ? rules.map(ruleRow) : [none()]));
  return cardOf("card tight kvc", "트리거", ...kids);
}

// --- 지표 차트: 라이브러리 없이 SVG 를 직접 그린다. 지표마다 작은 차트 하나 (단위가 달라 한 축에 겹치지 않는다) ---

const SVG = "http://www.w3.org/2000/svg"; // 네임스페이스 식별자일 뿐 요청하지 않는다
function sv(tag, attrs, text) {
  const e = document.createElementNS(SVG, tag);
  for (const [k, v] of Object.entries(attrs)) e.setAttribute(k, v);
  if (text != null) e.textContent = text;
  return e;
}

const compact = new Intl.NumberFormat("ko-KR", { notation: "compact", maximumFractionDigits: 1 });
const W = 320;
const H = 160;
const PAD = { left: 52, right: 12, top: 16, bottom: 24 };
const hhmm = (sec) => kst(sec * 1000).time.slice(0, 5);
// 값이 빠진 시점 표시: null 값은 그 시점 하나, 응답에서 빠진 구간은 [시작초, null, {to, count}] 한 점으로 둔다.
const gapCount = (p) => p[2]?.count ?? 1;

const nearest = (pts, sec) => pts.reduce((b, p) => (Math.abs(p[0] - sec) < Math.abs(b[0] - sec) ? p : b), pts[0]);

function chart(s, idx) {
  const f = (v) => fmtValue(v, s.unit);
  const pts = s.points;
  const vals = pts.filter((p) => p[1] != null);
  const ys = vals.map((p) => p[1]);
  const xs = pts.map((p) => p[0]);
  const x0 = Math.min(...xs);
  const x1 = Math.max(...xs);
  const hasTh = Number.isFinite(s.threshold);
  // 임계선이 보이도록 축에 임계값을 포함한다
  const count = s.unit === "COUNT";
  const rawMax = Math.max(...ys, hasTh ? s.threshold : -Infinity) * 1.1 || 1;
  const yMin = Math.min(0, ...ys);
  // COUNT 는 눈금이 정수가 되게 위 끝을 짝수 정수로 올린다
  const yMax = count ? Math.max(2, Math.ceil(rawMax / 2) * 2) : rawMax;
  const tf = (v) => (count ? compact.format(v) : f(v)); // 눈금은 짧게 (1.2억)
  // 점이 하나뿐이면 가운데에 둔다
  const sx = (sec) => PAD.left + (x1 === x0 ? 0.5 : (sec - x0) / (x1 - x0)) * (W - PAD.left - PAD.right);
  const sy = (v) => H - PAD.bottom - ((v - yMin) / (yMax - yMin || 1)) * (H - PAD.top - PAD.bottom);
  // 수집 공백 (null) 에서 선을 끊는다 — 공백 다음 점은 새 선분 (M) 으로 시작한다
  const d = pts.map(([sec, v], i) => (v == null ? "" : `${i === 0 || pts[i - 1][1] == null ? "M" : "L"}${sx(sec).toFixed(1)},${sy(v).toFixed(1)}`))
    .filter(Boolean).join(" ");
  // 앞뒤가 공백인 외딴 점은 선이 안 보여 점으로 찍는다
  const lonely = pts.filter(([, v], i) => v != null && pts[i - 1]?.[1] == null && pts[i + 1]?.[1] == null);
  const marker = decidedSec != null && decidedSec >= x0 && decidedSec <= x1 ? decidedSec : null;
  const atMarker = marker != null ? nearest(vals, marker)[1] : null;
  const over = ys.filter((v) => hasTh && v > s.threshold).length;
  const summary = [
    `시작 ${f(ys[0])}`,
    atMarker != null ? `판단 시각 ${f(atMarker)}` : null,
    `끝 ${f(ys.at(-1))}`,
    `최대 ${f(Math.max(...ys))}`,
    hasTh ? `임계 ${f(s.threshold)}, 임계 초과 ${over}개 시점` : null,
    vals.length < pts.length ? `수집 공백 ${pts.filter((p) => p[1] == null).reduce((n, p) => n + gapCount(p), 0)}개 시점` : null,
  ].filter(Boolean).join(" · ");

  const capId = `chart-cap-${idx}`;
  const fig = h("figure", "chart");
  const cap = h("figcaption", null, null, { id: capId });
  cap.append(h("strong", null, s.title ?? s.name), h("span", "r-code", s.name), h("span", "sr", summary));
  // 요약은 figcaption 이 한 번 읽는다. 그림 자체는 보조기기에서 숨긴다.
  const svg = sv("svg", { viewBox: `0 0 ${W} ${H}`, "aria-hidden": "true" });
  // 같은 문구로 반올림되는 눈금은 한 번만 그린다
  const mid = count ? Math.round((yMin + yMax) / 2) : (yMin + yMax) / 2;
  const ticks = [yMin, mid, yMax].filter((v, i, all) => all.findIndex((w) => tf(w) === tf(v)) === i);
  for (const v of ticks) {
    svg.append(sv("line", { class: "c-grid", x1: PAD.left, x2: W - PAD.right, y1: sy(v), y2: sy(v) }),
      sv("text", { class: "c-tick", x: PAD.left - 6, y: sy(v), "text-anchor": "end", "dominant-baseline": "middle" }, tf(v)));
  }
  svg.append(
    sv("line", { class: "c-axis", x1: PAD.left, x2: W - PAD.right, y1: H - PAD.bottom, y2: H - PAD.bottom }),
    ...(x1 === x0 ? [sv("text", { class: "c-tick", x: sx(x0), y: H - 6, "text-anchor": "middle" }, hhmm(x0))] : [
      sv("text", { class: "c-tick", x: PAD.left, y: H - 6 }, hhmm(x0)),
      sv("text", { class: "c-tick", x: W - PAD.right, y: H - 6, "text-anchor": "end" }, hhmm(x1))]),
  );
  if (hasTh && s.threshold >= yMin && s.threshold <= yMax) {
    svg.append(sv("line", { class: "c-th", x1: PAD.left, x2: W - PAD.right, y1: sy(s.threshold), y2: sy(s.threshold) }),
      sv("text", { class: "c-th-label", x: W - PAD.right, y: sy(s.threshold) - 4, "text-anchor": "end" }, `임계 ${tf(s.threshold)}`));
  }
  if (marker != null) {
    const mx = sx(marker);
    svg.append(sv("line", { class: "c-marker", x1: mx, x2: mx, y1: PAD.top, y2: H - PAD.bottom }),
      sv("text", { class: "c-marker-label", x: mx, y: PAD.top - 5, "text-anchor": mx > W - 40 ? "end" : "middle" }, "판단"));
  }
  svg.append(sv("path", { class: "c-line", d }));
  for (const [sec, v] of lonely) svg.append(sv("circle", { class: "c-dot", cx: sx(sec), cy: sy(v), r: 3.5 }));
  fig.append(cap, svg);
  return fig;
}

function seriesTable(s) {
  const wrap = h("div", "m-table");
  const t = h("table");
  t.append(h("caption", null, s.title ?? s.name));
  const head = h("tr");
  head.append(h("th", null, "시각 (KST)", { scope: "col" }), h("th", null, "값", { scope: "col" }));
  const body = h("tbody");
  for (const [sec, v, gap] of s.points) {
    const tr = h("tr", v == null ? "gap" : null);
    tr.append(h("td", null, gap ? `${kst(sec * 1000).time} ~ ${kst(gap.to * 1000).time}` : kst(sec * 1000).time),
      h("td", null, v != null ? fmtValue(v, s.unit) : gap ? `수집 공백 (${gap.count}개 시점)` : "수집 공백"));
    body.append(tr);
  }
  const thead = h("thead");
  thead.append(head);
  t.append(thead, body);
  wrap.append(t);
  return wrap;
}

// 차트 카드는 한 번만 만들고 상세를 다시 그릴 때 같은 요소를 옮겨 붙인다 (표 보기 상태 유지)
const metricsCard = h("section", "card", null, { id: "metrics" });
let metrics = null; // 마지막으로 받은 지표
let metricsError = null;
let showTable = false;
let metricsBusy = false;

function renderMetrics() {
  const kids = [h("h2", null, "판단 전후 지표", { tabindex: "-1" })];
  if (metricsError) {
    const err = h("div", "notice danger", null, { role: "alert" });
    err.append(h("span", null, metrics ? `지표를 새로 받지 못했습니다. 마지막으로 받은 값을 표시하고 있습니다. (${metricsError})` : `지표를 받지 못했습니다. (${metricsError})`));
    const retry = h("button", "btn sm", "다시 시도", { type: "button" });
    retry.onclick = () => loadMetrics();
    err.append(retry);
    kids.push(err);
  }
  if (!metrics && !metricsError) kids.push(h("p", "none", "불러오는 중…", { role: "status" }));
  if (metrics) {
    const all = metrics.series.map((x) => ({ ...x, points: withGaps(x.points, metrics.stepSec) }));
    const drawable = all.filter((x) => x.points.some((p) => p[1] != null));
    const empty = all.filter((x) => !drawable.includes(x));
    if (!drawable.length) kids.push(h("p", "none", "이 판단 구간의 지표가 없습니다"));
    else {
      const a = kst(metrics.from);
      const b = kst(metrics.to);
      const at = kst(decidedSec * 1000);
      kids.push(h("p", "hint", `${a.date} ${a.time.slice(0, 5)} ~ ${b.date === a.date ? "" : `${b.date} `}${b.time.slice(0, 5)} KST · ${metrics.stepSec}초 간격 · 판단 ${at.time.slice(0, 5)}`));
      const legend = h("div", "c-legend", null, { "aria-hidden": "true" });
      legend.append(h("span", "lg-line", "지표 값"), h("span", "lg-th", "임계"), h("span", "lg-marker", "판단 시각"));
      const grid = h("div", "charts");
      grid.append(...drawable.map(chart), ...empty.map((x) => {
        // 값이 하나도 없는 규칙도 빠뜨리지 않고 "지표 없음" 으로 보인다
        const fig = h("figure", "chart empty");
        const cap = h("figcaption");
        cap.append(h("strong", null, x.title ?? x.name), h("span", "r-code", x.name));
        fig.append(cap, h("p", "none", "지표 없음 — 이 구간에 값이 없습니다"));
        return fig;
      }));
      // 누를 때마다 글자가 바뀌어 keepFocus 가 id 로 찾게 한다
      const toggle = h("button", "btn sm", showTable ? "표 숨기기" : "표로 보기",
        { type: "button", id: "metric-toggle", "aria-expanded": String(showTable), "aria-controls": "metric-tables" });
      const tables = h("div", "m-tables", null, { id: "metric-tables" });
      tables.hidden = !showTable;
      tables.append(...drawable.map(seriesTable));
      toggle.onclick = () => { showTable = !showTable; keepFocus(metricsCard, renderMetrics); };
      kids.push(legend, grid, toggle, tables);
    }
  }
  metricsCard.replaceChildren(...kids);
}

async function loadMetrics() {
  if (metricsBusy) return;
  metricsBusy = true;
  try {
    metrics = await fetchJson(`/api/v1/aiops/decisions/${encodeURIComponent(id)}/metrics`, undefined, false);
    metricsError = null;
  } catch (e) {
    metricsError = e.status === 502 ? "지표 저장소 조회 실패" : e.message;
  } finally {
    metricsBusy = false;
  }
  const inside = metricsCard.contains(document.activeElement);
  keepFocus(metricsCard, renderMetrics);
  // 누른 "다시 시도" 가 사라지면 카드 제목으로 포커스를 옮긴다
  if (inside && !metricsCard.contains(document.activeElement)) metricsCard.querySelector("h2").focus();
}

function render(d) {
  document.title = `${d.eventTitle} · 판단 상세`;
  const at = kst(d.decidedAt);
  const crumb = h("div", "crumb");
  const l = h("div", "crumb-l");
  l.append(h("a", null, "‹  판단 내역", { href: "index.html" }), h("span", "sep", "/"), h("span", "mono", d.id));
  const r = h("div", "crumb-r");
  r.append(h("span", "fresh", `마지막 갱신 ${now()}${live ? " · 30초마다 자동 갱신" : ""}`), h("span", "at", `${at.date} ${at.time} KST`));
  crumb.append(l, r);

  const tb = h("div", "title-block");
  const tl = h("div");
  tl.append(h("h1", null, d.eventTitle), h("p", null, `${d.resource}  ·  ${d.region}  ·  ${d.id}`));
  const meta = [["대상", d.target], ["모드", d.mode && label(MODE, d.mode)], ["판단 주체", d.decidedBy && label(DECIDED_BY, d.decidedBy)]]
    .filter(([, x]) => x);
  if (meta.length) {
    const dl = h("dl", "meta");
    for (const [k, x] of meta) {
      const item = h("div");
      item.append(h("dt", null, k), h("dd", null, x));
      dl.append(item);
    }
    tl.append(dl);
  }
  tb.append(tl, outcomeTag(d.outcome));

  const errors = [];
  if (d.aiError) errors.push(["AI 오류", AI_ERROR[d.aiError] ? `${AI_ERROR[d.aiError]} (${d.aiError})` : d.aiError]);
  if (d.execution?.error) errors.push(["실행 오류", d.execution.error]);
  const notices = errors.map(([k, x]) => {
    const n = h("div", "notice danger");
    n.append(h("strong", null, k), h("span", null, x));
    return n;
  });

  const sum = h("section", "summary");
  sum.append(h("span", "k", "AI 판단"), h("span", "t", d.decisionTitle), h("span", "s", d.summary));

  const ex = d.execution;
  const left = h("div", "col");
  left.append(evidenceCard(d.evidence), optionsCard(d.options), verificationCard(d.verification), policyCard(d), transcriptCard(d.transcript));
  const right = h("div", "col");
  if (d.trigger) right.append(triggerCard(d.trigger));
  right.append(
    timelineCard(d.timeline),
    cardOf("card tight kvc", "실행 정보", kv([
      ["대상", ex?.target ?? "—"], ["작업", ex?.operation ?? "—"],
      ["처리 시간", durationText(d.durationMs)], ["실행 상태", ex?.status ?? "—"],
    ])),
  );
  const cols = h("div", "cols");
  cols.append(left, right);

  const bottom = h("div", "bottom");
  bottom.append(h("a", "btn", "‹  내역으로", { href: "index.html" }));
  const wasOpen = app.querySelector("details")?.open;
  // 차트 카드를 옮기면 그 안의 포커스가 풀리므로 옮기기도 keepFocus 안에서 한다
  keepFocus(app, () => {
    left.insertBefore(metricsCard, left.children[1]);
    app.replaceChildren(crumb, tb, sum, ...notices, cols, bottom);
  });
  if (wasOpen) app.querySelector("details").open = true;
}

// silent: 자동 갱신. 실패하면 화면을 그대로 두고 경고만 보인다.
async function load(silent = false) {
  if (!id) return message("판단을 찾을 수 없습니다", "alert");
  if (busy) return;
  busy = true;
  try {
    const d = await fetchJson(`/api/v1/aiops/decisions/${encodeURIComponent(id)}`);
    live = LIVE.has(d.outcome);
    decidedSec = Math.floor(Date.parse(d.decidedAt) / 1000); // 지표 시각은 초 단위
    render(d);
    if (silent || !metrics) loadMetrics();
  } catch (e) {
    if (!silent) message(e.status === 404 ? "판단을 찾을 수 없습니다" : e.message, "alert");
    else if (!app.querySelector(".notice.warning")) app.querySelector(".crumb")?.after(staleNotice());
  } finally {
    busy = false;
  }
}
every(REFRESH_MS, () => { if (live) load(true); });
renderMetrics();
loadMode();
load();
