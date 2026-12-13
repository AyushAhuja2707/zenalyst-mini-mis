package zenmis;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static zenmis.Helpers.addToList;
import static zenmis.Helpers.combinations;
import static zenmis.Helpers.daysBetween;
import static zenmis.Helpers.digitSlip;
import static zenmis.Helpers.narrationRefs;
import static zenmis.Helpers.refKey;
import static zenmis.Helpers.saysPartPayment;

/**
 * MATCHING: SAP invoices <-> Tally vouchers <-> bank lines.
 *
 * Think of three piles of paper on a desk:
 *   SAP pile   = bills (invoices)          "they owe us / we owe them"
 *   Tally pile = the accountant's notebook "we received / we paid"
 *   Bank pile  = the bank statement        "the money really moved"
 *
 * This class STAPLES papers that belong to the same payment. Each staple is a Link,
 * with a reason. The surest staples are made first; a paper that is already stapled
 * is out of the game, so later (less sure) steps cannot take it.
 * Whatever is left at the end goes on the PROBLEMS list (exceptions).
 *
 * THE STEPS, in order (see run()):
 *   0  prepare                  read the bank descriptions; find each voucher's SAP party
 *   1  findDuplicates           a voucher typed twice
 *   2  learnTdsRates            learn the tax rate each party deducts
 *   3a matchSapByReference      invoice <-> voucher: "against Inv 2111" in the narration
 *   3b matchSapByPartyAndAmount invoice <-> voucher: same party, amount fits after tax
 *   4a matchJournals            journal <-> bank: interest and bank charges
 *   4b matchBankExact           voucher <-> bank: same amount, party and dates
 *   4c matchBankManyToOne       several vouchers <-> one bank line
 *   4d matchBankAmountDiffers   voucher <-> bank: amount a little off -> link AND flag
 *   5  buildExceptions          everything left over -> problems list
 *
 * Money is in PAISE (whole numbers): Rs 1 = 100, Rs 100 = 10000.
 */
public class Reconciler {

    // =========================================================================
    // Settings
    // =========================================================================

    /** Common Indian TDS rates. Step 2 learns which one each party uses. */
    static final List<BigDecimal> TDS_RATES = List.of(
            new BigDecimal("0"), new BigDecimal("0.001"), new BigDecimal("0.0075"), new BigDecimal("0.01"),
            new BigDecimal("0.015"), new BigDecimal("0.02"), new BigDecimal("0.05"), new BigDecimal("0.075"),
            new BigDecimal("0.1"), new BigDecimal("0.2"));

    /** The bank line may be up to 5 days BEFORE or 10 days AFTER the voucher date. */
    static final int BANK_DAYS_BEFORE = -5;
    static final int BANK_DAYS_AFTER = 10;

    /** How alike two names must be (0 = nothing alike, 1 = identical) to count as the same party. */
    static final double SAME_PARTY = 0.6;

    /** One voucher may pay at most this many invoices together. */
    static final int MAX_INVOICES_PER_VOUCHER = 4;

    static final long ONE_RUPEE = 100;              // in paise
    static final long HUNDRED_RUPEES = 10_000;      // in paise

    // =========================================================================
    // What we work with
    // =========================================================================

    private final Data data;                       // the invoices, vouchers and bank lines
    private final Result result = new Result();    // what we produce: links + exceptions

    // Which staples each record already has (so we can ask "is this one taken?")
    private final Map<String, List<Link>> sapLinksOfVoucher = new HashMap<>();   // voucherNo -> its SAP links
    private final Map<String, List<Link>> bankLinksOfVoucher = new HashMap<>();  // voucherNo -> its bank links
    private final Map<String, List<Link>> linksOfBankLine = new HashMap<>();     // txnId -> its links

    // Quick look-ups, built once in the constructor
    private final Map<String, List<Invoice>> invoicesByRef = new HashMap<>();    // "INV2113" -> invoices
    private final Map<String, List<Invoice>> invoicesByParty = new HashMap<>();  // partyId -> invoices, oldest first

    // Notes collected on the way, turned into exceptions in step 5
    private final Map<String, String> reviewNotes = new LinkedHashMap<>();       // voucherNo -> why it needs a person
    private final Map<String, String> wrongSide = new LinkedHashMap<>();         // voucherNo -> what it was booked as

    // Sort order used in many steps: by date, then by voucher number
    private static final Comparator<Voucher> BY_DATE_THEN_NUMBER =
            Comparator.comparing((Voucher v) -> v.date).thenComparing(v -> v.voucherNo);

    public Reconciler(Data data) {
        this.data = data;

        for (Invoice invoice : data.invoices.values()) {
            addToList(invoicesByRef, refKey(invoice.reference), invoice);
        }

        List<Invoice> oldestFirst = new ArrayList<>(data.invoices.values());
        oldestFirst.sort(Comparator.comparing((Invoice i) -> i.postingDate).thenComparing(i -> i.docNo));
        for (Invoice invoice : oldestFirst) {
            addToList(invoicesByParty, invoice.partyId, invoice);
        }
    }

    /** Run all the steps on the data. */
    public static Result reconcile(Data data) {
        return new Reconciler(data).run();
    }

    // =========================================================================
    // THE RECIPE: the steps, in order. Read this first.
    // =========================================================================
    public Result run() {
        prepare();                  // step 0
        findDuplicates();           // step 1
        learnTdsRates();            // step 2
        matchSapByReference();      // step 3a
        matchSapByPartyAndAmount(); // step 3b
        matchJournals();            // step 4a
        matchBankExact();           // step 4b
        matchBankManyToOne();       // step 4c
        matchBankAmountDiffers();   // step 4d
        buildExceptions();          // step 5
        return result;
    }

    // =========================================================================
    // Small questions asked by many steps
    // =========================================================================

    private boolean hasSapLink(Voucher v) {
        return sapLinksOfVoucher.containsKey(v.voucherNo);
    }

    private boolean hasBankLink(Voucher v) {
        return bankLinksOfVoucher.containsKey(v.voucherNo);
    }

    /** A bank line nobody has been stapled to yet. */
    private boolean isFree(BankLine line) {
        return !linksOfBankLine.containsKey(line.txnId);
    }

    private static boolean isJournal(Voucher v) {
        return v.type.equals("Journal");
    }

    private static boolean isReceiptOrPayment(Voucher v) {
        return v.type.equals("Receipt") || v.type.equals("Payment");
    }

    /** Money in comes from SALES invoices, money out goes to PURCHASE invoices. */
    private static String invoiceTypeFor(Voucher v) {
        if (v.direction.equals("in")) {
            return "Sales";
        }
        return "Purchase";
    }

    /** Is the bank date between 5 days before and 10 days after the voucher date? */
    private static boolean inBankWindow(Voucher v, BankLine line) {
        long days = daysBetween(v.date, line.date);
        return BANK_DAYS_BEFORE <= days && days <= BANK_DAYS_AFTER;
    }

    /** All vouchers except the duplicates found in step 1. */
    private List<Voucher> activeVouchers() {
        List<Voucher> active = new ArrayList<>();
        for (Voucher v : data.vouchers.values()) {
            if (!result.duplicates.containsKey(v.voucherNo)) {
                active.add(v);
            }
        }
        return active;
    }

