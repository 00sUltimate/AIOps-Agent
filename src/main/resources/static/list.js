import { h, kst, outcomeTag, durationText, fetchJson, now, every, staleNotice, keepFocus, REFRESH_MS, ruleRow, setMode } from "./console.js";

const SIZE = 8;
const $ = (id) => document.getElementById(id);
const HOURS_LABEL = { 1: "최근 1시간", 6: "최근 6시간", 24: "최근 24시간", 168: "최근 7일", 720: "최근 30일" };
let ctl;
let busy = false;
let loaded = false; // 한 번이라도 목록을 받아 그렸는가

const query = () => new URLSearchParams(location.search);

// 상태는 URL 쿼리가 단일 출처다. patch 의 값이 비면 키를 지운다.
function setQuery(patch, replace) {
  const p = query();
  if (!("page" in patch)) p.delete("page");
  for (const [k, v] of Object.entries(patch)) (v ? p.set(k, v) : p.delete(k));
  history[replace ? "replaceState" : "pushState"](null, "", p.size ? `?${p}` : location.pathname);
}

function go(patch, replace = false) {
  setQuery(patch, replace);
  load();
}

function fillSelect(sel, values, current, prefix) {
  const keep = sel.options[0];
  const all = values.includes(current) || !current ? values : [...values, current];
  // 선택지가 같으면 다시 만들지 않는다 (열린 select · 포커스 유지)
  if ([...sel.options].slice(1).map((o) => o.value).join("\n") !== all.join("\n")) {
    sel.replaceChildren(keep);
    for (const v of all) sel.append(h("option", null, `${prefix}: ${v}`, { value: v }));
  }
  sel.value = current || "";
}

function state(text, kind, retry) {
  const box = h("div", `state${kind === "alert" ? " err" : ""}`, text, { role: kind });
  if (retry) {
    const b = h("button", "btn", "다시 시도", { type: "button" });
    b.onclick = () => load();
    box.append(b);
  }
  $("rows").replaceChildren(box);
}

function row(it) {
  const a = h("a", "grid row");
  a.href = `decision.html?id=${encodeURIComponent(it.id)}`;
  const t = kst(it.decidedAt);
  const cell = (...kids) => { const c = h("span", "cell"); c.append(...kids); return c; };
  const id = h("span", "t-id", it.id);
  const tagCell = h("span", "cell");
  tagCell.append(outcomeTag(it.outcome));
  a.append(
    cell(h("span", "t-time", t.time), h("span", "t-date", t.date)),
    cell(h("span", "t-main", it.eventTitle), h("span", "t-sub", it.resource)),
    cell(h("span", "t-dec", it.decisionTitle), h("span", "t-sub", it.reasonSummary)),
    tagCell,
    cell(id),
    cell(h("span", "t-dur", durationText(it.durationMs))),
    h("span", "arrow", "›", { "aria-hidden": "true" }),
  );
  return a;
}

function pageList(cur, last) {
  const set = new Set([1, last, cur - 1, cur, cur + 1].filter((n) => n >= 1 && n <= last));
  return [...set].sort((a, b) => a - b);
}

function renderPager(page, total) {
  const last = Math.max(1, Math.ceil(total / SIZE));
  const from = total ? (page - 1) * SIZE + 1 : 0;
  $("p-info").textContent = total ? `${from}–${Math.min(page * SIZE, total)} / ${total}건` : "0건";
  const nav = $("pages");
  nav.replaceChildren();
  if (!total) return;
  const btn = (label, target, extra = {}) => {
    const b = h("button", "pg", label, { type: "button", ...extra });
    b.onclick = () => go({ page: target > 1 ? String(target) : "" });
    return b;
  };
  const prev = btn("‹", page - 1, { "aria-label": "이전 페이지" });
  prev.disabled = page <= 1;
  nav.append(prev);
  let before = 0;
  for (const n of pageList(page, last)) {
    if (n - before > 1) nav.append(h("span", "pg", "…", { "aria-hidden": "true" }));
    nav.append(btn(String(n), n, n === page ? { "aria-current": "page" } : {}));
    before = n;
  }
  const next = btn("›", page + 1, { "aria-label": "다음 페이지" });
  next.disabled = page >= last;
  nav.append(next);
}

