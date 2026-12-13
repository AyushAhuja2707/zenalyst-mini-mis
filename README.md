# Mini MIS: SAP · Tally · Bank reconciliation

This project takes a company's SAP invoices, Tally bank-book vouchers and bank statement and loads them into SQLite. It links every invoice to the voucher that settled it and every voucher to the bank line that moved the money, then flags what doesn't match and computes the monthly MIS figures a CFO reads. A one-page dashboard shows the results.

It is written in plain **Java 17+**. The only library is the SQLite JDBC driver, which is already in `lib/`, so there is nothing to install except a JDK (Java Development Kit).

## Run it

```bash
./run --input <folder with the three CSVs> --output <folder>        # macOS / Linux / Git Bash
run.cmd --input <folder> --output <folder>                          # Windows cmd / PowerShell
```

`run` compiles the code with `javac` into `target/` (about 2 seconds) and then runs `zenmis.Main`. Maven is **not** needed, but there is a `pom.xml` so the project opens in IntelliJ, Eclipse or VS Code. With Docker: `docker build -t zenmis .` and then `docker run --rm -v "$PWD/data:/in" -v "$PWD/out:/out" zenmis --input /in --output /out`.

| Option | Meaning |
|---|---|
| `--input` | Folder holding the SAP, Tally and bank CSVs. Files are recognised by their **headers**, not their names. `opening_balances.json` is read if it is there. |
| `--output` | Where all outputs are written; the folder is created if it doesn't exist. |
| `--month YYYY-MM` | Month for the top-level `matches.csv` / `exceptions.csv`. The default is the **latest month in the data**, which is October for the hidden test. |
| `--db PATH` | SQLite file. The default is `<output>/zenmis.db`. Re-running into the same database creates no duplicates. |
| `--no-dashboard` | Skip `dashboard.html`. |
| `--rules FILE` | Accepted for command compatibility and ignored: the bonus rule engine was not built (see the end of this file). |

A full run on three months takes about a second, plus about 2 seconds to compile.

### What it writes

```
<output>/
  matches.csv          links for the reported month (the latest month by default)
  exceptions.csv       exceptions for the reported month
  mis_summary.json     MIS figures for every month in the data, keyed "YYYY-MM"
  months/<YYYY-MM>/    matches.csv and exceptions.csv for every month
  dashboard.html       the dashboard: one self-contained page that works offline
  zenmis.db            the SQLite database (raw + clean tables + results)
```

Open `dashboard.html` in any browser. It has a month filter, KPI tiles with the change against the previous month, three-month trends (revenue against expenses, net cash flow, receivables against payables), the top 5 vendors, reconciliation coverage, a link count by rule, and the exception list with a type filter. Its numbers are read from the same run results that produce the output files.

Output for July–September is in [`outputs/`](outputs/).

### Tests

```bash
./test          # or test.cmd: parsers, idempotent ingest, July against the answer key (11 checks)
java -cp "target/test-classes:target/classes:lib/*" zenmis.Evaluate \
     --output outputs/months/2026-07 --key <pack>/answer_key_july --mis outputs/mis_summary.json -v
```
(On Windows, separate the classpath with `;` instead of `:`.) The tests are plain Java (`src/test/java/zenmis/SelfTest.java`), so no test library is needed.

The data pack is not committed, because the brief says not to share it. Set `ZENMIS_DATA=<folder>` if it is not at `./Zenalyst_MIS_Assignment_Data/Zenalyst_MIS_Assignment_Data`.

**July against the answer key:** links F1 = 1.000 (591/591, no false links), exceptions F1 = 1.000 (5/5), MIS 9/9 figures within ₹1.
**Simulated "last month"**, where the data is cut at 31 July the way October will be cut: 589/591 links. The 2 misses are bank lines dated in August, which aren't in that data. Exceptions and MIS are still exact.

## How it works