    // =========================================================================
    // STEP 0 - GET READY
    //  - Each bank line: read the party name, cheque number and references out of
    //    its description ("RTGS CR-KARB0700606-DECCAN LOGISTICS PARKS").
    //  - Each voucher: find its SAP party (names are spelled differently, so we
    //    compare them by similarity), and read invoice numbers out of the narration.
    //  - Catch a voucher booked on the wrong side (a payment typed as a receipt).
    // =========================================================================
    void prepare() {
        for (BankLine line : data.bank.values()) {
            readBankDescription(line);
        }
        for (Voucher v : data.vouchers.values()) {
            fixWrongSide(v);
            findParty(v);
            result.voucherParty.put(v.voucherNo, v.partyId);
            v.refs = narrationRefs(v.narration);            // "against Inv 2111" -> [INV2111]
            v.chequeNo = Helpers.chequeNumber(v.narration);  // "chq no 004512"    -> "004512"
        }
    }

    /** "RTGS CR-KARB0700606-DECCAN LOGISTICS PARKS" -> kind "rtgs", name "DECCAN LOGISTICS PARKS". */
    private void readBankDescription(BankLine line) {
        Names.BankDescription description = Names.parseBankDescription(line.description);
        line.kind = description.kind();
        line.name = description.name();
        line.chequeNo = description.chequeNo();
        line.refs = description.refs();
    }

    /**
     * A Receipt whose narration says "Being payment to X" was booked on the wrong side.
     * We believe the narration (so it can still be matched) and note it for a person to fix.
     */
    private void fixWrongSide(Voucher v) {
        String narrationSays = Helpers.narrationDirection(v.narration);   // "in", "out" or null
        if (!isReceiptOrPayment(v) || narrationSays == null || narrationSays.equals(v.direction)) {
            return;                         // nothing wrong
        }
        if (v.direction.equals("in")) {
            wrongSide.put(v.voucherNo, "Receipt (money in)");
        } else {
            wrongSide.put(v.voucherNo, "Payment (money out)");
        }
        v.direction = narrationSays;
        if (narrationSays.equals("in")) {
            v.type = "Receipt";
        } else {
            v.type = "Payment";
        }
    }

    /**
     * Which SAP party is this voucher for?
     *   1st try: by name.
     *   2nd try: by the invoice numbers written in the narration.
     */
    private void findParty(Voucher v) {
        v.partyId = null;
        v.partyRule = "";
        if (!isReceiptOrPayment(v)) {
            return;                         // journals (bank charges, interest) have no party
        }

        String byName = partyByName(v);
        if (byName != null) {
            v.partyId = byName;
            v.partyRule = "name";
            return;
        }

        String byInvoiceNumbers = partyByInvoiceNumbers(v);
        if (byInvoiceNumbers != null) {
            v.partyId = byInvoiceNumbers;
            v.partyRule = "reference";
        }
    }

    /**
     * The SAP party whose name is most like the Tally name, or null.
     * It must be alike enough (0.6) AND clearly better than the runner-up (by 0.15),
     * otherwise we can't be sure, and we don't guess.
     */
    private String partyByName(Voucher v) {
        // A receipt is most likely from a customer and a payment to a vendor, so that kind
        // gets a tiny bonus. The other kind is still allowed (a vendor refund is a receipt).
        String likelyKind = "vendor";
        if (v.type.equals("Receipt")) {
            likelyKind = "customer";
        }

        // Find the best and the second-best name score
        String bestParty = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        double secondScore = Double.NEGATIVE_INFINITY;
        for (String partyId : data.parties.keySet()) {
            Data.Party party = data.parties.get(partyId);
            double score = Names.similarity(v.ledger, party.name());
            if (party.kind().equals(likelyKind)) {
                score = score + 0.01;
            }
            if (score > bestScore) {
                secondScore = bestScore;
                bestScore = score;
                bestParty = partyId;
            } else if (score > secondScore) {
                secondScore = score;
            }
        }
        if (bestParty != null && bestScore >= SAME_PARTY && bestScore - secondScore >= 0.15) {
            return bestParty;
        }
        return null;
    }

    /** "against Inv 2111" -> INV-2111 belongs to C10052 -> C10052. Null unless ALL the numbers point to ONE party. */
    private String partyByInvoiceNumbers(Voucher v) {
        Set<String> parties = new HashSet<>();
        for (String ref : narrationRefs(v.narration)) {
            for (Invoice invoice : invoicesByRef.getOrDefault(ref, List.of())) {
                parties.add(invoice.partyId);
            }
        }
        if (parties.size() == 1) {
            return parties.iterator().next();
        }
        return null;
    }

    // =========================================================================
    // STEP 1 - FIND DUPLICATES
    // Two vouchers that look the same (same party, direction, amount and narration,
    // within 3 days), but the bank shows the money moved only once: the later one
    // was typed twice by mistake. We set it aside so it never gets matched.
    // =========================================================================
    void findDuplicates() {
        for (List<Voucher> group : groupSameLookingVouchers()) {
            if (group.size() < 2) {
                continue;                   // only one: nothing to compare
            }
            for (List<Voucher> cluster : splitIntoThreeDayClusters(group)) {
                markExtraCopies(cluster);
            }
        }
    }

    /** Vouchers with the same party, direction, amount and narration go into one group. */
    private List<List<Voucher>> groupSameLookingVouchers() {
        Map<String, List<Voucher>> groups = new LinkedHashMap<>();
        for (Voucher v : data.vouchers.values()) {
            if (isJournal(v)) {
                continue;                   // journals repeat every month on purpose
            }
            addToList(groups, sameLookKey(v), v);
        }
        return new ArrayList<>(groups.values());
    }

    /** e.g. "abc traders|out|5000000|being payment to abc traders" */
    private static String sameLookKey(Voucher v) {
        String narration = String.join(" ", v.narration.toLowerCase(Locale.ROOT).strip().split("\\s+"));
        return v.ledger.toLowerCase(Locale.ROOT) + "|" + v.direction + "|" + v.amount + "|" + narration;
    }

    /**
     * Monthly rent looks the same every month, but is not a duplicate.
     * So only copies within 3 days of each other are compared: 1 Jul, 2 Jul | 1 Aug | 1 Sep.
     */
    private static List<List<Voucher>> splitIntoThreeDayClusters(List<Voucher> group) {
        group.sort(BY_DATE_THEN_NUMBER);
        List<List<Voucher>> clusters = new ArrayList<>();
        List<Voucher> cluster = new ArrayList<>();
        for (Voucher v : group) {
            if (!cluster.isEmpty() && daysBetween(cluster.get(0).date, v.date) > 3) {
                clusters.add(cluster);      // this cluster is complete
                cluster = new ArrayList<>();
            }
            cluster.add(v);
        }
        clusters.add(cluster);              // the last cluster
        return clusters;
    }

