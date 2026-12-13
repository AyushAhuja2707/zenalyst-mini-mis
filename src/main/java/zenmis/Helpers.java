package zenmis;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Small tools used by the Reconciler. None of them know about matching;
 * each one answers one simple question about a piece of text or a number.
 */
public final class Helpers {
    private Helpers() { }

    // =========================================================================
    // Invoice references
    // =========================================================================

    /** "SBC/897/26-27" -> "SBC8972627": only letters and digits, upper case, so spellings compare equal. */
    static String refKey(String reference) {
        return reference.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "");
    }

    // A vendor bill number like "SBC/897/26-27"
    private static final Pattern BILL_NUMBER = Pattern.compile(
            "\\b([A-Z]{1,6})\\s*[/-]\\s*(\\d{1,6})\\s*[/-]\\s*(\\d{2}\\s*-\\s*\\d{2})", Pattern.CASE_INSENSITIVE);
    // An invoice number like "Inv 2113", "INV-2103 & 2140", "invoice no. 2231"
    private static final Pattern INVOICE_NUMBER = Pattern.compile(
            "\\bINV(?:OICE)?\\.?\\s*(?:NO\\.?)?\\s*[-:#/]?\\s*"
                    + "(\\d{2,7}(?:\\s*(?:,|&|AND|/)\\s*(?:INV[-\\s]*)?\\d{2,7})*)", Pattern.CASE_INSENSITIVE);
    private static final Pattern DIGITS = Pattern.compile("\\d{2,7}");

    /**
     * The invoice references written in a narration, in order, as ref keys.
     *   "Being payment against bill no SBC/897/26-27"   -> [SBC8972627]
     *   "Recd from X against Inv 2103 & 2140"            -> [INV2103, INV2140]
     */
    static List<String> narrationRefs(String narration) {
        Set<String> refs = new LinkedHashSet<>();          // keeps the order, drops repeats

        Matcher bill = BILL_NUMBER.matcher(narration);
        while (bill.find()) {
            refs.add(refKey(bill.group(1) + bill.group(2) + bill.group(3)));
        }

        Matcher invoice = INVOICE_NUMBER.matcher(narration);
        while (invoice.find()) {
            // "2103 & 2140" -> 2103, 2140
            Matcher number = DIGITS.matcher(invoice.group(1));
            while (number.find()) {
                refs.add("INV" + number.group());
            }
        }
        return new ArrayList<>(refs);
    }

    // =========================================================================
    // Other things a narration can tell us
    // =========================================================================

    private static final Pattern PART = Pattern.compile("\\bpart\\b|\\bpartial\\b", Pattern.CASE_INSENSITIVE);

    /** Does the narration say this is a part payment? ("part payment", "partial") */
    static boolean saysPartPayment(String narration) {
        return PART.matcher(narration).find();
    }

    private static final Pattern SAYS_OUT = Pattern.compile("\\b(being )?payment to\\b|\\bpaid to\\b");
    private static final Pattern SAYS_IN = Pattern.compile("\\b(recd|received|rcvd)\\b.*\\bfrom\\b|\\breceipt from\\b");

    /** Which way does the narration say the money went? "Being payment to X" -> "out", "Recd from X" -> "in", else null. */
    static String narrationDirection(String narration) {
        String text = narration.toLowerCase(Locale.ROOT);
        if (SAYS_OUT.matcher(text).find()) {
            return "out";
        }
        if (SAYS_IN.matcher(text).find()) {
            return "in";
        }
        return null;
    }

    private static final Pattern CHEQUE_NO = Pattern.compile("chq\\.?\\s*(?:no\\.?)?\\s*(\\d{4,8})",
            Pattern.CASE_INSENSITIVE);

    /** "paid by chq no 004512" -> "004512", or "" if there is no cheque number. */
    static String chequeNumber(String narration) {
        Matcher m = CHEQUE_NO.matcher(narration);
        if (m.find()) {
            return m.group(1);
        }
        return "";
    }

    /** "004512" -> "4512", so cheque numbers compare equal with or without leading zeros. */
    static String stripLeadingZeros(String text) {
        int i = 0;
        while (i < text.length() && text.charAt(i) == '0') {
            i++;
        }
        return text.substring(i);
    }

    // =========================================================================
    // Numbers and dates
    // =========================================================================

    /**
     * Do two amounts differ by a typing slip?
     *   one digit wrong:            10568666 vs 10568966  -> true
     *   two neighbours swapped:     10568666 vs 10586666  -> true
     */
    static boolean digitSlip(long a, long b) {
        String textA = Long.toString(a);
        String textB = Long.toString(b);
        if (textA.length() != textB.length() || textA.equals(textB)) {
            return false;
        }
        // positions where the digits differ
        List<Integer> differences = new ArrayList<>();
        for (int i = 0; i < textA.length(); i++) {
            if (textA.charAt(i) != textB.charAt(i)) {
                differences.add(i);
            }
        }
        if (differences.size() == 1) {
            return true;                                // one digit wrong
        }
        if (differences.size() == 2) {
            int i = differences.get(0);
            int j = differences.get(1);
            boolean neighbours = (j == i + 1);
            boolean swapped = textA.charAt(i) == textB.charAt(j) && textA.charAt(j) == textB.charAt(i);
            return neighbours && swapped;               // two digits swapped
        }
        return false;
    }

    /** Days from one date to another (negative if "to" is earlier). */
    static long daysBetween(LocalDate from, LocalDate to) {
        return ChronoUnit.DAYS.between(from, to);
    }

    // =========================================================================
    // Collections
    // =========================================================================

    /** Add a value to the list stored under a key, creating the list the first time. */
    static <K, V> void addToList(Map<K, List<V>> map, K key, V value) {
        List<V> list = map.get(key);
        if (list == null) {
            list = new ArrayList<>();
            map.put(key, list);
        }
        list.add(value);
    }

    /**
     * Every group of k items, in order.
     *   combinations([A, B, C], 2) = [A, B], [A, C], [B, C]
     * Used to try "which 2, 3 or 4 invoices add up to this payment?".
     */
    static <T> List<List<T>> combinations(List<T> items, int k) {
        List<List<T>> result = new ArrayList<>();
        int n = items.size();
        if (k > n || k <= 0) {
            return result;
        }
        // positions[] holds the positions of the chosen items, e.g. [0, 1] = A and B
        int[] positions = new int[k];
        for (int i = 0; i < k; i++) {
            positions[i] = i;
        }
        while (true) {
            List<T> group = new ArrayList<>(k);
            for (int p : positions) {
                group.add(items.get(p));
            }
            result.add(group);

            // Move to the next group, like a counter: find the last position that can still move right
            int i = k - 1;
            while (i >= 0 && positions[i] == n - k + i) {
                i--;
            }
            if (i < 0) {
                return result;                          // all groups done
            }
            positions[i]++;
            for (int j = i + 1; j < k; j++) {
                positions[j] = positions[j - 1] + 1;
            }
        }
    }
}
