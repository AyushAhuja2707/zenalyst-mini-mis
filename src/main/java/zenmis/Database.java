package zenmis;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * The SQLite database: tables, loading the CSV files, and saving results.
 *
 * Two layers of tables:
 *   raw_*   every source row exactly as it was in the file (as JSON text),
 *           keyed by the source's own ID column.
 *   clean   parties, invoices, vouchers, bank_lines with proper types
 *           (ISO dates, whole paise, direction in/out).
 * Every insert is an UPSERT on the record's ID ("insert, or update if the ID
 * already exists"), so importing the same files twice never creates duplicates.
 * Results (links, exceptions, mis_monthly) are rebuilt on every run.
 */
public final class Database implements AutoCloseable {

    private static final String SCHEMA = """
            CREATE TABLE IF NOT EXISTS import_batch (
                batch_id     INTEGER PRIMARY KEY AUTOINCREMENT,
                source       TEXT NOT NULL CHECK (source IN ('sap','tally','bank','opening')),
                file_name    TEXT NOT NULL,
                file_sha256  TEXT NOT NULL,
                row_count    INTEGER NOT NULL,
                imported_at  TEXT NOT NULL
            );

            -- raw layer: text exactly as received
            CREATE TABLE IF NOT EXISTS raw_sap (
                document_no TEXT PRIMARY KEY, row_json TEXT NOT NULL, batch_id INTEGER REFERENCES import_batch);
            CREATE TABLE IF NOT EXISTS raw_tally (
                voucher_no  TEXT PRIMARY KEY, row_json TEXT NOT NULL, batch_id INTEGER REFERENCES import_batch);
            CREATE TABLE IF NOT EXISTS raw_bank (
                txn_id      TEXT PRIMARY KEY, row_json TEXT NOT NULL, batch_id INTEGER REFERENCES import_batch);

            -- clean layer
            CREATE TABLE IF NOT EXISTS parties (
                party_id   TEXT PRIMARY KEY,                 -- SAP Customer/Vendor ID
                name       TEXT NOT NULL,                    -- SAP name (the official one)
                kind       TEXT NOT NULL CHECK (kind IN ('customer','vendor'))
            );

            CREATE TABLE IF NOT EXISTS party_alias (            -- other spellings seen in Tally
                source     TEXT NOT NULL CHECK (source IN ('tally','bank')),
                alias      TEXT NOT NULL,
                party_id   TEXT NOT NULL REFERENCES parties(party_id),
                rule       TEXT NOT NULL,
                PRIMARY KEY (source, alias)
            );

            CREATE TABLE IF NOT EXISTS invoices (
                document_no  TEXT PRIMARY KEY,
                posting_date TEXT NOT NULL,                  -- ISO yyyy-mm-dd
                doc_type     TEXT NOT NULL CHECK (doc_type IN ('Sales','Purchase')),
                party_id     TEXT NOT NULL REFERENCES parties(party_id),
                reference    TEXT,
                net_paise    INTEGER NOT NULL,
                gst_paise    INTEGER NOT NULL,
                gross_paise  INTEGER NOT NULL,
                due_date     TEXT
            );
            CREATE INDEX IF NOT EXISTS ix_invoices_party_date ON invoices(party_id, posting_date);
            CREATE INDEX IF NOT EXISTS ix_invoices_reference  ON invoices(reference);
            CREATE INDEX IF NOT EXISTS ix_invoices_type_date  ON invoices(doc_type, posting_date);

            CREATE TABLE IF NOT EXISTS vouchers (
                voucher_no   TEXT PRIMARY KEY,
                voucher_date TEXT NOT NULL,
                voucher_type TEXT NOT NULL,                  -- Receipt / Payment / Journal
                party_ledger TEXT NOT NULL,
                narration    TEXT,
                direction    TEXT NOT NULL CHECK (direction IN ('in','out')),  -- Debit = in, Credit = out
                amount_paise INTEGER NOT NULL CHECK (amount_paise >= 0)
            );
            CREATE INDEX IF NOT EXISTS ix_vouchers_date   ON vouchers(voucher_date);
            CREATE INDEX IF NOT EXISTS ix_vouchers_amount ON vouchers(direction, amount_paise);
            CREATE INDEX IF NOT EXISTS ix_vouchers_ledger ON vouchers(party_ledger);

            CREATE TABLE IF NOT EXISTS bank_lines (
                txn_id       TEXT PRIMARY KEY,
                txn_date     TEXT NOT NULL,
                value_date   TEXT,
                description  TEXT,
                ref_no       TEXT,
                direction    TEXT NOT NULL CHECK (direction IN ('in','out')),
                amount_paise INTEGER NOT NULL CHECK (amount_paise >= 0),
                balance_paise INTEGER,
                line_no      INTEGER NOT NULL                -- position in the statement
            );
            CREATE INDEX IF NOT EXISTS ix_bank_date   ON bank_lines(txn_date);
            CREATE INDEX IF NOT EXISTS ix_bank_amount ON bank_lines(direction, amount_paise);

            CREATE TABLE IF NOT EXISTS opening_balance (
                as_of        TEXT PRIMARY KEY,
                book_paise   INTEGER,
                bank_paise   INTEGER
            );

            -- results (rebuilt on every run)
            CREATE TABLE IF NOT EXISTS links (
                match_id     TEXT NOT NULL,
                left_source  TEXT NOT NULL,
                left_id      TEXT NOT NULL,
                right_source TEXT NOT NULL,
                right_id     TEXT NOT NULL,
                match_type   TEXT NOT NULL CHECK (match_type IN ('exact','fuzzy','review')),
                confidence   REAL NOT NULL CHECK (confidence BETWEEN 0 AND 1),
                reason       TEXT NOT NULL,
                rule         TEXT NOT NULL,                  -- name of the step that made it
                PRIMARY KEY (left_source, left_id, right_source, right_id)
            );
            CREATE INDEX IF NOT EXISTS ix_links_right ON links(right_source, right_id);

            CREATE TABLE IF NOT EXISTS exceptions (
                source         TEXT NOT NULL,
                record_id      TEXT NOT NULL,
                exception_type TEXT NOT NULL CHECK (exception_type IN
                               ('unmatched','duplicate','amount_mismatch','needs_review')),
                note           TEXT NOT NULL,
                record_date    TEXT,
                PRIMARY KEY (source, record_id)               -- at most one exception per record
            );

            CREATE TABLE IF NOT EXISTS mis_monthly (
                month        TEXT PRIMARY KEY,
                figures_json TEXT NOT NULL
            );
            """;