    /** 2 vouchers but the money moved only once in the bank? The later voucher is a duplicate. */
    private void markExtraCopies(List<Voucher> cluster) {
        if (cluster.size() < 2) {
            return;
        }
        int realOnes = Math.max(countBankMovements(cluster), 1);    // at least one is the real one
        int extraCopies = cluster.size() - realOnes;
        Voucher original = cluster.get(0);
        for (int i = cluster.size() - extraCopies; i < cluster.size(); i++) {
            result.duplicates.put(cluster.get(i).voucherNo, original.voucherNo);
        }
    }

    /** How many times did this exact amount really move in the bank around these dates? */
    private int countBankMovements(List<Voucher> cluster) {
        Voucher first = cluster.get(0);
        Voucher last = cluster.get(cluster.size() - 1);
        LocalDate from = first.date.plusDays(BANK_DAYS_BEFORE);
        LocalDate to = last.date.plusDays(BANK_DAYS_AFTER);

        int count = 0;
        for (BankLine line : data.bank.values()) {
            boolean sameMoney = line.direction.equals(first.direction) && line.amount == first.amount;
            boolean inDates = !line.date.isBefore(from) && !line.date.isAfter(to);
            if (sameMoney && inDates) {
                count++;
            }
        }
        return count;
    }

    // =========================================================================
    // STEP 2 - LEARN EACH PARTY'S TDS RATE
    // Cash paid = invoice gross - TDS, where TDS = rate x net amount.
    // The rate differs per party (0.1%, 1%, 2%, 10% ...). We take the easy vouchers
    // that name exactly one invoice, try every rate, and note which rate gives the
    // exact cash amount. The rate seen most often becomes the party's rate.
    //   Example: gross 9,00,196.04, net 7,62,878, rate 2%
    //            TDS = 15,258  ->  cash = 8,84,938.04  (exactly the voucher)
    // =========================================================================
    void learnTdsRates() {
        // partyId -> (rate -> how many vouchers fit that rate)
        Map<String, Map<BigDecimal, Integer>> votes = new LinkedHashMap<>();

        for (Voucher v : activeVouchers()) {
            Invoice invoice = theOneInvoiceOf(v);
            if (invoice == null) {
                continue;                   // not an easy voucher
            }
            BigDecimal rate = rateThatGives(invoice, v.amount);
            if (rate != null) {
                addVote(votes, v.partyId, rate);
            }
        }

        for (String partyId : votes.keySet()) {
            result.partyRates.put(partyId, mostVotes(votes.get(partyId)));
        }
    }

    /**
     * An "easy" voucher names exactly one invoice of its own party and is not a part payment.
     * Returns that invoice, or null if the voucher is not easy.
     */
    private Invoice theOneInvoiceOf(Voucher v) {
        if (v.partyId == null || v.refs.size() != 1 || saysPartPayment(v.narration)) {
            return null;
        }
        List<Invoice> invoices = new ArrayList<>();
        for (Invoice invoice : invoicesByRef.getOrDefault(v.refs.get(0), List.of())) {
            if (invoice.partyId.equals(v.partyId)) {
                invoices.add(invoice);
            }
        }
        if (invoices.size() != 1) {
            return null;
        }
        return invoices.get(0);
    }

    /** Try every TDS rate: which one turns the invoice into exactly this cash amount? Null if none. */
    private static BigDecimal rateThatGives(Invoice invoice, long cash) {
        for (BigDecimal rate : TDS_RATES) {
            if (expectedCash(invoice, rate) == cash) {
                return rate;
            }
        }
        return null;
    }

    private static void addVote(Map<String, Map<BigDecimal, Integer>> votes, String partyId, BigDecimal rate) {
        Map<BigDecimal, Integer> partyVotes = votes.get(partyId);
        if (partyVotes == null) {
            partyVotes = new LinkedHashMap<>();
            votes.put(partyId, partyVotes);
        }
        partyVotes.put(rate, partyVotes.getOrDefault(rate, 0) + 1);
    }

    /** The rate with the most votes (the first one seen, if tied). */
    private static BigDecimal mostVotes(Map<BigDecimal, Integer> partyVotes) {
        BigDecimal bestRate = null;
        int bestVotes = 0;
        for (BigDecimal rate : partyVotes.keySet()) {
            if (partyVotes.get(rate) > bestVotes) {
                bestRate = rate;
                bestVotes = partyVotes.get(rate);
            }
        }
        return bestRate;
    }

    /**
     * The cash expected for an invoice at a TDS rate:
     *   cash = gross - TDS,   TDS = rate x net, rounded to the rupee.
     */
    static long expectedCash(Invoice invoice, BigDecimal rate) {
        long tds = Parse.roundRupee(BigDecimal.valueOf(invoice.net).multiply(rate));
        return invoice.gross - tds;
    }

    /** Rates to try for a party: its learned rate first, then all the others. */
    private List<BigDecimal> ratesToTry(String partyId) {
        BigDecimal learned = result.partyRates.get(partyId);
        if (learned == null) {
            return TDS_RATES;
        }
        List<BigDecimal> rates = new ArrayList<>();
        rates.add(learned);
        for (BigDecimal rate : TDS_RATES) {
            if (rate.compareTo(learned) != 0) {
                rates.add(rate);
            }
        }
        return rates;
    }

    /** Cash still to come for an invoice, at the party's learned rate. */
    private long stillDue(Invoice invoice) {
        BigDecimal rate = result.partyRates.getOrDefault(invoice.partyId, BigDecimal.ZERO);
        return stillDue(invoice, rate);
    }

    /** Cash still to come for an invoice at this rate: expected cash minus what was already paid. */
    private long stillDue(Invoice invoice, BigDecimal rate) {
        long paidSoFar = result.paid.getOrDefault(invoice.docNo, 0L);
        return expectedCash(invoice, rate) - paidSoFar;
    }

    /** The party's not-yet-paid invoices of the right type, raised on or before the voucher date. */
    private List<Invoice> openInvoices(Voucher v) {
        String wantedType = invoiceTypeFor(v);
        List<Invoice> open = new ArrayList<>();
        for (Invoice invoice : invoicesByParty.getOrDefault(v.partyId, List.of())) {
            boolean rightType = invoice.docType.equals(wantedType);
            boolean raisedBefore = !invoice.postingDate.isAfter(v.date);
            boolean notPaidYet = !result.settledOn.containsKey(invoice.docNo);
            if (rightType && raisedBefore && notPaidYet) {
                open.add(invoice);
            }
        }
        return open;
    }

    // =========================================================================
    // STEP 3 - STAPLE SAP INVOICES TO TALLY VOUCHERS
    //   3a matchSapByReference: the narration says "against Inv 2111" -> find
    //      INV-2111, but only accept it if the party AND the amount also agree
    //      (references are often mistyped).
    //   3b matchSapByPartyAndAmount: no usable reference -> same party and the amount
    //      fits after TDS. Tries one invoice, then 2-4 invoices together, then a part payment.
    //   If two invoices fit equally well we DON'T guess: the voucher needs a person.
    // =========================================================================

    /** How much of a voucher's money goes to one invoice. */
    record Allocation(Invoice invoice, long paise) { }

