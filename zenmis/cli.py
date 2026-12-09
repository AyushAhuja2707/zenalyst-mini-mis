"""Command line: run --input <folder> --output <folder> [--month YYYY-MM] [--db path] [--rules file]"""
from __future__ import annotations

import argparse
import sys
import time
from pathlib import Path

from . import db, mis, model, output
from .reconcile import reconcile


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(prog="run", description="Reconcile SAP, Tally and bank data and produce MIS figures.")
    ap.add_argument("--input", required=True, help="folder holding the SAP, Tally and bank CSVs")
    ap.add_argument("--output", required=True, help="folder to write matches.csv, exceptions.csv, mis_summary.json")
    ap.add_argument("--month", help="month for the top-level matches/exceptions files (default: latest month in the data)")
    ap.add_argument("--db", help="SQLite database file (default: <output>/zenmis.db)")
    ap.add_argument("--rules", help="(bonus, not implemented) plain-English rules file; accepted and ignored")
    ap.add_argument("--no-dashboard", action="store_true", help="skip writing dashboard.html")
    args = ap.parse_args(argv)

    t0 = time.time()
    out = Path(args.output)
    out.mkdir(parents=True, exist_ok=True)
    db_path = Path(args.db) if args.db else out / "zenmis.db"

    conn = db.connect(db_path)
    counts = db.ingest(conn, args.input)
    print(f"[ingest] sap={counts['sap']} tally={counts['tally']} bank={counts['bank']} -> {db_path}")

    data = model.load(conn)
    res = reconcile(data)
    mids = output.assign_match_ids(res, data)

    months = mis.months_in(data)
    figures = {m: mis.compute(data, res, m) for m in months}
    output.write_mis(out / "mis_summary.json", figures)

    for m in months:
        output.write_month(out / "months" / m, m, res, data, mids)
    target = args.month or months[-1]
    n_links, n_exc = output.write_month(out, target, res, data, mids)
    output.persist(conn, res, data, mids, figures)
    print(f"[reconcile] {len(res.links)} links, {len(res.exceptions)} exceptions over {', '.join(months)}")
    print(f"[output] {target}: {n_links} links, {n_exc} exceptions -> {out}")

    if args.rules:
        # The bonus rule engine is not implemented (its sample rules were not in the data
        # pack); accept the flag so the core outputs are still produced.
        print(f"[rules] --rules {args.rules} ignored: the bonus rule engine is not part of this build")

    if not args.no_dashboard:
        from . import dashboard
        path = dashboard.build(conn, data, out, months, res.in_transit)
        print(f"[dashboard] {path}")
    conn.close()
    print(f"done in {time.time() - t0:.1f}s")
    return 0


if __name__ == "__main__":
    sys.exit(main())
