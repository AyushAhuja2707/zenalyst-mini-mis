"""Party-name normalisation and similarity, and bank-description parsing.

The same party is written three ways ("Sri Balaji Cements Pvt Ltd" in SAP,
"Balaji Cements (Sri)" in Tally, "BALAJI CEMENTS" truncated in the bank), so
we compare normalised tokens allowing prefixes (truncation, "Edu" for
"Educational"), acronyms ("RMC" for "Ready Mix Concrete") and merged words
("Saikrupa" vs "Sai Krupa").
"""
from __future__ import annotations

import re
from functools import lru_cache

# Words that carry no identity: legal forms, honorifics, connectors.
_STOP = {
    "PVT", "PRIVATE", "LTD", "LIMITED", "LLP", "P", "CO", "COMPANY", "THE", "M", "S", "MS",
    "AND", "OF", "SRI", "SHRI", "SMT", "INC", "CORP", "CORPORATION",
}


@lru_cache(maxsize=None)
def tokens(name: str) -> tuple[str, ...]:
    s = name.upper().replace("&", " AND ")
    s = re.sub(r"[^A-Z0-9 ]", " ", s)
    return tuple(t for t in s.split() if t not in _STOP and not t.isdigit())


def _tok_match(a: str, b: str) -> bool:
    if a == b:
        return True
    short, long_ = (a, b) if len(a) <= len(b) else (b, a)
    return len(short) >= 3 and long_.startswith(short)


def _acronym_hits(acr: str, toks: tuple[str, ...]) -> int:
    """If `acr` (e.g. RMC) is the initials of consecutive tokens, return how many tokens it covers."""
    if not (2 <= len(acr) <= 5) or not acr.isalpha():
        return 0
    initials = "".join(t[0] for t in toks)
    i = initials.find(acr)
    if i >= 0:
        return len(acr)
    # truncated tail (e.g. "READY MI" for "READY MIX CONCRETE"): accept a prefix of the acronym at the end
    for k in range(len(acr) - 1, 1, -1):
        if initials.endswith(acr[:k]):
            return k
    return 0


@lru_cache(maxsize=None)
def similarity(a: str, b: str) -> float:
    """Return 0..1: share of the shorter name's identity tokens found in the other name."""
    ta, tb = tokens(a), tokens(b)
    if not ta or not tb:
        return 0.0
    if len(ta) > len(tb):
        ta, tb = tb, ta
    hits = 0.0
    used = set()
    for t in ta:
        for j, u in enumerate(tb):
            if j not in used and _tok_match(t, u):
                used.add(j)
                hits += 1
                break
        else:
            n = _acronym_hits(t, tuple(u for j, u in enumerate(tb) if j not in used))
            if n:
                hits += 1
    tok_score = hits / len(ta)
    # merged / split words: compare the names with spaces removed
    ca, cb = "".join(ta), "".join(tb)
    lcp = 0
    for x, y in zip(ca, cb):
        if x != y:
            break
        lcp += 1
    comp_score = lcp / min(len(ca), len(cb)) if lcp >= 6 else 0.0
    # first token carries most identity: penalise a mismatch there
    first_ok = _tok_match(ta[0], tb[0]) or ca.startswith(cb[:6]) or cb.startswith(ca[:6])
    score = max(tok_score, comp_score)
    if not first_ok:
        score *= 0.6
    return round(min(score, 1.0), 4)


# ---------------------------------------------------------------------------
# Bank descriptions
# ---------------------------------------------------------------------------
_TRANSFER = re.compile(r"^(RTGS|NEFT|IMPS|UPI)\s*(CR|DR)[-/ ]+[A-Z]{4}0[A-Z0-9]{6}[-/ ]+(.*)$", re.I)
_CHEQUE = re.compile(r"^(CHQ PAID|CHQ DEP|CLG CR|CLG DR|CHQ)[-/ ]+(\d{4,8})[-/ ]+(.*)$", re.I)


def parse_bank_description(desc: str) -> tuple[str, str, str, str]:
    """Return (kind, counterparty name, cheque no, trailing reference text)."""
    d = " ".join(desc.split())
    m = _TRANSFER.match(d)
    if m:
        name, refs = _split_name_refs(m.group(3))
        return m.group(1).lower(), name, "", refs
    m = _CHEQUE.match(d)
    if m:
        name, refs = _split_name_refs(m.group(3))
        return ("chq" if "PAID" in m.group(1).upper() or m.group(1).upper() == "CHQ" else "clg"), name, m.group(2), refs
    u = d.upper()
    if "CHGS" in u or "CHARGES" in u or "CHRG" in u:
        return "charge", "", "", ""
    if re.search(r"\bINT(EREST)?\b.*\bCR\b|\bINT CR\b|INTEREST", u):
        return "interest", "", "", ""
    return "other", "", "", ""


def _split_name_refs(rest: str) -> tuple[str, str]:
    """Split 'TUNGABHADRA BUILDERS L INV 2103 INV 2140' into name and reference tail."""
    words = rest.split()
    cut = len(words)
    for i, w in enumerate(words):
        if any(ch.isdigit() for ch in w) or w.upper() in {"INV", "INV-", "BILL", "REF"}:
            cut = i
            break
    name = " ".join(words[:cut])
    # a trailing short all-caps token like RKLC is a bill-series code, not part of the name
    return name, " ".join(words[cut:])


def doc_numbers(text: str) -> set[str]:
    """Numbers (3+ digits) appearing in a reference text, e.g. 'INV 2103 INV 2140' -> {2103, 2140}."""
    return set(re.findall(r"\d{3,}", text or ""))