function renderSummary(s, hours) {
  const check = s.policyBlocked + s.executionFailed + s.pendingApproval;
  $("m-total").textContent = s.total;
  $("n-total").textContent = HOURS_LABEL[hours];
  $("m-executed").textContent = s.executed;
  $("m-noAction").textContent = s.noAction;
  $("m-check").textContent = check;
  $("n-check").textContent = `정책 차단 ${s.policyBlocked} · 실행 실패 ${s.executionFailed}` +
    (s.pendingApproval > 0 ? ` · 승인 필요 ${s.pendingApproval}` : "");
}

// 확인 필요 배너: 기간 안의 승인 필요 · 실행 실패 · 정책 차단 최신 3건. 실패해도 목록은 막지 않고 이전 배너를 둔다.
async function loadAlerts(hours, signal) {
  let data;
  try {
    data = await fetchJson(`/api/v1/aiops/decisions?${new URLSearchParams({ hours, outcome: "NEEDS_CHECK", page: 1, size: 3 })}`, signal, false);
  } catch {
    return;
  }
  const box = $("alerts");
  if (!data.items.length) return box.replaceChildren();
  const head = h("div", "al-head");
  head.append(h("h2", null, "확인이 필요한 판단"), h("span", "t-count", `${data.total}건`));
  if (data.total > data.items.length) {
    const more = h("button", "al-more", "모두 보기", { type: "button" });
    // 기간만 남기고 다른 필터를 지워 배너 건수와 결과 건수를 맞춘다
    more.onclick = () => go({ outcome: "NEEDS_CHECK", resource: "", event: "", q: "" });
    head.append(more);
  }
  const rows = data.items.map((it) => {
    const t = kst(it.decidedAt);
    const a = h("a", "al-row", null, { href: `decision.html?id=${encodeURIComponent(it.id)}` });
    const body = h("span", "al-body");
    body.append(h("span", "t-main", it.eventTitle), h("span", "t-sub", `${it.decisionTitle ?? ""}  ·  ${it.resource ?? ""}`));
    a.append(outcomeTag(it.outcome), body, h("span", "al-at", `${t.date.slice(5)} ${t.time}`), h("span", "arrow", "›", { "aria-hidden": "true" }));
    return a;
  });
  keepFocus(box, () => box.replaceChildren(head, ...rows));
}

// silent: 자동 갱신. 불러오는 중 표시를 하지 않고, 실패하면 이전 값을 둔 채 경고만 보인다.
async function load(silent = false) {
  if (silent && busy) return;
  ctl?.abort();
  const mine = ctl = new AbortController();
  busy = true;
  try {
    await fetchList(silent, mine.signal);
  } finally {
    if (ctl === mine) busy = false;
  }
}

async function fetchList(silent, signal) {
  const p = query();
  const hours = HOURS_LABEL[p.get("hours")] ? p.get("hours") : "24";
  const page = Math.max(1, parseInt(p.get("page"), 10) || 1);
  $("hours").value = hours;
  $("outcome").value = p.get("outcome") ?? "";
  if (document.activeElement !== $("q")) $("q").value = p.get("q") ?? "";

  const qs = new URLSearchParams({ hours, page, size: SIZE });
  for (const k of ["outcome", "resource", "event", "q"]) if (p.get(k)) qs.set(k, p.get(k));

  if (!silent) state("불러오는 중…", "status");
  loadAlerts(hours, signal);
  let data;
  try {
    data = await fetchJson(`/api/v1/aiops/decisions?${qs}`, signal);
  } catch (e) {
    if (e.name === "AbortError") return;
    if (!silent) {
      $("stale").replaceChildren();
      state(e.message, "alert", true);
    } else if (loaded && !$("stale").firstChild) $("stale").replaceChildren(staleNotice());
    return;
  }
  // 필터 · 데이터 변화로 현재 페이지가 범위를 벗어나면 마지막 페이지로. 같은 요청 안에서 다시 받는다.
  if (!data.items.length && data.total > 0) {
    const last = Math.ceil(data.total / SIZE);
    setQuery({ page: last > 1 ? String(last) : "" }, true);
    return fetchList(silent, signal);
  }
  keepFocus(document.querySelector("main"), () => {
    renderSummary(data.summary, hours);
    fillSelect($("resource"), data.facets.resources, p.get("resource"), "리소스");
    fillSelect($("event"), data.facets.events, p.get("event"), "이벤트");
    $("t-count").textContent = `${data.total}건`;
    if (data.items.length) $("rows").replaceChildren(...data.items.map(row));
    else state("조건에 맞는 판단이 없습니다", "status");
    renderPager(data.page, data.total);
  });
  loaded = true;
  $("stale").replaceChildren();
  $("fresh").textContent = `마지막 갱신 ${now()}`;
}