    /** Staple one invoice to a voucher, and note how much of the invoice is now paid. */
    private void linkSap(Voucher v, Allocation allocation, String matchType, double confidence,
                         String reason, String rule) {
        Invoice invoice = allocation.invoice();
        long paidNow = result.paid.getOrDefault(invoice.docNo, 0L) + allocation.paise();
        result.paid.put(invoice.docNo, paidNow);

        // Fully paid (within Rs 1)? Remember the date it was settled.
        BigDecimal rate = result.partyRates.getOrDefault(invoice.partyId, BigDecimal.ZERO);
        if (paidNow >= expectedCash(invoice, rate) - ONE_RUPEE) {
            result.settledOn.putIfAbsent(invoice.docNo, v.date);
        }

        Link link = new Link("sap", invoice.docNo, "tally", v.voucherNo, matchType, confidence,
                reason, rule, v.voucherNo, allocation.paise());
        result.links.add(link);
        addToList(sapLinksOfVoucher, v.voucherNo, link);
    }

    /** Staple several invoices to a voucher, all with the same reason. */
    private void linkSapAll(Voucher v, List<Allocation> allocations, String matchType, double confidence,
                            String reason, String rule) {
        for (Allocation allocation : allocations) {
            linkSap(v, allocation, matchType, confidence, reason, rule);
        }
    }

    /**
     * Does this amount pay exactly what is still due on these invoices, at ONE TDS rate?
     * First we try for an exact fit, then within Rs 1 (TDS rounded the other way).
     * Returns how the amount splits over the invoices, or null if it does not fit.
     */
    private List<Allocation> fits(List<Invoice> invoices, long amount) {
        String partyId = invoices.get(0).partyId;
        for (long tolerance : new long[]{0, ONE_RUPEE}) {
            for (BigDecimal rate : ratesToTry(partyId)) {
                long[] due = new long[invoices.size()];
                long total = 0;
                boolean allStillDue = true;
                for (int i = 0; i < invoices.size(); i++) {
                    due[i] = stillDue(invoices.get(i), rate);
                    total = total + due[i];
                    if (due[i] <= 0) {
                        allStillDue = false;
                    }
                }
                if (allStillDue && Math.abs(total - amount) <= tolerance) {
                    result.partyRates.putIfAbsent(partyId, rate);
                    due[due.length - 1] += amount - total;      // so the parts add up to exactly the cash paid
                    List<Allocation> split = new ArrayList<>();
                    for (int i = 0; i < invoices.size(); i++) {
                        split.add(new Allocation(invoices.get(i), due[i]));
                    }
                    return split;
                }
            }
        }
        return null;
    }

    // ---- 3a ------------------------------------------------------------------
    void matchSapByReference() {
        List<Voucher> vouchers = activeVouchers();
        vouchers.sort(BY_DATE_THEN_NUMBER);

        for (Voucher v : vouchers) {
            if (isJournal(v) || v.refs.isEmpty() || hasSapLink(v)) {
                continue;
            }

            // Every reference must point to exactly ONE open invoice of the right type and party
            List<Invoice> invoices = findReferencedInvoices(v);
            if (invoices == null) {
                continue;
            }
            if (v.partyId == null) {
                v.partyId = invoices.get(0).partyId;
            }

            // ... and the amount must agree
            List<Allocation> split = fits(invoices, v.amount);
            boolean partPayment = false;
            if (split == null && invoices.size() == 1) {
                Invoice invoice = invoices.get(0);
                if (slightlyOff(stillDue(invoice), v.amount)) {
                    // The reference is right but the amount was typed slightly wrong.
                    // Step 4 will flag the voucher as amount_mismatch.
                    split = List.of(new Allocation(invoice, stillDue(invoice)));
                } else if (looksLikePartPayment(invoice, v)) {
                    split = List.of(new Allocation(invoice, v.amount));
                    partPayment = true;
                }
            }
            if (split == null) {
                continue;       // the reference does not agree with the amount: leave it for 3b
            }

            if (partlyPaidBefore(split)) {
                partPayment = true;         // an earlier instalment exists, so this is one too
            }
            linkByReference(v, split, partPayment);
        }
    }

    /** One digit wrong, two digits swapped, or off by Rs 100 or less. */
    private static boolean slightlyOff(long due, long amount) {
        long gap = Math.abs(due - amount);
        return digitSlip(due, amount) || (0 < gap && gap <= HUNDRED_RUPEES);
    }

    /** Was any of these invoices already partly paid by an earlier voucher? */
    private boolean partlyPaidBefore(List<Allocation> split) {
        for (Allocation allocation : split) {
            if (result.paid.getOrDefault(allocation.invoice().docNo, 0L) != 0) {
                return true;
            }
        }
        return false;
    }

    /** Staple each invoice with the reason "Reference INV-2111 in narration". */
    private void linkByReference(Voucher v, List<Allocation> split, boolean partPayment) {
        String extra = "";
        if (partPayment) {
            extra = "; part payment";
        }
        for (Allocation allocation : split) {
            String reason = "Reference " + allocation.invoice().reference + " in narration" + extra;
            linkSap(v, allocation, "exact", 1.0, reason, "sap_tally_reference");
        }
    }

    /**
     * The invoices the narration's references point to. Each reference must point to exactly one
     * open invoice of the right type (and of the voucher's party, if known), and all of them must
     * belong to one party. Returns null if that is not the case.
     */
    private List<Invoice> findReferencedInvoices(Voucher v) {
        String wantedType = invoiceTypeFor(v);
        List<Invoice> found = new ArrayList<>();
        Set<String> parties = new HashSet<>();

        for (String ref : v.refs) {
            List<Invoice> candidates = new ArrayList<>();
            for (Invoice invoice : invoicesByRef.getOrDefault(ref, List.of())) {
                boolean rightType = invoice.docType.equals(wantedType);
                boolean rightParty = v.partyId == null || invoice.partyId.equals(v.partyId);
                boolean notPaidYet = !result.settledOn.containsKey(invoice.docNo);
                if (rightType && rightParty && notPaidYet) {
                    candidates.add(invoice);
                }
            }
            if (candidates.size() != 1) {
                return null;                // none, or more than one: not usable
            }
            found.add(candidates.get(0));
            parties.add(candidates.get(0).partyId);
        }
        if (parties.size() != 1) {
            return null;                    // the references belong to different parties
        }
        return found;
    }

    /**
     * A first instalment: less than what is due, and either the narration says "part",
     * or it is a round figure (whole Rs 100) that is 20-80% of what is due.
     */
    private boolean looksLikePartPayment(Invoice invoice, Voucher v) {
        long due = stillDue(invoice);
        if (v.amount <= 0 || v.amount >= due) {
            return false;
        }
        if (saysPartPayment(v.narration)) {
            return true;
        }
        double share = (double) v.amount / due;
        boolean roundFigure = v.amount % HUNDRED_RUPEES == 0;
        return roundFigure && 0.2 <= share && share <= 0.8;
    }

    // ---- 3b ------------------------------------------------------------------
    void matchSapByPartyAndAmount() {
        for (Voucher v : vouchersWaitingForInvoice()) {
            List<Invoice> open = openInvoices(v);
            if (paysOneInvoice(v, open)) {
                continue;
            }
            if (paysSeveralInvoices(v, open)) {
                continue;
            }
            paysFirstInstalment(v, open);
        }
    }

