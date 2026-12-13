package zenmis;

import java.io.IOException;
import java.io.InputStream;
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

/**
 * Builds dashboard.html: ONE self-contained page (no internet, no server).
 *
 * The page template is src/main/resources/zenmis/dashboard.html (HTML + CSS + a
 * little JavaScript). We put the numbers into it as JSON. The numbers are the
 * SAME objects that were written to mis_summary.json / matches.csv /
 * exceptions.csv, so the page and the files always agree.
 */
public final class Dashboard {
    private Dashboard() { }

    public static Path build(Data data, Result res, Map<String, String> matchIds,
                             Map<String, Map<String, Object>> mis, List<String> months, Path outDir)
            throws IOException {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("months", months);
        payload.put("mis", mis);
        payload.put("exceptions", exceptionRows(data, res));
        addLinkStats(payload, data, res, matchIds, months);
        payload.put("cover", coverage(data, res, months));
        payload.put("transit", transitRows(data, res));

        String json = Json.write(payload).replace("</", "<\\/");    // keep "</script>" out of the page
        String html = template().replace("/*__DATA__*/null", json);
        Path file = outDir.resolve("dashboard.html");
        Files.writeString(file, html, StandardCharsets.UTF_8);
        return file;
    }

    private static String template() throws IOException {
        try (InputStream in = Dashboard.class.getResourceAsStream("/zenmis/dashboard.html")) {
            if (in == null) throw new IOException("dashboard.html template is missing from the build");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** Exceptions with the record's amount and party, oldest first. */
    private static List<Map<String, Object>> exceptionRows(Data data, Result res) {
        List<ExceptionItem> sorted = new ArrayList<>(res.exceptions.values());
        sorted.sort(Comparator.comparing((ExceptionItem e) -> e.recordDate.toString())
                .thenComparing(e -> e.source).thenComparing(e -> e.recordId));
        List<Map<String, Object>> rows = new ArrayList<>();
        for (ExceptionItem e : sorted) {
            Json.Money amount = null;
            String party = "";
            if (e.source.equals("tally") && data.vouchers.containsKey(e.recordId)) {
                Voucher v = data.vouchers.get(e.recordId);
                amount = new Json.Money(v.amount);
                party = v.ledger;
            } else if (e.source.equals("bank") && data.bank.containsKey(e.recordId)) {
                BankLine b = data.bank.get(e.recordId);
                amount = new Json.Money(b.amount);
                party = b.description;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("month", e.recordDate.toString().substring(0, 7));
            row.put("date", e.recordDate.toString());
            row.put("source", e.source);
            row.put("id", e.recordId);
            row.put("type", e.type);
            row.put("note", e.note);
            row.put("amount", amount);
            row.put("party", party);
            rows.add(row);
        }
        return rows;
    }

    /** Per month: links by match type, by direction, and by the rule that made them. */
    private static void addLinkStats(Map<String, Object> payload, Data data, Result res,
                                     Map<String, String> matchIds, List<String> months) {
        Map<String, Map<String, Integer>> stats = new LinkedHashMap<>();
        Map<String, Map<String, Integer>> rules = new LinkedHashMap<>();
        for (String m : months) {
            Map<String, Integer> s = new LinkedHashMap<>();
            for (String k : List.of("exact", "fuzzy", "review", "sap_tally", "tally_bank")) s.put(k, 0);
            stats.put(m, s);
            rules.put(m, new LinkedHashMap<>());
        }
        for (Link l : res.links) {
            for (String m : Output.linkMonths(l, data)) {
                if (!stats.containsKey(m)) continue;
                addOne(stats.get(m), l.matchType);              // exact / fuzzy / review
                if (l.leftSource.equals("sap")) {
                    addOne(stats.get(m), "sap_tally");
                } else {
                    addOne(stats.get(m), "tally_bank");
                }
                addOne(rules.get(m), l.rule);                   // which step made it
            }
        }
        payload.put("links", stats);
        payload.put("rules", rules);
    }

    /** counts[key] = counts[key] + 1 */
    private static void addOne(Map<String, Integer> counts, String key) {
        counts.put(key, counts.getOrDefault(key, 0) + 1);
    }

    /** Per month: how many vouchers and bank lines are linked. */
    private static Map<String, Object> coverage(Data data, Result res, List<String> months) {
        Set<String> linked = new HashSet<>();
        for (Link l : res.links) {
            if (l.leftSource.equals("tally")) linked.add(l.leftId);
            if (l.rightSource.equals("tally") || l.rightSource.equals("bank")) linked.add(l.rightId);
        }
        Map<String, Object> cover = new LinkedHashMap<>();
        for (String m : months) {
            int vouchers = 0, vouchersLinked = 0, bank = 0, bankLinked = 0;
            for (Voucher v : data.vouchers.values()) {
                if (!Parse.monthKey(v.date).equals(m)) continue;
                vouchers++;
                if (linked.contains(v.voucherNo)) vouchersLinked++;
            }
            for (BankLine b : data.bank.values()) {
                if (!Parse.monthKey(b.date).equals(m)) continue;
                bank++;
                if (linked.contains(b.txnId)) bankLinked++;
            }
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("vouchers", vouchers);
            c.put("vouchers_linked", vouchersLinked);
            c.put("bank", bank);
            c.put("bank_linked", bankLinked);
            cover.put(m, c);
        }
        return cover;
    }

    /** Vouchers at the end of the data still waiting for their bank line. */
    private static List<Map<String, Object>> transitRows(Data data, Result res) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (String no : res.inTransit) {
            Voucher v = data.vouchers.get(no);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("month", Parse.monthKey(v.date));
            row.put("date", v.date.toString());
            row.put("id", no);
            row.put("party", v.ledger);
            row.put("amount", new Json.Money(v.amount));
            if (v.direction.equals("in")) {
                row.put("dir", "receipt");
            } else {
                row.put("dir", "payment");
            }
            rows.add(row);
        }
        return rows;
    }
}