$("hours").onchange = (e) => go({ hours: e.target.value === "24" ? "" : e.target.value });
$("outcome").onchange = (e) => go({ outcome: e.target.value });
$("resource").onchange = (e) => go({ resource: e.target.value });
$("event").onchange = (e) => go({ event: e.target.value });
$("refresh").onclick = () => load();
let timer;
$("q").oninput = (e) => {
  clearTimeout(timer);
  timer = setTimeout(() => go({ q: e.target.value.trim() }, true), 300);
};
window.onpopstate = () => load();
// --- 현재 상태 요약: 목록과 따로 불러오고, 실패해도 목록을 막지 않는다 (경고는 이 영역 안에만) ---
let stBusy = false;
let stLoaded = false;

function targetCard(t) {
  const c = h("article", t.stale ? "st-card stale" : "st-card");
  const head = h("div", "st-card-h");
  const name = h("div", "st-name");
  name.append(h("span", "st-target", t.target), h("span", "t-sub", t.resource));
  head.append(name);
  if (t.stale) head.append(h("span", "tag sm warning", "지표 조회 실패"));
  if (t.alertOnly) head.append(h("span", "tag sm neutral", "알림만 받음"));
  c.append(head);
  if (t.rules.length) c.append(...t.rules.map(ruleRow));
  else c.append(h("p", "none", t.alertOnly ? "알림만 받는 대상입니다. 규칙 검사 · 판단을 하지 않습니다." : "규칙이 없습니다"));
  return c;
}

async function loadStatus() {
  if (stBusy) return;
  stBusy = true;
  let s;
  try {
    s = await fetchJson("/api/v1/aiops/status", undefined, false);
  } catch (e) {
    if (stLoaded) {
      if (!$("st-warn").firstChild) $("st-warn").replaceChildren(h("div", "notice warning", "현재 상태를 새로 받지 못했습니다. 마지막으로 받은 값을 표시하고 있습니다.", { role: "alert" }));
    } else {
      setMode(null, true);
      const box = h("div", "notice warning", null, { role: "alert" });
      const retry = h("button", "btn sm", "다시 시도", { type: "button" });
      retry.onclick = () => loadStatus();
      box.append(h("span", null, `현재 상태를 받지 못했습니다. (${e.message})`), retry);
      keepFocus($("st-body").parentElement, () => $("st-body").replaceChildren(box));
    }
    return;
  } finally {
    stBusy = false;
  }
  stLoaded = true;
  setMode(s.mode);
  $("st-warn").replaceChildren();
  $("st-at").textContent = `기준 ${kst(s.checkedAt).time} KST`;
  const sec = $("st-body").parentElement;
  const inside = sec.contains(document.activeElement);
  keepFocus(sec, () => $("st-body").replaceChildren(...(s.targets.length ? s.targets.map(targetCard) : [h("p", "none", "설정된 대상이 없습니다")])));
  // 누른 "다시 시도" 가 사라지면 영역 제목으로 포커스를 옮긴다
  if (inside && !sec.contains(document.activeElement)) $("st-h").focus();
}

every(REFRESH_MS, () => { load(true); loadStatus(); });
loadStatus();
load();
