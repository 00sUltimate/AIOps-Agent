import { h, kst, outcomeTag, durationText, fetchJson } from "./console.js";

const SIZE = 8;
const $ = (id) => document.getElementById(id);
const HOURS_LABEL = { 1: "최근 1시간", 6: "최근 6시간", 24: "최근 24시간", 168: "최근 7일", 720: "최근 30일" };
let ctl;

const query = () => new URLSearchParams(location.search);

// 상태는 URL 쿼리가 단일 출처다. patch 의 값이 비면 키를 지운다.
function go(patch, replace = false) {
  const p = query();
  if (!("page" in patch)) p.delete("page");
  for (const [k, v] of Object.entries(patch)) (v ? p.set(k, v) : p.delete(k));
  history[replace ? "replaceState" : "pushState"](null, "", p.size ? `?${p}` : location.pathname);
  load();
}

function fillSelect(sel, values, current, prefix) {
  const keep = sel.options[0];
  sel.replaceChildren(keep);
  const all = values.includes(current) || !current ? values : [...values, current];
  for (const v of all) sel.append(h("option", null, `${prefix}: ${v}`, { value: v }));
  sel.value = current || "";
}

function state(text, kind, retry) {
  const box = h("div", `state${kind === "alert" ? " err" : ""}`, text, { role: kind });
  if (retry) {
    const b = h("button", "btn", "다시 시도", { type: "button" });
    b.onclick = load;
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

async function load() {
  ctl?.abort();
  ctl = new AbortController();
  const p = query();
  const hours = HOURS_LABEL[p.get("hours")] ? p.get("hours") : "24";
  const page = Math.max(1, parseInt(p.get("page"), 10) || 1);
  $("hours").value = hours;
  $("outcome").value = p.get("outcome") ?? "";
  if (document.activeElement !== $("q")) $("q").value = p.get("q") ?? "";

  const qs = new URLSearchParams({ hours, page, size: SIZE });
  for (const k of ["outcome", "resource", "event", "q"]) if (p.get(k)) qs.set(k, p.get(k));

  state("불러오는 중…", "status");
  let data;
  try {
    data = await fetchJson(`/api/v1/aiops/decisions?${qs}`, ctl.signal);
  } catch (e) {
    if (e.name === "AbortError") return;
    state(e.message, "alert", true);
    return;
  }
  // 필터 · 데이터 변화로 현재 페이지가 범위를 벗어나면 마지막 페이지로
  if (!data.items.length && data.total > 0) {
    const last = Math.ceil(data.total / SIZE);
    go({ page: last > 1 ? String(last) : "" }, true);
    return;
  }
  renderSummary(data.summary, hours);
  fillSelect($("resource"), data.facets.resources, p.get("resource"), "리소스");
  fillSelect($("event"), data.facets.events, p.get("event"), "이벤트");
  $("t-count").textContent = `${data.total}건`;
  if (data.items.length) $("rows").replaceChildren(...data.items.map(row));
  else state("조건에 맞는 판단이 없습니다", "status");
  renderPager(data.page, data.total);
}

$("hours").onchange = (e) => go({ hours: e.target.value === "24" ? "" : e.target.value });
$("outcome").onchange = (e) => go({ outcome: e.target.value });
$("resource").onchange = (e) => go({ resource: e.target.value });
$("event").onchange = (e) => go({ event: e.target.value });
$("refresh").onclick = load;
let timer;
$("q").oninput = (e) => {
  clearTimeout(timer);
  timer = setTimeout(() => go({ q: e.target.value.trim() }, true), 300);
};
window.onpopstate = load;
load();
