package zenmis;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Writes matches.csv, exceptions.csv and mis_summary.json.
 *
 * Which month a row belongs to (same rules as the July answer key):
 *   SAP-Tally link   -> month of the Tally voucher
 *   Tally-Bank link  -> month of the voucher AND month of the bank line (can be in both)
 *   exception        -> month of the flagged record
 */
public final class Output {
    private Output() { }

    static final List<String> MATCH_COLUMNS = List.of("match_id", "left_source", "left_id", "right_source",
            "right_id", "match_type", "confidence", "reason");
    static final List<String> EXCEPTION_COLUMNS = List.of("source", "record_id", "exception_type", "note");

    /** The month(s) a link belongs to. */
    public static Set<String> linkMonths(Link link, Data data) {
        Set<String> months = new TreeSet<>();
        if (link.leftSource.equals("tally")) months.add(Parse.monthKey(data.vouchers.get(link.leftId).date));
        if (link.rightSource.equals("tally")) months.add(Parse.monthKey(data.vouchers.get(link.rightId).date));
        if (link.rightSource.equals("bank") && link.leftSource.equals("tally")) {
            months.add(Parse.monthKey(data.bank.get(link.rightId).date));
        }
        return months;
    }

    /**
     * One match_id per payment group (a voucher with its invoices and bank lines),
     * numbered M00001, M00002 ... in date order, so ids stay the same from run to run.
     */
    public static Map<String, String> assignMatchIds(Result res, Data data) {
        Set<String> groups = new HashSet<>();
        for (Link l : res.links) groups.add(l.group);
        List<String> sorted = new ArrayList<>(groups);
        sorted.sort(Comparator.comparing((String g) -> {
            Voucher v = data.vouchers.get(g);
            return v == null ? "9999" : v.date.toString();
        }).thenComparing(g -> g));
        Map<String, String> ids = new LinkedHashMap<>();
        for (int i = 0; i < sorted.size(); i++) {
            ids.put(sorted.get(i), String.format(java.util.Locale.ROOT, "M%05d", i + 1));
        }
        return ids;
    }

    /** Write matches.csv and exceptions.csv for one month into a folder. Returns [links, exceptions]. */
    public static int[] writeMonth(Path folder, String month, Result res, Data data, Map<String, String> matchIds)
            throws IOException {
        Files.createDirectories(folder);

        List<Link> links = new ArrayList<>();
        for (Link l : res.links) {
            if (linkMonths(l, data).contains(month)) links.add(l);
        }
        // by match id, SAP links before bank links, then by ids
        links.sort(Comparator.comparing((Link l) -> matchIds.get(l.group))
                .thenComparingInt(l -> l.leftSource.equals("sap") ? 0 : 1)
                .thenComparing(l -> l.leftId)
                .thenComparing(l -> l.rightId));
        List<List<String>> matchRows = new ArrayList<>();
        for (Link l : links) {
            matchRows.add(List.of(matchIds.get(l.group), l.leftSource, l.leftId, l.rightSource, l.rightId,
                    l.matchType, confidenceText(l.confidence), l.reason));
        }
        Csv.write(folder.resolve("matches.csv"), MATCH_COLUMNS, matchRows);

        List<ExceptionItem> exceptions = new ArrayList<>();
        for (ExceptionItem e : res.exceptions.values()) {
            if (Parse.monthKey(e.recordDate).equals(month)) exceptions.add(e);
        }
        exceptions.sort(Comparator.comparing((ExceptionItem e) -> e.source)
                .thenComparing(e -> e.recordDate)
                .thenComparing(e -> e.recordId));
        List<List<String>> exceptionRows = new ArrayList<>();
        for (ExceptionItem e : exceptions) {
            exceptionRows.add(List.of(e.source, e.recordId, e.type, e.note));
        }
        Csv.write(folder.resolve("exceptions.csv"), EXCEPTION_COLUMNS, exceptionRows);
        return new int[]{links.size(), exceptions.size()};
    }

    /** 1.0 -> "1.0", 0.85 -> "0.85", 0.8 -> "0.8" */
    static String confidenceText(double c) {
        if (c == 1.0) return "1.0";
        String s = java.math.BigDecimal.valueOf(c).stripTrailingZeros().toPlainString();
        return s;
    }

    /** mis_summary.json: {"2026-07": {...figures...}, "2026-08": {...}} */
    public static void writeMis(Path file, Map<String, Map<String, Object>> mis) throws IOException {
        Files.writeString(file, Json.writePretty(mis, 2), StandardCharsets.UTF_8);
    }
}
