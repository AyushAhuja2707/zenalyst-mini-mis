"""SQLite schema and idempotent ingest.

Two layers:
  * raw_*   : every source row exactly as it appeared in the file (text),
              keyed by the source's own ID column, so re-importing the same
              file updates in place instead of duplicating.
  * clean   : parties, invoices, vouchers, bank_lines with typed columns
              (ISO dates, integer paise amounts, direction in/out).
Results of a run (links, exceptions, mis_monthly) are rebuilt on every run.
"""
from __future__ import annotations

import csv
import hashlib
import json
import os
import sqlite3
from datetime import datetime
from pathlib import Path

from .parse import parse_amount, parse_date

SCHEMA = """
PRAGMA foreign_keys = ON;

CREATE TABLE IF NOT EXISTS import_batch (
    batch_id     INTEGER PRIMARY KEY AUTOINCREMENT,
    source       TEXT NOT NULL CHECK (source IN ('sap','tally','bank','opening')),
    file_name    TEXT NOT NULL,
    file_sha256  TEXT NOT NULL,
    row_count    INTEGER NOT NULL,
    imported_at  TEXT NOT NULL
);

-- raw layer: text exactly as received ---------------------------------------
CREATE TABLE IF NOT EXISTS raw_sap (
    document_no TEXT PRIMARY KEY, row_json TEXT NOT NULL, batch_id INTEGER REFERENCES import_batch);
CREATE TABLE IF NOT EXISTS raw_tally (
    voucher_no  TEXT PRIMARY KEY, row_json TEXT NOT NULL, batch_id INTEGER REFERENCES import_batch);
CREATE TABLE IF NOT EXISTS raw_bank (
    txn_id      TEXT PRIMARY KEY, row_json TEXT NOT NULL, batch_id INTEGER REFERENCES import_batch);

-- clean layer ---------------------------------------------------------------
CREATE TABLE IF NOT EXISTS parties (
    party_id   TEXT PRIMARY KEY,                 -- SAP Customer/Vendor ID
    name       TEXT NOT NULL,                    -- SAP name (canonical)
    kind       TEXT NOT NULL CHECK (kind IN ('customer','vendor'))
);

CREATE TABLE IF NOT EXISTS party_alias (            -- learned names in Tally / bank
    source     TEXT NOT NULL CHECK (source IN ('tally','bank')),
    alias      TEXT NOT NULL,
    party_id   TEXT NOT NULL REFERENCES parties(party_id),
    rule       TEXT NOT NULL,
    PRIMARY KEY (source, alias)
);

CREATE TABLE IF NOT EXISTS invoices (
    document_no  TEXT PRIMARY KEY,
    posting_date TEXT NOT NULL,                  -- ISO yyyy-mm-dd
    doc_type     TEXT NOT NULL CHECK (doc_type IN ('Sales','Purchase')),
    party_id     TEXT NOT NULL REFERENCES parties(party_id),
    reference    TEXT,
    net_paise    INTEGER NOT NULL,
    gst_paise    INTEGER NOT NULL,
    gross_paise  INTEGER NOT NULL,
    due_date     TEXT
);
CREATE INDEX IF NOT EXISTS ix_invoices_party_date ON invoices(party_id, posting_date);
CREATE INDEX IF NOT EXISTS ix_invoices_reference  ON invoices(reference);
CREATE INDEX IF NOT EXISTS ix_invoices_type_date  ON invoices(doc_type, posting_date);

CREATE TABLE IF NOT EXISTS vouchers (
    voucher_no   TEXT PRIMARY KEY,
    voucher_date TEXT NOT NULL,
    voucher_type TEXT NOT NULL,                  -- Receipt / Payment / Journal
    party_ledger TEXT NOT NULL,
    narration    TEXT,
    direction    TEXT NOT NULL CHECK (direction IN ('in','out')),  -- Debit = in, Credit = out
    amount_paise INTEGER NOT NULL CHECK (amount_paise >= 0)
);
CREATE INDEX IF NOT EXISTS ix_vouchers_date   ON vouchers(voucher_date);
CREATE INDEX IF NOT EXISTS ix_vouchers_amount ON vouchers(direction, amount_paise);
CREATE INDEX IF NOT EXISTS ix_vouchers_ledger ON vouchers(party_ledger);

CREATE TABLE IF NOT EXISTS bank_lines (
    txn_id       TEXT PRIMARY KEY,
    txn_date     TEXT NOT NULL,
    value_date   TEXT,
    description  TEXT,
    ref_no       TEXT,
    direction    TEXT NOT NULL CHECK (direction IN ('in','out')),
    amount_paise INTEGER NOT NULL CHECK (amount_paise >= 0),
    balance_paise INTEGER,
    line_no      INTEGER NOT NULL                -- position in statement (orders same-day lines)
);
CREATE INDEX IF NOT EXISTS ix_bank_date   ON bank_lines(txn_date);
CREATE INDEX IF NOT EXISTS ix_bank_amount ON bank_lines(direction, amount_paise);

CREATE TABLE IF NOT EXISTS opening_balance (
    as_of        TEXT PRIMARY KEY,
    book_paise   INTEGER,
    bank_paise   INTEGER
);

-- results (rebuilt on every run) --------------------------------------------
CREATE TABLE IF NOT EXISTS links (
    match_id     TEXT NOT NULL,
    left_source  TEXT NOT NULL,
    left_id      TEXT NOT NULL,
    right_source TEXT NOT NULL,
    right_id     TEXT NOT NULL,
    match_type   TEXT NOT NULL CHECK (match_type IN ('exact','fuzzy','review')),
    confidence   REAL NOT NULL CHECK (confidence BETWEEN 0 AND 1),
    reason       TEXT NOT NULL,
    rule         TEXT NOT NULL,                  -- machine name of the pass that made it
    PRIMARY KEY (left_source, left_id, right_source, right_id)
);
CREATE INDEX IF NOT EXISTS ix_links_right ON links(right_source, right_id);

CREATE TABLE IF NOT EXISTS exceptions (
    source         TEXT NOT NULL,
    record_id      TEXT NOT NULL,
    exception_type TEXT NOT NULL CHECK (exception_type IN
                   ('unmatched','duplicate','amount_mismatch','needs_review')),
    note           TEXT NOT NULL,
    record_date    TEXT,
    PRIMARY KEY (source, record_id)               -- at most one exception per record
);

CREATE TABLE IF NOT EXISTS mis_monthly (
    month        TEXT PRIMARY KEY,
    figures_json TEXT NOT NULL
);
"""

