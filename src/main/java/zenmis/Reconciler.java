package zenmis;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * RECONCILIATION: link SAP invoices -> Tally vouchers -> bank lines.
 *
 * IN SIMPLE WORDS
 * ---------------
 * Think of three piles of paper:
 *   SAP pile   = bills (invoices)            "they owe us / we owe them this much"
 *   Tally pile = our accountant's diary      "we paid / we received money"
 *   Bank pile  = the bank statement          "money really moved"
 *
 * This class staples papers from the three piles together, so each bill can be
 * followed to the money. Every staple is a {@link Link}, with a reason.
 *
 * We staple the EASIEST, SUREST pairs first. A paper that is already stapled is
 * taken off the table, so the harder steps later have fewer papers to confuse.
 * Anything still un-stapled at the end goes on the "problems" list (exceptions).
 *
 * THE STEPS (see run() at the bottom - read that first):
 *   0 prepare             read bank descriptions; find each voucher's SAP party
 *   1 findDuplicates      the same voucher typed twice
 *   2 learnRates          learn each party's TDS rate
 *   3 SAP <-> Tally       a) invoice number in the narration   b) party + amount
 *   4 Tally <-> Bank      a) journals  b) exact  c) many-to-one  d) amount differs
 *   5 buildExceptions     everything left over -> exceptions.csv
 *
 * Money is in PAISE (whole numbers): Rs 1 = 100, Rs 100 = 10000.
 */
public class Reconciler {

    /** Common Indian TDS rates. The rate actually used is learned for each party. */
    static final List<BigDecimal> TDS_RATES = List.of(
            new BigDecimal("0"), new BigDecimal("0.001"), new BigDecimal("0.0075"), new BigDecimal("0.01"),
            new BigDecimal("0.015"), new BigDecimal("0.02"), new BigDecimal("0.05"), new BigDecimal("0.075"),
            new BigDecimal("0.1"), new BigDecimal("0.2"));

    /** The bank line may be up to 5 days BEFORE or 10 days AFTER the voucher date. */
    static final int BANK_DAYS_BEFORE = -5;
    static final int BANK_DAYS_AFTER = 10;
    /** Name similarity (0..1) needed to say two names are the same party. */
    static final double PARTY_THRESHOLD = 0.6;
    /** One voucher may pay at most this many invoices together. */
    static final int MAX_COMBO = 4;

    static final long ONE_RUPEE = 100;              // in paise
    static final long HUNDRED_RUPEES = 10_000;      // in paise

    private final Data d;
    private final Result res = new Result();

    // Who is already stapled to what:
    private final Map<String, List<Link>> sapLinksOfVoucher = new HashMap<>();   // voucher -> its SAP links
    private final Map<String, List<Link>> bankLinksOfVoucher = new HashMap<>();  // voucher -> its bank links
    private final Map<String, List<Link>> linksOfBankLine = new HashMap<>();     // bank line -> its links

    // Look-up tables built once:
    private final Map<String, List<Invoice>> invoicesByRef = new HashMap<>();    // "INV2113" -> invoices
    private final Map<String, List<Invoice>> invoicesByParty = new HashMap<>();  // partyId -> invoices (oldest first)

    /** Vouchers we could not decide on: voucherNo -> note for the person checking. */
    private final Map<String, String> reviewVouchers = new LinkedHashMap<>();
    /** Vouchers booked on the wrong side: voucherNo -> what it was booked as. */
    private final Map<String, String> wrongSide = new LinkedHashMap<>();

    public Reconciler(Data data) {
        this.d = data;
        for (Invoice inv : data.invoices.values()) {
            invoicesByRef.computeIfAbsent(refKey(inv.reference), k -> new ArrayList<>()).add(inv);
        }
        List<Invoice> sorted = new ArrayList<>(data.invoices.values());
        sorted.sort(Comparator.comparing((Invoice i) -> i.postingDate).thenComparing(i -> i.docNo));
        for (Invoice inv : sorted) {
            invoicesByParty.computeIfAbsent(inv.partyId, k -> new ArrayList<>()).add(inv);
        }
    }

    /** Convenience: run all steps on the data. */
    public static Result reconcile(Data data) {
        return new Reconciler(data).run();
    }

    // =====================================================================
    // THE MAIN RECIPE - the steps, in order. Read this first.
    // =====================================================================
    public Result run() {
        prepare();                  // step 0
        findDuplicates();           // step 1
        learnRates();               // step 2
        matchSapByReference();      // step 3a
        matchSapByPartyAndAmount(); // step 3b
        matchJournals();            // step 4a
        matchBankExact();           // step 4b
        matchBankManyToOne();       // step 4c
        matchBankAmountDiffers();   // step 4d
        buildExceptions();          // step 5
        return res;
    }

    // =====================================================================
    // Small helpers
    // =====================================================================