    // Which CSV columns we need, by (lower-case) header name -> our short name.
    private static final Map<String, String> SAP_COLUMNS = Map.of(
            "posting date", "posting_date", "document no", "document_no", "document type", "doc_type",
            "customer/vendor id", "party_id", "customer/vendor name", "party_name", "reference", "reference",
            "net amount", "net", "gst amount", "gst", "gross amount", "gross", "due date", "due_date");
    private static final Map<String, String> TALLY_COLUMNS = Map.of(
            "date", "date", "voucher type", "vtype", "voucher no", "voucher_no", "party ledger", "ledger",
            "narration", "narration", "debit", "debit", "credit", "credit");
    private static final Map<String, String> BANK_COLUMNS = Map.of(
            "txn date", "txn_date", "value date", "value_date", "description", "description",
            "ref / cheque no", "ref_no", "debit", "debit", "credit", "credit", "balance", "balance",
            "txn id", "txn_id");

    private final Connection conn;

    private Database(Connection conn) {
        this.conn = conn;
    }

    /** Open (or create) the database file and make sure all tables exist. */
    public static Database open(Path file) throws SQLException {
        Connection conn = DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath());
        try (Statement st = conn.createStatement()) {
            st.execute("PRAGMA foreign_keys = ON");
            for (String sql : SCHEMA.split(";")) {
                if (!sql.isBlank()) st.execute(sql);
            }
        }
        conn.setAutoCommit(false);          // we commit ourselves: much faster
        return new Database(conn);
    }

    @Override
    public void close() throws SQLException {
        conn.close();
    }

    public Connection connection() {
        return conn;
    }

    // ------------------------------------------------------------------ finding the files

    /** "Customer/Vendor ID" -> "customer/vendor id" */
    private static String normHeader(String h) {
        return String.join(" ", h.replace("﻿", "").strip().toLowerCase(Locale.ROOT)
                .replace("_", " ").split("\\s+"));
    }

    /** Find the SAP, Tally and bank CSVs in a folder by their COLUMN HEADERS, not their file names. */
    public static Map<String, Path> detectSources(Path folder) throws IOException {
        List<Path> csvFiles;
        try (Stream<Path> files = Files.list(folder)) {
            csvFiles = files.filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".csv"))
                    .sorted().toList();
        }
        Map<String, Path> found = new LinkedHashMap<>();
        for (Path p : csvFiles) {
            List<List<String>> rows = Csv.readRows(p);
            Set<String> header = new HashSet<>();
            if (!rows.isEmpty()) {
                for (String h : rows.get(0)) header.add(normHeader(h));
            }
            if (header.contains("document no") && header.contains("gross amount")) {
                found.putIfAbsent("sap", p);
            } else if (header.contains("voucher no") && header.contains("party ledger")) {
                found.putIfAbsent("tally", p);
            } else if (header.contains("txn id") && header.contains("balance")) {
                found.putIfAbsent("bank", p);
            }
        }
        List<String> missing = new ArrayList<>();
        for (String s : List.of("bank", "sap", "tally")) {
            if (!found.containsKey(s)) missing.add(s);
        }
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException("Input folder " + folder + " is missing CSV(s) for: "
                    + String.join(", ", missing));
        }
        return found;
    }

    /** Keep only the columns we know, under our short names, with spaces trimmed. */
    private static Map<String, String> remap(Map<String, String> row, Map<String, String> columns) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : row.entrySet()) {
            String key = columns.get(normHeader(e.getKey()));
            if (key != null) out.put(key, e.getValue() == null ? "" : e.getValue().strip());
        }
        return out;
    }

    // ------------------------------------------------------------------ ingest

    /** Load the three CSVs (and opening balances if present). Safe to run again and again. */
    public Map<String, Integer> ingest(Path folder) throws IOException, SQLException {
        Map<String, Path> files = detectSources(folder);
        Map<String, Integer> counts = new LinkedHashMap<>();
        counts.put("sap", ingestSap(files.get("sap")));
        counts.put("tally", ingestTally(files.get("tally")));
        counts.put("bank", ingestBank(files.get("bank")));
        ingestOpeningBalance(folder.resolve("opening_balances.json"));
        conn.commit();
        return counts;
    }

    private int ingestSap(Path file) throws IOException, SQLException {
        List<Map<String, String>> rows = Csv.read(file).rows();
        long batch = newBatch("sap", file, rows.size());
        try (PreparedStatement raw = conn.prepareStatement(
                "INSERT INTO raw_sap VALUES (?,?,?) ON CONFLICT(document_no) DO UPDATE SET "
                        + "row_json=excluded.row_json, batch_id=excluded.batch_id");
             PreparedStatement party = conn.prepareStatement(
                     "INSERT INTO parties VALUES (?,?,?) ON CONFLICT(party_id) DO UPDATE SET name=excluded.name");
             PreparedStatement invoice = conn.prepareStatement(
                     "INSERT INTO invoices VALUES (?,?,?,?,?,?,?,?,?) ON CONFLICT(document_no) DO UPDATE SET "
                             + "posting_date=excluded.posting_date, doc_type=excluded.doc_type, "
                             + "party_id=excluded.party_id, reference=excluded.reference, "
                             + "net_paise=excluded.net_paise, gst_paise=excluded.gst_paise, "
                             + "gross_paise=excluded.gross_paise, due_date=excluded.due_date")) {
            for (Map<String, String> rawRow : rows) {
                Map<String, String> r = remap(rawRow, SAP_COLUMNS);
                String docNo = r.get("document_no");
                execute(raw, docNo, Json.write(rawRow), batch);

                String docType = r.get("doc_type").toLowerCase(Locale.ROOT).startsWith("s") ? "Sales" : "Purchase";
                String kind = docType.equals("Sales") ? "customer" : "vendor";
                execute(party, r.get("party_id"), r.get("party_name"), kind);

                Long net = Parse.amount(r.get("net"));
                Long gst = Parse.amount(r.get("gst"));
                Long gross = Parse.amount(r.get("gross"));
                if (gst == null) gst = gross - net;
                LocalDate due = Parse.date(r.get("due_date"));
                execute(invoice, docNo, Parse.date(r.get("posting_date")).toString(), docType, r.get("party_id"),
                        r.get("reference"), net, gst, gross, due == null ? null : due.toString());
            }
        }
        return rows.size();
    }

    private int ingestTally(Path file) throws IOException, SQLException {
        List<Map<String, String>> rows = Csv.read(file).rows();
        long batch = newBatch("tally", file, rows.size());
        try (PreparedStatement raw = conn.prepareStatement(
                "INSERT INTO raw_tally VALUES (?,?,?) ON CONFLICT(voucher_no) DO UPDATE SET "
                        + "row_json=excluded.row_json, batch_id=excluded.batch_id");
             PreparedStatement voucher = conn.prepareStatement(
                     "INSERT INTO vouchers VALUES (?,?,?,?,?,?,?) ON CONFLICT(voucher_no) DO UPDATE SET "
                             + "voucher_date=excluded.voucher_date, voucher_type=excluded.voucher_type, "
                             + "party_ledger=excluded.party_ledger, narration=excluded.narration, "
                             + "direction=excluded.direction, amount_paise=excluded.amount_paise")) {
            for (Map<String, String> rawRow : rows) {
                Map<String, String> r = remap(rawRow, TALLY_COLUMNS);
                String voucherNo = r.get("voucher_no");
                execute(raw, voucherNo, Json.write(rawRow), batch);

                // Tally: Debit = money IN, Credit = money OUT
                long debit = orZero(Parse.amount(r.get("debit")));
                long credit = orZero(Parse.amount(r.get("credit")));
                String direction = debit >= credit ? "in" : "out";
                long amount = debit >= credit ? debit - credit : credit - debit;
                execute(voucher, voucherNo, Parse.date(r.get("date")).toString(), orEmpty(r.get("vtype")),
                        orEmpty(r.get("ledger")), orEmpty(r.get("narration")), direction, amount);
            }
        }
        return rows.size();
    }

    private int ingestBank(Path file) throws IOException, SQLException {
        List<Map<String, String>> rows = Csv.read(file).rows();
        long batch = newBatch("bank", file, rows.size());
        try (PreparedStatement raw = conn.prepareStatement(
                "INSERT INTO raw_bank VALUES (?,?,?) ON CONFLICT(txn_id) DO UPDATE SET "
                        + "row_json=excluded.row_json, batch_id=excluded.batch_id");
             PreparedStatement line = conn.prepareStatement(
                     "INSERT INTO bank_lines VALUES (?,?,?,?,?,?,?,?,?) ON CONFLICT(txn_id) DO UPDATE SET "
                             + "txn_date=excluded.txn_date, value_date=excluded.value_date, "
                             + "description=excluded.description, ref_no=excluded.ref_no, "
                             + "direction=excluded.direction, amount_paise=excluded.amount_paise, "
                             + "balance_paise=excluded.balance_paise, line_no=excluded.line_no")) {
            int lineNo = 0;
            for (Map<String, String> rawRow : rows) {
                lineNo++;
                Map<String, String> r = remap(rawRow, BANK_COLUMNS);
                String txnId = r.get("txn_id");
                execute(raw, txnId, Json.write(rawRow), batch);

                // Bank: Credit = money IN, Debit = money OUT
                long debit = orZero(Parse.amount(r.get("debit")));
                long credit = orZero(Parse.amount(r.get("credit")));
                String direction = credit >= debit ? "in" : "out";
                long amount = credit >= debit ? credit - debit : debit - credit;
                LocalDate valueDate = Parse.date(r.get("value_date"));
                execute(line, txnId, Parse.date(r.get("txn_date")).toString(),
                        valueDate == null ? null : valueDate.toString(), orEmpty(r.get("description")),
                        orEmpty(r.get("ref_no")), direction, amount, Parse.amount(r.get("balance")), lineNo);
            }
        }
        return rows.size();
    }

    /** opening_balances.json is optional: {"as_of": ..., "bank_statement_opening_balance": ...} */
    @SuppressWarnings("unchecked")
    private void ingestOpeningBalance(Path file) throws IOException, SQLException {
        if (!Files.exists(file)) return;
        Map<String, Object> json = (Map<String, Object>) Json.read(Files.readString(file, StandardCharsets.UTF_8));
        Object book = json.get("tally_bank_ledger_opening_balance");
        Object bank = json.get("bank_statement_opening_balance");
        Object asOf = json.getOrDefault("as_of", "");
        try (PreparedStatement st = conn.prepareStatement(
                "INSERT INTO opening_balance VALUES (?,?,?) ON CONFLICT(as_of) DO UPDATE SET "
                        + "book_paise=excluded.book_paise, bank_paise=excluded.bank_paise")) {
            execute(st, String.valueOf(asOf), amountOf(book), amountOf(bank));
        }
    }

    private static Long amountOf(Object jsonNumber) {
        if (jsonNumber == null) return null;
        String text = jsonNumber instanceof BigDecimal bd ? bd.toPlainString() : jsonNumber.toString();
        return Parse.amount(text);
    }

    private long newBatch(String source, Path file, int rowCount) throws IOException, SQLException {
        try (PreparedStatement st = conn.prepareStatement(
                "INSERT INTO import_batch(source, file_name, file_sha256, row_count, imported_at) VALUES (?,?,?,?,?)")) {
            execute(st, source, file.getFileName().toString(), sha256(file), rowCount,
                    LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS).toString());
        }
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT last_insert_rowid()")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static String sha256(Path file) throws IOException {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Fill the ? placeholders in order and run the statement. */
    private static void execute(PreparedStatement st, Object... values) throws SQLException {
        for (int i = 0; i < values.length; i++) st.setObject(i + 1, values[i]);
        st.executeUpdate();
    }

    private static long orZero(Long v) {
        return v == null ? 0 : v;
    }

    private static String orEmpty(String s) {
        return s == null ? "" : s;
    }

    // ------------------------------------------------------------------ loading for matching

    /** Read the clean tables into Java objects. */
    public Data load() throws SQLException {
        Data data = new Data();
        try (Statement st = conn.createStatement()) {
            try (ResultSet r = st.executeQuery("SELECT party_id, name, kind FROM parties ORDER BY rowid")) {
                while (r.next()) {
                    data.parties.put(r.getString("party_id"), new Data.Party(r.getString("name"), r.getString("kind")));
                }
            }
            try (ResultSet r = st.executeQuery("SELECT * FROM invoices ORDER BY posting_date, document_no")) {
                while (r.next()) {
                    String partyId = r.getString("party_id");
                    data.invoices.put(r.getString("document_no"), new Invoice(
                            r.getString("document_no"), date(r.getString("posting_date")), r.getString("doc_type"),
                            partyId, data.parties.get(partyId).name(), orEmpty(r.getString("reference")),
                            r.getLong("net_paise"), r.getLong("gst_paise"), r.getLong("gross_paise"),
                            date(r.getString("due_date"))));
                }
            }
            try (ResultSet r = st.executeQuery("SELECT * FROM vouchers ORDER BY voucher_date, voucher_no")) {
                while (r.next()) {
                    data.vouchers.put(r.getString("voucher_no"), new Voucher(
                            r.getString("voucher_no"), date(r.getString("voucher_date")), r.getString("voucher_type"),
                            r.getString("party_ledger"), orEmpty(r.getString("narration")),
                            r.getString("direction"), r.getLong("amount_paise")));
                }
            }
            try (ResultSet r = st.executeQuery("SELECT * FROM bank_lines ORDER BY line_no")) {
                while (r.next()) {
                    long balance = r.getLong("balance_paise");
                    Long balanceOrNull = r.wasNull() ? null : balance;
                    data.bank.put(r.getString("txn_id"), new BankLine(
                            r.getString("txn_id"), date(r.getString("txn_date")), date(r.getString("value_date")),
                            orEmpty(r.getString("description")), orEmpty(r.getString("ref_no")),
                            r.getString("direction"), r.getLong("amount_paise"), balanceOrNull, r.getInt("line_no")));
                }
            }
            try (ResultSet r = st.executeQuery("SELECT * FROM opening_balance ORDER BY as_of LIMIT 1")) {
                if (r.next()) {
                    long bank = r.getLong("bank_paise");
                    data.openingBank = r.wasNull() ? null : bank;
                    long book = r.getLong("book_paise");
                    data.openingBook = r.wasNull() ? null : book;
                }
            }
        }
        return data;
    }

    private static LocalDate date(String iso) {
        return iso == null || iso.isEmpty() ? null : LocalDate.parse(iso);
    }

    // ------------------------------------------------------------------ saving results

    /** Store this run's results (links, exceptions, MIS); they are rebuilt from scratch every run. */
    public void saveResults(Result res, Data data, Map<String, String> matchIds,
                            Map<String, Map<String, Object>> mis) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("DELETE FROM links");
            st.executeUpdate("DELETE FROM exceptions");
            st.executeUpdate("DELETE FROM mis_monthly");
            st.executeUpdate("DELETE FROM party_alias");
        }
        try (PreparedStatement st = conn.prepareStatement("INSERT OR REPLACE INTO links VALUES (?,?,?,?,?,?,?,?,?)")) {
            for (Link l : res.links) {
                execute(st, matchIds.get(l.group), l.leftSource, l.leftId, l.rightSource, l.rightId, l.matchType,
                        l.confidence, l.reason, l.rule);
            }
        }
        try (PreparedStatement st = conn.prepareStatement("INSERT OR REPLACE INTO exceptions VALUES (?,?,?,?,?)")) {
            for (ExceptionItem e : res.exceptions.values()) {
                execute(st, e.source, e.recordId, e.type, e.note, e.recordDate.toString());
            }
        }
        try (PreparedStatement st = conn.prepareStatement("INSERT OR REPLACE INTO mis_monthly VALUES (?,?)")) {
            for (Map.Entry<String, Map<String, Object>> e : mis.entrySet()) {
                execute(st, e.getKey(), Json.write(e.getValue()));
            }
        }
        // remember which Tally spelling belongs to which SAP party
        Map<String, String[]> aliases = new LinkedHashMap<>();
        for (Voucher v : data.vouchers.values()) {
            if (v.partyId != null) {
                aliases.put(v.ledger, new String[]{v.partyId, v.partyRule.isEmpty() ? "name" : v.partyRule});
            }
        }
        try (PreparedStatement st = conn.prepareStatement("INSERT OR REPLACE INTO party_alias VALUES (?,?,?,?)")) {
            for (Map.Entry<String, String[]> e : aliases.entrySet()) {
                execute(st, "tally", e.getKey(), e.getValue()[0], e.getValue()[1]);
            }
        }
        conn.commit();
    }

    /** Count rows in a table (used by the self-test). */
    public int count(String table) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet r = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
            r.next();
            return r.getInt(1);
        }
    }
}