# Columns we need from each source, with tolerant header matching.
_SAP_COLS = {
    "posting date": "posting_date", "document no": "document_no", "document type": "doc_type",
    "customer/vendor id": "party_id", "customer/vendor name": "party_name", "reference": "reference",
    "net amount": "net", "gst amount": "gst", "gross amount": "gross", "due date": "due_date",
}
_TALLY_COLS = {
    "date": "date", "voucher type": "vtype", "voucher no": "voucher_no", "party ledger": "ledger",
    "narration": "narration", "debit": "debit", "credit": "credit",
}
_BANK_COLS = {
    "txn date": "txn_date", "value date": "value_date", "description": "description",
    "ref / cheque no": "ref_no", "debit": "debit", "credit": "credit", "balance": "balance",
    "txn id": "txn_id",
}


def _norm_header(h: str) -> str:
    return " ".join(h.replace("﻿", "").strip().lower().replace("_", " ").split())


def connect(db_path: str | os.PathLike) -> sqlite3.Connection:
    conn = sqlite3.connect(str(db_path))
    conn.row_factory = sqlite3.Row
    conn.executescript(SCHEMA)
    return conn


def _read_csv(path: Path) -> tuple[list[str], list[dict]]:
    with open(path, newline="", encoding="utf-8-sig") as fh:
        reader = csv.DictReader(fh)
        rows = [r for r in reader if any((v or "").strip() for v in r.values())]
        return list(reader.fieldnames or []), rows


def detect_sources(folder: str | os.PathLike) -> dict[str, Path]:
    """Find the SAP, Tally and bank CSVs in a folder by their headers, not their names."""
    found: dict[str, Path] = {}
    for path in sorted(Path(folder).glob("*.csv")):
        with open(path, newline="", encoding="utf-8-sig") as fh:
            header = {_norm_header(h) for h in next(csv.reader(fh), [])}
        if {"document no", "gross amount"} <= header:
            found.setdefault("sap", path)
        elif {"voucher no", "party ledger"} <= header:
            found.setdefault("tally", path)
        elif {"txn id", "balance"} <= header:
            found.setdefault("bank", path)
    missing = {"sap", "tally", "bank"} - found.keys()
    if missing:
        raise SystemExit(f"Input folder {folder} is missing CSV(s) for: {', '.join(sorted(missing))}")
    return found


def _remap(row: dict, colmap: dict) -> dict:
    out = {}
    for k, v in row.items():
        if k is None:
            continue
        key = colmap.get(_norm_header(k))
        if key:
            out[key] = (v or "").strip()
    return out


def _sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def _batch(conn, source, path, n) -> int:
    cur = conn.execute(
        "INSERT INTO import_batch(source, file_name, file_sha256, row_count, imported_at) VALUES (?,?,?,?,?)",
        (source, path.name, _sha256(path), n, datetime.now().isoformat(timespec="seconds")))
    return cur.lastrowid


