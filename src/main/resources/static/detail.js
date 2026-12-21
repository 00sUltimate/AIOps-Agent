import { h, kst, outcomeTag, durationText, fetchJson } from "./console.js";

const app = document.getElementById("app");
const id = new URLSearchParams(location.search).get("id");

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
  if (v.length) viol.append(...v.map((x) => h("li", null, x)));
  return card("정책 검사", kv([["조치 수준", a?.level ?? "—"], ["조치 유형", a?.type ?? "—"], ["신뢰도", pct]]), viol);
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

function render(d) {
  document.title = `${d.eventTitle} · 판단 상세`;
  const at = kst(d.decidedAt);
  const crumb = h("div", "crumb");
  const l = h("div", "crumb-l");
  l.append(h("a", null, "‹  판단 내역", { href: "index.html" }), h("span", "sep", "/"), h("span", "mono", d.id));
  crumb.append(l, h("span", "at", `${at.date} ${at.time} KST`));

  const tb = h("div", "title-block");
  const tl = h("div");
  tl.append(h("h1", null, d.eventTitle), h("p", null, `${d.resource}  ·  ${d.region}  ·  ${d.id}`));
  tb.append(tl, outcomeTag(d.outcome));

  const sum = h("section", "summary");
  sum.append(h("span", "k", "AI 판단"), h("span", "t", d.decisionTitle), h("span", "s", d.summary));

  const ex = d.execution;
  const left = h("div", "col");
  left.append(evidenceCard(d.evidence), optionsCard(d.options), verificationCard(d.verification), policyCard(d), transcriptCard(d.transcript));
  const right = h("div", "col");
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
  app.replaceChildren(crumb, tb, sum, cols, bottom);
}

async function load() {
  if (!id) return message("판단을 찾을 수 없습니다", "alert");
  try {
    render(await fetchJson(`/api/v1/aiops/decisions/${encodeURIComponent(id)}`));
  } catch (e) {
    message(e.status === 404 ? "판단을 찾을 수 없습니다" : e.message, "alert");
  }
}
load();
