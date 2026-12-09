"""Typed records loaded from the clean tables, used by the reconciliation."""
from __future__ import annotations

import sqlite3
from dataclasses import dataclass, field
from datetime import date


@dataclass
class Invoice:
    doc_no: str
    posting_date: date
    doc_type: str            # Sales / Purchase
    party_id: str
    party_name: str
    reference: str
    net: int                 # paise
    gst: int
    gross: int
    due_date: date | None

    @property
    def direction(self) -> str:   # direction of the cash that settles it
        return "in" if self.doc_type == "Sales" else "out"


@dataclass
class Voucher:
    voucher_no: str
    vdate: date
    vtype: str
    ledger: str
    narration: str
    direction: str
    amount: int              # paise
    party_id: str | None = None     # resolved SAP party
    party_rule: str = ""            # how the party was resolved (name / reference)
    refs: list[str] = field(default_factory=list)   # reference keys found in the narration
    chq: str = ""                   # cheque number in the narration, if any


@dataclass
class BankLine:
    txn_id: str
    tdate: date
    value_date: date | None
    description: str
    ref_no: str
    direction: str
    amount: int
    balance: int | None
    line_no: int
    name: str = ""           # counterparty name parsed out of the description
    kind: str = ""           # rtgs/neft/chq/clg/charge/interest/other
    chq: str = ""            # cheque number, for CHQ PAID / CLG CR lines
    refs: str = ""           # reference text after the name (e.g. "INV 2103 INV 2140")


@dataclass
class Data:
    invoices: dict[str, Invoice] = field(default_factory=dict)
    vouchers: dict[str, Voucher] = field(default_factory=dict)
    bank: dict[str, BankLine] = field(default_factory=dict)
    parties: dict[str, tuple[str, str]] = field(default_factory=dict)  # id -> (name, kind)
    opening_bank: int | None = None
    opening_book: int | None = None


def _d(s):
    return date.fromisoformat(s) if s else None


def load(conn: sqlite3.Connection) -> Data:
    data = Data()
    for r in conn.execute("SELECT party_id, name, kind FROM parties"):
        data.parties[r["party_id"]] = (r["name"], r["kind"])
    for r in conn.execute("SELECT * FROM invoices ORDER BY posting_date, document_no"):
        data.invoices[r["document_no"]] = Invoice(
            r["document_no"], _d(r["posting_date"]), r["doc_type"], r["party_id"],
            data.parties[r["party_id"]][0], r["reference"] or "", r["net_paise"], r["gst_paise"],
            r["gross_paise"], _d(r["due_date"]))
    for r in conn.execute("SELECT * FROM vouchers ORDER BY voucher_date, voucher_no"):
        data.vouchers[r["voucher_no"]] = Voucher(
            r["voucher_no"], _d(r["voucher_date"]), r["voucher_type"], r["party_ledger"],
            r["narration"] or "", r["direction"], r["amount_paise"])
    for r in conn.execute("SELECT * FROM bank_lines ORDER BY line_no"):
        data.bank[r["txn_id"]] = BankLine(
            r["txn_id"], _d(r["txn_date"]), _d(r["value_date"]), r["description"] or "",
            r["ref_no"] or "", r["direction"], r["amount_paise"], r["balance_paise"], r["line_no"])
    ob = conn.execute("SELECT * FROM opening_balance ORDER BY as_of LIMIT 1").fetchone()
    if ob:
        data.opening_bank, data.opening_book = ob["bank_paise"], ob["book_paise"]
    return data