    /** Vouchers with a party but no invoice yet, in date order (so a 2nd instalment sees the 1st). */
    private List<Voucher> vouchersWaitingForInvoice() {
        List<Voucher> waiting = new ArrayList<>();
        for (Voucher v : activeVouchers()) {
            if (!isJournal(v) && v.partyId != null && !hasSapLink(v)) {
                waiting.add(v);
            }
        }
        waiting.sort(BY_DATE_THEN_NUMBER);
        return waiting;
    }

    /**
     * (1) Does the amount pay exactly ONE open invoice? Then staple it.
     * If it fits 2 or more equally, we don't guess: a person must check.
     * Returns true if the voucher is dealt with.
     */
    private boolean paysOneInvoice(Voucher v, List<Invoice> open) {
        List<Invoice> fitting = new ArrayList<>();
        for (Invoice invoice : open) {
            if (fits(List.of(invoice), v.amount) != null) {
                fitting.add(invoice);
            }
        }
        if (fitting.size() == 1) {
            Invoice invoice = fitting.get(0);
            String reason = "Party, amount (net of TDS) and date";
            if (result.paid.getOrDefault(invoice.docNo, 0L) != 0) {
                reason = reason + "; part payment";
            }
            linkSapAll(v, fits(List.of(invoice), v.amount), "fuzzy", 0.85, reason, "sap_tally_party_amount");
            return true;
        }
        if (fitting.size() > 1) {
            reviewNotes.put(v.voucherNo, "Amount fits " + fitting.size()
                    + " open invoices of the party equally (" + firstFourRefs(fitting) + "); confirm which one");
            return true;
        }
        return false;
    }

    /**
     * (2) Does the amount pay 2 to 4 open invoices together? Then staple them all.
     * Returns true if the voucher is dealt with (stapled, or noted for review).
     */
    private boolean paysSeveralInvoices(Voucher v, List<Invoice> open) {
        List<Invoice> group = findInvoiceGroup(v, open);
        if (group != null) {
            linkSapAll(v, fits(group, v.amount), "fuzzy", 0.85,
                    "Party, amount (net of TDS) and date", "sap_tally_party_amount_combo");
            return true;
        }
        return reviewNotes.containsKey(v.voucherNo);    // several groups fit: we don't guess
    }

    /** (3) Is it a first instalment (a round share of exactly one open invoice)? Then staple it. */
    private void paysFirstInstalment(Voucher v, List<Invoice> open) {
        List<Invoice> fitting = new ArrayList<>();
        for (Invoice invoice : open) {
            if (looksLikePartPayment(invoice, v) && isRoundShare(invoice, v)) {
                fitting.add(invoice);
            }
        }
        if (fitting.size() == 1) {
            linkSap(v, new Allocation(fitting.get(0), v.amount), "fuzzy", 0.85,
                    "Party, amount (net of TDS) and date; part payment", "sap_tally_part_payment");
        } else if (fitting.size() > 1 && saysPartPayment(v.narration)) {
            reviewNotes.put(v.voucherNo, "Part payment could belong to any of " + firstFourRefs(fitting));
        }
    }

    /** "INV-2101, INV-2102, ..." (at most 4), for review notes. */
    private static String firstFourRefs(List<Invoice> invoices) {
        List<String> refs = new ArrayList<>();
        for (int i = 0; i < invoices.size() && i < 4; i++) {
            refs.add(invoices.get(i).reference);
        }
        return String.join(", ", refs);
    }

    /** First instalments are a round share of what is due: 10%, 20% ... 90%, rounded to Rs 100. */
    private boolean isRoundShare(Invoice invoice, Voucher v) {
        long due = stillDue(invoice);
        for (int percent = 10; percent < 100; percent += 10) {
            double share = (double) (due * percent) / 100;
            long roundedTo100 = (long) Math.rint(share / HUNDRED_RUPEES) * HUNDRED_RUPEES;
            if (Math.abs(v.amount - roundedTo100) < 1 && Math.abs(v.amount - share) <= HUNDRED_RUPEES) {
                return true;
            }
        }
        return false;
    }

    /**
     * The smallest group (2 to 4) of open invoices that the voucher pays together.
     * There must be only ONE such group; if there are more, we note it for review.
     */
    private List<Invoice> findInvoiceGroup(Voucher v, List<Invoice> open) {
        List<Invoice> usable = new ArrayList<>();
        for (Invoice invoice : open) {
            long due = stillDue(invoice);
            if (0 < due && due < v.amount) {
                usable.add(invoice);
            }
        }
        if (usable.size() > 40) {
            usable = usable.subList(0, 40);     // keep the search small
        }

        for (int size = 2; size <= MAX_INVOICES_PER_VOUCHER; size++) {
            List<Invoice> firstFit = null;
            int fitCount = 0;
            for (List<Invoice> group : combinations(usable, size)) {
                if (fits(group, v.amount) != null) {
                    fitCount++;
                    if (firstFit == null) {
                        firstFit = group;
                    }
                    if (fitCount > 1) {
                        break;
                    }
                }
            }
            if (fitCount == 1) {
                return firstFit;
            }
            if (fitCount > 1) {
                reviewNotes.put(v.voucherNo,
                        "Amount equals more than one combination of open invoices; confirm which were paid");
                return null;
            }
        }
        return null;
    }

    // =========================================================================
    // STEP 4 - STAPLE TALLY VOUCHERS TO BANK LINES
    //   4a matchJournals: interest and bank-charge entries.
    //   4b matchBankExact: same amount, same party, bank date between 5 days before
    //      and 10 days after the voucher. Most staples are made here.
    //   4c matchBankManyToOne: one bank line = the total of several vouchers.
    //   4d matchBankAmountDiffers: same party and dates, amount a little off
    //      (bank charges or a typing mistake) -> staple it AND flag it.
    // =========================================================================

    /** Staple a voucher to a bank line. */
    private void linkBank(Voucher v, BankLine line, String matchType, double confidence, String reason, String rule) {
        Link link = new Link("tally", v.voucherNo, "bank", line.txnId, matchType, confidence, reason, rule,
                v.voucherNo, 0);
        result.links.add(link);
        addToList(bankLinksOfVoucher, v.voucherNo, link);
        addToList(linksOfBankLine, line.txnId, link);
    }

    /** How alike the voucher's party and the name on the bank line are (0 to 1). */
    private double nameScore(Voucher v, BankLine line) {
        if (line.name.isEmpty()) {
            return 0.0;
        }
        double best = Names.similarity(v.ledger, line.name);
        if (v.partyId != null) {
            String sapName = data.parties.get(v.partyId).name();
            best = Math.max(best, Names.similarity(sapName, line.name));
        }
        return best;
    }

    /** True if the bank line clearly names a DIFFERENT SAP party than the voucher's. */
    private boolean bankNamesOtherParty(Voucher v, BankLine line) {
        if (line.name.isEmpty()) {
            return false;                   // no name on the line: nothing against it
        }
        if (nameScore(v, line) >= SAME_PARTY) {
            return false;                   // it names the voucher's own party
        }
        double best = 0;
        for (Data.Party party : data.parties.values()) {
            best = Math.max(best, Names.similarity(party.name(), line.name));
        }
        return best >= SAME_PARTY;
    }