def ingest(conn: sqlite3.Connection, folder: str | os.PathLike) -> dict[str, int]:
    """Load the three CSVs (and opening balances if present). Safe to run repeatedly:
    every table is keyed by the source ID and written with upserts."""
    files = detect_sources(folder)
    counts = {}

    # ---- SAP -------------------------------------------------------------
    _, rows = _read_csv(files["sap"])
    bid = _batch(conn, "sap", files["sap"], len(rows))
    for raw in rows:
        r = _remap(raw, _SAP_COLS)
        doc = r["document_no"]
        conn.execute("INSERT INTO raw_sap VALUES (?,?,?) ON CONFLICT(document_no) DO UPDATE SET "
                     "row_json=excluded.row_json, batch_id=excluded.batch_id",
                     (doc, json.dumps(raw), bid))
        dtype = "Sales" if r["doc_type"].lower().startswith("s") else "Purchase"
        kind = "customer" if dtype == "Sales" else "vendor"
        conn.execute("INSERT INTO parties VALUES (?,?,?) ON CONFLICT(party_id) DO UPDATE SET "
                     "name=excluded.name", (r["party_id"], r["party_name"], kind))
        net, gst, gross = parse_amount(r["net"]), parse_amount(r.get("gst")), parse_amount(r["gross"])
        if gst is None:
            gst = gross - net
        due = parse_date(r.get("due_date"))
        conn.execute(
            "INSERT INTO invoices VALUES (?,?,?,?,?,?,?,?,?) ON CONFLICT(document_no) DO UPDATE SET "
            "posting_date=excluded.posting_date, doc_type=excluded.doc_type, party_id=excluded.party_id, "
            "reference=excluded.reference, net_paise=excluded.net_paise, gst_paise=excluded.gst_paise, "
            "gross_paise=excluded.gross_paise, due_date=excluded.due_date",
            (doc, parse_date(r["posting_date"]).isoformat(), dtype, r["party_id"], r.get("reference"),
             net, gst, gross, due.isoformat() if due else None))
    counts["sap"] = len(rows)

    # ---- Tally -----------------------------------------------------------
    _, rows = _read_csv(files["tally"])
    bid = _batch(conn, "tally", files["tally"], len(rows))
    for raw in rows:
        r = _remap(raw, _TALLY_COLS)
        vno = r["voucher_no"]
        conn.execute("INSERT INTO raw_tally VALUES (?,?,?) ON CONFLICT(voucher_no) DO UPDATE SET "
                     "row_json=excluded.row_json, batch_id=excluded.batch_id",
                     (vno, json.dumps(raw), bid))
        dr, cr = parse_amount(r.get("debit")) or 0, parse_amount(r.get("credit")) or 0
        direction, amount = ("in", dr - cr) if dr >= cr else ("out", cr - dr)
        conn.execute(
            "INSERT INTO vouchers VALUES (?,?,?,?,?,?,?) ON CONFLICT(voucher_no) DO UPDATE SET "
            "voucher_date=excluded.voucher_date, voucher_type=excluded.voucher_type, "
            "party_ledger=excluded.party_ledger, narration=excluded.narration, "
            "direction=excluded.direction, amount_paise=excluded.amount_paise",
            (vno, parse_date(r["date"]).isoformat(), r.get("vtype") or "", r.get("ledger") or "",
             r.get("narration") or "", direction, amount))
    counts["tally"] = len(rows)

    # ---- Bank ------------------------------------------------------------
    _, rows = _read_csv(files["bank"])
    bid = _batch(conn, "bank", files["bank"], len(rows))
    for i, raw in enumerate(rows, 1):
        r = _remap(raw, _BANK_COLS)
        tid = r["txn_id"]
        conn.execute("INSERT INTO raw_bank VALUES (?,?,?) ON CONFLICT(txn_id) DO UPDATE SET "
                     "row_json=excluded.row_json, batch_id=excluded.batch_id",
                     (tid, json.dumps(raw), bid))
        dr, cr = parse_amount(r.get("debit")) or 0, parse_amount(r.get("credit")) or 0
        direction, amount = ("in", cr - dr) if cr >= dr else ("out", dr - cr)
        vd = parse_date(r.get("value_date"))
        conn.execute(
            "INSERT INTO bank_lines VALUES (?,?,?,?,?,?,?,?,?) ON CONFLICT(txn_id) DO UPDATE SET "
            "txn_date=excluded.txn_date, value_date=excluded.value_date, description=excluded.description, "
            "ref_no=excluded.ref_no, direction=excluded.direction, amount_paise=excluded.amount_paise, "
            "balance_paise=excluded.balance_paise, line_no=excluded.line_no",
            (tid, parse_date(r["txn_date"]).isoformat(), vd.isoformat() if vd else None,
             r.get("description") or "", r.get("ref_no") or "", direction, amount,
             parse_amount(r.get("balance")), i))
    counts["bank"] = len(rows)

    # ---- Opening balances (optional) -------------------------------------
    ob = Path(folder) / "opening_balances.json"
    if ob.exists():
        data = json.loads(ob.read_text(encoding="utf-8"))
        book = data.get("tally_bank_ledger_opening_balance")
        bank = data.get("bank_statement_opening_balance")
        conn.execute("INSERT INTO opening_balance VALUES (?,?,?) ON CONFLICT(as_of) DO UPDATE SET "
                     "book_paise=excluded.book_paise, bank_paise=excluded.bank_paise",
                     (data.get("as_of", ""), parse_amount(str(book)) if book is not None else None,
                      parse_amount(str(bank)) if bank is not None else None))
    conn.commit()
    return counts
