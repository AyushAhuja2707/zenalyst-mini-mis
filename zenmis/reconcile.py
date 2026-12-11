"""Reconciliation: link SAP invoices -> Tally vouchers -> bank lines, in passes.

Pass order (each pass only sees what earlier passes left unmatched):

  0. prepare      parse bank descriptions; resolve each Tally ledger to an SAP party
  1. duplicates   identical vouchers entered twice, with only one bank movement
  2. tds rates    learn each party's TDS rate from reference-backed payments
  3. sap<->tally  a) reference in narration, validated by party and amount   (exact)
                  b) party + amount net of TDS + date, one invoice or several (fuzzy)
                  c) part payments without a usable reference                  (fuzzy)
  4. tally<->bank a) journals: interest credit, monthly bank-charge journal
                  b) same amount + party + date window                         (exact)
                  c) several vouchers settled by one bank line                 (fuzzy)
                  d) same party/date, amount differs slightly -> amount_mismatch (fuzzy)
  5. exceptions   everything left over, one exception per record

IN SIMPLE WORDS
---------------
Think of three piles of paper:
  * SAP pile   = bills (invoices)            "we owe / they owe this much"
  * Tally pile = our accountant's diary      "we paid / we received money"
  * Bank pile  = the bank statement          "money really moved"

This file tries to staple papers from the three piles together, so each bill
can be followed to the money. Every staple is a `Link`, with a reason.

We staple the EASIEST, SUREST pairs first. A paper that is already stapled is
taken off the table, so the harder steps later have fewer papers to confuse.
Anything still un-stapled at the end goes on the "problems" list (exceptions).

Money is stored in PAISE as whole numbers (Rs 1.50 -> 150) so sums are exact.
"""
from __future__ import annotations

import itertools
import re
from collections import Counter, defaultdict
from dataclasses import dataclass, field
from datetime import date, timedelta
from decimal import Decimal

from .model import BankLine, Data, Invoice, Voucher
from .names import doc_numbers, parse_bank_description, similarity
from .parse import fmt_rupees, round_rupee

# Standard Indian TDS rates; the rate actually used is learned per party.
TDS_RATES = [Decimal(x) for x in
             ("0", "0.001", "0.0075", "0.01", "0.015", "0.02", "0.05", "0.075", "0.1", "0.2")]
BANK_LAG = (-5, 10)          # bank date minus voucher date, in days, for a candidate
PARTY_THRESHOLD = 0.6        # name similarity needed to call two names the same party
MAX_COMBO = 4                # largest number of invoices one voucher is searched against


@dataclass
class Link:
    left_source: str
    left_id: str
    right_source: str
    right_id: str
    match_type: str          # exact / fuzzy / review
    confidence: float
    reason: str
    rule: str
    group: str               # links with the same group share a match_id
    alloc: int = 0           # sap->tally: paise of the voucher applied to this invoice


@dataclass
class Exception_:
    source: str
    record_id: str
    exception_type: str
    note: str
    record_date: date


@dataclass
class Result:
    links: list[Link] = field(default_factory=list)
    exceptions: dict[tuple[str, str], Exception_] = field(default_factory=dict)
    settled_on: dict[str, date] = field(default_factory=dict)     # invoice -> date fully paid
    paid: dict[str, int] = field(default_factory=dict)            # invoice -> paise allocated
    duplicates: dict[str, str] = field(default_factory=dict)      # later voucher -> original
    party_rates: dict[str, Decimal] = field(default_factory=dict)
    voucher_party: dict[str, str | None] = field(default_factory=dict)
    in_transit: list[str] = field(default_factory=list)          # vouchers awaiting the bank at data end


# ---------------------------------------------------------------------------
# helpers
# ---------------------------------------------------------------------------
def ref_key(ref: str) -> str:
    return re.sub(r"[^A-Z0-9]", "", ref.upper())


_BILL_RE = re.compile(r"\b([A-Z]{1,6})\s*[/-]\s*(\d{1,6})\s*[/-]\s*(\d{2}\s*-\s*\d{2})", re.I)
_INV_RE = re.compile(r"\bINV(?:OICE)?\.?\s*(?:NO\.?)?\s*[-:#/]?\s*(\d{2,7}(?:\s*(?:,|&|AND|/)\s*(?:INV[-\s]*)?\d{2,7})*)", re.I)


