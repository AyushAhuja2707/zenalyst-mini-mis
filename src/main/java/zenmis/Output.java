package zenmis;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Writes the answer files: matches.csv, exceptions.csv and mis_summary.json.
 *
 * Which month a row belongs to (the same rules as the July answer key):
 *   SAP-Tally link   -> the month of the Tally voucher
 *   Tally-Bank link  -> the month of the voucher AND the month of the bank line (can be in both)
 *   exception        -> the month of the record it is about
 */
public final class Output {
    private Output() { }

    static final List<String> MATCH_COLUMNS = List.of("match_id", "left_source", "left_id", "right_source",
            "right_id", "match_type", "confidence", "reason");
    static final List<String> EXCEPTION_COLUMNS = List.of("source", "record_id", "exception_type", "note");

    // =========================================================================
    // Match ids
    // =========================================================================

    /**
     * One match_id per payment group (a voucher with its invoices and bank lines),
     * numbered M00001, M00002 ... in date order, so the ids are the same on every run.
     */
    public static Map<String, String> assignMatchIds(Result result, Data data) {
        // The groups (each group is named after its voucher number)
        Set<String> groupSet = new HashSet<>();
        for (Link link : result.links) {
            groupSet.add(link.group);
        }
        List<String> groups = new ArrayList<>(groupSet);

        // Sort by the voucher's date, then by the voucher number
        groups.sort((a, b) -> {
            int byDate = groupDate(a, data).compareTo(groupDate(b, data));
            if (byDate != 0) {
                return byDate;
            }
            return a.compareTo(b);
        });

        Map<String, String> matchIds = new LinkedHashMap<>();
        for (int i = 0; i < groups.size(); i++) {
            String matchId = String.format(Locale.ROOT, "M%05d", i + 1);     // 1 -> M00001
            matchIds.put(groups.get(i), matchId);
        }
        return matchIds;
    }

    /** The date of a group's voucher, as text ("9999" if there is none, so it sorts last). */
    private static String groupDate(String group, Data data) {
        Voucher v = data.vouchers.get(group);
        if (v == null) {
            return "9999";
        }
        return v.date.toString();
    }

    // =========================================================================
    // matches.csv and exceptions.csv
    // =========================================================================

    /** Write matches.csv and exceptions.csv for one month. Returns {number of links, number of exceptions}. */
    public static int[] writeMonth(Path folder, String month, Result result, Data data, Map<String, String> matchIds)
            throws IOException {
        Files.createDirectories(folder);
        int linkCount = writeMatches(folder.resolve("matches.csv"), month, result, data, matchIds);
        int exceptionCount = writeExceptions(folder.resolve("exceptions.csv"), month, result);
        return new int[]{linkCount, exceptionCount};
    }

    private static int writeMatches(Path file, String month, Result result, Data data, Map<String, String> matchIds)
            throws IOException {
        // The links that belong to this month
        List<Link> links = new ArrayList<>();
        for (Link link : result.links) {
            if (linkMonths(link, data).contains(month)) {
                links.add(link);
            }
        }

        // Sort: by match id; in a group the SAP links come before the bank links; then by ids
        links.sort(Comparator.comparing((Link link) -> matchIds.get(link.group))
                .thenComparingInt(link -> sapFirst(link))
                .thenComparing(link -> link.leftId)
                .thenComparing(link -> link.rightId));

        List<List<String>> rows = new ArrayList<>();
        for (Link link : links) {
            rows.add(List.of(matchIds.get(link.group), link.leftSource, link.leftId, link.rightSource,
                    link.rightId, link.matchType, confidenceText(link.confidence), link.reason));
        }
        Csv.write(file, MATCH_COLUMNS, rows);
        return links.size();
    }

    private static int sapFirst(Link link) {
        if (link.leftSource.equals("sap")) {
            return 0;
        }
        return 1;
    }

    /** The month(s) a link belongs to. */
    public static Set<String> linkMonths(Link link, Data data) {
        Set<String> months = new TreeSet<>();
        if (link.leftSource.equals("tally")) {
            months.add(Parse.monthKey(data.vouchers.get(link.leftId).date));
        }
        if (link.rightSource.equals("tally")) {
            months.add(Parse.monthKey(data.vouchers.get(link.rightId).date));
        }
        if (link.leftSource.equals("tally") && link.rightSource.equals("bank")) {
            months.add(Parse.monthKey(data.bank.get(link.rightId).date));
        }
        return months;
    }

    private static int writeExceptions(Path file, String month, Result result) throws IOException {
        // The exceptions of this month
        List<ExceptionItem> problems = new ArrayList<>();
        for (ExceptionItem problem : result.exceptions.values()) {
            if (Parse.monthKey(problem.recordDate).equals(month)) {
                problems.add(problem);
            }
        }

        // Sort: by source (bank, sap, tally), then date, then record id
        problems.sort(Comparator.comparing((ExceptionItem p) -> p.source)
                .thenComparing(p -> p.recordDate)
                .thenComparing(p -> p.recordId));

        List<List<String>> rows = new ArrayList<>();
        for (ExceptionItem problem : problems) {
            rows.add(List.of(problem.source, problem.recordId, problem.type, problem.note));
        }
        Csv.write(file, EXCEPTION_COLUMNS, rows);
        return problems.size();
    }

    /** 1.0 -> "1.0", 0.85 -> "0.85", 0.8 -> "0.8" */
    static String confidenceText(double confidence) {
        if (confidence == 1.0) {
            return "1.0";
        }
        return BigDecimal.valueOf(confidence).stripTrailingZeros().toPlainString();
    }

    // =========================================================================
    // mis_summary.json
    // =========================================================================

    /** mis_summary.json: {"2026-07": {...figures...}, "2026-08": {...}} */
    public static void writeMis(Path file, Map<String, Map<String, Object>> figuresByMonth) throws IOException {
        Files.writeString(file, Json.writePretty(figuresByMonth, 2), StandardCharsets.UTF_8);
    }
}
