import { h, fetchJson, durationIso, fmtValue, label, SEVERITY, loadMode } from "./console.js";

const app = document.getElementById("app");

function tile(name, value, note) {
  const t = h("div", "metric pol-tile");
  t.append(h("span", "m-label", name), h("span", "m-value", value), h("span", "m-note", note));
  return t;
}

// 축소 규칙은 가중치 · 심각도를 판정에 쓰지 않아 그 열을 뺀다
function ruleTable(rules, scaleIn = false) {
  const entries = Object.entries(rules ?? {});
  if (!entries.length) return h("p", "none", "규칙이 없습니다");
  const t = h("table", "pol-rules");
  const head = h("tr");
  for (const c of scaleIn ? ["규칙", "임계 (미만이어야 통과)"] : ["규칙", "임계", "가중치", "심각도"]) head.append(h("th", null, c, { scope: "col" }));
  const thead = h("thead");
  thead.append(head);
  const body = h("tbody");
  for (const [name, r] of entries) {
    const tr = h("tr");
    const n = h("td");
    n.append(h("span", "r-title", r.title ?? name), h("span", "r-code", name));
    tr.append(n, h("td", "mono-cell", fmtValue(r.threshold, r.unit)));
    if (!scaleIn) tr.append(h("td", "mono-cell", r.weight == null ? "—" : String(r.weight)), h("td", null, label(SEVERITY, r.severity) ?? "—"));
    // PromQL 은 길어서 접어 둔다
    const q = h("tr", "pol-q");
    const qc = h("td", null, null, { colspan: scaleIn ? "2" : "4" });
    const det = h("details");
    det.append(h("summary", null, "PromQL 보기"), h("pre", null, r.promql ?? "—"));
    qc.append(det);
    q.append(qc);
    body.append(tr, q);
  }
  t.append(thead, body);
  const wrap = h("div", "pol-scroll");
  wrap.append(t);
  return wrap;
}

function targetCard(name, t) {
  const c = h("section", "card");
  const head = h("div", "st-card-h");
  const nm = h("div", "st-name");
  nm.append(h("h3", "st-target", name), h("span", "t-sub", t.resource));
  head.append(nm);
  if (t.alertOnly) head.append(h("span", "tag sm neutral", "알림만 받음"));
  const kv = h("dl", "kv");
  const row = h("div");
  row.append(h("dt", null, "쿨다운"), h("dd", null, durationIso(t.cooldown)));
  kv.append(row);
  if (t.verifyDelay != null) {
    const delay = h("div");
    delay.append(h("dt", null, "검증 지연"), h("dd", null, durationIso(t.verifyDelay)));
    kv.append(delay);
  }
  c.append(head, kv);
  if (t.alertOnly) c.append(h("p", "hint", "알림만 받는 대상입니다. 규칙 검사 · 판단을 하지 않습니다."));
  c.append(ruleTable(t.rules));
  if (Object.keys(t.scaleInRules ?? {}).length) {
    c.append(h("p", "hint", "축소 규칙 — 모두 값이 있고 임계 미만일 때만 2번째 노드를 줄입니다."), ruleTable(t.scaleInRules, true));
  }
  return c;
}

async function load() {
  app.replaceChildren(h("p", "none", "불러오는 중…", { role: "status" }));
  let p;
  try {
    p = await fetchJson("/api/v1/aiops/policy");
  } catch (e) {
    const box = h("div", "state err", e.message, { role: "alert" });
    const b = h("button", "btn", "다시 시도", { type: "button" });
    b.onclick = load;
    box.append(b);
    app.replaceChildren(box);
    return;
  }
  const tiles = h("section", "pol-tiles", null, { "aria-label": "공통 설정" });
  tiles.append(
    tile("AI 호출 상한", p.aiCallsPerHourLimit == null ? "—" : `${p.aiCallsPerHourLimit}회`, "1시간당 · 도달하면 기본 정책으로 판단"),
    tile("신뢰도 하한", fmtValue(p.minConfidence, "PERCENT"), "이보다 낮으면 정책 차단"),
    tile("활성 판단 창", durationIso(p.activeDecisionWindow), "이 안에 진행 중 · 승인 필요 판단이 있으면 새 이벤트 억제 · 단, 과부하 알림은 축소 판단에 억제되지 않음"),
    tile("재판단 억제 시간", durationIso(p.rejudgeSuppressWindow), "조치 없이 끝난 판단 뒤 상황이 그대로면 새 이벤트 억제"),
    tile("점수 허용 폭", fmtValue(p.rejudgeScoreMargin), "점수가 이보다 더 오르면 억제 중에도 다시 판단 · 기준 점수 1 이상이면 비율"),
    tile("검증 지연", durationIso(p.verifyDelay), "조치 성공 뒤 검증까지 기다리는 시간 · 대상에 따로 있으면 그 값"),
  );
  const targets = Object.entries(p.targets ?? {});
  const grid = h("div", "pol-targets");
  grid.append(...(targets.length ? targets.map(([n, t]) => targetCard(n, t)) : [h("p", "none", "설정된 대상이 없습니다")]));
  app.replaceChildren(tiles, h("h2", "pol-sec", `대상 ${targets.length}개`), grid);
}

loadMode();
load();
