package zenmis;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Party names and bank descriptions.
 *
 * The same party is written differently in each system:
 *   SAP   "Sri Balaji Cements Pvt Ltd"
 *   Tally "Balaji Cements (Sri)"
 *   Bank  "BALAJI CEMENTS"   (often cut short)
 * So we compare the important WORDS of two names, allowing:
 *   - cut-short words ("EDU" for "EDUCATIONAL"),
 *   - initials ("RMC" for "Ready Mix Concrete"),
 *   - joined words ("Saikrupa" vs "Sai Krupa").
 */
public final class Names {
    private Names() { }

    /** Words that say nothing about WHO the party is. */
    private static final Set<String> STOP_WORDS = Set.of(
            "PVT", "PRIVATE", "LTD", "LIMITED", "LLP", "P", "CO", "COMPANY", "THE", "M", "S", "MS",
            "AND", "OF", "SRI", "SHRI", "SMT", "INC", "CORP", "CORPORATION");

    private static final Map<String, List<String>> TOKEN_CACHE = new HashMap<>();
    private static final Map<String, Double> SIMILARITY_CACHE = new HashMap<>();

    /** "Sri Balaji Cements Pvt Ltd" -> [BALAJI, CEMENTS] */
    public static List<String> tokens(String name) {
        List<String> cached = TOKEN_CACHE.get(name);
        if (cached != null) return cached;
        String s = name.toUpperCase(Locale.ROOT).replace("&", " AND ");
        s = s.replaceAll("[^A-Z0-9 ]", " ");
        List<String> out = new ArrayList<>();
        for (String t : s.strip().split("\\s+")) {
            if (!t.isEmpty() && !STOP_WORDS.contains(t) && !onlyDigits(t)) {
                out.add(t);
            }
        }
        TOKEN_CACHE.put(name, out);
        return out;
    }

    /** Same word, or one is the start of the other (at least 3 letters): EDU ~ EDUCATIONAL. */
    private static boolean wordsMatch(String a, String b) {
        if (a.equals(b)) {
            return true;
        }
        String shorter = a;
        String longer = b;
        if (a.length() > b.length()) {
            shorter = b;
            longer = a;
        }
        return shorter.length() >= 3 && longer.startsWith(shorter);
    }

    private static boolean onlyDigits(String word) {
        for (char c : word.toCharArray()) {
            if (!Character.isDigit(c)) {
                return false;
            }
        }
        return true;
    }