```
CSV files ─► Database.ingest ─► raw_* tables (text as received)
                               └► clean tables: parties, invoices, vouchers, bank_lines (typed)
          ─► Database.load ─► Invoice / Voucher / BankLine objects
          ─► Reconciler.run: passes over still-unmatched records ─► links, exceptions
          ─► Mis.compute ─► Output (CSV / JSON files) ─► Database.saveResults ─► Dashboard.build
```
`Main.java` runs these steps in this order. Start reading there, then `Reconciler.run()`.

### Ingest
- **Dates:** each source has its own format (`21.05.2026`, `4-Jul-26` and `2026-07-04` in Tally, `04/07/2026`). One parser handles every day-first format plus ISO and month names, so mixed formats within a file also work.
- **Amounts** are stored as **integer paise**, so all arithmetic is exact. Indian digit grouping (`16,11,944.26`), `Rs`/`₹`, `Dr`/`Cr` and `(negatives)` are all handled. Tally Debit = money in, Credit = money out. Every voucher and bank line gets a `direction` (in/out) and a positive amount.
- **Idempotency:** every table is keyed by the source's own ID (Document No, Voucher No, Txn ID) and written with `INSERT … ON CONFLICT DO UPDATE`. Each import is also logged in `import_batch` with the file's SHA-256 hash.

### Matching passes

Each pass only looks at what earlier passes left unmatched, and every link stores the rule that made it (`links.rule`).

