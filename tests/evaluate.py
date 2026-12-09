"""Score an output folder against an answer key folder, the way the brief describes.

    python tests/evaluate.py --output out/months/2026-07 --key <data>/answer_key_july --mis out/mis_summary.json -v
"""
from __future__ import annotations

import argparse
import csv
import json
from pathlib import Path


def _pairs(path):
    pairs, review = {}, set()
    for r in csv.DictReader(open(path, encoding="utf-8")):
        k = frozenset([(r["left_source"], r["left_id"]), (r["right_source"], r["right_id"])])
        if r["match_type"] == "review":
            review.add(k)
        else:
            pairs[k] = r
    return pairs, review


def f1(tp, fp, fn):
    p = tp / (tp + fp) if tp + fp else 1.0
    r = tp / (tp + fn) if tp + fn else 1.0
    return (2 * p * r / (p + r) if p + r else 0.0), p, r


def score(out_dir: Path, key_dir: Path, mis_path: Path | None, month: str, verbose=False):
    mine, review = _pairs(out_dir / "matches.csv")
    key, _ = _pairs(key_dir / "matches.csv")
    mine_s = {k for k in mine if k not in review}
    keyset = set(key) - review          # review links neither earn nor lose
    tp, fp, fn = len(mine_s & keyset), len(mine_s - set(key)), len(keyset - mine_s)
    lf, lp, lr = f1(tp, fp, fn)
    print(f"links      F1={lf:.4f} P={lp:.4f} R={lr:.4f}  tp={tp} fp={fp} fn={fn} review={len(review)}")
    if verbose:
        for k in sorted(mine_s - set(key), key=str):
            print("   FP", sorted(k), mine[k]["reason"])
        for k in sorted(keyset - mine_s, key=str):
            print("   FN", sorted(k), key[k]["reason"])

    ex_m = {(r["source"], r["record_id"], r["exception_type"]): r["note"]
            for r in csv.DictReader(open(out_dir / "exceptions.csv", encoding="utf-8"))}
    ex_k = {(r["source"], r["record_id"], r["exception_type"]): r["note"]
            for r in csv.DictReader(open(key_dir / "exceptions.csv", encoding="utf-8"))}
    etp = len(set(ex_m) & set(ex_k))
    ef, ep, er = f1(etp, len(set(ex_m) - set(ex_k)), len(set(ex_k) - set(ex_m)))
    print(f"exceptions F1={ef:.4f} P={ep:.4f} R={er:.4f}  mine={len(ex_m)} key={len(ex_k)}")
    if verbose:
        for k in sorted(set(ex_m) - set(ex_k)):
            print("   FP", k, ex_m[k])
        for k in sorted(set(ex_k) - set(ex_m)):
            print("   FN", k, ex_k[k])

    mis_score = None
    if mis_path:
        mm = json.load(open(mis_path))[month]
        km = json.load(open(key_dir / "mis_summary.json"))[month]
        ok = 0
        for f, kv in km.items():
            mv = mm.get(f)
            if f == "top_5_vendors":
                good = [x["vendor"] for x in mv] == [x["vendor"] for x in kv] and all(
                    abs(a["net_amount"] - b["net_amount"]) <= 1 for a, b in zip(mv, kv))
            else:
                good = mv is not None and abs(mv - kv) <= 1
            ok += good
            if verbose or not good:
                print(f"   {'OK ' if good else 'BAD'} {f}: mine={mv} key={kv}")
        mis_score = ok / len(km)
        print(f"mis        {ok}/{len(km)}")
    total = 40 * lf + 20 * ef + (30 * mis_score if mis_score is not None else 0) + 10
    print(f"estimated core score: {total:.1f} / 100")
    return total


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--output", required=True)
    ap.add_argument("--key", required=True)
    ap.add_argument("--mis")
    ap.add_argument("--month", default="2026-07")
    ap.add_argument("-v", action="store_true")
    a = ap.parse_args()
    score(Path(a.output), Path(a.key), Path(a.mis) if a.mis else None, a.month, a.v)