    private static boolean onlyLetters(String word) {
        for (char c : word.toCharArray()) {
            if (!Character.isLetter(c)) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasDigit(String word) {
        for (char c : word.toCharArray()) {
            if (Character.isDigit(c)) {
                return true;
            }
        }
        return false;
    }

    /** If "RMC" is the initials of words in the other name, how many words it covers (else 0). */
    private static int acronymHits(String acronym, List<String> words) {
        if (acronym.length() < 2 || acronym.length() > 5) return 0;
        if (!onlyLetters(acronym)) return 0;
        StringBuilder initials = new StringBuilder();
        for (String w : words) initials.append(w.charAt(0));
        if (initials.indexOf(acronym) >= 0) return acronym.length();
        // the bank cut the name short ("READY MI"): accept the start of the acronym at the end
        for (int k = acronym.length() - 1; k > 1; k--) {
            if (initials.toString().endsWith(acronym.substring(0, k))) return k;
        }
        return 0;
    }

    /**
     * How alike two party names are, from 0 (different) to 1 (same).
     * Score = share of the shorter name's words found in the other name.
     */
    public static double similarity(String a, String b) {
        String key = a + "\u0001" + b;
        Double cached = SIMILARITY_CACHE.get(key);
        if (cached != null) return cached;
        double result = computeSimilarity(a, b);
        SIMILARITY_CACHE.put(key, result);
        return result;
    }

    private static double computeSimilarity(String a, String b) {
        List<String> ta = tokens(a);
        List<String> tb = tokens(b);
        if (ta.isEmpty() || tb.isEmpty()) return 0.0;
        if (ta.size() > tb.size()) {            // ta = the shorter name
            List<String> tmp = ta;
            ta = tb;
            tb = tmp;
        }

        // 1) word by word
        double hits = 0;
        Set<Integer> used = new HashSet<>();
        for (String t : ta) {
            boolean found = false;
            for (int j = 0; j < tb.size(); j++) {
                if (!used.contains(j) && wordsMatch(t, tb.get(j))) {
                    used.add(j);
                    hits += 1;
                    found = true;
                    break;
                }
            }
            if (!found) {
                List<String> unused = new ArrayList<>();
                for (int j = 0; j < tb.size(); j++) {
                    if (!used.contains(j)) unused.add(tb.get(j));
                }
                if (acronymHits(t, unused) > 0) hits += 1;
            }
        }
        double wordScore = hits / ta.size();

        // 2) joined words: compare the names with the spaces removed
        String ca = String.join("", ta);
        String cb = String.join("", tb);
        int common = 0;
        while (common < ca.length() && common < cb.length() && ca.charAt(common) == cb.charAt(common)) {
            common++;
        }
        double joinedScore = 0.0;
        if (common >= 6) {                      // at least 6 letters the same from the start
            joinedScore = (double) common / Math.min(ca.length(), cb.length());
        }

        // 3) the first word carries most of the identity: penalise a mismatch there
        boolean firstOk = wordsMatch(ta.get(0), tb.get(0))
                || ca.startsWith(cb.substring(0, Math.min(6, cb.length())))
                || cb.startsWith(ca.substring(0, Math.min(6, ca.length())));
        double score = Math.max(wordScore, joinedScore);
        if (!firstOk) score *= 0.6;
        return Parse.round(Math.min(score, 1.0), 4);
    }

    // ------------------------------------------------------------------
    // Bank descriptions
    // ------------------------------------------------------------------

    /** What we read out of a bank description. */
    public record BankDescription(String kind, String name, String chequeNo, String refs) { }

    // "RTGS CR-KARB0626117-KANCHI EDUCATIONAL SOC INV-2113"
    private static final Pattern TRANSFER = Pattern.compile(
            "^(RTGS|NEFT|IMPS|UPI)\\s*(CR|DR)[-/ ]+[A-Z]{4}0[A-Z0-9]{6}[-/ ]+(.*)$", Pattern.CASE_INSENSITIVE);
    // "CHQ PAID-123456-SOME VENDOR"
    private static final Pattern CHEQUE = Pattern.compile(
            "^(CHQ PAID|CHQ DEP|CLG CR|CLG DR|CHQ)[-/ ]+(\\d{4,8})[-/ ]+(.*)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern INTEREST = Pattern.compile("\\bINT(EREST)?\\b.*\\bCR\\b|\\bINT CR\\b|INTEREST");

    /**
     * Read a bank description.
     * kind = rtgs / neft / imps / upi / chq / clg / charge / interest / other.
     */
    public static BankDescription parseBankDescription(String description) {
        String d = String.join(" ", description.strip().split("\\s+"));
        Matcher m = TRANSFER.matcher(d);
        if (m.find()) {
            String[] nameAndRefs = splitNameAndRefs(m.group(3));
            return new BankDescription(m.group(1).toLowerCase(Locale.ROOT), nameAndRefs[0], "", nameAndRefs[1]);
        }
        m = CHEQUE.matcher(d);
        if (m.find()) {
            String[] nameAndRefs = splitNameAndRefs(m.group(3));
            String type = m.group(1).toUpperCase(Locale.ROOT);
            String kind = "clg";                // clearing
            if (type.contains("PAID") || type.equals("CHQ")) {
                kind = "chq";                   // cheque
            }
            return new BankDescription(kind, nameAndRefs[0], m.group(2), nameAndRefs[1]);
        }
        String u = d.toUpperCase(Locale.ROOT);
        if (u.contains("CHGS") || u.contains("CHARGES") || u.contains("CHRG")) {
            return new BankDescription("charge", "", "", "");
        }
        if (INTEREST.matcher(u).find()) {
            return new BankDescription("interest", "", "", "");
        }
        return new BankDescription("other", "", "", "");
    }

    /** "TUNGABHADRA BUILDERS L INV 2103 INV 2140" -> ["TUNGABHADRA BUILDERS L", "INV 2103 INV 2140"] */
    private static String[] splitNameAndRefs(String rest) {
        String[] words = new String[0];
        if (!rest.strip().isEmpty()) {
            words = rest.strip().split("\\s+");
        }
        int cut = words.length;
        for (int i = 0; i < words.length; i++) {
            String w = words[i];
            String upper = w.toUpperCase(Locale.ROOT);
            if (hasDigit(w) || upper.equals("INV") || upper.equals("INV-") || upper.equals("BILL") || upper.equals("REF")) {
                cut = i;
                break;
            }
        }
        String name = String.join(" ", java.util.Arrays.copyOfRange(words, 0, cut));
        String refs = String.join(" ", java.util.Arrays.copyOfRange(words, cut, words.length));
        return new String[]{name, refs};
    }
}
