package zenmis;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * START HERE.  The program is started with:
 *
 *     run --input <folder with the 3 CSV files> --output <folder for the results>
 *
 * This class is only the "manager". It calls the other classes in this order:
 *
 *   Step 1. Read the CSV files into the database      -> Database.ingest
 *   Step 2. Load the records back as Java objects     -> Database.load
 *   Step 3. Match the records (the main work)         -> Reconciler.reconcile
 *   Step 4. Give each matched group a number (M00001) -> Output.assignMatchIds
 *   Step 5. Work out the monthly MIS figures          -> Mis.compute
 *   Step 6. Write matches.csv / exceptions.csv        -> Output.writeMonth
 *   Step 7. Save the results in the database          -> Database.saveResults
 *   Step 8. Make the dashboard web page               -> Dashboard.build
 */
public final class Main {

    private static final String HELP_TEXT = """
            usage: run --input <folder> --output <folder> [--month YYYY-MM] [--db FILE] [--rules FILE] [--no-dashboard]

            Reconcile SAP, Tally and bank data and produce MIS figures.

              --input FOLDER   folder holding the SAP, Tally and bank CSVs
              --output FOLDER  folder to write matches.csv, exceptions.csv, mis_summary.json
              --month YYYY-MM  month for the top-level matches/exceptions files (default: latest month)
              --db FILE        SQLite database file (default: <output>/zenmis.db)
              --rules FILE     (bonus, not implemented) plain-English rules file; accepted and ignored
              --no-dashboard   skip writing dashboard.html
            """;

    /** Java starts the program here. */
    public static void main(String[] args) {
        int exitCode;
        try {
            exitCode = run(args);
        } catch (IllegalArgumentException e) {
            // A problem with the input we already explain in words (e.g. a CSV is missing)
            System.err.println("run: " + e.getMessage());
            exitCode = 1;
        } catch (Exception e) {
            // Anything unexpected: print the full error so it can be fixed
            System.err.println("run: failed: " + e);
            e.printStackTrace();
            exitCode = 1;
        }
        System.exit(exitCode);   // 0 = success, anything else = failure
    }