    /** "SBC/897/26-27" -> "SBC8972627" (only letters and digits, upper case). */
    static String refKey(String ref) {
        return ref.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "");
    }

    // Vendor bill numbers like "SBC/897/26-27"
    private static final Pattern BILL_REF = Pattern.compile(
            "\\b([A-Z]{1,6})\\s*[/-]\\s*(\\d{1,6})\\s*[/-]\\s*(\\d{2}\\s*-\\s*\\d{2})", Pattern.CASE_INSENSITIVE);
    // Invoice numbers like "Inv 2113", "INV-2103 & 2140", "invoice no. 2231"
    private static final Pattern INVOICE_REF = Pattern.compile(
            "\\bINV(?:OICE)?\\.?\\s*(?:NO\\.?)?\\s*[-:#/]?\\s*"
                    + "(\\d{2,7}(?:\\s*(?:,|&|AND|/)\\s*(?:INV[-\\s]*)?\\d{2,7})*)", Pattern.CASE_INSENSITIVE);
    private static final Pattern NUMBER = Pattern.compile("\\d{2,7}");

    /** The invoice references written in a narration, in order, as ref keys. */
    static List<String> narrationRefs(String text) {
        Set<String> refs = new LinkedHashSet<>();          // keeps order, drops repeats
        Matcher m = BILL_REF.matcher(text);
        while (m.find()) refs.add(refKey(m.group(1) + m.group(2) + m.group(3)));
        m = INVOICE_REF.matcher(text);
        while (m.find()) {
            Matcher n = NUMBER.matcher(m.group(1));
            while (n.find()) refs.add("INV" + n.group());
        }
        return new ArrayList<>(refs);
    }

    private static final Pattern PART = Pattern.compile("\\bpart\\b|\\bpartial\\b", Pattern.CASE_INSENSITIVE);

    /** Does the text say this is a part payment? */
    static boolean isPart(String text) {
        return PART.matcher(text).find();
    }

    /**
     * Cash expected for an invoice at a TDS rate:
     * gross - TDS, where TDS = rate x net, rounded to the rupee.
     */
    static long expectedCash(Invoice inv, BigDecimal rate) {
        return inv.gross - Parse.roundRupee(BigDecimal.valueOf(inv.net).multiply(rate));
    }

    private static boolean isReceiptOrPayment(Voucher v) {
        return v.type.equals("Receipt") || v.type.equals("Payment");
    }

    private static long daysBetween(LocalDate from, LocalDate to) {
        return ChronoUnit.DAYS.between(from, to);
    }

    /** Is the bank date inside the allowed window around the voucher date? */
    private static boolean inBankWindow(Voucher v, BankLine b) {
        long lag = daysBetween(v.date, b.date);
        return BANK_DAYS_BEFORE <= lag && lag <= BANK_DAYS_AFTER;
    }

    private static final Comparator<Voucher> BY_DATE_THEN_NUMBER =
            Comparator.comparing((Voucher v) -> v.date).thenComparing(v -> v.voucherNo);

    private boolean hasSapLink(Voucher v) {
        return !sapLinksOfVoucher.getOrDefault(v.voucherNo, List.of()).isEmpty();
    }

    private boolean hasBankLink(Voucher v) {
        return !bankLinksOfVoucher.getOrDefault(v.voucherNo, List.of()).isEmpty();
    }

    private boolean isFree(BankLine b) {
        return linksOfBankLine.getOrDefault(b.txnId, List.of()).isEmpty();
    }

    /** All vouchers except the duplicates found in step 1. */
    private List<Voucher> activeVouchers() {
        List<Voucher> out = new ArrayList<>();
        for (Voucher v : d.vouchers.values()) {
            if (!res.duplicates.containsKey(v.voucherNo)) out.add(v);
        }
        return out;
    }

    // =====================================================================
    // STEP 0 - GET READY
    // For every bank line: read its description (party name, cheque no, refs).
    // For every Tally voucher: find which SAP customer/vendor it belongs to
    //   (names are spelled differently, so we compare them by similarity), and
    //   pull out invoice numbers written in the narration.
    // Also catch a voucher saved on the wrong side (a payment typed as a receipt).
    // =====================================================================
    private static final Pattern CHEQUE_NO = Pattern.compile("chq\\.?\\s*(?:no\\.?)?\\s*(\\d{4,8})",
            Pattern.CASE_INSENSITIVE);

    void prepare() {
        for (BankLine b : d.bank.values()) {
            Names.BankDescription desc = Names.parseBankDescription(b.description);
            b.kind = desc.kind();
            b.name = desc.name();
            b.chequeNo = desc.chequeNo();
            b.refs = desc.refs();
        }
        for (Voucher v : d.vouchers.values()) {
            // Booked on the wrong side? Trust the narration for matching, and flag it for review.
            String said = narrationDirection(v.narration);
            if (isReceiptOrPayment(v) && said != null && !said.equals(v.direction)) {
                wrongSide.put(v.voucherNo, v.direction.equals("in") ? "Receipt (money in)" : "Payment (money out)");
                v.direction = said;
                v.type = said.equals("in") ? "Receipt" : "Payment";
            }
            findParty(v);
            res.voucherParty.put(v.voucherNo, v.partyId);
            v.refs = narrationRefs(v.narration);
            Matcher m = CHEQUE_NO.matcher(v.narration);
            v.chequeNo = m.find() ? m.group(1) : "";
        }
    }

    /** Find the voucher's SAP party: by the most similar name, else by an invoice number in the narration. */
    private void findParty(Voucher v) {
        v.partyId = null;
        v.partyRule = "";
        if (!isReceiptOrPayment(v)) return;

        // A receipt is most likely from a customer, a payment to a vendor (small bonus of 0.01),
        // but the other kind is allowed (a vendor refund is a receipt).
        String want = v.type.equals("Receipt") ? "customer" : "vendor";
        record Scored(double score, String partyId) { }
        List<Scored> scored = new ArrayList<>();
        for (Map.Entry<String, Data.Party> e : d.parties.entrySet()) {
            double bonus = e.getValue().kind().equals(want) ? 0.01 : 0;
            scored.add(new Scored(Names.similarity(v.ledger, e.getValue().name()) + bonus, e.getKey()));
        }
        scored.sort(Comparator.comparingDouble(Scored::score).thenComparing(Scored::partyId).reversed());
        if (!scored.isEmpty() && scored.get(0).score() >= PARTY_THRESHOLD
                && (scored.size() == 1 || scored.get(0).score() - scored.get(1).score() >= 0.15)) {
            v.partyId = scored.get(0).partyId();      // best name is clearly better than the 2nd best
            v.partyRule = "name";
            return;
        }
        // fall back on the invoice numbers in the narration
        Set<String> parties = new HashSet<>();
        for (String ref : narrationRefs(v.narration)) {
            for (Invoice inv : invoicesByRef.getOrDefault(ref, List.of())) parties.add(inv.partyId);
        }
        if (parties.size() == 1) {
            v.partyId = parties.iterator().next();
            v.partyRule = "reference";
        }
    }

    private static final Pattern SAYS_OUT = Pattern.compile("\\b(being )?payment to\\b|\\bpaid to\\b");
    private static final Pattern SAYS_IN = Pattern.compile("\\b(recd|received|rcvd)\\b.*\\bfrom\\b|\\breceipt from\\b");

    /** "Being payment to X" -> "out", "Recd from X" -> "in", otherwise null. */
    static String narrationDirection(String text) {
        String t = text.toLowerCase(Locale.ROOT);
        if (SAYS_OUT.matcher(t).find()) return "out";
        if (SAYS_IN.matcher(t).find()) return "in";
        return null;
    }

    // =====================================================================
    // STEP 1 - FIND DUPLICATES
    // Two vouchers that look identical (same party, amount, narration, within
    // 3 days), but the bank shows the money moved only once -> the later one
    // was typed twice by mistake. We put it aside so it never gets matched.
    // =====================================================================
    void findDuplicates() {
        Map<String, List<Voucher>> groups = new LinkedHashMap<>();
        for (Voucher v : d.vouchers.values()) {
            if (v.type.equals("Journal")) continue;
            String narration = String.join(" ", v.narration.toLowerCase(Locale.ROOT).strip().split("\\s+"));
            String key = v.ledger.toLowerCase(Locale.ROOT) + "|" + v.direction + "|" + v.amount + "|" + narration;
            groups.computeIfAbsent(key, k -> new ArrayList<>()).add(v);
        }
        for (List<Voucher> same : groups.values()) {
            if (same.size() < 2) continue;
            same.sort(BY_DATE_THEN_NUMBER);
            // walk through them, collecting "clusters" of copies within 3 days of the first one
            List<Voucher> cluster = new ArrayList<>(List.of(same.get(0)));
            for (int i = 1; i <= same.size(); i++) {
                Voucher v = i < same.size() ? same.get(i) : null;
                if (v != null && daysBetween(cluster.get(0).date, v.date) <= 3) {
                    cluster.add(v);
                    continue;
                }
                if (cluster.size() > 1) markExtraCopies(cluster);
                if (v != null) cluster = new ArrayList<>(List.of(v));
            }
        }
    }

    /** More copies than bank movements? The extra (latest) copies are duplicates. */
    private void markExtraCopies(List<Voucher> cluster) {
        Voucher first = cluster.get(0);
        LocalDate from = first.date.plusDays(BANK_DAYS_BEFORE);
        LocalDate to = cluster.get(cluster.size() - 1).date.plusDays(BANK_DAYS_AFTER);
        int bankMovements = 0;
        for (BankLine b : d.bank.values()) {
            if (b.direction.equals(first.direction) && b.amount == first.amount
                    && !b.date.isBefore(from) && !b.date.isAfter(to)) {
                bankMovements++;
            }
        }
        int extra = cluster.size() - Math.max(bankMovements, 1);
        for (int i = cluster.size() - extra; i < cluster.size(); i++) {
            res.duplicates.put(cluster.get(i).voucherNo, first.voucherNo);
        }
    }

    // =====================================================================
    // STEP 2 - LEARN EACH PARTY'S TDS RATE
    // Cash paid = invoice gross - TDS, and TDS = rate x net amount.
    // The rate differs per party (0.1%, 1%, 2%, 10%...). We look at the easy
    // payments that name exactly one invoice, try each rate, and remember the
    // rate that gives the exact cash amount. Later steps use this rate.
    //   Example: gross 16,39,736.26, net 13,89,607, rate 2%
    //            TDS = 27,792 -> cash = 16,11,944.26  (matches the voucher)
    // =====================================================================
    void learnRates() {
        Map<String, Map<BigDecimal, Integer>> votes = new LinkedHashMap<>();
        for (Voucher v : activeVouchers()) {
            if (v.partyId == null || v.refs.size() != 1 || isPart(v.narration)) continue;
            List<Invoice> invs = new ArrayList<>();
            for (Invoice i : invoicesByRef.getOrDefault(v.refs.get(0), List.of())) {
                if (i.partyId.equals(v.partyId)) invs.add(i);
            }
            if (invs.size() != 1) continue;
            for (BigDecimal rate : TDS_RATES) {
                if (expectedCash(invs.get(0), rate) == v.amount) {
                    votes.computeIfAbsent(v.partyId, k -> new LinkedHashMap<>()).merge(rate, 1, Integer::sum);
                    break;
                }
            }
        }
        // the rate with the most votes wins (the first one seen, if tied)
        for (Map.Entry<String, Map<BigDecimal, Integer>> e : votes.entrySet()) {
            BigDecimal best = null;
            int bestVotes = 0;
            for (Map.Entry<BigDecimal, Integer> r : e.getValue().entrySet()) {
                if (r.getValue() > bestVotes) {
                    best = r.getKey();
                    bestVotes = r.getValue();
                }
            }
            res.partyRates.put(e.getKey(), best);
        }
    }

    /** Rates to try for a party: its learned rate first, then all the others. */
    private List<BigDecimal> ratesFor(String partyId) {
        BigDecimal learned = res.partyRates.get(partyId);
        if (learned == null) return TDS_RATES;
        List<BigDecimal> out = new ArrayList<>(List.of(learned));
        for (BigDecimal r : TDS_RATES) {
            if (r.compareTo(learned) != 0) out.add(r);
        }
        return out;
    }

    /** Cash still to come for an invoice, at the party's learned rate. */
    private long remaining(Invoice inv) {
        return remaining(inv, res.partyRates.getOrDefault(inv.partyId, BigDecimal.ZERO));
    }

    private long remaining(Invoice inv, BigDecimal rate) {
        return expectedCash(inv, rate) - res.paid.getOrDefault(inv.docNo, 0L);
    }

    /** The party's unpaid invoices of the right kind, raised on or before the voucher date. */
    private List<Invoice> openInvoices(Voucher v) {
        String want = v.direction.equals("in") ? "Sales" : "Purchase";
        List<Invoice> out = new ArrayList<>();
        for (Invoice i : invoicesByParty.getOrDefault(v.partyId, List.of())) {
            if (i.docType.equals(want) && !i.postingDate.isAfter(v.date) && !res.settledOn.containsKey(i.docNo)) {
                out.add(i);
            }
        }
        return out;
    }

    // =====================================================================
    // STEP 3 - STAPLE SAP INVOICES TO TALLY VOUCHERS
    //   3a matchSapByReference: the narration says "against Inv 2113" -> find
    //      invoice INV-2113, but only accept it if the party AND the amount also
    //      agree (references are often mistyped).
    //   3b matchSapByPartyAndAmount: no usable reference -> same party + amount
    //      after TDS. Tries one invoice, then 2-4 invoices together, then a part payment.
    //   If two invoices fit equally well, we DON'T guess: mark "needs_review".
    // =====================================================================

    /** How much of a voucher goes to one invoice. */
    record Allocation(Invoice invoice, long paise) { }

    /** Create the SAP->Tally staples, and remember how much of each invoice is now paid. */
    private void linkSap(Voucher v, List<Allocation> allocations, String matchType, double confidence,
                         Function<Invoice, String> reason, String rule) {
        for (Allocation a : allocations) {
            Invoice inv = a.invoice();
            long paidNow = res.paid.getOrDefault(inv.docNo, 0L) + a.paise();
            res.paid.put(inv.docNo, paidNow);
            BigDecimal rate = res.partyRates.getOrDefault(inv.partyId, BigDecimal.ZERO);
            if (paidNow >= expectedCash(inv, rate) - ONE_RUPEE) {      // fully paid (within Rs 1)
                res.settledOn.putIfAbsent(inv.docNo, v.date);
            }
            Link link = new Link("sap", inv.docNo, "tally", v.voucherNo, matchType, confidence,
                    reason.apply(inv), rule, v.voucherNo, a.paise());
            res.links.add(link);
            sapLinksOfVoucher.computeIfAbsent(v.voucherNo, k -> new ArrayList<>()).add(link);
        }
    }

    /**
     * Does {@code amount} exactly pay what is left on these invoices, at one TDS rate?
     * First exactly, then within Rs 1 (TDS rounded the other way).
     * Returns how the amount splits over the invoices, or null if it does not fit.
     */
    private List<Allocation> fits(List<Invoice> invs, long amount) {
        String partyId = invs.get(0).partyId;
        for (long tolerance : new long[]{0, ONE_RUPEE}) {
            for (BigDecimal rate : ratesFor(partyId)) {
                long[] rem = new long[invs.size()];
                long sum = 0;
                boolean allPositive = true;
                for (int i = 0; i < invs.size(); i++) {
                    rem[i] = remaining(invs.get(i), rate);
                    sum += rem[i];
                    if (rem[i] <= 0) allPositive = false;
                }
                if (allPositive && Math.abs(sum - amount) <= tolerance) {
                    res.partyRates.putIfAbsent(partyId, rate);
                    rem[rem.length - 1] += amount - sum;      // use exactly the cash paid
                    List<Allocation> out = new ArrayList<>();
                    for (int i = 0; i < invs.size(); i++) out.add(new Allocation(invs.get(i), rem[i]));
                    return out;
                }
            }
        }
        return null;
    }

    // ----- 3a
    void matchSapByReference() {
        List<Voucher> vouchers = activeVouchers();
        vouchers.sort(BY_DATE_THEN_NUMBER);
        for (Voucher v : vouchers) {
            if (v.type.equals("Journal") || v.refs.isEmpty() || hasSapLink(v)) continue;
            String want = v.direction.equals("in") ? "Sales" : "Purchase";

            // every reference must point to exactly one open invoice of the right kind and party
            List<Invoice> invs = new ArrayList<>();
            boolean ok = true;
            for (String ref : v.refs) {
                List<Invoice> candidates = new ArrayList<>();
                for (Invoice i : invoicesByRef.getOrDefault(ref, List.of())) {
                    if (i.docType.equals(want) && (v.partyId == null || i.partyId.equals(v.partyId))
                            && !res.settledOn.containsKey(i.docNo)) {
                        candidates.add(i);
                    }
                }
                if (candidates.size() != 1) {
                    ok = false;
                    break;
                }
                invs.add(candidates.get(0));
            }
            if (!ok || invs.stream().map(i -> i.partyId).distinct().count() != 1) continue;
            if (v.partyId == null) v.partyId = invs.get(0).partyId;

            // ... and the amount must agree
            List<Allocation> alloc = fits(invs, v.amount);
            boolean part = false;
            if (alloc == null && invs.size() == 1) {
                Invoice inv = invs.get(0);
                long rem = remaining(inv);
                long gap = Math.abs(rem - v.amount);
                if (digitSlip(rem, v.amount) || (0 < gap && gap <= HUNDRED_RUPEES)) {
                    // the reference is right but the amount was keyed slightly wrong;
                    // step 4 will flag the voucher as amount_mismatch
                    alloc = List.of(new Allocation(inv, rem));
                } else if (plausiblePart(inv, v)) {
                    alloc = List.of(new Allocation(inv, v.amount));
                    part = true;
                }
            }
            if (alloc == null) continue;     // reference does not agree with the amount: leave it for 3b

            boolean alreadyPart = false;
            for (Allocation a : alloc) {
                if (res.paid.getOrDefault(a.invoice().docNo, 0L) != 0) alreadyPart = true;
            }
            String suffix = (part || alreadyPart) ? "; part payment" : "";
            linkSap(v, alloc, "exact", 1.0,
                    inv -> "Reference " + inv.reference + " in narration" + suffix, "sap_tally_reference");
        }
    }

    /**
     * A first instalment: less than the balance, and either the narration says
     * "part", or it is a round figure that is 20-80% of the balance.
     */
    private boolean plausiblePart(Invoice inv, Voucher v) {
        long rem = remaining(inv);
        if (!(0 < v.amount && v.amount < rem)) return false;
        double share = (double) v.amount / rem;
        return isPart(v.narration) || (v.amount % HUNDRED_RUPEES == 0 && 0.2 <= share && share <= 0.8);
    }

    // ----- 3b
    void matchSapByPartyAndAmount() {
        // vouchers in date order, so a second instalment sees the first one
        List<Voucher> pending = new ArrayList<>();
        for (Voucher v : activeVouchers()) {
            if (!v.type.equals("Journal") && v.partyId != null && !hasSapLink(v)) pending.add(v);
        }
        pending.sort(BY_DATE_THEN_NUMBER);

        for (Voucher v : pending) {
            List<Invoice> open = openInvoices(v);

            // (1) the amount pays exactly ONE open invoice
            List<Invoice> singles = new ArrayList<>();
            for (Invoice i : open) {
                if (fits(List.of(i), v.amount) != null) singles.add(i);
            }
            if (singles.size() == 1) {
                Invoice inv = singles.get(0);
                boolean part = res.paid.getOrDefault(inv.docNo, 0L) != 0;
                linkSap(v, fits(List.of(inv), v.amount), "fuzzy", 0.85,
                        i -> "Party, amount (net of TDS) and date" + (part ? "; part payment" : ""),
                        "sap_tally_party_amount");
                continue;
            }
            if (singles.size() > 1) {
                List<String> refs = new ArrayList<>();
                for (Invoice i : singles.subList(0, Math.min(4, singles.size()))) refs.add(i.reference);
                reviewVouchers.put(v.voucherNo, "Amount fits " + singles.size()
                        + " open invoices of the party equally (" + String.join(", ", refs) + "); confirm which one");
                continue;
            }

            // (2) the amount pays SEVERAL open invoices together
            List<Invoice> combo = findCombo(v, open);
            if (combo != null) {
                linkSap(v, fits(combo, v.amount), "fuzzy", 0.85,
                        i -> "Party, amount (net of TDS) and date", "sap_tally_party_amount_combo");
                continue;
            }
            if (reviewVouchers.containsKey(v.voucherNo)) continue;

            // (3) a first instalment with no usable reference
            List<Invoice> candidates = new ArrayList<>();
            for (Invoice i : open) {
                if (plausiblePart(i, v) && roundShare(i, v)) candidates.add(i);
            }
            if (candidates.size() == 1) {
                linkSap(v, List.of(new Allocation(candidates.get(0), v.amount)), "fuzzy", 0.85,
                        i -> "Party, amount (net of TDS) and date; part payment", "sap_tally_part_payment");
            } else if (candidates.size() > 1 && isPart(v.narration)) {
                List<String> refs = new ArrayList<>();
                for (Invoice i : candidates.subList(0, Math.min(4, candidates.size()))) refs.add(i.reference);
                reviewVouchers.put(v.voucherNo, "Part payment could belong to any of " + String.join(", ", refs));
            }
        }
    }

    /** First instalments are a round share of the balance (e.g. 70%, rounded to Rs 100). */
    private boolean roundShare(Invoice inv, Voucher v) {
        long rem = remaining(inv);
        for (int pct = 10; pct < 100; pct += 10) {
            double target = (double) (rem * pct) / 100;
            long roundedTo100 = (long) Math.rint(target / HUNDRED_RUPEES) * HUNDRED_RUPEES;
            if (Math.abs(v.amount - roundedTo100) < 1 && Math.abs(v.amount - target) <= HUNDRED_RUPEES) {
                return true;
            }
        }
        return false;
    }

    /** The smallest group (2 to 4) of open invoices whose balances add up to the voucher. Must be the ONLY one. */
    private List<Invoice> findCombo(Voucher v, List<Invoice> open) {
        List<Invoice> usable = new ArrayList<>();
        for (Invoice i : open) {
            long rem = remaining(i);
            if (0 < rem && rem < v.amount) usable.add(i);
        }
        if (usable.size() > 40) usable = usable.subList(0, 40);
        for (int k = 2; k <= MAX_COMBO; k++) {
            List<Invoice> firstHit = null;
            int hits = 0;
            for (List<Invoice> combo : combinations(usable, k)) {
                if (fits(combo, v.amount) != null) {
                    hits++;
                    if (firstHit == null) firstHit = combo;
                    if (hits > 1) break;
                }
            }
            if (hits == 1) return firstHit;
            if (hits > 1) {
                reviewVouchers.put(v.voucherNo,
                        "Amount equals more than one combination of open invoices; confirm which were paid");
                return null;
            }
        }
        return null;
    }

    // =====================================================================
    // STEP 4 - STAPLE TALLY VOUCHERS TO BANK LINES
    //   4a matchJournals: interest and bank-charge entries.
    //   4b matchBankExact: same amount, same party, bank date between 5 days
    //      before and 10 days after the voucher. Most links are made here.
    //   4c matchBankManyToOne: one bank line = total of several vouchers.
    //   4d matchBankAmountDiffers: same party and dates but the amount is a bit
    //      off (bank charges or a typing mistake) -> link it AND flag it.
    // =====================================================================

    /** Create the staple between a voucher and a bank line. */
    private void linkBank(Voucher v, BankLine b, String matchType, double confidence, String reason, String rule) {
        Link link = new Link("tally", v.voucherNo, "bank", b.txnId, matchType, confidence, reason, rule,
                v.voucherNo, 0);
        res.links.add(link);
        bankLinksOfVoucher.computeIfAbsent(v.voucherNo, k -> new ArrayList<>()).add(link);
        linksOfBankLine.computeIfAbsent(b.txnId, k -> new ArrayList<>()).add(link);
    }

    /** How alike the voucher's party name and the bank line's name are (0..1). */
    private double nameScore(Voucher v, BankLine b) {
        if (b.name.isEmpty()) return 0.0;
        double best = Names.similarity(v.ledger, b.name);
        if (v.partyId != null) {
            best = Math.max(best, Names.similarity(d.parties.get(v.partyId).name(), b.name));
        }
        return best;
    }

    /** True if the bank line clearly names a DIFFERENT SAP party than the voucher. */
    private boolean bankNamesOtherParty(Voucher v, BankLine b) {
        if (b.name.isEmpty()) return false;
        if (nameScore(v, b) >= PARTY_THRESHOLD) return false;
        double best = 0;
        for (Data.Party p : d.parties.values()) best = Math.max(best, Names.similarity(p.name(), b.name));
        return best >= PARTY_THRESHOLD;
    }

    // ----- 4a
    void matchJournals() {
        for (Voucher v : activeVouchers()) {
            if (!v.type.equals("Journal")) continue;
            String text = (v.ledger + " " + v.narration).toLowerCase(Locale.ROOT);
            List<BankLine> sameMonth = new ArrayList<>();
            for (BankLine b : d.bank.values()) {
                if (b.date.getYear() == v.date.getYear() && b.date.getMonthValue() == v.date.getMonthValue()
                        && b.direction.equals(v.direction) && isFree(b)) {
                    sameMonth.add(b);
                }
            }
            if (text.contains("interest")) {
                List<BankLine> candidates = new ArrayList<>();
                for (BankLine b : sameMonth) {
                    if (b.kind.equals("interest") && b.amount == v.amount) candidates.add(b);
                }
                if (candidates.size() == 1) {
                    linkBank(v, candidates.get(0), "exact", 1.0, "Journal books this interest credit",
                            "journal_interest");
                }
                continue;
            }
            if (text.contains("charge")) {
                List<BankLine> charges = new ArrayList<>();
                for (BankLine b : sameMonth) {
                    if (b.kind.equals("charge")) charges.add(b);
                }
                List<BankLine> chosen = chargeSubset(charges, v.amount);
                if (chosen != null) {
                    for (BankLine b : chosen) {
                        linkBank(v, b, "fuzzy", 0.8, "Monthly journal books this bank charge", "journal_bank_charges");
                    }
                }
            }
        }
    }

    /**
     * The bank-charge lines a month's charge journal covers: all of them, or all but
     * 1-3 unusual ones whose total is exactly the difference.
     */
    static List<BankLine> chargeSubset(List<BankLine> charges, long amount) {
        long total = 0;
        for (BankLine b : charges) total += b.amount;
        if (total == amount) return charges;
        long excess = total - amount;
        if (excess <= 0) return null;
        // routine charges share one description pattern; try leaving out the unusual ones first
        Map<String, Integer> patternCount = new HashMap<>();
        for (BankLine b : charges) patternCount.merge(b.description.replaceAll("\\d", ""), 1, Integer::sum);
        List<BankLine> ordered = new ArrayList<>(charges);
        ordered.sort(Comparator.comparingInt(b -> patternCount.get(b.description.replaceAll("\\d", ""))));
        List<BankLine> firstTwelve = ordered.subList(0, Math.min(12, ordered.size()));
        for (int k = 1; k <= 3; k++) {
            for (List<BankLine> drop : combinations(firstTwelve, k)) {
                long sum = 0;
                for (BankLine b : drop) sum += b.amount;
                if (sum == excess) {
                    List<BankLine> kept = new ArrayList<>(charges);
                    kept.removeAll(drop);
                    return kept;
                }
            }
        }
        return null;
    }

    // ----- 4b
    /** How good a bank line is for a voucher: cheque number first, then name, then closest date. */
    private record BankScore(int sameCheque, double name, double closeness) implements Comparable<BankScore> {
        @Override
        public int compareTo(BankScore o) {
            if (sameCheque != o.sameCheque) return sameCheque < o.sameCheque ? -1 : 1;
            if (name != o.name) return name < o.name ? -1 : 1;
            if (closeness != o.closeness) return closeness < o.closeness ? -1 : 1;
            return 0;
        }
    }

    private record Candidate(BankScore score, Voucher v, BankLine b) { }

    /** Same direction and amount, inside the date window. Ties are not guessed. */
    void matchBankExact() {
        // bank lines grouped by direction + amount, for fast look-up
        Map<String, List<BankLine>> byAmount = new HashMap<>();
        for (BankLine b : d.bank.values()) {
            if (!b.kind.equals("charge")) {
                byAmount.computeIfAbsent(b.direction + "|" + b.amount, k -> new ArrayList<>()).add(b);
            }
        }
        List<Candidate> candidates = new ArrayList<>();
        for (Voucher v : activeVouchers()) {
            if (v.type.equals("Journal")) continue;
            for (BankLine b : byAmount.getOrDefault(v.direction + "|" + v.amount, List.of())) {
                if (!inBankWindow(v, b) || bankNamesOtherParty(v, b)) continue;
                long lag = daysBetween(v.date, b.date);
                boolean sameCheque = !v.chequeNo.isEmpty() && !b.chequeNo.isEmpty()
                        && stripZeros(v.chequeNo).equals(stripZeros(b.chequeNo));
                double closeness = -Math.abs(lag) - (lag < 0 ? 0.5 : 0.0);   // a bank line before the voucher is a bit worse
                BankScore score = new BankScore(sameCheque ? 1 : 0, Parse.round(nameScore(v, b), 1), closeness);
                candidates.add(new Candidate(score, v, b));
            }
        }
        candidates.sort(Comparator.comparing(Candidate::score).reversed());     // best first

        Map<String, List<Candidate>> perVoucher = new HashMap<>();
        for (Candidate c : candidates) perVoucher.computeIfAbsent(c.v().voucherNo, k -> new ArrayList<>()).add(c);

        for (Candidate c : candidates) {
            Voucher v = c.v();
            BankLine b = c.b();
            if (hasBankLink(v) || !isFree(b)) continue;
            boolean tie = false;
            for (Candidate other : perVoucher.get(v.voucherNo)) {
                if (other.b() != b && isFree(other.b()) && other.score().compareTo(c.score()) == 0) tie = true;
            }
            if (tie) {
                reviewVouchers.putIfAbsent(v.voucherNo, "Several bank lines with the same amount and date fit this voucher");
                continue;
            }
            linkBank(v, b, "exact", 1.0, "Same amount, party and date window", "tally_bank_amount_date");
        }
    }

    private static String stripZeros(String s) {
        int i = 0;
        while (i < s.length() && s.charAt(i) == '0') i++;
        return s.substring(i);
    }

    // ----- 4c
    /** Several vouchers of one party paid/received in ONE bank line. */
    void matchBankManyToOne() {
        record PartyKey(String party, String direction) { }
        Map<PartyKey, List<Voucher>> byParty = new LinkedHashMap<>();
        for (Voucher v : activeVouchers()) {
            if (v.type.equals("Journal") || hasBankLink(v)) continue;
            String party = v.partyId != null && !v.partyId.isEmpty() ? v.partyId : v.ledger;
            byParty.computeIfAbsent(new PartyKey(party, v.direction), k -> new ArrayList<>()).add(v);
        }
        List<BankLine> lines = new ArrayList<>(d.bank.values());
        lines.sort(Comparator.comparingInt(b -> b.lineNo));
        for (BankLine b : lines) {
            if (!isFree(b) || b.kind.equals("charge") || b.name.isEmpty()) continue;
            for (Map.Entry<PartyKey, List<Voucher>> e : byParty.entrySet()) {
                if (!e.getKey().direction().equals(b.direction)) continue;
                List<Voucher> near = new ArrayList<>();
                for (Voucher v : e.getValue()) {
                    if (!hasBankLink(v) && inBankWindow(v, b) && nameScore(v, b) >= PARTY_THRESHOLD) near.add(v);
                }
                // exact total first; then (receipts only) total minus the customer's bank charges
                List<Voucher> found = null;
                long shortBy = 0;
                search:
                for (boolean exact : new boolean[]{true, false}) {
                    for (int k = 2; k <= Math.min(near.size(), 5); k++) {
                        for (List<Voucher> combo : combinations(near, k)) {
                            long gap = -b.amount;
                            for (Voucher v : combo) gap += v.amount;
                            boolean chargesOnly = !exact && b.direction.equals("in") && 0 < gap && gap <= HUNDRED_RUPEES;
                            if (gap == 0 || chargesOnly) {
                                found = combo;
                                shortBy = gap;
                                break search;
                            }
                        }
                    }
                }
                if (found != null) {
                    for (Voucher v : found) {
                        linkBank(v, b, "fuzzy", 0.8, "One bank line for several vouchers", "tally_bank_many_to_one");
                        if (shortBy != 0) {
                            List<String> others = new ArrayList<>();
                            for (Voucher x : found) {
                                if (x != v) others.add(x.voucherNo);
                            }
                            addException("tally", v.voucherNo, "amount_mismatch",
                                    "Bank credit is Rs " + Parse.fmtRupees(shortBy) + " less than this voucher and "
                                            + String.join(", ", others) + " together: customer's bank deducted charges",
                                    v.date);
                        }
                    }
                    break;
                }
            }
        }
    }

    // ----- 4d
    private record NearMiss(long days, long diff, BankLine b, String why) { }

    /** Same party and date window, but the amount is off by bank charges or a typing slip. */
    void matchBankAmountDiffers() {
        List<Voucher> free = new ArrayList<>();
        for (Voucher v : activeVouchers()) {
            if (!v.type.equals("Journal") && !hasBankLink(v)) free.add(v);
        }
        free.sort(BY_DATE_THEN_NUMBER);
        for (Voucher v : free) {
            List<NearMiss> candidates = new ArrayList<>();
            for (BankLine b : d.bank.values()) {
                if (!isFree(b) || !b.direction.equals(v.direction) || b.kind.equals("charge") || !inBankWindow(v, b)) {
                    continue;
                }
                if (nameScore(v, b) < PARTY_THRESHOLD) continue;
                long diff = b.amount - v.amount;
                String why = null;
                if (diff < 0 && -diff <= HUNDRED_RUPEES && v.direction.equals("in")) {
                    why = "charges";        // customer's bank kept a small fee
                } else if (digitSlip(v.amount, b.amount)) {
                    why = "typo";           // one digit wrong, or two digits swapped
                } else if (Math.abs(diff) <= HUNDRED_RUPEES) {
                    why = "small";
                }
                if (why != null) {
                    candidates.add(new NearMiss(Math.abs(daysBetween(v.date, b.date)), Math.abs(diff), b, why));
                }
            }
            if (candidates.isEmpty()) continue;
            candidates.sort(Comparator.comparingLong(NearMiss::days).thenComparingLong(NearMiss::diff));
            if (candidates.size() > 1 && candidates.get(0).days() == candidates.get(1).days()
                    && candidates.get(0).diff() == candidates.get(1).diff()) {
                continue;                   // two equally good bank lines: don't guess
            }
            NearMiss best = candidates.get(0);
            BankLine b = best.b();
            linkBank(v, b, "fuzzy", 0.8, "Same transaction, amounts differ (see exceptions)", "tally_bank_amount_mismatch");
            String note;
            if (best.why().equals("charges")) {
                note = "Bank credit is Rs " + Parse.fmtRupees(v.amount - b.amount)
                        + " less than the voucher: customer's bank deducted charges";
            } else {
                String verb = v.direction.equals("in") ? "received" : "paid";
                note = "Voucher says " + Parse.fmtRupees(v.amount) + ", bank " + verb + " " + Parse.fmtRupees(b.amount);
            }
            addException("tally", v.voucherNo, "amount_mismatch", note, v.date);
        }
    }

    /** Two amounts that differ by one mistyped digit, or two swapped neighbouring digits. */
    static boolean digitSlip(long a, long b) {
        String sa = Long.toString(a);
        String sb = Long.toString(b);
        if (sa.length() != sb.length() || sa.equals(sb)) return false;
        List<Integer> diffs = new ArrayList<>();
        for (int i = 0; i < sa.length(); i++) {
            if (sa.charAt(i) != sb.charAt(i)) diffs.add(i);
        }
        if (diffs.size() == 1) return true;
        if (diffs.size() == 2) {
            int i = diffs.get(0);
            int j = diffs.get(1);
            return j == i + 1 && sa.charAt(i) == sb.charAt(j) && sa.charAt(j) == sb.charAt(i);
        }
        return false;
    }

    // =====================================================================
    // STEP 5 - MAKE THE PROBLEMS LIST (exceptions.csv)
    // Everything still un-stapled gets ONE row with a note a finance person can
    // act on: duplicate, amount_mismatch, needs_review or unmatched.
    // If one record has two problems, we keep the most important one.
    // Special case: a voucher in the last 10 days of the data whose bank line may
    // simply not have arrived yet is "in transit", not a problem.
    // =====================================================================
    private static final Map<String, Integer> IMPORTANCE =
            Map.of("duplicate", 0, "amount_mismatch", 1, "needs_review", 2, "unmatched", 3);

    private void addException(String source, String recordId, String type, String note, LocalDate date) {
        String key = source + "|" + recordId;
        ExceptionItem current = res.exceptions.get(key);
        if (current == null || IMPORTANCE.get(type) < IMPORTANCE.get(current.type)) {
            res.exceptions.put(key, new ExceptionItem(source, recordId, type, note, date));
        }
    }

    private boolean hasException(Voucher v) {
        return res.exceptions.containsKey("tally|" + v.voucherNo);
    }

    void buildExceptions() {
        // duplicates
        for (Map.Entry<String, String> e : res.duplicates.entrySet()) {
            Voucher v = d.vouchers.get(e.getKey());
            addException("tally", v.voucherNo, "duplicate", "Same payment entered twice (see " + e.getValue() + ")", v.date);
        }
        // booked on the wrong side
        for (Map.Entry<String, String> e : wrongSide.entrySet()) {
            Voucher v = d.vouchers.get(e.getKey());
            String what = v.direction.equals("out") ? "a payment out" : "a receipt in";
            String seen = hasBankLink(v) ? " and the bank line" : "";
            addException("tally", v.voucherNo, "needs_review", "Booked as a " + e.getValue() + " but the narration"
                    + seen + " show " + what + "; correct the voucher type", v.date);
        }
        // undecided cases (unless they got fully linked later)
        for (Map.Entry<String, String> e : reviewVouchers.entrySet()) {
            Voucher v = d.vouchers.get(e.getKey());
            if (hasSapLink(v) && hasBankLink(v)) continue;
            addException("tally", v.voucherNo, "needs_review", e.getValue(), v.date);
        }
        // vouchers with no bank line
        LocalDate lastBankDate = null;
        for (BankLine b : d.bank.values()) {
            if (lastBankDate == null || b.date.isAfter(lastBankDate)) lastBankDate = b.date;
        }
        for (Voucher v : activeVouchers()) {
            if (hasBankLink(v) || hasException(v)) continue;
            if (lastBankDate != null && v.date.plusDays(BANK_DAYS_AFTER).isAfter(lastBankDate)) {
                res.inTransit.add(v.voucherNo);     // its bank line may arrive after the statement ends
                continue;
            }
            String what = v.direction.equals("in") ? "receipt" : "payment";
            String cheque = v.chequeNo.isEmpty() ? "" : " (cheque " + v.chequeNo + " not yet cleared?)";
            addException("tally", v.voucherNo, "unmatched",
                    "No bank line found for this " + what + " of " + Parse.fmtRupees(v.amount) + cheque, v.date);
        }
        // vouchers of a known party with no SAP invoice
        for (Voucher v : activeVouchers()) {
            if (isReceiptOrPayment(v) && v.partyId != null && !hasSapLink(v) && !hasException(v)) {
                String kind = v.direction.equals("in") ? "sales invoice" : "purchase invoice";
                addException("tally", v.voucherNo, "unmatched", "No open SAP " + kind + " of "
                        + d.parties.get(v.partyId).name() + " matches " + Parse.fmtRupees(v.amount), v.date);
            }
        }
        // bank lines with no voucher
        for (BankLine b : d.bank.values()) {
            if (!isFree(b)) continue;
            String note;
            if (b.kind.equals("charge")) {
                note = "Bank charge not booked in Tally";
            } else if (b.kind.equals("interest")) {
                note = "Interest credit not booked in Tally";
            } else {
                String who = b.name.isEmpty() ? b.description : b.name;
                note = b.direction.equals("in")
                        ? "Money received (" + who + ") but no receipt voucher in Tally"
                        : "Money paid (" + who + ") but no payment voucher in Tally";
            }
            addException("bank", b.txnId, "unmatched", note, b.date);
        }
    }

    // =====================================================================
    // Utility: all groups of k items, in order (like Python's itertools.combinations)
    // e.g. combinations([A,B,C], 2) = [A,B], [A,C], [B,C]
    // =====================================================================
    static <T> List<List<T>> combinations(List<T> items, int k) {
        List<List<T>> out = new ArrayList<>();
        int n = items.size();
        if (k > n || k <= 0) return out;
        int[] idx = new int[k];
        for (int i = 0; i < k; i++) idx[i] = i;
        while (true) {
            List<T> combo = new ArrayList<>(k);
            for (int i : idx) combo.add(items.get(i));
            out.add(combo);
            // move to the next combination
            int i = k - 1;
            while (i >= 0 && idx[i] == n - k + i) i--;
            if (i < 0) return out;
            idx[i]++;
            for (int j = i + 1; j < k; j++) idx[j] = idx[j - 1] + 1;
        }
    }
}
