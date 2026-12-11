# Design note

## Database structure (SQLite, `Database.java`)

There are three layers, so you can always trace a figure back to the exact text it came from:

| Layer | Tables | Key / constraints |
|---|---|---|
| **Raw**: each row exactly as received, stored as JSON text | `raw_sap`, `raw_tally`, `raw_bank`, plus `import_batch` (file name, SHA-256 hash, row count, time) | PK = the source's own ID, so re-importing a file updates in place |
| **Clean**: typed records | `parties` (SAP ID, name, customer/vendor), `invoices`, `vouchers`, `bank_lines`, `opening_balance`, `party_alias` (Tally ledger → SAP party, plus the rule that resolved it) | ISO dates, amounts as **INTEGER paise**, `direction` ∈ {in, out} with `CHECK`, `doc_type` CHECK, FK invoices → parties |
| **Results**: rebuilt on every run | `links` (match_id, both ends, type, confidence, reason, **rule**), `exceptions`, `mis_monthly` | `links` PK = (left_source, left_id, right_source, right_id); `exceptions` PK = (source, record_id), which enforces one exception per record |

Ingest is idempotent because every write is an upsert on the natural key. Results are derived data, so each run deletes and rewrites them. Old links never linger after the rules change, and each link records which pass created it.

**Indexes and why**
- `invoices(party_id, posting_date)` – the fuzzy pass reads "open invoices of this party posted before date X".
- `invoices(reference)` – resolves narration references.
- `invoices(doc_type, posting_date)` – revenue, expenses and outstanding amounts by month.
- `vouchers(direction, amount_paise)`, `bank_lines(direction, amount_paise)` – the Tally↔bank candidate search is an equality join on (direction, amount) restricted to a date window.
- `vouchers(voucher_date)`, `bank_lines(txn_date)` – month slicing, the date window, and month-end balances.
- `vouchers(party_ledger)` – duplicate detection and alias lookups. `links(right_source, right_id)` – "is this bank line linked?" when computing unreconciled lines.

Matching itself runs in memory over records loaded from the clean tables, which takes about 0.3 s for 3 months. The candidate generation is written the way it would run as SQL: an equality join on amount, or on party, plus a date range.

## Serving 50 clients × 10 lakh transactions a month each

At 5 crore rows a month, or about 60 crore a year, these are the changes:

1. **Postgres, multi-tenant.** Add `client_id` to every table and make it the leading column of every PK and index. Partition `vouchers`, `bank_lines` and `links` by month (range), plus hash sub-partitions by `client_id` (or LIST by client for the largest few). Old months detach to cheap storage. Row-level security on `client_id` stops one client's data leaking into another's.
2. **Bulk, incremental ingest.** Load with `COPY` into an unlogged staging table, then `INSERT … ON CONFLICT` into the clean tables. Skip files whose SHA-256 hash is already in `import_batch`. Load only new natural keys, and keep a `content_hash` per row so a corrected re-export updates just the changed rows.
3. **Incremental matching on the unmatched set only.** Keep a `match_state` (unmatched / linked / review) on each record with a partial index `WHERE match_state = 'unmatched'`. Each run touches only new records plus that open set, not history. Candidate generation stays a blocked equality join (`client_id, direction, amount_paise` + date window; `client_id, party_id` + open invoices), so the cost stays close to linear instead of every row against every row. The subset-sum search is capped per party.
4. **Workers.** One job per (client, period) on a queue (e.g. Postgres `SKIP LOCKED`, SQS or Celery). Clients reconcile in parallel, and a per-client advisory lock prevents overlapping runs. Matching is CPU-bound, so scale out with more workers rather than bigger machines.
5. **Precomputed MIS.** Keep a `mis_monthly(client_id, month)` table, updated incrementally after each run, with per-invoice settlement dates stored so outstanding balances are a range sum. Dashboards read only these precomputed tables, never the raw transactions.
6. **Per-client configuration and audit.** TDS bands, date window, name aliases and thresholds move from code constants to a per-client config table. Rule versions are stored with each link (`rule`, `rule_version`), so links can be re-processed and compared when rules change. Analysts' review decisions are stored as `manual` links that later runs never overwrite.
