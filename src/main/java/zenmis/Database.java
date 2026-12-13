package zenmis;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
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
import java.util.Collections;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Everything to do with the SQLite database.
 *
 *   open()         open the file and create the tables (if they are not there yet)
 *   ingest()       read the 3 CSV files and save them        (Step 1 in Main)
 *   load()         read the saved records back as objects    (Step 2 in Main)
 *   saveResults()  save the matches, problems and figures    (Step 7 in Main)
 *
 * The tables are in 3 layers ("shelves"):
 *   RAW      raw_sap, raw_tally, raw_bank: each CSV row exactly as received
 *   CLEAN    parties, invoices, vouchers, bank_lines: tidy dates, amounts in paise, in/out
 *   RESULTS  links, exceptions, mis_monthly: the answers, rebuilt on every run
 *
 * Running twice never creates duplicates: every row is saved with
 * "INSERT ... ON CONFLICT DO UPDATE", which means "add it, or if that ID is
 * already there, update it".
 */
public final class Database implements AutoCloseable {

    // =========================================================================
    // The tables
    // =========================================================================
    private static final String CREATE_TABLES = """
            CREATE TABLE IF NOT EXISTS import_batch (
                batch_id     INTEGER PRIMARY KEY AUTOINCREMENT,
                source       TEXT NOT NULL CHECK (source IN ('sap','tally','bank','opening')),
                file_name    TEXT NOT NULL,
                file_sha256  TEXT NOT NULL,
                row_count    INTEGER NOT NULL,
                imported_at  TEXT NOT NULL
            );

            -- RAW layer: text exactly as received
            CREATE TABLE IF NOT EXISTS raw_sap (
                document_no TEXT PRIMARY KEY, row_json TEXT NOT NULL, batch_id INTEGER REFERENCES import_batch);
            CREATE TABLE IF NOT EXISTS raw_tally (
                voucher_no  TEXT PRIMARY KEY, row_json TEXT NOT NULL, batch_id INTEGER REFERENCES import_batch);
            CREATE TABLE IF NOT EXISTS raw_bank (
                txn_id      TEXT PRIMARY KEY, row_json TEXT NOT NULL, batch_id INTEGER REFERENCES import_batch);

            -- CLEAN layer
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

            -- RESULTS layer (rebuilt on every run)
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

    // "Add the row, or update it if the ID is already there" for each table.
    private static final String SAVE_RAW_SAP =
            "INSERT INTO raw_sap VALUES (?,?,?) ON CONFLICT(document_no) DO UPDATE SET "
            + "row_json=excluded.row_json, batch_id=excluded.batch_id";
    private static final String SAVE_RAW_TALLY =
            "INSERT INTO raw_tally VALUES (?,?,?) ON CONFLICT(voucher_no) DO UPDATE SET "
            + "row_json=excluded.row_json, batch_id=excluded.batch_id";
    private static final String SAVE_RAW_BANK =
            "INSERT INTO raw_bank VALUES (?,?,?) ON CONFLICT(txn_id) DO UPDATE SET "
            + "row_json=excluded.row_json, batch_id=excluded.batch_id";
    private static final String SAVE_PARTY =
            "INSERT INTO parties VALUES (?,?,?) ON CONFLICT(party_id) DO UPDATE SET name=excluded.name";
    private static final String SAVE_INVOICE =
            "INSERT INTO invoices VALUES (?,?,?,?,?,?,?,?,?) ON CONFLICT(document_no) DO UPDATE SET "
            + "posting_date=excluded.posting_date, doc_type=excluded.doc_type, "
            + "party_id=excluded.party_id, reference=excluded.reference, "
            + "net_paise=excluded.net_paise, gst_paise=excluded.gst_paise, "
            + "gross_paise=excluded.gross_paise, due_date=excluded.due_date";
    private static final String SAVE_VOUCHER =
            "INSERT INTO vouchers VALUES (?,?,?,?,?,?,?) ON CONFLICT(voucher_no) DO UPDATE SET "
            + "voucher_date=excluded.voucher_date, voucher_type=excluded.voucher_type, "
            + "party_ledger=excluded.party_ledger, narration=excluded.narration, "
            + "direction=excluded.direction, amount_paise=excluded.amount_paise";
    private static final String SAVE_BANK_LINE =
            "INSERT INTO bank_lines VALUES (?,?,?,?,?,?,?,?,?) ON CONFLICT(txn_id) DO UPDATE SET "
            + "txn_date=excluded.txn_date, value_date=excluded.value_date, "
            + "description=excluded.description, ref_no=excluded.ref_no, "
            + "direction=excluded.direction, amount_paise=excluded.amount_paise, "
            + "balance_paise=excluded.balance_paise, line_no=excluded.line_no";
    private static final String SAVE_OPENING_BALANCE =
            "INSERT INTO opening_balance VALUES (?,?,?) ON CONFLICT(as_of) DO UPDATE SET "
            + "book_paise=excluded.book_paise, bank_paise=excluded.bank_paise";

    // CSV header (in lower case) -> the short name we use in the code.
    // Columns not listed here are ignored.
    private static final Map<String, String> SAP_COLUMNS = Map.of(
            "posting date", "posting_date",
            "document no", "document_no",
            "document type", "doc_type",
            "customer/vendor id", "party_id",
            "customer/vendor name", "party_name",
            "reference", "reference",
            "net amount", "net",
            "gst amount", "gst",
            "gross amount", "gross",
            "due date", "due_date");
    private static final Map<String, String> TALLY_COLUMNS = Map.of(
            "date", "date",
            "voucher type", "vtype",
            "voucher no", "voucher_no",
            "party ledger", "ledger",
            "narration", "narration",
            "debit", "debit",
            "credit", "credit");
    private static final Map<String, String> BANK_COLUMNS = Map.of(
            "txn date", "txn_date",
            "value date", "value_date",
            "description", "description",
            "ref / cheque no", "ref_no",
            "debit", "debit",
            "credit", "credit",
            "balance", "balance",
            "txn id", "txn_id");

    private final Connection conn;      // the open connection to the SQLite file

    private Database(Connection conn) {
        this.conn = conn;
    }

    // =========================================================================
    // Open and close
    // =========================================================================

    /** Open the database file (SQLite creates it if it does not exist) and create the tables. */
    public static Database open(Path file) throws SQLException {
        Connection conn = DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath());
        try (Statement st = conn.createStatement()) {
            st.execute("PRAGMA foreign_keys = ON");
            // CREATE_TABLES holds many SQL commands separated by ";". Run them one by one.
            for (String sql : CREATE_TABLES.split(";")) {
                if (!sql.isBlank()) {
                    st.execute(sql);
                }
            }
        }
        // We call commit() ourselves after a whole file. Much faster than saving row by row.
        conn.setAutoCommit(false);
        return new Database(conn);
    }

    @Override
    public void close() throws SQLException {
        conn.close();
    }

    public Connection connection() {
        return conn;
    }

    // =========================================================================
    // INGEST: CSV files -> RAW tables + CLEAN tables
    // =========================================================================

    /** Read the 3 CSV files (and opening_balances.json if it is there). Safe to run again and again. */
    public Map<String, Integer> ingest(Path folder) throws IOException, SQLException {
        Map<String, Path> files = findCsvFiles(folder);

        Map<String, Integer> rowCounts = new LinkedHashMap<>();
        rowCounts.put("sap", ingestSap(files.get("sap")));
        rowCounts.put("tally", ingestTally(files.get("tally")));
        rowCounts.put("bank", ingestBank(files.get("bank")));
        ingestOpeningBalance(folder.resolve("opening_balances.json"));

        conn.commit();      // save everything to the file
        return rowCounts;
    }

    /**
     * Which CSV is which? We look at the COLUMN NAMES, not the file name, so
     * a renamed file still works:
     *   has "Document No" and "Gross Amount"  -> SAP
     *   has "Voucher No" and "Party Ledger"   -> Tally
     *   has "Txn ID" and "Balance"            -> bank
     */
    public static Map<String, Path> findCsvFiles(Path folder) throws IOException {
        // 1. List the .csv files in the folder (sorted, so the result is always the same)
        List<Path> csvFiles = new ArrayList<>();
        try (DirectoryStream<Path> folderContents = Files.newDirectoryStream(folder)) {
            for (Path file : folderContents) {
                String fileName = file.getFileName().toString().toLowerCase(Locale.ROOT);
                if (fileName.endsWith(".csv")) {
                    csvFiles.add(file);
                }
            }
        }
        Collections.sort(csvFiles);

        // 2. Look at the header row of each file
        Map<String, Path> found = new LinkedHashMap<>();
        for (Path file : csvFiles) {
            Set<String> header = new HashSet<>();
            List<List<String>> rows = Csv.readRows(file);
            if (!rows.isEmpty()) {
                for (String columnName : rows.get(0)) {
                    header.add(tidyHeader(columnName));
                }
            }

            String source = null;
            if (header.contains("document no") && header.contains("gross amount")) {
                source = "sap";
            } else if (header.contains("voucher no") && header.contains("party ledger")) {
                source = "tally";
            } else if (header.contains("txn id") && header.contains("balance")) {
                source = "bank";
            }
            if (source != null && !found.containsKey(source)) {
                found.put(source, file);       // keep the first file found for each source
            }
        }

        // 3. All three must be there
        List<String> missing = new ArrayList<>();
        for (String source : List.of("bank", "sap", "tally")) {
            if (!found.containsKey(source)) {
                missing.add(source);
            }
        }
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException("Input folder " + folder + " is missing CSV(s) for: "
                    + String.join(", ", missing));
        }
        return found;
    }

    // ---- SAP invoices --------------------------------------------------------

    private int ingestSap(Path file) throws IOException, SQLException {
        List<Map<String, String>> rows = Csv.read(file).rows();
        long batchId = logImport("sap", file, rows.size());

        try (PreparedStatement saveRaw = conn.prepareStatement(SAVE_RAW_SAP);
             PreparedStatement saveParty = conn.prepareStatement(SAVE_PARTY);
             PreparedStatement saveInvoice = conn.prepareStatement(SAVE_INVOICE)) {

            for (Map<String, String> originalRow : rows) {
                Map<String, String> row = keepKnownColumns(originalRow, SAP_COLUMNS);
                String docNo = row.get("document_no");

                // RAW: the row exactly as it was in the file
                runSql(saveRaw, docNo, Json.write(originalRow), batchId);

                // CLEAN: the customer or vendor
                String docType;
                String partyKind;
                if (row.get("doc_type").toLowerCase(Locale.ROOT).startsWith("s")) {
                    docType = "Sales";          // we billed a customer
                    partyKind = "customer";
                } else {
                    docType = "Purchase";       // a vendor billed us
                    partyKind = "vendor";
                }
                runSql(saveParty, row.get("party_id"), row.get("party_name"), partyKind);

                // CLEAN: the invoice, with amounts in paise and dates as yyyy-mm-dd
                Long net = Parse.amount(row.get("net"));
                Long gst = Parse.amount(row.get("gst"));
                Long gross = Parse.amount(row.get("gross"));
                if (gst == null) {
                    gst = gross - net;          // GST column empty: work it out
                }
                String postingDate = Parse.date(row.get("posting_date")).toString();
                String dueDate = dateText(Parse.date(row.get("due_date")));

                runSql(saveInvoice, docNo, postingDate, docType, row.get("party_id"),
                        row.get("reference"), net, gst, gross, dueDate);
            }
        }
        return rows.size();
    }

    // ---- Tally vouchers ------------------------------------------------------

    private int ingestTally(Path file) throws IOException, SQLException {
        List<Map<String, String>> rows = Csv.read(file).rows();
        long batchId = logImport("tally", file, rows.size());

        try (PreparedStatement saveRaw = conn.prepareStatement(SAVE_RAW_TALLY);
             PreparedStatement saveVoucher = conn.prepareStatement(SAVE_VOUCHER)) {

            for (Map<String, String> originalRow : rows) {
                Map<String, String> row = keepKnownColumns(originalRow, TALLY_COLUMNS);
                String voucherNo = row.get("voucher_no");

                // RAW
                runSql(saveRaw, voucherNo, Json.write(originalRow), batchId);

                // CLEAN. In Tally: Debit = money IN, Credit = money OUT
                long debit = zeroIfMissing(Parse.amount(row.get("debit")));
                long credit = zeroIfMissing(Parse.amount(row.get("credit")));
                String direction;
                long amount;
                if (debit >= credit) {
                    direction = "in";
                    amount = debit - credit;
                } else {
                    direction = "out";
                    amount = credit - debit;
                }
                String date = Parse.date(row.get("date")).toString();

                runSql(saveVoucher, voucherNo, date, emptyIfMissing(row.get("vtype")),
                        emptyIfMissing(row.get("ledger")), emptyIfMissing(row.get("narration")),
                        direction, amount);
            }
        }
        return rows.size();
    }

    // ---- Bank statement ------------------------------------------------------

    private int ingestBank(Path file) throws IOException, SQLException {
        List<Map<String, String>> rows = Csv.read(file).rows();
        long batchId = logImport("bank", file, rows.size());

        try (PreparedStatement saveRaw = conn.prepareStatement(SAVE_RAW_BANK);
             PreparedStatement saveLine = conn.prepareStatement(SAVE_BANK_LINE)) {

            int lineNo = 0;     // position in the statement: orders lines of the same day
            for (Map<String, String> originalRow : rows) {
                lineNo = lineNo + 1;
                Map<String, String> row = keepKnownColumns(originalRow, BANK_COLUMNS);
                String txnId = row.get("txn_id");

                // RAW
                runSql(saveRaw, txnId, Json.write(originalRow), batchId);

                // CLEAN. In the bank: Credit = money IN, Debit = money OUT (opposite of Tally!)
                long debit = zeroIfMissing(Parse.amount(row.get("debit")));
                long credit = zeroIfMissing(Parse.amount(row.get("credit")));
                String direction;
                long amount;
                if (credit >= debit) {
                    direction = "in";
                    amount = credit - debit;
                } else {
                    direction = "out";
                    amount = debit - credit;
                }
                String txnDate = Parse.date(row.get("txn_date")).toString();
                String valueDate = dateText(Parse.date(row.get("value_date")));
                Long balance = Parse.amount(row.get("balance"));

                runSql(saveLine, txnId, txnDate, valueDate, emptyIfMissing(row.get("description")),
                        emptyIfMissing(row.get("ref_no")), direction, amount, balance, lineNo);
            }
        }
        return rows.size();
    }

    // ---- Opening balance (optional file) --------------------------------------

    /** opening_balances.json looks like {"as_of": ..., "bank_statement_opening_balance": ...} */
    @SuppressWarnings("unchecked")
    private void ingestOpeningBalance(Path file) throws IOException, SQLException {
        if (!Files.exists(file)) {
            return;                         // the file is optional
        }
        String text = Files.readString(file, StandardCharsets.UTF_8);
        Map<String, Object> json = (Map<String, Object>) Json.read(text);

        Object asOf = json.get("as_of");
        if (asOf == null) {
            asOf = "";
        }
        Long book = jsonAmountToPaise(json.get("tally_bank_ledger_opening_balance"));
        Long bank = jsonAmountToPaise(json.get("bank_statement_opening_balance"));

        try (PreparedStatement save = conn.prepareStatement(SAVE_OPENING_BALANCE)) {
            runSql(save, String.valueOf(asOf), book, bank);
        }
    }

    // ---- Small helpers for ingest ----------------------------------------------

    /** "  Customer/Vendor ID " -> "customer/vendor id" (so headers match however they are typed) */
    private static String tidyHeader(String header) {
        String text = header.replace("﻿", "");             // remove an invisible Excel marker
        text = text.strip().toLowerCase(Locale.ROOT).replace("_", " ");
        return String.join(" ", text.split("\\s+"));            // many spaces -> one space
    }

    /** Keep only the columns we know, under our short names, with spaces trimmed. */
    private static Map<String, String> keepKnownColumns(Map<String, String> row, Map<String, String> columns) {
        Map<String, String> result = new LinkedHashMap<>();
        for (Map.Entry<String, String> cell : row.entrySet()) {
            String shortName = columns.get(tidyHeader(cell.getKey()));
            if (shortName == null) {
                continue;                   // a column we do not need
            }
            String value = cell.getValue();
            if (value == null) {
                value = "";
            }
            result.put(shortName, value.strip());
        }
        return result;
    }

    /** Write one line in import_batch (which file, when, its fingerprint). Returns its batch_id. */
    private long logImport(String source, Path file, int rowCount) throws IOException, SQLException {
        String fileName = file.getFileName().toString();
        String now = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS).toString();
        try (PreparedStatement save = conn.prepareStatement(
                "INSERT INTO import_batch(source, file_name, file_sha256, row_count, imported_at) VALUES (?,?,?,?,?)")) {
            runSql(save, source, fileName, fingerprint(file), rowCount, now);
        }
        // Ask SQLite which batch_id it just gave the new line
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT last_insert_rowid()")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    /** SHA-256 of the file: the same file always gives the same 64-letter code. */
    private static String fingerprint(Path file) throws IOException {
        try {
            byte[] bytes = Files.readAllBytes(file);
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(bytes);
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A JSON number (e.g. 36450000.0) -> paise. */
    private static Long jsonAmountToPaise(Object jsonNumber) {
        if (jsonNumber == null) {
            return null;
        }
        String text;
        if (jsonNumber instanceof BigDecimal) {
            text = ((BigDecimal) jsonNumber).toPlainString();   // 3.645E+7 -> 36450000
        } else {
            text = jsonNumber.toString();
        }
        return Parse.amount(text);
    }

    // =========================================================================
    // LOAD: CLEAN tables -> Java objects (for matching)
    // =========================================================================

    /** Read the clean tables into Java objects. */
    public Data load() throws SQLException {
        Data data = new Data();
        try (Statement st = conn.createStatement()) {
            loadParties(st, data);
            loadInvoices(st, data);
            loadVouchers(st, data);
            loadBankLines(st, data);
            loadOpeningBalance(st, data);
        }
        return data;
    }

    private void loadParties(Statement st, Data data) throws SQLException {
        try (ResultSet row = st.executeQuery("SELECT party_id, name, kind FROM parties ORDER BY rowid")) {
            while (row.next()) {
                Data.Party party = new Data.Party(row.getString("name"), row.getString("kind"));
                data.parties.put(row.getString("party_id"), party);
            }
        }
    }

    private void loadInvoices(Statement st, Data data) throws SQLException {
        try (ResultSet row = st.executeQuery("SELECT * FROM invoices ORDER BY posting_date, document_no")) {
            while (row.next()) {
                String partyId = row.getString("party_id");
                String partyName = data.parties.get(partyId).name();
                Invoice invoice = new Invoice(
                        row.getString("document_no"),
                        toDate(row.getString("posting_date")),
                        row.getString("doc_type"),
                        partyId,
                        partyName,
                        emptyIfMissing(row.getString("reference")),
                        row.getLong("net_paise"),
                        row.getLong("gst_paise"),
                        row.getLong("gross_paise"),
                        toDate(row.getString("due_date")));
                data.invoices.put(invoice.docNo, invoice);
            }
        }
    }

    private void loadVouchers(Statement st, Data data) throws SQLException {
        try (ResultSet row = st.executeQuery("SELECT * FROM vouchers ORDER BY voucher_date, voucher_no")) {
            while (row.next()) {
                Voucher voucher = new Voucher(
                        row.getString("voucher_no"),
                        toDate(row.getString("voucher_date")),
                        row.getString("voucher_type"),
                        row.getString("party_ledger"),
                        emptyIfMissing(row.getString("narration")),
                        row.getString("direction"),
                        row.getLong("amount_paise"));
                data.vouchers.put(voucher.voucherNo, voucher);
            }
        }
    }

    private void loadBankLines(Statement st, Data data) throws SQLException {
        try (ResultSet row = st.executeQuery("SELECT * FROM bank_lines ORDER BY line_no")) {
            while (row.next()) {
                // getLong() gives 0 for an empty cell; wasNull() tells us it was really empty
                Long balance = row.getLong("balance_paise");
                if (row.wasNull()) {
                    balance = null;
                }
                BankLine line = new BankLine(
                        row.getString("txn_id"),
                        toDate(row.getString("txn_date")),
                        toDate(row.getString("value_date")),
                        emptyIfMissing(row.getString("description")),
                        emptyIfMissing(row.getString("ref_no")),
                        row.getString("direction"),
                        row.getLong("amount_paise"),
                        balance,
                        row.getInt("line_no"));
                data.bank.put(line.txnId, line);
            }
        }
    }

    private void loadOpeningBalance(Statement st, Data data) throws SQLException {
        try (ResultSet row = st.executeQuery("SELECT * FROM opening_balance ORDER BY as_of LIMIT 1")) {
            if (!row.next()) {
                return;                     // no opening balance was given
            }
            data.openingBank = row.getLong("bank_paise");
            if (row.wasNull()) {
                data.openingBank = null;
            }
            data.openingBook = row.getLong("book_paise");
            if (row.wasNull()) {
                data.openingBook = null;
            }
        }
    }

    // =========================================================================
    // SAVE RESULTS: links, exceptions, MIS figures -> RESULTS tables
    // =========================================================================

    /** Store this run's answers. Old answers are deleted first, so they never linger. */
    public void saveResults(Result result, Data data, Map<String, String> matchIds,
                            Map<String, Map<String, Object>> figuresByMonth) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("DELETE FROM links");
            st.executeUpdate("DELETE FROM exceptions");
            st.executeUpdate("DELETE FROM mis_monthly");
            st.executeUpdate("DELETE FROM party_alias");
        }
        saveLinks(result, matchIds);
        saveExceptions(result);
        saveFigures(figuresByMonth);
        savePartyAliases(data);
        conn.commit();
    }

    private void saveLinks(Result result, Map<String, String> matchIds) throws SQLException {
        try (PreparedStatement save = conn.prepareStatement("INSERT OR REPLACE INTO links VALUES (?,?,?,?,?,?,?,?,?)")) {
            for (Link link : result.links) {
                String matchId = matchIds.get(link.group);
                runSql(save, matchId, link.leftSource, link.leftId, link.rightSource, link.rightId,
                        link.matchType, link.confidence, link.reason, link.rule);
            }
        }
    }

    private void saveExceptions(Result result) throws SQLException {
        try (PreparedStatement save = conn.prepareStatement("INSERT OR REPLACE INTO exceptions VALUES (?,?,?,?,?)")) {
            for (ExceptionItem problem : result.exceptions.values()) {
                runSql(save, problem.source, problem.recordId, problem.type, problem.note,
                        problem.recordDate.toString());
            }
        }
    }

    private void saveFigures(Map<String, Map<String, Object>> figuresByMonth) throws SQLException {
        try (PreparedStatement save = conn.prepareStatement("INSERT OR REPLACE INTO mis_monthly VALUES (?,?)")) {
            for (String month : figuresByMonth.keySet()) {
                runSql(save, month, Json.write(figuresByMonth.get(month)));
            }
        }
    }

    /** Remember which Tally spelling belongs to which SAP party. */
    private void savePartyAliases(Data data) throws SQLException {
        // Tally name -> {party id, how we found it}. A Map keeps one entry per name.
        Map<String, String[]> aliases = new LinkedHashMap<>();
        for (Voucher voucher : data.vouchers.values()) {
            if (voucher.partyId == null) {
                continue;                   // e.g. Salaries, GST: not an SAP party
            }
            String howFound = voucher.partyRule;
            if (howFound.isEmpty()) {
                howFound = "name";
            }
            aliases.put(voucher.ledger, new String[]{voucher.partyId, howFound});
        }

        try (PreparedStatement save = conn.prepareStatement("INSERT OR REPLACE INTO party_alias VALUES (?,?,?,?)")) {
            for (String tallyName : aliases.keySet()) {
                String[] partyAndRule = aliases.get(tallyName);
                runSql(save, "tally", tallyName, partyAndRule[0], partyAndRule[1]);
            }
        }
    }

    // =========================================================================
    // Small shared helpers
    // =========================================================================

    /**
     * Put the values into the ? marks of the SQL, in order, and run it.
     * Example: runSql(save, "RCT-0411", "2026-07-01")  fills the 1st and 2nd ?.
     */
    private static void runSql(PreparedStatement statement, Object... values) throws SQLException {
        for (int i = 0; i < values.length; i++) {
            statement.setObject(i + 1, values[i]);     // SQL counts the ? marks from 1
        }
        statement.executeUpdate();
    }

    /** Count rows in a table (used by the self-test). */
    public int count(String table) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet row = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
            row.next();
            return row.getInt(1);
        }
    }

    private static long zeroIfMissing(Long amount) {
        if (amount == null) {
            return 0;
        }
        return amount;
    }

    private static String emptyIfMissing(String text) {
        if (text == null) {
            return "";
        }
        return text;
    }

    /** A date as "yyyy-mm-dd" text, or null if there is no date. */
    private static String dateText(LocalDate date) {
        if (date == null) {
            return null;
        }
        return date.toString();
    }

    /** "yyyy-mm-dd" text -> a date, or null if empty. */
    private static LocalDate toDate(String isoText) {
        if (isoText == null || isoText.isEmpty()) {
            return null;
        }
        return LocalDate.parse(isoText);
    }
}