    // ---- 4a ------------------------------------------------------------------
    void matchJournals() {
        for (Voucher v : activeVouchers()) {
            if (!isJournal(v)) {
                continue;
            }
            String text = (v.ledger + " " + v.narration).toLowerCase(Locale.ROOT);
            if (text.contains("interest")) {
                matchInterestJournal(v);
            } else if (text.contains("charge")) {
                matchChargesJournal(v);
            }
        }
    }

    /** Bank lines nobody has taken yet, in the same month and direction as the voucher. */
    private List<BankLine> freeLinesOfSameMonth(Voucher v) {
        List<BankLine> lines = new ArrayList<>();
        for (BankLine line : data.bank.values()) {
            boolean sameMonth = line.date.getYear() == v.date.getYear()
                    && line.date.getMonthValue() == v.date.getMonthValue();
            if (sameMonth && line.direction.equals(v.direction) && isFree(line)) {
                lines.add(line);
            }
        }
        return lines;
    }

    /** Interest journal: staple it to the ONE interest line with the same amount. */
    private void matchInterestJournal(Voucher v) {
        List<BankLine> found = new ArrayList<>();
        for (BankLine line : freeLinesOfSameMonth(v)) {
            if (line.kind.equals("interest") && line.amount == v.amount) {
                found.add(line);
            }
        }
        if (found.size() == 1) {
            linkBank(v, found.get(0), "exact", 1.0, "Journal books this interest credit", "journal_interest");
        }
    }

    /** Bank-charges journal: staple it to the month's charge lines that add up to it. */
    private void matchChargesJournal(Voucher v) {
        List<BankLine> charges = new ArrayList<>();
        for (BankLine line : freeLinesOfSameMonth(v)) {
            if (line.kind.equals("charge")) {
                charges.add(line);
            }
        }
        List<BankLine> covered = chargesCoveredBy(charges, v.amount);
        if (covered == null) {
            return;
        }
        for (BankLine line : covered) {
            linkBank(v, line, "fuzzy", 0.8, "Monthly journal books this bank charge", "journal_bank_charges");
        }
    }

    /**
     * The bank-charge lines that a month's charge journal covers: all of them, or all
     * except 1-3 unusual ones whose total is exactly the difference. Those left out
     * become "Bank charge not booked in Tally" in step 5.
     */
    static List<BankLine> chargesCoveredBy(List<BankLine> charges, long journalAmount) {
        long total = sumOf(charges);
        if (total == journalAmount) {
            return charges;                 // the journal covers all of them
        }
        long notCovered = total - journalAmount;
        if (notCovered <= 0) {
            return null;
        }

        // Which 1 to 3 lines add up to exactly what is not covered? Try the unusual ones first.
        List<BankLine> firstTwelve = rarestFirst(charges);
        if (firstTwelve.size() > 12) {
            firstTwelve = firstTwelve.subList(0, 12);
        }
        for (int size = 1; size <= 3; size++) {
            for (List<BankLine> leftOut : combinations(firstTwelve, size)) {
                if (sumOf(leftOut) == notCovered) {
                    List<BankLine> covered = new ArrayList<>(charges);
                    covered.removeAll(leftOut);
                    return covered;
                }
            }
        }
        return null;
    }

    private static long sumOf(List<BankLine> lines) {
        long sum = 0;
        for (BankLine line : lines) {
            sum = sum + line.amount;
        }
        return sum;
    }

    /**
     * Routine charges share one description ("RTGS CHGS INCL GST ..."); unusual ones are rare.
     * Sorts the lines so the rarest descriptions (digits ignored) come first.
     */
    private static List<BankLine> rarestFirst(List<BankLine> charges) {
        Map<String, Integer> howCommon = new HashMap<>();
        for (BankLine line : charges) {
            String pattern = line.description.replaceAll("\\d", "");
            howCommon.put(pattern, howCommon.getOrDefault(pattern, 0) + 1);
        }
        List<BankLine> sorted = new ArrayList<>(charges);
        sorted.sort(Comparator.comparingInt(line -> howCommon.get(line.description.replaceAll("\\d", ""))));
        return sorted;
    }

    // ---- 4b ------------------------------------------------------------------

    /** One possible voucher + bank line pair, with how good it is. */
    private static class BankCandidate {
        Voucher voucher;
        BankLine line;
        int sameCheque;         // 1 if both show the same cheque number
        double nameScore;       // how alike the names are, rounded to 0.1
        double closeness;       // 0 = same day; minus 1 per day apart; a bit worse if the bank is earlier

        boolean sameScoreAs(BankCandidate other) {
            return sameCheque == other.sameCheque && nameScore == other.nameScore && closeness == other.closeness;
        }
    }

    /** Best pair first: same cheque number wins, then the more alike name, then the closer date. */
    private static final Comparator<BankCandidate> BEST_FIRST =
            Comparator.comparingInt((BankCandidate c) -> c.sameCheque)
                    .thenComparingDouble(c -> c.nameScore)
                    .thenComparingDouble(c -> c.closeness)
                    .reversed();

    /** Same direction and amount, inside the date window. If two bank lines fit equally, we don't guess. */
    void matchBankExact() {
        List<BankCandidate> candidates = allPossiblePairs();
        candidates.sort(BEST_FIRST);

        // The pairs of each voucher (to spot ties)
        Map<String, List<BankCandidate>> candidatesOfVoucher = new HashMap<>();
        for (BankCandidate c : candidates) {
            addToList(candidatesOfVoucher, c.voucher.voucherNo, c);
        }

        // Take the best pairs first
        for (BankCandidate c : candidates) {
            if (hasBankLink(c.voucher) || !isFree(c.line)) {
                continue;                   // one of the two is already stapled
            }
            if (hasEqualRival(c, candidatesOfVoucher.get(c.voucher.voucherNo))) {
                reviewNotes.putIfAbsent(c.voucher.voucherNo,
                        "Several bank lines with the same amount and date fit this voucher");
                continue;                   // don't guess
            }
            linkBank(c.voucher, c.line, "exact", 1.0, "Same amount, party and date window", "tally_bank_amount_date");
        }
    }

    /** Every voucher + bank line pair with the same direction and amount, inside the date window. */
    private List<BankCandidate> allPossiblePairs() {
        // Bank lines grouped by "direction|amount" (e.g. "in|88493804"), for a fast look-up
        Map<String, List<BankLine>> linesByAmount = new HashMap<>();
        for (BankLine line : data.bank.values()) {
            if (!line.kind.equals("charge")) {
                addToList(linesByAmount, line.direction + "|" + line.amount, line);
            }
        }

        List<BankCandidate> candidates = new ArrayList<>();
        for (Voucher v : activeVouchers()) {
            if (isJournal(v)) {
                continue;
            }
            for (BankLine line : linesByAmount.getOrDefault(v.direction + "|" + v.amount, List.of())) {
                if (inBankWindow(v, line) && !bankNamesOtherParty(v, line)) {
                    candidates.add(scorePair(v, line));
                }
            }
        }
        return candidates;
    }

