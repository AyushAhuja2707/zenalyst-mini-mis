"""Build a self-contained dashboard.html (no internet, no server needed).

The figures are read back from the database tables the run just wrote
(mis_monthly, exceptions, links), which hold exactly what went into
mis_summary.json / exceptions.csv / matches.csv, so the page and the files agree.
"""
from __future__ import annotations

import json
import sqlite3
from pathlib import Path

from .model import Data
from .output import link_months
from .parse import month_key


def _payload(conn: sqlite3.Connection, data: Data, months: list[str], in_transit=()) -> dict:
    mis = {r["month"]: json.loads(r["figures_json"]) for r in conn.execute("SELECT * FROM mis_monthly")}
    exc = []
    for r in conn.execute("SELECT * FROM exceptions ORDER BY record_date, source, record_id"):
        amount = None
        if r["source"] == "tally" and r["record_id"] in data.vouchers:
            v = data.vouchers[r["record_id"]]
            amount, party = v.amount / 100, v.ledger
        elif r["source"] == "bank" and r["record_id"] in data.bank:
            b = data.bank[r["record_id"]]
            amount, party = b.amount / 100, b.description
        else:
            party = ""
        exc.append({"month": r["record_date"][:7], "date": r["record_date"], "source": r["source"],
                    "id": r["record_id"], "type": r["exception_type"], "note": r["note"],
                    "amount": amount, "party": party})
    # link statistics per month, by match type and by rule
    from .reconcile import Link
    stats = {m: {"exact": 0, "fuzzy": 0, "review": 0, "sap_tally": 0, "tally_bank": 0} for m in months}
    rules = {m: {} for m in months}
    for r in conn.execute("SELECT * FROM links"):
        l = Link(r["left_source"], r["left_id"], r["right_source"], r["right_id"], r["match_type"],
                 r["confidence"], r["reason"], r["rule"], r["match_id"])
        for m in link_months(l, data):
            if m in stats:
                stats[m][l.match_type] += 1
                stats[m]["sap_tally" if l.left_source == "sap" else "tally_bank"] += 1
                rules[m][l.rule] = rules[m].get(l.rule, 0) + 1
    # coverage: share of the month's vouchers / bank lines that are linked
    linked = {r[0] for r in conn.execute("SELECT left_id FROM links WHERE left_source='tally'")} | \
             {r[0] for r in conn.execute("SELECT right_id FROM links WHERE right_source IN ('tally','bank')")}
    cover = {}
    for m in months:
        vs = [v for v in data.vouchers.values() if month_key(v.vdate) == m]
        bs = [b for b in data.bank.values() if month_key(b.tdate) == m]
        cover[m] = {"vouchers": len(vs), "vouchers_linked": sum(v.voucher_no in linked for v in vs),
                    "bank": len(bs), "bank_linked": sum(b.txn_id in linked for b in bs)}
    transit = [{"month": month_key(data.vouchers[v].vdate), "date": data.vouchers[v].vdate.isoformat(), "id": v,
                "party": data.vouchers[v].ledger, "amount": data.vouchers[v].amount / 100,
                "dir": "receipt" if data.vouchers[v].direction == "in" else "payment"} for v in in_transit]
    return {"months": months, "mis": mis, "exceptions": exc, "links": stats, "rules": rules, "cover": cover,
            "transit": transit}


def build(conn: sqlite3.Connection, data: Data, out_dir: Path, months: list[str], in_transit=()) -> Path:
    payload = json.dumps(_payload(conn, data, months, in_transit)).replace("</", "<\\/")
    html = _TEMPLATE.replace("/*__DATA__*/null", payload)
    path = out_dir / "dashboard.html"
    path.write_text(html, encoding="utf-8")
    return path


