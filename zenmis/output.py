"""Write matches.csv, exceptions.csv and mis_summary.json, and persist results to the DB.

Month scoping follows the README conventions of the July answer key:
  * sap-tally link  -> month of the Tally voucher
  * tally-bank link -> month of the voucher AND month of the bank line (it can be in both)
  * exception       -> month of the flagged record
"""
from __future__ import annotations

import csv
import json
import sqlite3
from pathlib import Path

from .model import Data
from .parse import month_key
from .reconcile import Link, Result

MATCH_COLS = ["match_id", "left_source", "left_id", "right_source", "right_id",
              "match_type", "confidence", "reason"]
EXC_COLS = ["source", "record_id", "exception_type", "note"]


def link_months(link: Link, data: Data) -> set[str]:
    ms = set()
    for src, rid in ((link.left_source, link.left_id), (link.right_source, link.right_id)):
        if src == "tally":
            ms.add(month_key(data.vouchers[rid].vdate))
        elif src == "bank" and link.left_source == "tally":
            ms.add(month_key(data.bank[rid].tdate))
    return ms


def assign_match_ids(res: Result, data: Data) -> dict[str, str]:
    """One match_id per payment group (a voucher with its invoices and bank lines),
    numbered in date order so ids are stable from run to run."""
    def gdate(g):
        v = data.vouchers.get(g)
        return (v.vdate.isoformat() if v else "9999", g)
    groups = sorted({l.group for l in res.links}, key=gdate)
    return {g: f"M{i:05d}" for i, g in enumerate(groups, 1)}


def _sorted_links(res: Result):
    order = {"sap": 0, "tally": 1}
    return sorted(res.links, key=lambda l: (l.group, order.get(l.left_source, 2), l.left_id, l.right_id))


def write_month(out_dir: Path, month: str, res: Result, data: Data, mids: dict[str, str]):
    out_dir.mkdir(parents=True, exist_ok=True)
    rows = [l for l in _sorted_links(res) if month in link_months(l, data)]
    rows.sort(key=lambda l: (mids[l.group], 0 if l.left_source == "sap" else 1, l.left_id, l.right_id))
    with open(out_dir / "matches.csv", "w", newline="", encoding="utf-8") as fh:
        w = csv.writer(fh)
        w.writerow(MATCH_COLS)
        for l in rows:
            w.writerow([mids[l.group], l.left_source, l.left_id, l.right_source, l.right_id,
                        l.match_type, f"{l.confidence:g}" if l.confidence != 1 else "1.0", l.reason])
    excs = sorted((e for e in res.exceptions.values() if month_key(e.record_date) == month),
                  key=lambda e: (e.source, e.record_date, e.record_id))
    with open(out_dir / "exceptions.csv", "w", newline="", encoding="utf-8") as fh:
        w = csv.writer(fh)
        w.writerow(EXC_COLS)
        for e in excs:
            w.writerow([e.source, e.record_id, e.exception_type, e.note])
    return len(rows), len(excs)


def write_mis(path: Path, mis: dict[str, dict]):
    path.write_text(json.dumps(mis, indent=2), encoding="utf-8")


def persist(conn: sqlite3.Connection, res: Result, data: Data, mids: dict[str, str], mis: dict[str, dict]):
    """Store this run's results; they are rebuilt from scratch on every run."""
    conn.execute("DELETE FROM links")
    conn.execute("DELETE FROM exceptions")
    conn.execute("DELETE FROM mis_monthly")
    conn.execute("DELETE FROM party_alias")
    conn.executemany(
        "INSERT OR REPLACE INTO links VALUES (?,?,?,?,?,?,?,?,?)",
        [(mids[l.group], l.left_source, l.left_id, l.right_source, l.right_id, l.match_type,
          l.confidence, l.reason, l.rule) for l in res.links])
    conn.executemany(
        "INSERT OR REPLACE INTO exceptions VALUES (?,?,?,?,?)",
        [(e.source, e.record_id, e.exception_type, e.note, e.record_date.isoformat())
         for e in res.exceptions.values()])
    conn.executemany("INSERT OR REPLACE INTO mis_monthly VALUES (?,?)",
                     [(m, json.dumps(f)) for m, f in mis.items()])
    aliases = {}
    for v in data.vouchers.values():
        if v.party_id:
            aliases[("tally", v.ledger)] = (v.party_id, v.party_rule or "name")
    conn.executemany("INSERT OR REPLACE INTO party_alias VALUES (?,?,?,?)",
                     [(s, a, pid, rule) for (s, a), (pid, rule) in aliases.items()])
    conn.commit()
