"""Tests: parsers, idempotent ingest, and the July output against the answer key.

    python -m unittest discover -s tests -v

The data pack is not committed (it is confidential); point ZENMIS_DATA at the folder
holding the CSVs and answer_key_july/ if it is not at the default location.
"""
from __future__ import annotations

import csv
import io
import json
import os
import shutil
import sys
import tempfile
import unittest
from contextlib import redirect_stdout
from datetime import date
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))

from zenmis import cli, db  # noqa: E402
from zenmis.names import similarity  # noqa: E402
from zenmis.parse import parse_amount, parse_date  # noqa: E402

DATA = Path(os.environ.get("ZENMIS_DATA",
                           ROOT / "Zenalyst_MIS_Assignment_Data" / "Zenalyst_MIS_Assignment_Data"))
HAVE_DATA = (DATA / "answer_key_july" / "matches.csv").exists()


class ParseTests(unittest.TestCase):
    def test_dates_in_every_format(self):
        for text in ("4-Jul-26", "04-Jul-2026", "2026-07-04", "04/07/2026", "04.07.2026", "4 Jul 2026"):
            self.assertEqual(parse_date(text), date(2026, 7, 4), text)
        self.assertIsNone(parse_date(""))

    def test_amounts_are_exact_paise(self):
        self.assertEqual(parse_amount("16,11,944.26"), 161194426)
        self.assertEqual(parse_amount("1611944.26"), 161194426)
        self.assertEqual(parse_amount("Rs 2,44,051.36"), 24405136)
        self.assertEqual(parse_amount("(590.00)"), -59000)
        self.assertIsNone(parse_amount(""))

    def test_party_names_across_systems(self):
        self.assertGreaterEqual(similarity("Balaji Cements (Sri)", "Sri Balaji Cements Pvt Ltd"), 0.9)
        self.assertGreaterEqual(similarity("Kaveri RMC Pvt Ltd", "Kaveri Ready Mix Concrete Pvt Ltd"), 0.9)
        self.assertGreaterEqual(similarity("SRI LAKSHMI SAND AND A", "Sri Lakshmi Sand & Aggregates"), 0.9)
        self.assertGreaterEqual(similarity("Saikrupa Earth Works", "Sai Krupa Earthworks"), 0.9)
        self.assertLess(similarity("LAKSHMI PROPERTIES RENT JUL", "Sri Lakshmi Sand & Aggregates"), 0.6)


@unittest.skipUnless(HAVE_DATA, f"data pack not found at {DATA} (set ZENMIS_DATA)")
class PipelineTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = Path(tempfile.mkdtemp(prefix="zenmis_test_"))
        cls.out = cls.tmp / "out"
        with redirect_stdout(io.StringIO()):
            cli.main(["--input", str(DATA), "--output", str(cls.out)])
        cls.key = DATA / "answer_key_july"

    @classmethod
    def tearDownClass(cls):
        shutil.rmtree(cls.tmp, ignore_errors=True)

    def test_output_files_exist(self):
        for name in ("matches.csv", "exceptions.csv", "mis_summary.json", "dashboard.html"):
            self.assertTrue((self.out / name).exists(), name)

    def test_ingest_twice_creates_no_duplicates(self):
        conn = db.connect(self.tmp / "twice.db")
        first = db.ingest(conn, DATA)
        db.ingest(conn, DATA)
        for table, n in (("invoices", first["sap"]), ("vouchers", first["tally"]), ("bank_lines", first["bank"])):
            self.assertEqual(conn.execute(f"SELECT COUNT(*) FROM {table}").fetchone()[0], n, table)
        conn.close()

    def test_july_mis_matches_key(self):
        mine = json.loads((self.out / "mis_summary.json").read_text())["2026-07"]
        key = json.loads((self.key / "mis_summary.json").read_text())["2026-07"]
        for field, expected in key.items():
            if field == "top_5_vendors":
                self.assertEqual([v["vendor"] for v in mine[field]], [v["vendor"] for v in expected])
                for a, b in zip(mine[field], expected):
                    self.assertAlmostEqual(a["net_amount"], b["net_amount"], delta=1)
            else:
                self.assertAlmostEqual(mine[field], expected, delta=1, msg=field)

    def _pairs(self, path):
        with open(path, encoding="utf-8") as fh:
            return {frozenset([(r["left_source"], r["left_id"]), (r["right_source"], r["right_id"])])
                    for r in csv.DictReader(fh) if r["match_type"] != "review"}

    def test_july_links_match_key(self):
        mine = self._pairs(self.out / "months" / "2026-07" / "matches.csv")
        key = self._pairs(self.key / "matches.csv")
        self.assertEqual(sorted(map(sorted, mine - key)), [], "links not in the key")
        self.assertEqual(sorted(map(sorted, key - mine)), [], "key links missed")

    def test_july_exceptions_match_key(self):
        def rows(path):
            with open(path, encoding="utf-8") as fh:
                return {(r["source"], r["record_id"], r["exception_type"]) for r in csv.DictReader(fh)}
        self.assertEqual(rows(self.out / "months" / "2026-07" / "exceptions.csv"), rows(self.key / "exceptions.csv"))

    def test_every_record_has_a_link_or_an_exception_or_is_in_transit(self):
        import sqlite3
        conn = sqlite3.connect(self.out / "zenmis.db")
        loose_bank = conn.execute(
            "SELECT txn_id FROM bank_lines WHERE txn_id NOT IN (SELECT right_id FROM links) "
            "AND txn_id NOT IN (SELECT record_id FROM exceptions)").fetchall()
        self.assertEqual(loose_bank, [])
        conn.close()


if __name__ == "__main__":
    unittest.main()
