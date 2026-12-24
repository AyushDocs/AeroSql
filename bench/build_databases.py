#!/usr/bin/env python3
"""Build bench_100k.db / bench_1m.db (and *_noidx.db copies) with real SQLite.

Schema: t(id INTEGER PRIMARY KEY, k INTEGER, payload TEXT)
  k       = Random(DATA_SEED).randrange(N) sequential per row id 1..N (fresh RNG per N)
  payload = f"payload-{id:08d}"  (fixed 16 chars, no overflow pages)
Inserted in a single transaction, then CREATE INDEX idx_k ON t(k).

Lookup keys: Random(LOOKUP_SEED).sample(range(N), 1000) row positions -> their k
values (guaranteed existing). Written to bench/keys_<n>.txt, one key per line.
"""
import random
import shutil
import sqlite3
import sys
from pathlib import Path

DATA_SEED = 42
LOOKUP_SEED = 20261221
ROOT = Path(__file__).resolve().parent.parent

def build(n: int) -> None:
    name = "100k" if n == 100_000 else "1m"
    db = ROOT / f"bench_{name}.db"
    noidx = ROOT / f"bench_{name}_noidx.db"
    for p in (db, noidx):
        p.unlink(missing_ok=True)
    ks = []
    rng = random.Random(DATA_SEED)
    con = sqlite3.connect(db)
    try:
        con.execute("PRAGMA page_size=4096")
        con.execute("BEGIN")
        con.execute("CREATE TABLE t(id INTEGER PRIMARY KEY, k INTEGER, payload TEXT)")
        rows = []
        for i in range(1, n + 1):
            k = rng.randrange(n)
            ks.append(k)
            rows.append((i, k, f"payload-{i:08d}"))
        con.executemany("INSERT INTO t(id,k,payload) VALUES (?,?,?)", rows)
        con.execute("CREATE INDEX idx_k ON t(k)")
        con.commit()
        print(f"[{name}] rows={con.execute('SELECT COUNT(*) FROM t').fetchone()[0]}")
        print(f"[{name}] integrity_check={con.execute('PRAGMA integrity_check').fetchone()[0]}")
        print(f"[{name}] page_size={con.execute('PRAGMA page_size').fetchone()[0]} "
              f"page_count={con.execute('PRAGMA page_count').fetchone()[0]} "
              f"sqlite_version={sqlite3.sqlite_version}")
        idx = con.execute("SELECT name,sql FROM sqlite_master WHERE type='index'").fetchall()
        print(f"[{name}] indexes={idx}")
        sample = ks[0]
        plan = con.execute("EXPLAIN QUERY PLAN SELECT * FROM t WHERE k=?", (sample,)).fetchall()
        print(f"[{name}] EXPLAIN QUERY PLAN (k={sample}): {plan}")
        # no-index copy: file copy, drop index, vacuum to a clean table-only DB
        con.close()
        shutil.copy(db, noidx)
        con2 = sqlite3.connect(noidx)
        con2.execute("DROP INDEX idx_k")
        con2.execute("VACUUM")
        con2.commit()
        idx2 = con2.execute("SELECT name FROM sqlite_master WHERE type='index'").fetchall()
        print(f"[{name}_noidx] integrity_check={con2.execute('PRAGMA integrity_check').fetchone()[0]} indexes={idx2}")
        plan2 = con2.execute("EXPLAIN QUERY PLAN SELECT * FROM t WHERE k=?", (sample,)).fetchall()
        print(f"[{name}_noidx] EXPLAIN QUERY PLAN (k={sample}): {plan2}")
        con2.close()
    finally:
        pass
    # lookup keys: deterministic sample of existing k values
    lrng = random.Random(LOOKUP_SEED)
    positions = lrng.sample(range(n), 1000)
    keys = [ks[p] for p in positions]
    out = ROOT / "bench" / f"keys_{name}.txt"
    out.write_text("\n".join(str(k) for k in keys) + "\n")
    print(f"[{name}] wrote {out} (1000 keys, first 5={keys[:5]}) size={db.stat().st_size} noidx_size={noidx.stat().st_size}")

if __name__ == "__main__":
    for n in (100_000, 1_000_000):
        build(n)
