package zenmis;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Score an output folder against an answer key, the way the brief describes:
 *   links F1 x 40 + exceptions F1 x 20 + share of MIS figures within Rs 1 x 30 + 10 for running.
 *
 *   java -cp "build/test-classes;build/classes;lib/*" zenmis.Evaluate
 *        --output out/months/2026-07 --key <data>/answer_key_july --mis out/mis_summary.json [-v]
 */
public final class Evaluate {
    private Evaluate() { }

    public static void main(String[] args) throws Exception {
        Map<String, String> a = new LinkedHashMap<>();
        boolean verbose = false;
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("-v")) verbose = true;
            else a.put(args[i].replaceFirst("^--", ""), args[++i]);
        }
        if (!a.containsKey("output") || !a.containsKey("key")) {
            System.err.println("usage: Evaluate --output DIR --key DIR [--mis FILE] [--month YYYY-MM] [-v]");
            System.exit(2);
        }
        score(Path.of(a.get("output")), Path.of(a.get("key")), a.containsKey("mis") ? Path.of(a.get("mis")) : null,
                a.getOrDefault("month", "2026-07"), verbose);
    }

    /** A link as an unordered pair "sap:9000045131 <-> tally:RCT-0417" (sorted, so direction doesn't matter). */
    private static String pair(Map<String, String> r) {
        String x = r.get("left_source") + ":" + r.get("left_id");
        String y = r.get("right_source") + ":" + r.get("right_id");
        return x.compareTo(y) <= 0 ? x + " <-> " + y : y + " <-> " + x;
    }

    /** Links of a matches.csv, without the "review" ones (those neither earn nor lose points). */
    static Set<String> links(Path matchesCsv, Set<String> reviewOut) throws Exception {
        Set<String> out = new HashSet<>();
        for (Map<String, String> r : Csv.read(matchesCsv).rows()) {
            if (r.get("match_type").equals("review")) reviewOut.add(pair(r));
            else out.add(pair(r));
        }
        return out;
    }

    /** Exceptions of an exceptions.csv as "source|record_id|type". */
    static Set<String> exceptions(Path exceptionsCsv) throws Exception {
        Set<String> out = new HashSet<>();
        for (Map<String, String> r : Csv.read(exceptionsCsv).rows()) {
            out.add(r.get("source") + "|" + r.get("record_id") + "|" + r.get("exception_type"));
        }
        return out;
    }

    /** F1 score: 1.0 = perfect, rewards right answers and punishes wrong ones equally. */
    static double[] f1(int tp, int fp, int fn) {
        double p = tp + fp > 0 ? (double) tp / (tp + fp) : 1.0;
        double r = tp + fn > 0 ? (double) tp / (tp + fn) : 1.0;
        double f = p + r > 0 ? 2 * p * r / (p + r) : 0.0;
        return new double[]{f, p, r};
    }

    private static int countIn(Set<String> a, Set<String> b) {
        int n = 0;
        for (String x : a) if (b.contains(x)) n++;
        return n;
    }

    public static double score(Path outDir, Path keyDir, Path misFile, String month, boolean verbose)
            throws Exception {
        // ---- links
        Set<String> review = new HashSet<>();
        Set<String> mine = links(outDir.resolve("matches.csv"), review);
        Set<String> key = links(keyDir.resolve("matches.csv"), new HashSet<>());
        Set<String> keyScored = new HashSet<>(key);
        keyScored.removeAll(review);
        int tp = countIn(mine, keyScored);
        int fp = mine.size() - countIn(mine, key);
        int fn = keyScored.size() - tp;
        double[] lf = f1(tp, fp, fn);
        System.out.printf(java.util.Locale.ROOT, "links      F1=%.4f P=%.4f R=%.4f  tp=%d fp=%d fn=%d review=%d%n",
                lf[0], lf[1], lf[2], tp, fp, fn, review.size());
        if (verbose) {
            for (String x : new TreeSet<>(mine)) if (!key.contains(x)) System.out.println("   FP " + x);
            for (String x : new TreeSet<>(keyScored)) if (!mine.contains(x)) System.out.println("   FN " + x);
        }

        // ---- exceptions
        Set<String> exMine = exceptions(outDir.resolve("exceptions.csv"));
        Set<String> exKey = exceptions(keyDir.resolve("exceptions.csv"));
        int etp = countIn(exMine, exKey);
        double[] ef = f1(etp, exMine.size() - etp, exKey.size() - etp);
        System.out.printf(java.util.Locale.ROOT, "exceptions F1=%.4f P=%.4f R=%.4f  mine=%d key=%d%n",
                ef[0], ef[1], ef[2], exMine.size(), exKey.size());
        if (verbose) {
            for (String x : new TreeSet<>(exMine)) if (!exKey.contains(x)) System.out.println("   FP " + x);
            for (String x : new TreeSet<>(exKey)) if (!exMine.contains(x)) System.out.println("   FN " + x);
        }

        // ---- MIS figures
        double misScore = 0;
        if (misFile != null) {
            Map<?, ?> mineMis = (Map<?, ?>) ((Map<?, ?>) readJson(misFile)).get(month);
            Map<?, ?> keyMis = (Map<?, ?>) ((Map<?, ?>) readJson(keyDir.resolve("mis_summary.json"))).get(month);
            int ok = 0;
            for (Map.Entry<?, ?> e : keyMis.entrySet()) {
                Object mv = mineMis.get(e.getKey());
                boolean good = e.getKey().equals("top_5_vendors")
                        ? sameVendors((List<?>) mv, (List<?>) e.getValue())
                        : mv != null && Math.abs(num(mv) - num(e.getValue())) <= 1;
                if (good) ok++;
                if (verbose || !good) {
                    System.out.println("   " + (good ? "OK " : "BAD") + " " + e.getKey() + ": mine=" + mv
                            + " key=" + e.getValue());
                }
            }
            misScore = (double) ok / keyMis.size();
            System.out.println("mis        " + ok + "/" + keyMis.size());
        }
        double total = 40 * lf[0] + 20 * ef[0] + 30 * misScore + 10;
        System.out.printf(java.util.Locale.ROOT, "estimated core score: %.1f / 100%n", total);
        return total;
    }

    /** Same vendors in the same order, and each amount within Rs 1. */
    static boolean sameVendors(List<?> mine, List<?> key) {
        if (mine == null || mine.size() != key.size()) return false;
        for (int i = 0; i < key.size(); i++) {
            Map<?, ?> m = (Map<?, ?>) mine.get(i);
            Map<?, ?> k = (Map<?, ?>) key.get(i);
            if (!m.get("vendor").equals(k.get("vendor"))) return false;
            if (Math.abs(num(m.get("net_amount")) - num(k.get("net_amount"))) > 1) return false;
        }
        return true;
    }

    static double num(Object o) {
        return ((BigDecimal) o).doubleValue();
    }

    static Object readJson(Path file) throws Exception {
        return Json.read(Files.readString(file, StandardCharsets.UTF_8));
    }
}