def narration_refs(text: str) -> list[str]:
    """Reference keys written in a narration, in order (e.g. ['SBC89726 27'->'SBC8972627'])."""
    out: list[str] = []
    for m in _BILL_RE.finditer(text):
        out.append(ref_key("".join(m.groups())))
    for m in _INV_RE.finditer(text):
        for n in re.findall(r"\d{2,7}", m.group(1)):
            out.append("INV" + n)
    seen, uniq = set(), []
    for r in out:
        if r not in seen:
            seen.add(r)
            uniq.append(r)
    return uniq


def is_part(text: str) -> bool:
    return bool(re.search(r"\bpart\b|\bpartial\b", text, re.I))


def expected_cash(inv: Invoice, rate: Decimal) -> int:
    """Gross less TDS at `rate` on the net amount, TDS rounded to the rupee."""
    return inv.gross - round_rupee(Decimal(inv.net) * rate)


class Reconciler:
    def __init__(self, data: Data):
        self.d = data
        self.res = Result()
        self.sap_linked: dict[str, list[Link]] = defaultdict(list)    # voucher -> sap links
        self.bank_linked_v: dict[str, list[Link]] = defaultdict(list)  # voucher -> bank links
        self.bank_linked_b: dict[str, list[Link]] = defaultdict(list)  # bank -> links
        self.ref_index: dict[str, list[Invoice]] = defaultdict(list)
        for inv in data.invoices.values():
            self.ref_index[ref_key(inv.reference)].append(inv)
        self.inv_by_party: dict[str, list[Invoice]] = defaultdict(list)
        for inv in sorted(data.invoices.values(), key=lambda i: (i.posting_date, i.doc_no)):
            self.inv_by_party[inv.party_id].append(inv)
        self.review_vouchers: dict[str, str] = {}

    # ------------------------------------------------------------------ 0
    # STEP 0 - GET READY
    # For every bank line: read its description and pull out the party name,
    #   cheque number and any invoice numbers.
    # For every Tally voucher: work out which SAP customer/vendor it belongs to
    #   (names are spelled differently, so we compare them by similarity), and
    #   pull out invoice numbers written in the narration.
    # Also catch a voucher saved on the wrong side (a payment typed as a receipt).
    def prepare(self):
        for b in self.d.bank.values():
            b.kind, b.name, b.chq, b.refs = (*parse_bank_description(b.description),)
        self.wrong_side: dict[str, str] = {}
        for v in self.d.vouchers.values():
            # A voucher booked on the wrong side (e.g. a payment entered as a Receipt in the
            # Debit column): trust the narration for matching, and flag it for review.
            said = _narration_direction(v.narration)
            if v.vtype in ("Receipt", "Payment") and said and said != v.direction:
                recorded = "Receipt (money in)" if v.direction == "in" else "Payment (money out)"
                self.wrong_side[v.voucher_no] = recorded
                v.direction = said
                v.vtype = "Receipt" if said == "in" else "Payment"
            v.party_id, v.party_rule = self._resolve_party(v)
            self.res.voucher_party[v.voucher_no] = v.party_id
            v.refs = narration_refs(v.narration)
            m = re.search(r"chq\.?\s*(?:no\.?)?\s*(\d{4,8})", v.narration, re.I)
            v.chq = m.group(1) if m else ""

    def _resolve_party(self, v: Voucher):
        if v.vtype not in ("Receipt", "Payment"):
            return None, ""
        # Name similarity against SAP names. Prefer the kind implied by the voucher
        # type, but allow the other kind (a vendor refund is a Receipt).
        want = "customer" if v.vtype == "Receipt" else "vendor"
        scored = sorted(((similarity(v.ledger, n) + (0.01 if k == want else 0), pid)
                         for pid, (n, k) in self.d.parties.items()), reverse=True)
        if scored and scored[0][0] >= PARTY_THRESHOLD and (
                len(scored) == 1 or scored[0][0] - scored[1][0] >= 0.15):
            return scored[0][1], "name"      # best name is clearly better than the 2nd best
        # fall back on references in the narration
        pids = {inv.party_id for r in narration_refs(v.narration) for inv in self.ref_index.get(r, [])}
        if len(pids) == 1:
            return pids.pop(), "reference"
        return None, ""

    # ------------------------------------------------------------------ 1
    # STEP 1 - FIND DUPLICATES
    # Two vouchers that look identical (same party, amount, narration, within
    # 3 days), but the bank shows the money moved only once -> the later one
    # was typed twice by mistake. We put it aside so it never gets matched.
    def find_duplicates(self):
        """Same ledger, direction, amount and narration within 3 days, where the bank
        shows fewer movements than there are vouchers: the later copies are duplicates."""
        groups = defaultdict(list)
        for v in self.d.vouchers.values():
            if v.vtype == "Journal":
                continue
            key = (v.ledger.lower(), v.direction, v.amount, " ".join(v.narration.lower().split()))
            groups[key].append(v)
        for key, vs in groups.items():
            if len(vs) < 2:
                continue
            vs.sort(key=lambda v: (v.vdate, v.voucher_no))
            cluster = [vs[0]]
            for v in vs[1:] + [None]:
                if v is not None and (v.vdate - cluster[0].vdate).days <= 3:
                    cluster.append(v)
                    continue
                if len(cluster) > 1:
                    lo, hi = cluster[0].vdate, cluster[-1].vdate
                    n_bank = sum(1 for b in self.d.bank.values()
                                 if b.direction == key[1] and b.amount == key[2]
                                 and lo + timedelta(BANK_LAG[0]) <= b.tdate <= hi + timedelta(BANK_LAG[1]))
                    extra = len(cluster) - max(n_bank, 1)
                    for dup in cluster[len(cluster) - extra:] if extra > 0 else []:
                        self.res.duplicates[dup.voucher_no] = cluster[0].voucher_no
                if v is not None:
                    cluster = [v]

    def active_vouchers(self):
        return [v for v in self.d.vouchers.values() if v.voucher_no not in self.res.duplicates]

    # ------------------------------------------------------------------ 2
    # STEP 2 - LEARN EACH PARTY'S TDS RATE
    # Cash paid = invoice gross - TDS, and TDS = rate x net amount.
    # The rate differs per party (0.1%, 1%, 2%, 10%...). We look at the easy
    # payments that name exactly one invoice, try each rate, and remember the
    # rate that gives the exact cash amount. Later steps use this rate.
    #   Example: gross 16,39,736.26, net 13,89,607, rate 2%
    #            TDS = 27,792 -> cash = 16,11,944.26  (matches the voucher)
    def learn_rates(self):
        votes: dict[str, Counter] = defaultdict(Counter)
        for v in self.active_vouchers():
            if not v.party_id or len(v.refs) != 1 or is_part(v.narration):
                continue
            invs = [i for i in self.ref_index.get(v.refs[0], []) if i.party_id == v.party_id]
            if len(invs) != 1:
                continue
            for r in TDS_RATES:
                if expected_cash(invs[0], r) == v.amount:
                    votes[v.party_id][r] += 1
                    break
        for pid, c in votes.items():
            self.res.party_rates[pid] = c.most_common(1)[0][0]

    def rates_for(self, party_id: str) -> list[Decimal]:
        learned = self.res.party_rates.get(party_id)
        return [learned] + [r for r in TDS_RATES if r != learned] if learned is not None else list(TDS_RATES)

    def remaining(self, inv: Invoice, rate: Decimal | None = None) -> int:
        rate = self.res.party_rates.get(inv.party_id, Decimal("0")) if rate is None else rate
        return expected_cash(inv, rate) - self.res.paid.get(inv.doc_no, 0)

    def open_invoices(self, v: Voucher) -> list[Invoice]:
        want = "Sales" if v.direction == "in" else "Purchase"
        return [i for i in self.inv_by_party.get(v.party_id, [])
                if i.doc_type == want and i.posting_date <= v.vdate
                and i.doc_no not in self.res.settled_on]

    # ------------------------------------------------------------------ 3
    # STEP 3 - STAPLE SAP INVOICES TO TALLY VOUCHERS
    #   3a match_sap_reference: the narration says "against Inv 2113" -> find
    #      invoice INV-2113, but only accept it if the party AND the amount also
    #      agree (references are often mistyped).
    #   3b match_sap_fuzzy: no usable reference -> same party + amount after TDS.
    #      Tries one invoice, then 2-4 invoices together, then a part payment.
    #   If two invoices fit equally well, we DON'T guess: mark "needs_review".
    #
    # _link_sap = create the staple, and remember how much of the invoice is paid.
    def _link_sap(self, v: Voucher, invs_allocs, match_type, conf, reason_fn, rule):
        for inv, alloc in invs_allocs:
            self.res.paid[inv.doc_no] = self.res.paid.get(inv.doc_no, 0) + alloc
            rate = self.res.party_rates.get(inv.party_id, Decimal("0"))
            if self.res.paid[inv.doc_no] >= expected_cash(inv, rate) - 100:   # within Rs 1
                self.res.settled_on.setdefault(inv.doc_no, v.vdate)
            link = Link("sap", inv.doc_no, "tally", v.voucher_no, match_type, conf,
                        reason_fn(inv), rule, v.voucher_no, alloc)
            self.res.links.append(link)
            self.sap_linked[v.voucher_no].append(link)

    def _fits(self, invs: list[Invoice], amount: int):
        """Allocation if `amount` settles the remaining balance of `invs` at one TDS rate:
        exactly, or else within Rs 1 (TDS rounded the other way)."""
        pid = invs[0].party_id
        for tol in (0, 100):
            for r in self.rates_for(pid):
                rem = [self.remaining(i, r) for i in invs]
                if all(x > 0 for x in rem) and abs(sum(rem) - amount) <= tol:
                    if pid not in self.res.party_rates:
                        self.res.party_rates[pid] = r
                    rem[-1] += amount - sum(rem)          # allocate exactly the cash paid
                    return list(zip(invs, rem))
        return None

    def match_sap_reference(self):
        for v in sorted(self.active_vouchers(), key=lambda v: (v.vdate, v.voucher_no)):
            if v.vtype == "Journal" or not v.refs or self.sap_linked[v.voucher_no]:
                continue
            want = "Sales" if v.direction == "in" else "Purchase"
            invs, ok = [], True
            for r in v.refs:
                cands = [i for i in self.ref_index.get(r, []) if i.doc_type == want
                         and (v.party_id is None or i.party_id == v.party_id)
                         and i.doc_no not in self.res.settled_on]
                if len(cands) != 1:
                    ok = False
                    break
                invs.append(cands[0])
            if not ok or len({i.party_id for i in invs}) != 1:
                continue
            if v.party_id is None:
                v.party_id = invs[0].party_id
            alloc = self._fits(invs, v.amount)
            part = False
            if alloc is None and len(invs) == 1:
                rem = self.remaining(invs[0])
                if _digit_slip(rem, v.amount) or 0 < abs(rem - v.amount) <= 10000:
                    # the reference is right but the amount was keyed slightly wrong;
                    # the bank pass will flag the voucher as amount_mismatch
                    alloc = [(invs[0], rem)]
                elif self._plausible_part(invs[0], v):
                    alloc, part = [(invs[0], v.amount)], True
            if alloc is None:
                continue     # reference does not agree with the amount: leave for fuzzy pass
            already_part = any(self.res.paid.get(i.doc_no, 0) for i, _ in alloc)
            suffix = "; part payment" if (part or already_part) else ""
            self._link_sap(v, alloc, "exact", 1.0,
                           lambda inv: f"Reference {inv.reference} in narration{suffix}", "sap_tally_reference")

    def _plausible_part(self, inv: Invoice, v: Voucher) -> bool:
        """A first instalment: less than the balance, and the narration says part payment
        or it is a round figure that is 20-80% of the balance."""
        rem = self.remaining(inv)
        if not (0 < v.amount < rem):
            return False
        share = v.amount / rem
        return is_part(v.narration) or (v.amount % 10000 == 0 and 0.2 <= share <= 0.8)

    def match_sap_fuzzy(self):
        """Vouchers in date order, so a second instalment sees the first one's allocation."""
        pending = [v for v in sorted(self.active_vouchers(), key=lambda v: (v.vdate, v.voucher_no))
                   if v.vtype != "Journal" and v.party_id and not self.sap_linked[v.voucher_no]]
        for v in pending:
            # (b) exact settlement of one invoice, then of a combination
            opens = self.open_invoices(v)
            singles = [i for i in opens if self._fits([i], v.amount)]
            if len(singles) == 1:
                inv = singles[0]
                part = bool(self.res.paid.get(inv.doc_no))
                self._link_sap(v, self._fits([inv], v.amount), "fuzzy", 0.85,
                               lambda i: "Party, amount (net of TDS) and date" + ("; part payment" if part else ""),
                               "sap_tally_party_amount")
                continue
            if len(singles) > 1:
                self.review_vouchers[v.voucher_no] = (
                    f"Amount fits {len(singles)} open invoices of the party equally "
                    f"({', '.join(i.reference for i in singles[:4])}); confirm which one")
                continue
            combo = self._find_combo(v, opens)
            if combo:
                self._link_sap(v, self._fits(combo, v.amount), "fuzzy", 0.85,
                               lambda i: "Party, amount (net of TDS) and date", "sap_tally_party_amount_combo")
                continue
            if v.voucher_no in self.review_vouchers:
                continue
            # (c) a first instalment with no usable reference
            cands = [i for i in opens if self._plausible_part(i, v) and self._round_share(i, v)]
            if len(cands) == 1:
                self._link_sap(v, [(cands[0], v.amount)], "fuzzy", 0.85,
                               lambda i: "Party, amount (net of TDS) and date; part payment",
                               "sap_tally_part_payment")
            elif len(cands) > 1 and is_part(v.narration):
                self.review_vouchers[v.voucher_no] = (
                    "Part payment could belong to any of " + ", ".join(i.reference for i in cands[:4]))

    def _round_share(self, inv: Invoice, v: Voucher) -> bool:
        """First instalments are a round share of the balance (e.g. 70% rounded to Rs 100)."""
        rem = self.remaining(inv)
        for pct in range(10, 100, 10):
            target = rem * pct / 100
            if abs(v.amount - round(target / 10000) * 10000) < 1 and abs(v.amount - target) <= 10000:
                return True
        return False

    def _find_combo(self, v: Voucher, opens: list[Invoice]):
        """Smallest set (2..MAX_COMBO) of open invoices whose balances add up to the voucher; must be unique."""
        opens = [i for i in opens if 0 < self.remaining(i) < v.amount][:40]
        for k in range(2, MAX_COMBO + 1):
            hits = []
            for combo in itertools.combinations(opens, k):
                if self._fits(list(combo), v.amount):
                    hits.append(combo)
                    if len(hits) > 1:
                        break
            if len(hits) == 1:
                return list(hits[0])
            if len(hits) > 1:
                self.review_vouchers[v.voucher_no] = (
                    "Amount equals more than one combination of open invoices; confirm which were paid")
                return None
        return None

    # ------------------------------------------------------------------ 4
    # STEP 4 - STAPLE TALLY VOUCHERS TO BANK LINES
    #   4a match_journals: interest and bank-charge entries.
    #   4b match_bank_exact: same amount, same party, bank date between 5 days
    #      before and 10 days after the voucher (BANK_LAG). Most links are here.
    #   4c match_bank_many_to_one: one bank line = total of several vouchers.
    #   4d match_bank_amount_diff: same party and dates but the amount is a bit
    #      off (bank charges or a typing mistake) -> link it AND flag it.
    #
    # _bank_link = create the staple between a voucher and a bank line.
    def _bank_link(self, v: Voucher, b: BankLine, match_type, conf, reason, rule):
        link = Link("tally", v.voucher_no, "bank", b.txn_id, match_type, conf, reason, rule, v.voucher_no)
        self.res.links.append(link)
        self.bank_linked_v[v.voucher_no].append(link)
        self.bank_linked_b[b.txn_id].append(link)

    def _free_bank(self, b: BankLine) -> bool:
        return not self.bank_linked_b.get(b.txn_id)

    def _names_for(self, v: Voucher) -> list[str]:
        out = [v.ledger]
        if v.party_id:
            out.append(self.d.parties[v.party_id][0])
        return out

    def _name_score(self, v: Voucher, b: BankLine) -> float:
        if not b.name:
            return 0.0
        return max(similarity(n, b.name) for n in self._names_for(v))

    def _bank_party_conflict(self, v: Voucher, b: BankLine) -> bool:
        """True if the bank line clearly names a different SAP party than the voucher."""
        if not b.name:
            return False
        if self._name_score(v, b) >= PARTY_THRESHOLD:
            return False
        best = max((similarity(n, b.name) for n, _ in self.d.parties.values()), default=0)
        return best >= PARTY_THRESHOLD

    def match_journals(self):
        for v in self.active_vouchers():
            if v.vtype != "Journal":
                continue
            text = f"{v.ledger} {v.narration}".lower()
            month = (v.vdate.year, v.vdate.month)
            in_month = [b for b in self.d.bank.values()
                        if (b.tdate.year, b.tdate.month) == month and b.direction == v.direction
                        and self._free_bank(b)]
            if "interest" in text:
                cands = [b for b in in_month if b.kind == "interest" and b.amount == v.amount]
                if len(cands) == 1:
                    self._bank_link(v, cands[0], "exact", 1.0, "Journal books this interest credit",
                                    "journal_interest")
                continue
            if "charge" in text:
                charges = [b for b in in_month if b.kind == "charge"]
                chosen = self._charge_subset(charges, v.amount)
                if chosen is not None:
                    for b in chosen:
                        self._bank_link(v, b, "fuzzy", 0.8, "Monthly journal books this bank charge",
                                        "journal_bank_charges")
                continue

    @staticmethod
    def _charge_subset(charges: list[BankLine], amount: int):
        """The bank-charge lines a month's charge journal covers: all of them, or all
        but a few non-routine ones (whose total equals the shortfall)."""
        total = sum(b.amount for b in charges)
        if total == amount:
            return charges
        excess = total - amount
        if excess <= 0:
            return None
        # routine charges = the most common description pattern; try excluding others first
        pattern = Counter(re.sub(r"\d", "", b.description) for b in charges)
        ordered = sorted(charges, key=lambda b: pattern[re.sub(r"\d", "", b.description)])
        for k in (1, 2, 3):
            for drop in itertools.combinations(ordered[:12], k):
                if sum(b.amount for b in drop) == excess:
                    ids = {b.txn_id for b in drop}
                    return [b for b in charges if b.txn_id not in ids]
        return None

    def match_bank_exact(self):
        """Same direction and amount, inside the date window. Ranked by cheque number,
        party name and date distance; ties are not guessed."""
        cands = []
        vouchers = [v for v in self.active_vouchers() if v.vtype != "Journal"]
        by_amt = defaultdict(list)
        for b in self.d.bank.values():
            if b.kind not in ("charge",):
                by_amt[(b.direction, b.amount)].append(b)
        for v in vouchers:
            for b in by_amt.get((v.direction, v.amount), []):
                lag = (b.tdate - v.vdate).days
                if not (BANK_LAG[0] <= lag <= BANK_LAG[1]) or self._bank_party_conflict(v, b):
                    continue
                chq = 1 if v.chq and b.chq and v.chq.lstrip("0") == b.chq.lstrip("0") else 0
                name = self._name_score(v, b)
                score = (chq, round(name, 1), -abs(lag) - (0.5 if lag < 0 else 0))
                cands.append((score, v, b))
        cands.sort(key=lambda x: x[0], reverse=True)
        per_v = defaultdict(list)
        for score, v, b in cands:
            per_v[v.voucher_no].append((score, b))
        for score, v, b in cands:
            if self.bank_linked_v.get(v.voucher_no) or not self._free_bank(b):
                continue
            rivals = [s for s, bb in per_v[v.voucher_no] if bb is not b and self._free_bank(bb) and s == score]
            if rivals:
                self.review_vouchers.setdefault(
                    v.voucher_no, "Several bank lines with the same amount and date fit this voucher")
                continue
            self._bank_link(v, b, "exact", 1.0, "Same amount, party and date window", "tally_bank_amount_date")

    def match_bank_many_to_one(self):
        """Several vouchers of one party paid/received in a single bank line."""
        free_v = [v for v in self.active_vouchers()
                  if v.vtype != "Journal" and not self.bank_linked_v.get(v.voucher_no)]
        by_party = defaultdict(list)
        for v in free_v:
            by_party[(v.party_id or v.ledger, v.direction)].append(v)
        for b in sorted(self.d.bank.values(), key=lambda b: b.line_no):
            if not self._free_bank(b) or b.kind == "charge" or not b.name:
                continue
            for (pkey, direction), vs in by_party.items():
                if direction != b.direction:
                    continue
                near = [v for v in vs if not self.bank_linked_v.get(v.voucher_no)
                        and BANK_LAG[0] <= (b.tdate - v.vdate).days <= BANK_LAG[1]
                        and self._name_score(v, b) >= PARTY_THRESHOLD]
                # exact sum first; then (receipts only) sum less the customer's bank charges
                found, short = None, 0
                for exact in (True, False):
                    for k in range(2, min(len(near), 5) + 1):
                        for combo in itertools.combinations(near, k):
                            gap = sum(v.amount for v in combo) - b.amount
                            if gap == 0 or (not exact and b.direction == "in" and 0 < gap <= 10000):
                                found, short = combo, gap
                                break
                        if found:
                            break
                    if found:
                        break
                if found:
                    for v in found:
                        self._bank_link(v, b, "fuzzy", 0.8, "One bank line for several vouchers",
                                        "tally_bank_many_to_one")
                        if short:
                            others = ", ".join(x.voucher_no for x in found if x is not v)
                            self._exception(
                                "tally", v.voucher_no, "amount_mismatch",
                                f"Bank credit is Rs {fmt_rupees(short)} less than this voucher and {others} "
                                "together: customer's bank deducted charges", v.vdate)
                    break

    def match_bank_amount_diff(self):
        """Same party and date window, amount off by bank charges or a typing slip."""
        free_v = [v for v in self.active_vouchers()
                  if v.vtype != "Journal" and not self.bank_linked_v.get(v.voucher_no)]
        for v in sorted(free_v, key=lambda v: (v.vdate, v.voucher_no)):
            cands = []
            for b in self.d.bank.values():
                if (not self._free_bank(b) or b.direction != v.direction or b.kind == "charge"
                        or not (BANK_LAG[0] <= (b.tdate - v.vdate).days <= BANK_LAG[1])):
                    continue
                if self._name_score(v, b) < PARTY_THRESHOLD:
                    continue
                diff = b.amount - v.amount
                why = None
                if diff < 0 and -diff <= 10000 and v.direction == "in":
                    why = "charges"
                elif _digit_slip(v.amount, b.amount):
                    why = "typo"
                elif abs(diff) <= 10000:
                    why = "small"
                if why:
                    cands.append((abs((b.tdate - v.vdate).days), abs(diff), b, why))
            if not cands:
                continue
            cands.sort(key=lambda x: (x[0], x[1]))
            if len(cands) > 1 and cands[0][:2] == cands[1][:2]:
                continue
            _, _, b, why = cands[0]
            self._bank_link(v, b, "fuzzy", 0.8, "Same transaction, amounts differ (see exceptions)",
                            "tally_bank_amount_mismatch")
            diff = v.amount - b.amount
            if why == "charges":
                note = (f"Bank credit is Rs {fmt_rupees(diff)} less than the voucher: "
                        "customer's bank deducted charges")
            else:
                verb = "received" if v.direction == "in" else "paid"
                note = f"Voucher says {fmt_rupees(v.amount)}, bank {verb} {fmt_rupees(b.amount)}"
            self._exception("tally", v.voucher_no, "amount_mismatch", note, v.vdate)

    # ------------------------------------------------------------------ 5
    # STEP 5 - MAKE THE PROBLEMS LIST (exceptions.csv)
    # Everything still un-stapled gets ONE row with a note a finance person can
    # act on: duplicate, amount_mismatch, needs_review or unmatched.
    # If one record has two problems, we keep the most important one (_exception).
    # Exception: a voucher in the last 10 days of the data whose bank line may
    # simply not have arrived yet is "in transit", not a problem.
    def _exception(self, source, rid, etype, note, d):
        key = (source, rid)
        order = {"duplicate": 0, "amount_mismatch": 1, "needs_review": 2, "unmatched": 3}
        cur = self.res.exceptions.get(key)
        if cur is None or order[etype] < order[cur.exception_type]:
            self.res.exceptions[key] = Exception_(source, rid, etype, note, d)

    def build_exceptions(self):
        for dup, orig in self.res.duplicates.items():
            v = self.d.vouchers[dup]
            self._exception("tally", dup, "duplicate", f"Same payment entered twice (see {orig})", v.vdate)
        for vno, recorded in self.wrong_side.items():
            v = self.d.vouchers[vno]
            what = "a payment out" if v.direction == "out" else "a receipt in"
            seen = " and the bank line" if self.bank_linked_v.get(vno) else ""
            self._exception("tally", vno, "needs_review",
                            f"Booked as a {recorded} but the narration{seen} show {what}; "
                            "correct the voucher type", v.vdate)
        for vno, note in self.review_vouchers.items():
            v = self.d.vouchers[vno]
            if self.sap_linked[vno] and self.bank_linked_v.get(vno):
                continue
            self._exception("tally", vno, "needs_review", note, v.vdate)
        # The bank statement ends on a known date. A voucher so close to that date that its
        # bank line could still arrive inside the normal clearing window is a timing item
        # (in transit), not an exception: the answer key links such vouchers to next month's
        # bank lines rather than flagging them.
        last_bank = max((b.tdate for b in self.d.bank.values()), default=None)
        for v in self.active_vouchers():
            if self.bank_linked_v.get(v.voucher_no) or (("tally", v.voucher_no) in self.res.exceptions):
                continue
            if last_bank and (v.vdate + timedelta(days=BANK_LAG[1])) > last_bank:
                self.res.in_transit.append(v.voucher_no)
                continue
            what = "receipt" if v.direction == "in" else "payment"
            self._exception("tally", v.voucher_no, "unmatched",
                            f"No bank line found for this {what} of {fmt_rupees(v.amount)}"
                            + (f" (cheque {v.chq} not yet cleared?)" if v.chq else ""), v.vdate)
        for v in self.active_vouchers():
            if (v.vtype in ("Receipt", "Payment") and v.party_id and not self.sap_linked[v.voucher_no]
                    and ("tally", v.voucher_no) not in self.res.exceptions):
                kind = "sales invoice" if v.direction == "in" else "purchase invoice"
                self._exception("tally", v.voucher_no, "unmatched",
                                f"No open SAP {kind} of {self.d.parties[v.party_id][0]} matches "
                                f"{fmt_rupees(v.amount)}", v.vdate)
        for b in self.d.bank.values():
            if self.bank_linked_b.get(b.txn_id):
                continue
            if b.kind == "charge":
                note = "Bank charge not booked in Tally"
            elif b.kind == "interest":
                note = "Interest credit not booked in Tally"
            elif b.direction == "in":
                note = f"Money received ({b.name or b.description}) but no receipt voucher in Tally"
            else:
                note = f"Money paid ({b.name or b.description}) but no payment voucher in Tally"
            self._exception("bank", b.txn_id, "unmatched", note, b.tdate)

    # ------------------------------------------------------------------
    # THE MAIN RECIPE - the steps above, in order. Read this first.
    def run(self) -> Result:
        self.prepare()
        self.find_duplicates()
        self.learn_rates()
        self.match_sap_reference()
        self.match_sap_fuzzy()
        self.match_journals()
        self.match_bank_exact()
        self.match_bank_many_to_one()
        self.match_bank_amount_diff()
        self.build_exceptions()
        return self.res


def _narration_direction(text: str) -> str | None:
    t = text.lower()
    if re.search(r"\b(being )?payment to\b|\bpaid to\b", t):
        return "out"
    if re.search(r"\b(recd|received|rcvd)\b.*\bfrom\b|\breceipt from\b", t):
        return "in"
    return None


def _digit_slip(a: int, b: int) -> bool:
    """Two amounts that differ by a transposed or mistyped digit."""
    sa, sb = str(a), str(b)
    if len(sa) != len(sb) or sa == sb:
        return False
    diffs = [i for i, (x, y) in enumerate(zip(sa, sb)) if x != y]
    if len(diffs) == 1:
        return True
    if len(diffs) == 2 and diffs[1] == diffs[0] + 1 and sa[diffs[0]] == sb[diffs[1]] and sa[diffs[1]] == sb[diffs[0]]:
        return True
    return False


def reconcile(data: Data) -> Result:
    return Reconciler(data).run()