_TEMPLATE = r"""<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Mini MIS Dashboard</title>
<style>
.viz-root {
  color-scheme: light;
  --surface-0: #f6f6f4; --surface-1: #ffffff; --border: #e3e3df;
  --text-primary: #191919; --text-secondary: #666666; --grid: #ececea;
  --series-1: #257de0; --series-2: #f47230;
  --good: #008a17; --critical: #c62828; --warning: #9a6700;
}
@media (prefers-color-scheme: dark) {
  :root:where(:not([data-theme="light"])) .viz-root {
    color-scheme: dark;
    --surface-0: #111111; --surface-1: #191919; --border: #2e2e2e;
    --text-primary: #efefef; --text-secondary: #9c9c9c; --grid: #2a2a2a;
    --series-1: #338ced; --series-2: #e76624;
    --good: #0aac23; --critical: #eb6263; --warning: #d28e05;
  }
}
* { box-sizing: border-box; }
body { margin: 0; font: 14px/1.45 system-ui, -apple-system, "Segoe UI", Roboto, sans-serif; }
.viz-root { background: var(--surface-0); color: var(--text-primary); min-height: 100vh; padding: 20px 28px 40px; }
header { display: flex; align-items: baseline; gap: 16px; flex-wrap: wrap; margin-bottom: 18px; }
h1 { font-size: 20px; margin: 0; font-weight: 650; }
h2 { font-size: 14px; margin: 0 0 10px; font-weight: 600; }
.sub { color: var(--text-secondary); font-size: 13px; }
.filters { margin-left: auto; display: flex; gap: 8px; align-items: center; }
select { font: inherit; padding: 5px 10px; border-radius: 6px; border: 1px solid var(--border);
         background: var(--surface-1); color: var(--text-primary); }
.grid { display: grid; gap: 14px; }
.kpis { grid-template-columns: repeat(auto-fill, minmax(175px, 1fr)); margin-bottom: 14px; }
.card { background: var(--surface-1); border: 1px solid var(--border); border-radius: 10px; padding: 14px 16px; }
.kpi .label { color: var(--text-secondary); font-size: 12px; }
.kpi .value { font-size: 20px; white-space: nowrap; font-weight: 650; font-variant-numeric: tabular-nums; margin-top: 2px; }
.kpi .delta { font-size: 12px; color: var(--text-secondary); margin-top: 2px; }
.two { grid-template-columns: repeat(auto-fit, minmax(340px, 1fr)); margin-bottom: 14px; align-items: start; }
.three { grid-template-columns: repeat(auto-fit, minmax(300px, 1fr)); margin-bottom: 14px; }
svg text { fill: var(--text-secondary); font-size: 11px; }
.legend { display: flex; gap: 14px; font-size: 12px; color: var(--text-secondary); margin-bottom: 4px; }
.sw { display: inline-block; width: 10px; height: 10px; border-radius: 2px; margin-right: 5px; vertical-align: -1px; }
table { width: 100%; border-collapse: collapse; font-size: 13px; }
th, td { text-align: left; padding: 6px 8px; border-bottom: 1px solid var(--border); vertical-align: top; }
th { color: var(--text-secondary); font-weight: 500; font-size: 12px; }
td.num, th.num { text-align: right; font-variant-numeric: tabular-nums; white-space: nowrap; }
.tag { display: inline-block; padding: 1px 8px; border-radius: 10px; font-size: 11px; border: 1px solid var(--border); white-space: nowrap; }
.tag.unmatched::before { content: "○ "; } .tag.duplicate::before { content: "⧉ "; }
.tag.amount_mismatch::before { content: "≠ "; } .tag.needs_review::before { content: "? "; }
.tag.unmatched { color: var(--critical); } .tag.duplicate { color: var(--warning); }
.tag.amount_mismatch { color: var(--warning); } .tag.needs_review { color: var(--text-primary); }
.bar-row { display: grid; grid-template-columns: 210px 1fr 110px; gap: 8px; align-items: center; margin: 7px 0; font-size: 13px; }
.bar-track { height: 12px; }
.bar-fill { height: 12px; background: var(--series-1); border-radius: 0 4px 4px 0; }
#tip { position: fixed; pointer-events: none; background: var(--surface-1); color: var(--text-primary);
       border: 1px solid var(--border); border-radius: 6px; padding: 6px 9px; font-size: 12px;
       box-shadow: 0 2px 10px rgba(0,0,0,.12); display: none; z-index: 10; white-space: nowrap; }
.muted { color: var(--text-secondary); }
.chips { display: flex; gap: 6px; flex-wrap: wrap; margin-bottom: 8px; }
.chip { font: inherit; font-size: 12px; padding: 3px 10px; border-radius: 12px; cursor: pointer;
        border: 1px solid var(--border); background: var(--surface-1); color: var(--text-secondary); }
.chip.on { color: var(--text-primary); border-color: var(--text-secondary); }
</style>
</head>
<body>
<div class="viz-root">
  <header>
    <h1>Mini MIS Dashboard</h1>
    <span class="sub" id="period"></span>
    <div class="filters">
      <label for="month" class="sub">Month</label>
      <select id="month"></select>
    </div>
  </header>

  <section class="grid kpis" id="kpis"></section>

  <section class="grid three">
    <div class="card"><h2>Revenue vs expenses (net of GST)</h2>
      <div class="legend"><span><i class="sw" style="background:var(--series-1)"></i>Revenue</span>
        <span><i class="sw" style="background:var(--series-2)"></i>Expenses</span></div>
      <div id="c-rev"></div></div>
    <div class="card"><h2>Net cash flow &amp; closing bank balance</h2>
      <div class="legend"><span><i class="sw" style="background:var(--series-1)"></i>Net cash flow (bars)</span></div>
      <div id="c-cash"></div></div>
    <div class="card"><h2>Receivables vs payables outstanding (gross)</h2>
      <div class="legend"><span><i class="sw" style="background:var(--series-1)"></i>Receivables</span>
        <span><i class="sw" style="background:var(--series-2)"></i>Payables</span></div>
      <div id="c-out"></div></div>
  </section>

  <section class="grid two">
    <div class="card"><h2>Top 5 vendors by net purchases</h2><div id="vendors"></div></div>
    <div class="card"><h2>Reconciliation</h2><div id="recon"></div></div>
  </section>

  <section class="card">
    <h2>Exceptions <span class="muted" id="exc-count"></span></h2>
    <div class="chips" id="exc-filter"></div>
    <table><thead><tr><th>Date</th><th>Source</th><th>Record</th><th>Type</th><th>Party / description</th>
      <th class="num">Amount (₹)</th><th>Note</th></tr></thead><tbody id="exc-body"></tbody></table>
  </section>
  <section class="card" id="transit-card" style="margin-top:14px">
    <h2>In transit at statement end <span class="muted">· vouchers whose bank line can still arrive after the last statement date (timing items, not exceptions)</span></h2>
    <table><thead><tr><th>Date</th><th>Voucher</th><th>Party</th><th>Type</th><th class="num">Amount (₹)</th></tr></thead><tbody id="transit-body"></tbody></table>
  </section>
  <p class="sub">Figures are generated by the same run that wrote <code>mis_summary.json</code>,
    <code>matches.csv</code> and <code>exceptions.csv</code>. Amounts in ₹.</p>
</div>
<div id="tip"></div>
<script>
const D = /*__DATA__*/null;
const $ = s => document.querySelector(s);
const inr = (x, d=2) => x == null ? "–" : x.toLocaleString("en-IN", {minimumFractionDigits: d, maximumFractionDigits: d});
const cr = x => (x / 1e7).toLocaleString("en-IN", {maximumFractionDigits: 2}) + " Cr";
const lakhCr = x => Math.abs(x) >= 1e7 ? cr(x) : (x / 1e5).toLocaleString("en-IN", {maximumFractionDigits: 1}) + " L";
const MONTH_NAME = m => new Date(m + "-01T00:00:00").toLocaleString("en-IN", {month: "short", year: "numeric"});
const tip = $("#tip");
function showTip(e, html) { tip.innerHTML = html; tip.style.display = "block";
  tip.style.left = Math.min(e.clientX + 14, innerWidth - tip.offsetWidth - 8) + "px"; tip.style.top = (e.clientY + 14) + "px"; }
function hideTip() { tip.style.display = "none"; }

const sel = $("#month");
D.months.forEach(m => { const o = document.createElement("option"); o.value = m; o.textContent = MONTH_NAME(m); sel.appendChild(o); });
sel.value = D.months[D.months.length - 1];
$("#period").textContent = "Reconciled SAP · Tally · Bank, " + MONTH_NAME(D.months[0]) + " – " + MONTH_NAME(D.months[D.months.length - 1]);
let excType = "all";

function kpis(m) {
  const f = D.mis[m], i = D.months.indexOf(m), p = i > 0 ? D.mis[D.months[i - 1]] : null;
  const delta = k => p ? ((f[k] - p[k]) >= 0 ? "▲ " : "▼ ") + lakhCr(Math.abs(f[k] - p[k])) + " vs " + MONTH_NAME(D.months[i-1]) : "first month";
  const tiles = [
    ["Revenue", f.revenue, delta("revenue")], ["Expenses", f.expenses, delta("expenses")],
    ["Net cash flow", f.net_cash_flow, delta("net_cash_flow")], ["Closing bank balance", f.closing_bank_balance, delta("closing_bank_balance")],
    ["Receivables outstanding", f.receivables_outstanding, delta("receivables_outstanding")],
    ["Payables outstanding", f.payables_outstanding, delta("payables_outstanding")],
    ["Unreconciled bank lines", null, "₹ " + inr(f.unreconciled_amount) + " not linked to the books", f.unreconciled_count],
  ];
  $("#kpis").innerHTML = tiles.map(([l, v, d, n]) => `<div class="card kpi"><div class="label">${l}</div>
    <div class="value">${n != null ? n : "₹ " + inr(v)}</div><div class="delta">${d}</div></div>`).join("");
}

// ---- generic small chart: grouped bars (one axis, zero baseline) -------------
function barChart(el, series, opts = {}) {
  const W = 340, H = 190, L = 58, R = 8, T = 10, B = 26;
  const vals = series.flatMap(s => s.values);
  // "nice" tick step (1/2/2.5/5 x 10^k) so gridlines land on round rupee values
  const rawLo = Math.min(0, ...vals), rawHi = Math.max(0, ...vals);
  const rough = (rawHi - rawLo) / 4 || 1, mag = Math.pow(10, Math.floor(Math.log10(rough)));
  const step = [1, 2, 2.5, 5, 10].map(f => f * mag).find(x => x >= rough);
  const lo = Math.floor(rawLo / step) * step, hi = Math.ceil(rawHi / step) * step;
  const y = v => T + (H - T - B) * (hi - v) / (hi - lo || 1);
  const n = D.months.length, band = (W - L - R) / n, gap = 2, bw = Math.min(28, (band * 0.7 - gap * (series.length - 1)) / series.length);
  let s = `<svg viewBox="0 0 ${W} ${H}" width="100%" role="img" aria-label="${opts.label || ""}">`;
  for (let v = lo; v <= hi + step / 2; v += step) {
    s += `<line x1="${L}" x2="${W - R}" y1="${y(v)}" y2="${y(v)}" stroke="var(--grid)"/>`;
    s += `<text x="${L - 6}" y="${y(v) + 4}" text-anchor="end">${lakhCr(v)}</text>`; }
  s += `<line x1="${L}" x2="${W - R}" y1="${y(0)}" y2="${y(0)}" stroke="var(--text-secondary)" stroke-width="1"/>`;
  D.months.forEach((m, i) => {
    const x0 = L + band * i + (band - (bw * series.length + gap * (series.length - 1))) / 2;
    const active = m === sel.value;
    series.forEach((se, j) => {
      const v = se.values[i], x = x0 + j * (bw + gap), y1 = y(Math.max(v, 0)), y2 = y(Math.min(v, 0)), h = Math.max(1, y2 - y1);
      const r = Math.min(4, bw / 2), up = v >= 0;
      const path = up ? `M${x},${y2} V${y1 + r} Q${x},${y1} ${x + r},${y1} H${x + bw - r} Q${x + bw},${y1} ${x + bw},${y1 + r} V${y2} Z`
                      : `M${x},${y1} V${y2 - r} Q${x},${y2} ${x + r},${y2} H${x + bw - r} Q${x + bw},${y2} ${x + bw},${y2 - r} V${y1} Z`;
      s += `<path d="${h < 2*r ? `M${x},${y1} h${bw} v${h} h${-bw} Z` : path}" fill="${se.color}" opacity="${active ? 1 : 0.45}"/>`;
      s += `<rect x="${x - 3}" y="${T}" width="${bw + 6}" height="${H - T - B}" fill="transparent" data-tip="${MONTH_NAME(m)}<br><b>${se.name}</b>: ₹ ${inr(v)}"/>`;
    });
    s += `<text x="${L + band * i + band / 2}" y="${H - 8}" text-anchor="middle" style="${active ? "fill:var(--text-primary);font-weight:600" : ""}">${MONTH_NAME(m)}</text>`;
  });
  if (opts.line) {  // secondary info as text annotation, never a second y-axis
    s += opts.line;
  }
  el.innerHTML = s + "</svg>";
  el.querySelectorAll("[data-tip]").forEach(r => { r.addEventListener("mousemove", e => showTip(e, r.dataset.tip)); r.addEventListener("mouseleave", hideTip); });
}

function trends() {
  const g = k => D.months.map(m => D.mis[m][k]);
  barChart($("#c-rev"), [{name: "Revenue", values: g("revenue"), color: "var(--series-1)"},
                         {name: "Expenses", values: g("expenses"), color: "var(--series-2)"}], {label: "Revenue and expenses by month"});
  barChart($("#c-cash"), [{name: "Net cash flow", values: g("net_cash_flow"), color: "var(--series-1)"}], {label: "Net cash flow by month"});
  const el = $("#c-cash");
  el.insertAdjacentHTML("beforeend", `<div class="sub">Closing balance: ${D.months.map(m => MONTH_NAME(m) + " ₹ " + lakhCr(D.mis[m].closing_bank_balance)).join(" · ")}</div>`);
  barChart($("#c-out"), [{name: "Receivables", values: g("receivables_outstanding"), color: "var(--series-1)"},
                         {name: "Payables", values: g("payables_outstanding"), color: "var(--series-2)"}], {label: "Outstanding by month"});
}

function vendors(m) {
  const v = D.mis[m].top_5_vendors, max = Math.max(...v.map(x => x.net_amount), 1);
  $("#vendors").innerHTML = v.map(x => `<div class="bar-row"><span>${x.vendor}</span>
    <div class="bar-track"><div class="bar-fill" style="width:${100 * x.net_amount / max}%"></div></div>
    <span class="num" style="text-align:right">₹ ${inr(x.net_amount)}</span></div>`).join("")
    + `<p class="sub">Share of the month's purchases: ${(100 * v.reduce((a, x) => a + x.net_amount, 0) / D.mis[m].expenses).toFixed(1)}%</p>`;
}

function recon(m) {
  const s = D.links[m], c = D.cover[m], r = D.rules[m];
  const pct = (a, b) => b ? (100 * a / b).toFixed(1) + "%" : "–";
  const names = {sap_tally_reference: "SAP→Tally: reference in narration", sap_tally_party_amount: "SAP→Tally: party + amount net of TDS",
    sap_tally_party_amount_combo: "SAP→Tally: one voucher, several invoices", sap_tally_part_payment: "SAP→Tally: part payment",
    tally_bank_amount_date: "Tally→Bank: same amount, party, date window", tally_bank_many_to_one: "Tally→Bank: one bank line, several vouchers",
    tally_bank_amount_mismatch: "Tally→Bank: amounts differ (flagged)", journal_bank_charges: "Journal → bank charges",
    journal_interest: "Journal → interest credit"};
  $("#recon").innerHTML = `<table>
    <tr><th>Coverage</th><th class="num">Linked</th><th class="num">Total</th><th class="num">%</th></tr>
    <tr><td>Tally vouchers dated in month</td><td class="num">${c.vouchers_linked}</td><td class="num">${c.vouchers}</td><td class="num">${pct(c.vouchers_linked, c.vouchers)}</td></tr>
    <tr><td>Bank lines dated in month</td><td class="num">${c.bank_linked}</td><td class="num">${c.bank}</td><td class="num">${pct(c.bank_linked, c.bank)}</td></tr>
    </table><br><table><tr><th>Links in matches.csv by rule</th><th class="num">Count</th></tr>
    ${Object.entries(r).sort((a, b) => b[1] - a[1]).map(([k, n]) => `<tr><td>${names[k] || k}</td><td class="num">${n}</td></tr>`).join("")}
    <tr><td><b>Total</b> (exact ${s.exact} · fuzzy ${s.fuzzy} · review ${s.review})</td><td class="num"><b>${s.exact + s.fuzzy + s.review}</b></td></tr></table>`;
}

function exceptions(m) {
  const all = D.exceptions.filter(e => e.month === m), types = ["all", ...new Set(all.map(e => e.type))];
  if (!types.includes(excType)) excType = "all";
  $("#exc-filter").innerHTML = types.map(t => `<button class="chip ${t === excType ? "on" : ""}" data-t="${t}">${t === "all" ? "All" : t.replace("_", " ")} (${t === "all" ? all.length : all.filter(e => e.type === t).length})</button>`).join("");
  $("#exc-filter").querySelectorAll("button").forEach(b => b.onclick = () => { excType = b.dataset.t; exceptions(m); });
  const rows = all.filter(e => excType === "all" || e.type === excType);
  $("#exc-count").textContent = `· ${all.length} in ${MONTH_NAME(m)}`;
  $("#exc-body").innerHTML = rows.map(e => `<tr><td>${e.date}</td><td>${e.source}</td><td><code>${e.id}</code></td>
    <td><span class="tag ${e.type}">${e.type.replace("_", " ")}</span></td><td>${e.party}</td>
    <td class="num">${inr(e.amount)}</td><td>${e.note}</td></tr>`).join("") || `<tr><td colspan="7" class="muted">No exceptions</td></tr>`;
}

function transit(m) {
  const rows = D.transit.filter(t => t.month === m);
  $("#transit-card").style.display = rows.length ? "" : "none";
  $("#transit-body").innerHTML = rows.map(t => `<tr><td>${t.date}</td><td><code>${t.id}</code></td><td>${t.party}</td><td>${t.dir}</td><td class="num">${inr(t.amount)}</td></tr>`).join("");
}
function render() { const m = sel.value; kpis(m); trends(); vendors(m); recon(m); exceptions(m); transit(m); }
sel.onchange = render;
render();
</script>
</body>
</html>
"""
