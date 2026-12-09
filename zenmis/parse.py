"""Parsing helpers for the messy source formats.

Amounts are converted to integer paise (1 rupee = 100 paise) so that all
arithmetic in the reconciliation is exact. Dates are converted to
``datetime.date``.
"""
from __future__ import annotations

import re
from datetime import date, datetime
from decimal import ROUND_HALF_EVEN, ROUND_HALF_UP, Decimal, InvalidOperation

_MONTHS = {m: i for i, m in enumerate(
    ["jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec"], 1)}


def parse_date(text: str | None) -> date | None:
    """Parse any date format seen in the files (Indian day-first convention).

    Handles: 21.05.2026, 04/07/2026, 04-07-2026, 2026-07-04, 4-Jul-26,
    04-Jul-2026, 4 Jul 2026, 04/07/26.
    """
    if text is None:
        return None
    s = str(text).strip()
    if not s:
        return None
    # ISO: 2026-07-04 (optionally followed by a time)
    m = re.match(r"^(\d{4})[-/.](\d{1,2})[-/.](\d{1,2})", s)
    if m:
        return date(int(m.group(1)), int(m.group(2)), int(m.group(3)))
    # Day first numeric: 04/07/2026, 21.05.2026, 4-7-26
    m = re.match(r"^(\d{1,2})[-/.](\d{1,2})[-/.](\d{2,4})$", s)
    if m:
        d, mo, y = int(m.group(1)), int(m.group(2)), int(m.group(3))
        if y < 100:
            y += 2000
        return date(y, mo, d)
    # Month name: 4-Jul-26, 04 Jul 2026, 4-July-2026
    m = re.match(r"^(\d{1,2})[-/ .]([A-Za-z]{3,9})[-/ .,]+(\d{2,4})$", s)
    if m:
        mo = _MONTHS.get(m.group(2)[:3].lower())
        if mo:
            y = int(m.group(3))
            if y < 100:
                y += 2000
            return date(y, mo, int(m.group(1)))
    for fmt in ("%d %B %Y", "%B %d, %Y", "%b %d, %Y"):
        try:
            return datetime.strptime(s, fmt).date()
        except ValueError:
            pass
    raise ValueError(f"Unrecognised date: {text!r}")


def parse_amount(text: str | None) -> int | None:
    """Parse an amount into integer paise. Blank -> None.

    Accepts Indian grouping ("16,11,944.26"), currency markers ("Rs", "INR",
    "₹"), Dr/Cr suffixes and accounting negatives "(123.00)".
    """
    if text is None:
        return None
    s = str(text).strip()
    if not s or s in {"-", "--"}:
        return None
    neg = False
    if s.startswith("(") and s.endswith(")"):
        neg, s = True, s[1:-1]
    s = re.sub(r"(?i)\b(rs\.?|inr|dr|cr)\b|₹", "", s)
    s = s.replace(",", "").replace(" ", "")
    if s.startswith("-"):
        neg, s = (not neg), s[1:]
    if not s:
        return None
    try:
        value = Decimal(s)
    except InvalidOperation as exc:
        raise ValueError(f"Unrecognised amount: {text!r}") from exc
    paise = int((value * 100).quantize(Decimal("1"), rounding=ROUND_HALF_UP))
    return -paise if neg else paise


def rupees(paise: int | None) -> float:
    """Paise -> rupees rounded to 2 decimals, for output."""
    return 0.0 if paise is None else round(paise / 100.0, 2)


def fmt_rupees(paise: int) -> str:
    """Paise -> '105686.66' (plain 2-decimal string) for notes."""
    sign = "-" if paise < 0 else ""
    p = abs(paise)
    return f"{sign}{p // 100}.{p % 100:02d}"


def round_rupee(paise_exact: Decimal) -> int:
    """Round a paise value to the nearest whole rupee, in paise.

    Half-to-even (banker's rounding, Python's round()): TDS of Rs 63,780.50
    becomes Rs 63,780. Checked against the data: it reproduces more payments
    than half-up, and the matcher allows Rs 1 either way regardless.
    """
    rup = (paise_exact / 100).quantize(Decimal("1"), rounding=ROUND_HALF_EVEN)
    return int(rup) * 100


def month_key(d: date) -> str:
    return f"{d.year:04d}-{d.month:02d}"