| # | Pass | Rule | Output |
|---|---|---|---|
| 0 | Party resolution | Each Tally ledger is resolved to an SAP party by token similarity. This allows truncation and prefixes ("Edu" → "Educational"), acronyms ("RMC" → "Ready Mix Concrete") and merged words ("Saikrupa" → "Sai Krupa"). It needs a score ≥ 0.6 and a clear margin over the runner-up. Ledgers like Salaries, GST or Rent resolve to no party. Bank counterparties are parsed out of the description (`RTGS CR-<IFSC>-NAME refs`, `CHQ PAID-<no>-NAME`, `CLG CR-…`). | — |
| 1 | Duplicates | Vouchers with the same ledger, direction, amount and narration within 3 days, where the bank shows fewer movements than there are vouchers. The later copy is the duplicate. It is excluded from all matching. | `duplicate` |
| 2 | TDS learning | For every voucher with one valid reference, find the standard TDS rate (0.1 %, 1 %, 2 %, 10 % …) that reproduces the amount exactly. The most common rate becomes the party's rate. This is how the materials (0.1 %), individual-contractor (1 %), firm (2 %) and professional (10 %) bands are found, without hard-coding a vendor list. | — |
| 3a | SAP→Tally, reference | Invoice references in the narration (`Inv 2103, 2140`, `bill no SBC/897/26-27`) are resolved to invoices **of the same party**, and the **amount must agree**. The voucher must settle the invoices' remaining balance at one TDS rate, or be a plausible part payment, or differ only by a typing slip. A reference whose amount disagrees is *not* trusted. That catches mistyped references that point at real invoices. | exact 1.0 |
| 3b | SAP→Tally, party + amount | For vouchers with no usable reference: the party's open invoices posted on or before the voucher date whose balance net of TDS equals the amount. First one invoice, then a unique combination of 2–4 invoices (one voucher paying several bills). Vouchers are processed in date order, so a second instalment sees the first. Two equally good candidates → no guess (`needs_review`). | fuzzy 0.85 |
| 3c | SAP→Tally, part payment | A first instalment with no reference: a round share (about 30/50/70 %, rounded to ₹100) of exactly one open invoice's balance. | fuzzy 0.85 |
| 4a | Journals | An interest journal is linked to the month's `INT CR` bank line. The monthly bank-charge journal is linked to the set of charge lines that adds up to it: all of them, or all except the odd ones (e.g. an ECS-return or cheque-book charge) whose total equals the shortfall. Those odd lines become `unmatched`. | exact / fuzzy 0.8 |
| 4b | Tally→bank, exact | Same direction and same amount, with bank date − voucher date in [−5, +10] days, and the bank name not naming a *different* SAP party. Candidates are ranked by cheque number, then name similarity, then date distance. A tie is never guessed. | exact 1.0 |
| 4c | Tally→bank, many-to-one | One bank line equals the sum of 2–5 vouchers of the same party in the window. For receipts, the sum may also be up to ₹100 more than the bank line (the customer's bank deducted charges); then each voucher also gets `amount_mismatch`. | fuzzy 0.8 |
| 4d | Tally→bank, amount differs | Same party (name ≥ 0.6) and date window, and the amounts differ by customer bank charges (receipt short by ≤ ₹100), a digit slip or transposition, or ≤ ₹100. The voucher gets `amount_mismatch` with the two amounts in the note. | fuzzy 0.8 |
| 5 | Exceptions | Every record left over gets exactly one exception of the most specific type. See below. | |

**Why this order:** the surest evidence goes first: a reference *confirmed by* party and amount. Party + amount + date comes next, because in this data a mistyped reference is common but a mistyped amount is rare. Fuzzy amount matching comes last, and only when the party agrees. No pass matches on amount alone. Each Tally→bank candidate must also not name a different party, and a tie is left for review rather than guessed. TDS is applied as `gross − round(rate × net)`, rounded **half to even**: that reproduces the most reference-backed payments. The matcher also accepts ₹1 either way.

### Exceptions (one per record, most specific type)

| Type | When | Example note |
|---|---|---|
| `duplicate` | Later copy of a voucher entered twice | `Same payment entered twice (see PMT-1831)` |
| `amount_mismatch` | Voucher and bank line are the same transaction but the amounts differ (reported on the Tally voucher) | `Bank credit is Rs 23.60 less than the voucher: customer's bank deducted charges` |
| `needs_review` | A voucher booked on the wrong side (e.g. "Being payment to …" entered as a Receipt), or a voucher that fits several invoices or bank lines equally well | `Booked as a Receipt (money in) but the narration and the bank line show a payment out; correct the voucher type` |
| `unmatched` | A bank line with no voucher (e.g. an unbooked charge), a voucher with no bank line, or a party voucher with no SAP invoice | `Bank charge not booked in Tally` |

An SAP invoice that simply hasn't been paid is **not** an exception.

### MIS figures (`Mis.java`)

| Figure | Computed as |
|---|---|
| revenue / expenses | Net amount of Sales / Purchase invoices with a posting date in the month |
| net_cash_flow | Bank credits − debits, by bank transaction date in the month |
| closing_bank_balance | `Balance` of the month's last bank line, in statement order |
| receivables / payables_outstanding | Gross amount of invoices posted by month end that are not fully settled by vouchers **dated on or before month end**. "Fully settled" means the amounts allocated to the invoice cover its balance net of TDS, to within ₹1. |
| top_5_vendors | Purchase net amounts in the month, grouped by SAP vendor name, highest first |
| unreconciled_count / _amount | Bank lines dated in the month that have no link to a voucher dated on or before month end. The amount is the sum of their absolute values. |

| Month | Revenue | Expenses | Net cash flow | Closing balance | Receivables | Payables | Unreconciled |
|---|---:|---:|---:|---:|---:|---:|---|
| 2026-07 | 4,96,32,299.00 | 4,03,26,028.86 | −1,96,04,077.61 | 1,68,45,922.39 | 10,00,53,528.96 | 4,56,43,027.69 | 1 · ₹590.00 |
| 2026-08 | 5,75,58,782.00 | 3,89,58,815.11 | 1,32,69,649.77 | 3,01,15,572.16 | 10,62,82,003.18 | 4,67,77,462.68 | 1 · ₹118.00 |
| 2026-09 | 5,08,34,332.00 | 3,75,54,633.21 | −1,93,064.76 | 2,99,22,507.40 | 11,38,54,278.02 | 4,48,22,708.19 | 0 |

## Assumptions and judgement calls

1. **Month scope of the output files.** This follows the README's convention for the July key. An SAP→Tally link belongs to the voucher's month. A Tally→bank link belongs to the month of the voucher *and* the month of the bank line (it can be in both). An exception belongs to its record's month. The top-level files hold the latest month, because only October is scored. Every month is under `months/`, and `mis_summary.json` holds all months.
2. **Timing items at the end of the data.** A voucher whose bank line could still arrive inside the clearing window after the statement's last date (voucher date + 10 days > last bank date) is reported as *in transit* on the dashboard, **not** as an exception. The July key links month-end vouchers to the next month's bank lines rather than flagging them. Flagging them would put false exceptions in the last month.
3. **References are evidence, not truth.** A reference in the narration is used only when the invoice belongs to the voucher's party and the amount agrees. Many references are mistyped (`MSW/719/62-27`, `Inv 3105`), and some point at a real but wrong invoice. Those vouchers fall through to party + amount.
4. **Combined receipt short by bank charges.** Several vouchers settled by one bank credit that is ₹11.80 / ₹29.50 short: each voucher is linked to the bank line and each gets `amount_mismatch`, because the shortfall can't be pinned on one voucher.
5. **Wrong-side vouchers.** "Being payment to SafeSite …" was entered as a Receipt in the Debit column. It is matched on what the narration says (a payment, which the bank debit and the SAP bill confirm) and flagged `needs_review` so the voucher gets corrected.
6. **Part payments.** An invoice counts as settled only when its instalments cover the balance net of TDS. Until then it stays outstanding at its full gross amount, as the README says.
7. **Unreconciled is per month:** the month's own bank lines, not a running total of all earlier unreconciled lines.
8. **Bank charges booked by a monthly journal** are linked to that journal. The line(s) the journal leaves out are the unbooked charges.

### Data mess found (and handled)
- Three date formats, sometimes mixed within Tally. Indian digit grouping. Debit/Credit meaning reversed between Tally and the bank.
- Party names differ in every system, and bank names are truncated at about 22 characters.
- References missing, only in the narration, listing several invoices, or mistyped (swapped digits, wrong year `26-72`, `62-27`, wrong series `Inv 3105`).
- TDS at 0.1 % / 1 % / 2 % / 10 %, rounded to the rupee (half-even, so ₹63,780.50 → ₹63,780).
- Part payments (about 70/30 or 50/50, the first part rounded to ₹100) with and without references.
- One voucher paying several bills. One bank line settling several vouchers.
- Customer banks deducting ₹17.70 / ₹23.60 / ₹29.50 from incoming RTGS, sometimes from a combined credit.
- A voucher amount keyed with transposed digits (105686.66 vs 105668.66).
- Duplicate vouchers (one a month). Unbooked bank charges (an ECS-return charge, a cheque-book charge). A payment booked as a receipt.
- Non-SAP flows (salaries, GST, TDS, PF/ESI, rent, loan EMI, FD interest) that exist only in Tally and the bank.

## Bonus (AI rule engine): not attempted

The brief's bonus needs `bonus/rules_sample.md` and its expected July output. Neither file is in the data pack I received (zip and extracted folder), so there was nothing to build or check the engine against. `--rules` is accepted so the scoring command runs, and it is ignored.

## Layout

```
run, run.cmd              one command: compile, then run
build, build.cmd          compile only (javac -> target/)
test, test.cmd            build, then run the tests
lib/                      sqlite-jdbc driver (the only library)
pom.xml                   for IDEs / Maven users (not needed to run)

src/main/java/zenmis/
  Main.java               the pipeline, step by step (start here)
  Parse.java              date / amount parsing (paise), rounding
  Csv.java, Json.java     small CSV and JSON readers/writers
  Database.java           SQLite schema, file detection, idempotent ingest, saving results
  Invoice.java, Voucher.java, BankLine.java, Data.java   the records
  Link.java, ExceptionItem.java, Result.java             what matching produces
  Names.java              party-name similarity, bank-description parsing
  Reconciler.java         matching passes and exceptions (the core)
  Helpers.java            small text/number tools the matching uses (references, typos, combinations)
  Mis.java                MIS figures
  Output.java             CSV/JSON writers, month scoping
  Dashboard.java          builds dashboard.html
src/main/resources/zenmis/dashboard.html   the page template (HTML/CSS/JS)
src/test/java/zenmis/
  SelfTest.java           tests
  Evaluate.java           scores an output folder against an answer key
DESIGN.md                 database design note and scaling plan
```