    /** Does all the work. Returns 0 if everything went well. */
    public static int run(String[] args) throws Exception {
        long startTime = System.currentTimeMillis();

        // ---- Read what the user typed --------------------------------------------
        // Example: --input data --output out   becomes   {input=data, output=out}
        Map<String, String> options = readOptions(args);
        if (options == null) {
            return 2;                       // wrong options (or --help): stop here
        }

        Path inputFolder = Path.of(options.get("input"));
        Path outputFolder = Path.of(options.get("output"));
        Files.createDirectories(outputFolder);          // make the folder if it is missing

        // The database file: use --db if given, otherwise <output>/zenmis.db
        Path databaseFile;
        if (options.containsKey("db")) {
            databaseFile = Path.of(options.get("db"));
        } else {
            databaseFile = outputFolder.resolve("zenmis.db");
        }

        // Open the database. "try (...)" closes it automatically at the end.
        try (Database db = Database.open(databaseFile)) {

            // ---- Step 1: read the 3 CSV files into the database ------------------
            Map<String, Integer> rowCounts = db.ingest(inputFolder);
            System.out.println("[ingest] sap=" + rowCounts.get("sap")
                    + " tally=" + rowCounts.get("tally")
                    + " bank=" + rowCounts.get("bank")
                    + " -> " + databaseFile);

            // ---- Step 2: load the records as Java objects -------------------------
            // data has 3 lists: invoices (SAP), vouchers (Tally), bankLines (bank)
            Data data = db.load();

            // ---- Step 3: match the records (the main work) ------------------------
            // result has 2 lists: links (the matches) and exceptions (the problems)
            Result result = Reconciler.reconcile(data);

            // ---- Step 4: number each group of matched records: M00001, M00002 ... --
            Map<String, String> matchIds = Output.assignMatchIds(result, data);

            // ---- Step 5: monthly MIS figures (revenue, expenses, balance ...) -----
            List<String> months = Mis.months(data);       // e.g. [2026-07, 2026-08, 2026-09]
            Map<String, Map<String, Object>> figuresByMonth = new LinkedHashMap<>();
            for (String month : months) {
                Map<String, Object> figures = Mis.compute(data, result, month);
                figuresByMonth.put(month, figures);
            }   
            Output.writeMis(outputFolder.resolve("mis_summary.json"), figuresByMonth);

            // ---- Step 6: write matches.csv and exceptions.csv ---------------------
            // (a) one folder per month: <output>/months/2026-07/ ...
            for (String month : months) {
                Path monthFolder = outputFolder.resolve("months").resolve(month);
                Output.writeMonth(monthFolder, month, result, data, matchIds);
            }

            // (b) one month directly in <output>/ : the --month given, or else the last month
            String lastMonth = months.get(months.size() - 1);
            String reportMonth = lastMonth;
            if (options.containsKey("month")) {
                reportMonth = options.get("month");
            }
            int[] counts = Output.writeMonth(outputFolder, reportMonth, result, data, matchIds);
            int linksWritten = counts[0];
            int exceptionsWritten = counts[1];

            // ---- Step 7: save the results in the database -------------------------
            db.saveResults(result, data, matchIds, figuresByMonth);

            System.out.println("[reconcile] " + result.links.size() + " links, "
                    + result.exceptions.size() + " exceptions over " + String.join(", ", months));
            System.out.println("[output] " + reportMonth + ": " + linksWritten + " links, "
                    + exceptionsWritten + " exceptions -> " + outputFolder);

            // The bonus (rule engine) was not built. We accept --rules so the
            // command still works, and simply say that it is ignored.
            if (options.containsKey("rules")) {
                System.out.println("[rules] --rules " + options.get("rules")
                        + " ignored: the bonus rule engine is not part of this build");
            }

            // ---- Step 8: make the dashboard web page ------------------------------
            if (!options.containsKey("no-dashboard")) {
                Path page = Dashboard.build(data, result, matchIds, figuresByMonth, months, outputFolder);
                System.out.println("[dashboard] " + page);
            }
        }   // <- the database is closed here automatically

        double seconds = (System.currentTimeMillis() - startTime) / 1000.0;
        System.out.printf(java.util.Locale.ROOT, "done in %.1fs%n", seconds);
        return 0;
    }

    /**
     * Turns the typed words into a map.
     *   --input data --output out   ->   {input=data, output=out}
     *   --no-dashboard              ->   {no-dashboard=yes}
     * Returns null (after printing the help text) if something is wrong.
     */
    static Map<String, String> readOptions(String[] args) {
        List<String> optionsWithValue = List.of("input", "output", "month", "db", "rules");
        Map<String, String> options = new HashMap<>();

        int i = 0;
        while (i < args.length) {
            String word = args[i];

            if (word.equals("-h") || word.equals("--help")) {
                System.out.print(HELP_TEXT);
                return null;
            }
            if (!word.startsWith("--")) {
                return showError("unexpected argument: " + word);
            }

            String name = word.substring(2);          // "--input" -> "input"
            String value = null;

            // Also allow the form --input=data
            int equalsSign = name.indexOf('=');
            if (equalsSign >= 0) {
                value = name.substring(equalsSign + 1);
                name = name.substring(0, equalsSign);
            }

            if (name.equals("no-dashboard")) {
                options.put(name, "yes");             // a switch: it has no value
            } else if (optionsWithValue.contains(name)) {
                if (value == null) {                  // the value is the next word
                    if (i + 1 >= args.length) {
                        return showError("--" + name + " needs a value");
                    }
                    i = i + 1;
                    value = args[i];
                }
                options.put(name, value);
            } else {
                return showError("unknown option: " + word);
            }
            i = i + 1;
        }

        if (!options.containsKey("input") || !options.containsKey("output")) {
            return showError("--input and --output are required");
        }
        return options;
    }

    private static Map<String, String> showError(String message) {
        System.err.print(HELP_TEXT);
        System.err.println("run: error: " + message);
        return null;
    }
}