    /** Is another free bank line exactly as good for this voucher? Then we can't choose. */
    private boolean hasEqualRival(BankCandidate c, List<BankCandidate> sameVoucher) {
        for (BankCandidate other : sameVoucher) {
            if (other.line != c.line && isFree(other.line) && other.sameScoreAs(c)) {
                return true;
            }
        }
        return false;
    }

    private BankCandidate scorePair(Voucher v, BankLine line) {
        BankCandidate c = new BankCandidate();
        c.voucher = v;
        c.line = line;

        c.sameCheque = 0;
        if (!v.chequeNo.isEmpty() && !line.chequeNo.isEmpty()
                && Helpers.stripLeadingZeros(v.chequeNo).equals(Helpers.stripLeadingZeros(line.chequeNo))) {
            c.sameCheque = 1;
        }

        c.nameScore = Parse.round(nameScore(v, line), 1);

        long days = daysBetween(v.date, line.date);
        c.closeness = -Math.abs(days);
        if (days < 0) {
            c.closeness = c.closeness - 0.5;    // the bank before the voucher is a little less likely
        }
        return c;
    }

    // ---- 4c ------------------------------------------------------------------

    /** Several vouchers of one party, paid or received in ONE bank line. */
    void matchBankManyToOne() {
        Map<String, List<Voucher>> vouchersByParty = vouchersWithoutBankLineByParty();

        for (BankLine line : bankLinesInStatementOrder()) {
            if (!isFree(line) || line.kind.equals("charge") || line.name.isEmpty()) {
                continue;
            }
            for (List<Voucher> partyVouchers : vouchersByParty.values()) {
                if (!partyVouchers.get(0).direction.equals(line.direction)) {
                    continue;
                }
                VoucherGroup group = findVoucherGroup(nearVouchers(partyVouchers, line), line);
                if (group != null) {
                    linkGroup(group, line);
                    break;                  // this bank line is used up
                }
            }
        }
    }

    /** Vouchers with no bank line yet, grouped by "party|direction". */
    private Map<String, List<Voucher>> vouchersWithoutBankLineByParty() {
        Map<String, List<Voucher>> byParty = new LinkedHashMap<>();
        for (Voucher v : activeVouchers()) {
            if (isJournal(v) || hasBankLink(v)) {
                continue;
            }
            String party = v.ledger;
            if (v.partyId != null && !v.partyId.isEmpty()) {
                party = v.partyId;
            }
            addToList(byParty, party + "|" + v.direction, v);
        }
        return byParty;
    }

    private List<BankLine> bankLinesInStatementOrder() {
        List<BankLine> lines = new ArrayList<>(data.bank.values());
        lines.sort(Comparator.comparingInt(line -> line.lineNo));
        return lines;
    }

    /** The party's free vouchers near the bank date, whose name fits the bank line. */
    private List<Voucher> nearVouchers(List<Voucher> partyVouchers, BankLine line) {
        List<Voucher> near = new ArrayList<>();
        for (Voucher v : partyVouchers) {
            if (!hasBankLink(v) && inBankWindow(v, line) && nameScore(v, line) >= SAME_PARTY) {
                near.add(v);
            }
        }
        return near;
    }

    /** Staple every voucher of the group to the bank line; flag them if the bank kept a fee. */
    private void linkGroup(VoucherGroup group, BankLine line) {
        for (Voucher v : group.vouchers) {
            linkBank(v, line, "fuzzy", 0.8, "One bank line for several vouchers", "tally_bank_many_to_one");
            if (group.shortBy != 0) {
                addException("tally", v.voucherNo, "amount_mismatch",
                        "Bank credit is Rs " + Parse.fmtRupees(group.shortBy) + " less than this voucher and "
                                + othersInGroup(group.vouchers, v) + " together: customer's bank deducted charges",
                        v.date);
            }
        }
    }

    /** A group of vouchers paid by one bank line, and by how much the bank line is short (0 if exact). */
    private static class VoucherGroup {
        List<Voucher> vouchers;
        long shortBy;
    }

    /**
     * 2 to 5 vouchers whose total equals the bank line.
     * First we look for an exact total; then (money in only) a total up to Rs 100 more
     * than the bank line: the customer's bank kept a small fee.
     */
    private VoucherGroup findVoucherGroup(List<Voucher> near, BankLine line) {
        for (boolean exactOnly : new boolean[]{true, false}) {
            for (int size = 2; size <= Math.min(near.size(), 5); size++) {
                for (List<Voucher> vouchers : combinations(near, size)) {
                    long total = 0;
                    for (Voucher v : vouchers) {
                        total = total + v.amount;
                    }
                    long gap = total - line.amount;
                    boolean bankKeptAFee = !exactOnly && line.direction.equals("in") && 0 < gap && gap <= HUNDRED_RUPEES;
                    if (gap == 0 || bankKeptAFee) {
                        VoucherGroup group = new VoucherGroup();
                        group.vouchers = vouchers;
                        group.shortBy = gap;
                        return group;
                    }
                }
            }
        }
        return null;
    }

    /** The voucher numbers in the group except this one, e.g. "RCT-0485". */
    private static String othersInGroup(List<Voucher> group, Voucher me) {
        List<String> others = new ArrayList<>();
        for (Voucher v : group) {
            if (v != me) {
                others.add(v.voucherNo);
            }
        }
        return String.join(", ", others);
    }

    // ---- 4d ------------------------------------------------------------------

    /** A bank line that is almost right for a voucher. */
    private static class NearMiss {
        BankLine line;
        long daysApart;
        long amountGap;
        String why;         // "charges", "typo" or "small"
    }

    /** Same party and date window, but the amount is off by bank charges or a typing slip. */
    void matchBankAmountDiffers() {
        List<Voucher> unstapled = new ArrayList<>();
        for (Voucher v : activeVouchers()) {
            if (!isJournal(v) && !hasBankLink(v)) {
                unstapled.add(v);
            }
        }
        unstapled.sort(BY_DATE_THEN_NUMBER);

        for (Voucher v : unstapled) {
            List<NearMiss> nearMisses = findNearMisses(v);
            if (nearMisses.isEmpty()) {
                continue;
            }
            // Closest date first, then smallest gap
            nearMisses.sort(Comparator.comparingLong((NearMiss n) -> n.daysApart).thenComparingLong(n -> n.amountGap));
            if (topTwoAreEqual(nearMisses)) {
                continue;                   // two equally good bank lines: don't guess
            }

            NearMiss best = nearMisses.get(0);
            linkBank(v, best.line, "fuzzy", 0.8, "Same transaction, amounts differ (see exceptions)", "tally_bank_amount_mismatch");
            addException("tally", v.voucherNo, "amount_mismatch", mismatchNote(v, best), v.date);
        }
    }

    private static boolean topTwoAreEqual(List<NearMiss> sorted) {
        if (sorted.size() < 2) {
            return false;
        }
        NearMiss best = sorted.get(0);
        NearMiss second = sorted.get(1);
        return best.daysApart == second.daysApart && best.amountGap == second.amountGap;
    }

