#!/usr/bin/env python3
"""Aggregate bench_results.csv raw batches -> medians table (us/lookup)."""
import csv
import statistics
import sys
from collections import defaultdict
from pathlib import Path

path = Path(sys.argv[1] if len(sys.argv) > 1 else "bench_results.csv")
cells = defaultdict(list)
with path.open() as f:
    for row in csv.DictReader(f):
        if row["phase"] == "timed":
            cells[(row["size"], row["cell"])].append(float(row["us_per_lookup"]))

order = [("100K", "aerosql_indexed"), ("100K", "sqlite_indexed"), ("100K", "aerosql_fullscan"),
         ("1M", "aerosql_indexed"), ("1M", "sqlite_indexed"), ("1M", "aerosql_fullscan")]
print("| Size | AeroSQL indexed | SQLite indexed | AeroSQL full scan |")
print("|------|-----------------|----------------|-------------------|")
med = {}
for size in ("100K", "1M"):
    vals = []
    for cell in ("aerosql_indexed", "sqlite_indexed", "aerosql_fullscan"):
        v = cells[(size, cell)]
        if not v:
            vals.append("")
            continue
        m = statistics.median(v)
        med[(size, cell)] = m
        vals.append(f"{m:.1f} [{min(v):.1f}-{max(v):.1f}]")
    print(f"| {size} | {vals[0]} | {vals[1]} | {vals[2]} |")
print()
for size in ("100K", "1M"):
    print(f"{size}: Aero/SQLite indexed ratio = {med[(size,'aerosql_indexed')]/med[(size,'sqlite_indexed')]:.2f}x ; "
          f"Aero scan/indexed speedup = {med[(size,'aerosql_fullscan')]/med[(size,'aerosql_indexed')]:.1f}x")
for cell in ("aerosql_indexed", "sqlite_indexed", "aerosql_fullscan"):
    print(f"{cell} 1M/100K median ratio = {med[('1M',cell)]/med[('100K',cell)]:.2f}x")
print()
for (size, cell), v in sorted(cells.items()):
    m = statistics.median(v)
    print(f"{size} {cell}: n={len(v)} median={m:.1f} min={min(v):.1f} max={max(v):.1f} "
          f"spread(max-min)/median={((max(v)-min(v))/m*100):.1f}% values={[round(x,1) for x in v]}")
