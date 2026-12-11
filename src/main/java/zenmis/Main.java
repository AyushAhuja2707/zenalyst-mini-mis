package zenmis;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The one command:  run --input <folder with the CSVs> --output <folder>
 *
 * What happens, in order:
 *   1. INGEST     CSV files -> SQLite database          (Database.ingest)
 *   2. LOAD       database  -> Java objects             (Database.load)
 *   3. RECONCILE  link invoices, vouchers, bank lines   (Reconciler.run)
 *   4. MATCH IDs  number the payment groups M00001...   (Output.assignMatchIds)
 *   5. MIS        monthly figures                       (Mis.compute)
 *   6. FILES      matches.csv, exceptions.csv, mis_summary.json  (Output)
 *   7. SAVE       results back into the database        (Database.saveResults)
 *   8. DASHBOARD  dashboard.html                        (Dashboard.build)
 */
public final class Main {
    private Main() { }

    private static final String USAGE = """
            usage: run --input <folder> --output <folder> [--month YYYY-MM] [--db FILE] [--rules FILE] [--no-dashboard]

            Reconcile SAP, Tally and bank data and produce MIS figures.

              --input FOLDER   folder holding the SAP, Tally and bank CSVs
              --output FOLDER  folder to write matches.csv, exceptions.csv, mis_summary.json
              --month YYYY-MM  month for the top-level matches/exceptions files (default: latest month)
              --db FILE        SQLite database file (default: <output>/zenmis.db)
              --rules FILE     (bonus, not implemented) plain-English rules file; accepted and ignored
              --no-dashboard   skip writing dashboard.html
            """;

    public static void main(String[] args) {
        int code;
        try {
            code = run(args);
        } catch (IllegalArgumentException e) {
            System.err.println("run: " + e.getMessage());
            code = 1;
        } catch (Exception e) {
            System.err.println("run: failed: " + e);
            e.printStackTrace();
            code = 1;
        }
        System.exit(code);
    }

    /** Runs the whole pipeline. Returns the exit code (0 = success). */
    public static int run(String[] args) throws Exception {
        Map<String, String> opts = parseArgs(args);
        if (opts == null) return 2;
        long start = System.currentTimeMillis();

        Path input = Path.of(opts.get("input"));
        Path out = Path.of(opts.get("output"));
        Files.createDirectories(out);
        Path dbFile = opts.containsKey("db") ? Path.of(opts.get("db")) : out.resolve("zenmis.db");

        try (Database db = Database.open(dbFile)) {
            // 1. ingest
            Map<String, Integer> counts = db.ingest(input);
            System.out.println("[ingest] sap=" + counts.get("sap") + " tally=" + counts.get("tally")
                    + " bank=" + counts.get("bank") + " -> " + dbFile);

            // 2-4. load, reconcile, number the groups
            Data data = db.load();
            Result res = Reconciler.reconcile(data);
            Map<String, String> matchIds = Output.assignMatchIds(res, data);

            // 5. MIS figures for every month
            List<String> months = Mis.months(data);
            Map<String, Map<String, Object>> figures = new LinkedHashMap<>();
            for (String m : months) figures.put(m, Mis.compute(data, res, m));
            Output.writeMis(out.resolve("mis_summary.json"), figures);

            // 6. files: one folder per month, plus the target month at the top level
            for (String m : months) Output.writeMonth(out.resolve("months").resolve(m), m, res, data, matchIds);
            String target = opts.getOrDefault("month", months.get(months.size() - 1));
            int[] written = Output.writeMonth(out, target, res, data, matchIds);

            // 7. save results in the database
            db.saveResults(res, data, matchIds, figures);
            System.out.println("[reconcile] " + res.links.size() + " links, " + res.exceptions.size()
                    + " exceptions over " + String.join(", ", months));
            System.out.println("[output] " + target + ": " + written[0] + " links, " + written[1]
                    + " exceptions -> " + out);

            if (opts.containsKey("rules")) {
                // The bonus rule engine is not implemented (its sample rules were not in the data
                // pack); accept the flag so the core outputs are still produced.
                System.out.println("[rules] --rules " + opts.get("rules")
                        + " ignored: the bonus rule engine is not part of this build");
            }

            // 8. dashboard
            if (!opts.containsKey("no-dashboard")) {
                Path page = Dashboard.build(data, res, matchIds, figures, months, out);
                System.out.println("[dashboard] " + page);
            }
        }
        System.out.printf(java.util.Locale.ROOT, "done in %.1fs%n", (System.currentTimeMillis() - start) / 1000.0);
        return 0;
    }

    /** Read "--name value" (or "--name=value") pairs. Returns null after printing help or an error. */
    static Map<String, String> parseArgs(String[] args) {
        List<String> withValue = List.of("input", "output", "month", "db", "rules");
        Map<String, String> opts = new LinkedHashMap<>();
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (a.equals("-h") || a.equals("--help")) {
                System.out.print(USAGE);
                return null;
            }
            if (!a.startsWith("--")) return usageError("unexpected argument: " + a);
            String name = a.substring(2);
            String value = null;
            int eq = name.indexOf('=');
            if (eq >= 0) {
                value = name.substring(eq + 1);
                name = name.substring(0, eq);
            }
            if (name.equals("no-dashboard")) {
                opts.put(name, "yes");
            } else if (withValue.contains(name)) {
                if (value == null) {
                    if (i + 1 >= args.length) return usageError("--" + name + " needs a value");
                    value = args[++i];
                }
                opts.put(name, value);
            } else {
                return usageError("unknown option: " + a);
            }
        }
        if (!opts.containsKey("input") || !opts.containsKey("output")) {
            return usageError("--input and --output are required");
        }
        return opts;
    }

    private static Map<String, String> usageError(String message) {
        System.err.print(USAGE);
        System.err.println("run: error: " + message);
        return null;
    }
}
