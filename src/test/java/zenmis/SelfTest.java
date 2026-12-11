package zenmis;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Tests, in plain Java (no test library needed). Run with:  ./test   (or test.cmd on Windows)
 *
 * The data pack is not in git (it is confidential). Set ZENMIS_DATA to the folder with
 * the CSVs and answer_key_july/ if it is not at the default place; without it, only the
 * parser tests run.
 */
public final class SelfTest {
    private SelfTest() { }

    private static int passed = 0;
    private static final List<String> failures = new ArrayList<>();

    /** A test is a named block that may throw. */
    interface Check {
        void run() throws Exception;
    }

    private static void test(String name, Check check) {
        try {
            check.run();
            passed++;
            System.out.println("PASS  " + name);
        } catch (Throwable e) {
            failures.add(name);
            System.out.println("FAIL  " + name + "\n      " + e.getMessage());
        }
    }

    private static void assertEquals(Object expected, Object actual, String what) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(what + ": expected <" + expected + "> but got <" + actual + ">");
        }
    }

    private static void assertTrue(boolean condition, String what) {
        if (!condition) throw new AssertionError(what);
    }

    public static void main(String[] args) throws Exception {
        // ---------------------------------------------------------------- parsers
        test("dates in every format", () -> {
            for (String text : List.of("4-Jul-26", "04-Jul-2026", "2026-07-04", "04/07/2026", "04.07.2026", "4 Jul 2026")) {
                assertEquals(LocalDate.of(2026, 7, 4), Parse.date(text), text);
            }
            assertEquals(null, Parse.date(""), "blank date");
        });
        test("amounts are exact paise", () -> {
            assertEquals(161194426L, Parse.amount("16,11,944.26"), "Indian grouping");
            assertEquals(161194426L, Parse.amount("1611944.26"), "plain");
            assertEquals(24405136L, Parse.amount("Rs 2,44,051.36"), "with Rs");
            assertEquals(-59000L, Parse.amount("(590.00)"), "negative in brackets");
            assertEquals(null, Parse.amount(""), "blank amount");
        });
        test("TDS example from the brief (2% of 13,89,607 = 27,792)", () -> {
            Invoice inv = new Invoice("9000045131", LocalDate.of(2026, 5, 21), "Sales", "C10061", "Kanchi",
                    "INV-2113", 138960700L, 25012926L, 163973626L, null);
            assertEquals(161194426L, Reconciler.expectedCash(inv, new java.math.BigDecimal("0.02")), "cash after TDS");
        });
        test("party names across systems", () -> {
            assertTrue(Names.similarity("Balaji Cements (Sri)", "Sri Balaji Cements Pvt Ltd") >= 0.9, "Balaji");
            assertTrue(Names.similarity("Kaveri RMC Pvt Ltd", "Kaveri Ready Mix Concrete Pvt Ltd") >= 0.9, "RMC");
            assertTrue(Names.similarity("SRI LAKSHMI SAND AND A", "Sri Lakshmi Sand & Aggregates") >= 0.9, "cut short");
            assertTrue(Names.similarity("Saikrupa Earth Works", "Sai Krupa Earthworks") >= 0.9, "joined words");
            assertTrue(Names.similarity("LAKSHMI PROPERTIES RENT JUL", "Sri Lakshmi Sand & Aggregates") < 0.6,
                    "different party");
        });
        test("references in narrations", () -> {
            assertEquals(List.of("INV2113"), Reconciler.narrationRefs("against Inv 2113, TDS deducted"), "invoice");
            assertEquals(List.of("SBC8972627"), Reconciler.narrationRefs("against bill no SBC/897/26-27"), "bill");
            assertEquals(List.of("INV2103", "INV2140"), Reconciler.narrationRefs("INV 2103 & 2140"), "two invoices");
        });

        // ---------------------------------------------------------------- full pipeline
        Path data = Path.of(System.getenv().getOrDefault("ZENMIS_DATA",
                "Zenalyst_MIS_Assignment_Data/Zenalyst_MIS_Assignment_Data"));
        Path key = data.resolve("answer_key_july");
        if (!Files.exists(key.resolve("matches.csv"))) {
            System.out.println("SKIP  pipeline tests: data pack not found at " + data + " (set ZENMIS_DATA)");
        } else {
            Path tmp = Files.createTempDirectory("zenmis_test_");
            Path out = tmp.resolve("out");
            PrintStream console = System.out;
            System.setOut(new PrintStream(new ByteArrayOutputStream()));      // keep the run quiet
            try {
                Main.run(new String[]{"--input", data.toString(), "--output", out.toString()});
            } finally {
                System.setOut(console);
            }

            test("output files exist", () -> {
                for (String f : List.of("matches.csv", "exceptions.csv", "mis_summary.json", "dashboard.html")) {
                    assertTrue(Files.exists(out.resolve(f)), f + " missing");
                }
            });
            test("ingest twice creates no duplicates", () -> {
                try (Database db = Database.open(tmp.resolve("twice.db"))) {
                    Map<String, Integer> first = db.ingest(data);
                    db.ingest(data);
                    assertEquals(first.get("sap"), db.count("invoices"), "invoices");
                    assertEquals(first.get("tally"), db.count("vouchers"), "vouchers");
                    assertEquals(first.get("bank"), db.count("bank_lines"), "bank_lines");
                }
            });
            test("July MIS matches the answer key (within Rs 1)", () -> {
                Map<?, ?> mine = (Map<?, ?>) ((Map<?, ?>) Evaluate.readJson(out.resolve("mis_summary.json"))).get("2026-07");
                Map<?, ?> expected = (Map<?, ?>) ((Map<?, ?>) Evaluate.readJson(key.resolve("mis_summary.json"))).get("2026-07");
                for (Map.Entry<?, ?> e : expected.entrySet()) {
                    Object m = mine.get(e.getKey());
                    if (e.getKey().equals("top_5_vendors")) {
                        assertTrue(Evaluate.sameVendors((List<?>) m, (List<?>) e.getValue()), "top_5_vendors");
                    } else {
                        assertTrue(Math.abs(Evaluate.num(m) - Evaluate.num(e.getValue())) <= 1,
                                e.getKey() + ": mine=" + m + " key=" + e.getValue());
                    }
                }
            });
            test("July links match the answer key", () -> {
                Set<String> mine = Evaluate.links(out.resolve("months/2026-07/matches.csv"), new HashSet<>());
                Set<String> expected = Evaluate.links(key.resolve("matches.csv"), new HashSet<>());
                Set<String> extra = new HashSet<>(mine);
                extra.removeAll(expected);
                Set<String> missed = new HashSet<>(expected);
                missed.removeAll(mine);
                assertTrue(extra.isEmpty(), "links not in the key: " + extra);
                assertTrue(missed.isEmpty(), "key links missed: " + missed);
            });
            test("July exceptions match the answer key", () -> {
                assertEquals(Evaluate.exceptions(key.resolve("exceptions.csv")),
                        Evaluate.exceptions(out.resolve("months/2026-07/exceptions.csv")), "exceptions");
            });
            test("every bank line has a link or an exception", () -> {
                try (Database db = Database.open(out.resolve("zenmis.db"));
                     Statement st = db.connection().createStatement();
                     ResultSet r = st.executeQuery("SELECT txn_id FROM bank_lines WHERE txn_id NOT IN "
                             + "(SELECT right_id FROM links) AND txn_id NOT IN (SELECT record_id FROM exceptions)")) {
                    List<String> loose = new ArrayList<>();
                    while (r.next()) loose.add(r.getString(1));
                    assertTrue(loose.isEmpty(), "bank lines with neither: " + loose);
                }
            });
            deleteFolder(tmp);
        }

        System.out.println();
        System.out.println(passed + " passed, " + failures.size() + " failed");
        System.exit(failures.isEmpty() ? 0 : 1);
    }

    private static void deleteFolder(Path folder) {
        try (Stream<Path> walk = Files.walk(folder)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (Exception ignored) {
            // temp folder; not important
        }
    }
}
