"""Monthly MIS figures, computed from the clean tables and the reconciliation result."""
from __future__ import annotations

import calendar
from collections import defaultdict
from datetime import date

from .model import Data
from .parse import month_key, rupees
from .reconcile import Result


def month_end(month: str) -> date:
    y, m = int(month[:4]), int(month[5:7])
    return date(y, m, calendar.monthrange(y, m)[1])


def months_in(data: Data) -> list[str]:
    """Months covered by the bank statement and Tally (the period being reported)."""
    ms = {month_key(b.tdate) for b in data.bank.values()} | {month_key(v.vdate) for v in data.vouchers.values()}
    return sorted(ms)


def compute(data: Data, res: Result, month: str) -> dict:
    me = month_end(month)
    in_month = lambda d: month_key(d) == month  # noqa: E731

    sales = [i for i in data.invoices.values() if i.doc_type == "Sales"]
    purchases = [i for i in data.invoices.values() if i.doc_type == "Purchase"]

    revenue = sum(i.net for i in sales if in_month(i.posting_date))
    expenses = sum(i.net for i in purchases if in_month(i.posting_date))

    lines = sorted((b for b in data.bank.values() if in_month(b.tdate)), key=lambda b: b.line_no)
    net_cash = sum(b.amount if b.direction == "in" else -b.amount for b in lines)
    closing = lines[-1].balance if lines else None

    def outstanding(invs):
        # open at month end: posted by then and not fully settled by a voucher dated by then
        return sum(i.gross for i in invs if i.posting_date <= me
                   and not (i.doc_no in res.settled_on and res.settled_on[i.doc_no] <= me))

    vendor_net = defaultdict(int)
    for i in purchases:
        if in_month(i.posting_date):
            vendor_net[i.party_name] += i.net
    top5 = sorted(vendor_net.items(), key=lambda kv: (-kv[1], kv[0]))[:5]

    # bank lines of the month with no link to a voucher dated on or before month end
    linked_by_me = set()
    for l in res.links:
        if l.right_source == "bank" and l.left_source == "tally":
            if data.vouchers[l.left_id].vdate <= me:
                linked_by_me.add(l.right_id)
    unrec = [b for b in lines if b.txn_id not in linked_by_me]

    return {
        "revenue": rupees(revenue),
        "expenses": rupees(expenses),
        "net_cash_flow": rupees(net_cash),
        "closing_bank_balance": rupees(closing),
        "receivables_outstanding": rupees(outstanding(sales)),
        "payables_outstanding": rupees(outstanding(purchases)),
        "top_5_vendors": [{"vendor": n, "net_amount": rupees(a)} for n, a in top5],
        "unreconciled_count": len(unrec),
        "unreconciled_amount": rupees(sum(b.amount for b in unrec)),
    }