    /** "Bank credit is Rs 23.60 less than the voucher ..." or "Voucher says 105686.66, bank paid 105668.66". */
    private static String mismatchNote(Voucher v, NearMiss best) {
        if (best.why.equals("charges")) {
            return "Bank credit is Rs " + Parse.fmtRupees(v.amount - best.line.amount)
                    + " less than the voucher: customer's bank deducted charges";
        }
        String verb = "paid";
        if (v.direction.equals("in")) {
            verb = "received";
        }
        return "Voucher says " + Parse.fmtRupees(v.amount) + ", bank " + verb + " " + Parse.fmtRupees(best.line.amount);
    }

    /** Free bank lines of the same party and dates whose amount is a little off. */
    private List<NearMiss> findNearMisses(Voucher v) {
        List<NearMiss> nearMisses = new ArrayList<>();
        for (BankLine line : data.bank.values()) {
            if (!isFree(line) || !line.direction.equals(v.direction) || line.kind.equals("charge")
                    || !inBankWindow(v, line)) {
                continue;
            }
            if (nameScore(v, line) < SAME_PARTY) {
                continue;                   // a different party
            }
            long gap = line.amount - v.amount;
            String why = null;
            if (gap < 0 && -gap <= HUNDRED_RUPEES && v.direction.equals("in")) {
                why = "charges";            // the customer's bank kept a small fee
            } else if (digitSlip(v.amount, line.amount)) {
                why = "typo";               // one digit wrong, or two digits swapped
            } else if (Math.abs(gap) <= HUNDRED_RUPEES) {
                why = "small";              // off by Rs 100 or less
            }
            if (why != null) {
                NearMiss n = new NearMiss();
                n.line = line;
                n.daysApart = Math.abs(daysBetween(v.date, line.date));
                n.amountGap = Math.abs(gap);
                n.why = why;
                nearMisses.add(n);
            }
        }
        return nearMisses;
    }

    // =========================================================================
    // STEP 5 - MAKE THE PROBLEMS LIST (exceptions.csv)
    // Everything still unstapled gets ONE row with a note a finance person can act on:
    // duplicate, amount_mismatch, needs_review or unmatched.
    // If a record has two problems, we keep the most important one.
    // Special case: a voucher in the last 10 days of the data, whose bank line may
    // simply not have arrived yet, is "in transit", not a problem.
    // =========================================================================

    /** Lower number = more important. */
    private static final Map<String, Integer> IMPORTANCE =
            Map.of("duplicate", 0, "amount_mismatch", 1, "needs_review", 2, "unmatched", 3);

    /** Add a problem, unless the record already has a more important one. */
    private void addException(String source, String recordId, String type, String note, LocalDate date) {
        String key = source + "|" + recordId;
        ExceptionItem current = result.exceptions.get(key);
        if (current == null || IMPORTANCE.get(type) < IMPORTANCE.get(current.type)) {
            result.exceptions.put(key, new ExceptionItem(source, recordId, type, note, date));
        }
    }

    private boolean hasException(Voucher v) {
        return result.exceptions.containsKey("tally|" + v.voucherNo);
    }

    void buildExceptions() {
        addDuplicateProblems();
        addWrongSideProblems();
        addReviewProblems();
        addVouchersWithoutBankLine();
        addVouchersWithoutInvoice();
        addBankLinesWithoutVoucher();
    }

    private void addDuplicateProblems() {
        for (String copyNo : result.duplicates.keySet()) {
            Voucher copy = data.vouchers.get(copyNo);
            String originalNo = result.duplicates.get(copyNo);
            addException("tally", copyNo, "duplicate", "Same payment entered twice (see " + originalNo + ")", copy.date);
        }
    }

    private void addWrongSideProblems() {
        for (String voucherNo : wrongSide.keySet()) {
            Voucher v = data.vouchers.get(voucherNo);
            String bookedAs = wrongSide.get(voucherNo);
            String reallyIs = "a receipt in";
            if (v.direction.equals("out")) {
                reallyIs = "a payment out";
            }
            String evidence = "";
            if (hasBankLink(v)) {
                evidence = " and the bank line";
            }
            addException("tally", voucherNo, "needs_review", "Booked as a " + bookedAs + " but the narration"
                    + evidence + " show " + reallyIs + "; correct the voucher type", v.date);
        }
    }

    /** The "we did not guess" cases, unless they got fully stapled later anyway. */
    private void addReviewProblems() {
        for (String voucherNo : reviewNotes.keySet()) {
            Voucher v = data.vouchers.get(voucherNo);
            if (hasSapLink(v) && hasBankLink(v)) {
                continue;
            }
            addException("tally", voucherNo, "needs_review", reviewNotes.get(voucherNo), v.date);
        }
    }

    private void addVouchersWithoutBankLine() {
        LocalDate lastBankDate = null;
        for (BankLine line : data.bank.values()) {
            if (lastBankDate == null || line.date.isAfter(lastBankDate)) {
                lastBankDate = line.date;
            }
        }

        for (Voucher v : activeVouchers()) {
            if (hasBankLink(v) || hasException(v)) {
                continue;
            }
            // Near the end of the statement? Its bank line may arrive later: "in transit", not a problem.
            if (lastBankDate != null && v.date.plusDays(BANK_DAYS_AFTER).isAfter(lastBankDate)) {
                result.inTransit.add(v.voucherNo);
                continue;
            }
            String what = "payment";
            if (v.direction.equals("in")) {
                what = "receipt";
            }
            String cheque = "";
            if (!v.chequeNo.isEmpty()) {
                cheque = " (cheque " + v.chequeNo + " not yet cleared?)";
            }
            addException("tally", v.voucherNo, "unmatched",
                    "No bank line found for this " + what + " of " + Parse.fmtRupees(v.amount) + cheque, v.date);
        }
    }

    private void addVouchersWithoutInvoice() {
        for (Voucher v : activeVouchers()) {
            if (isReceiptOrPayment(v) && v.partyId != null && !hasSapLink(v) && !hasException(v)) {
                String kind = "purchase invoice";
                if (v.direction.equals("in")) {
                    kind = "sales invoice";
                }
                String partyName = data.parties.get(v.partyId).name();
                addException("tally", v.voucherNo, "unmatched", "No open SAP " + kind + " of "
                        + partyName + " matches " + Parse.fmtRupees(v.amount), v.date);
            }
        }
    }

    private void addBankLinesWithoutVoucher() {
        for (BankLine line : data.bank.values()) {
            if (!isFree(line)) {
                continue;
            }
            String note;
            if (line.kind.equals("charge")) {
                note = "Bank charge not booked in Tally";
            } else if (line.kind.equals("interest")) {
                note = "Interest credit not booked in Tally";
            } else {
                String who = line.name;
                if (who.isEmpty()) {
                    who = line.description;
                }
                if (line.direction.equals("in")) {
                    note = "Money received (" + who + ") but no receipt voucher in Tally";
                } else {
                    note = "Money paid (" + who + ") but no payment voucher in Tally";
                }
            }
            addException("bank", line.txnId, "unmatched", note, line.date);
        }
    }
}
