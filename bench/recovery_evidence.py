#!/usr/bin/env python3
"""Generate docs/RECOVERY.md: AeroSQL --recover vs sqlite3 .recover on a fixed corruption set.

Run from the repository root after building the jar:
    mvn -o -DskipTests package
    python3 bench/recovery_evidence.py
When SQLITE3_BIN is unset the script builds a dbpage-enabled sqlite3 3.45.1
via bench/build_sqlite3_recover.sh (cached under /tmp/aerosql-sqlite3-build).

The base database is built deterministically by Python's sqlite3 module
(3 tables, one index, one overflow BLOB row, 11,001 rows total).
Every damage case is applied to a fresh copy with fixed offsets / a fixed seed.
Nothing here modifies the original (known-good) database; hashes of each
damaged input are verified before/after both recovery attempts.
"""
import hashlib
import os
import random
import shutil
import sqlite3 as pysq
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
# sqlite3 binary used for dumps/integrity/.recover measurements.
# Point SQLITE3_BIN at a custom build (e.g. with SQLITE_ENABLE_DBPAGE_VTAB) to
# enable the `sqlite3 .recover` comparison on systems whose stock build lacks it.
SQLITE3_BIN = os.environ.get("SQLITE3_BIN", "sqlite3")


def resolve_sqlite3_bin():
    """When SQLITE3_BIN is unset, build (or reuse) the dbpage-enabled sqlite3
    via bench/build_sqlite3_recover.sh and return its path."""
    global SQLITE3_BIN
    if "SQLITE3_BIN" in os.environ:
        return SQLITE3_BIN
    builder = ROOT / "bench" / "build_sqlite3_recover.sh"
    rc, out, err = run(["bash", str(builder)], timeout=600)
    if rc != 0:
        sys.exit(f"failed to build sqlite3 via {builder}: {err.strip()[:300]}")
    SQLITE3_BIN = out.strip().splitlines()[-1].strip()
    return SQLITE3_BIN


def java_bin():
    """Project JDK: $JAVA_HOME/bin/java, else a java-21 install, else PATH java."""
    jh = os.environ.get("JAVA_HOME")
    if jh and Path(jh, "bin", "java").exists():
        return str(Path(jh, "bin", "java"))
    for cand in ("/usr/lib/jvm/java-21-openjdk-amd64/bin/java",):
        if Path(cand).exists():
            return cand
    return "java"
JAR = ROOT / "target" / "aerosql.jar"
OUT_MD = ROOT / "docs" / "RECOVERY.md"
PAGE_SIZE = 4096
LEAF_DAMAGE_SEED = 20261221

TABLES = ["alpha", "beta", "gamma"]
DUMP_SQL = {
    "alpha": "SELECT id || char(31) || v FROM alpha ORDER BY id;",
    "beta": "SELECT id || char(31) || n || char(31) || r FROM beta ORDER BY id;",
    "gamma": "SELECT id || char(31) || coalesce(length(b), -1) || char(31) || coalesce(hex(b), '') FROM gamma ORDER BY id;",
}


def run(cmd, timeout=120, input_text=None):
    p = subprocess.run(cmd, capture_output=True, text=True, errors="replace",
                       timeout=timeout, input=input_text)
    return p.returncode, p.stdout, p.stderr


def run_bytes(cmd, timeout=120, input_bytes=None):
    p = subprocess.run(cmd, capture_output=True, timeout=timeout, input=input_bytes)
    return p.returncode, p.stdout, p.stderr


def sha256(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def build_base(path):
    if os.path.exists(path):
        os.remove(path)
    con = pysq.connect(path)
    con.execute(f"PRAGMA page_size={PAGE_SIZE}")
    con.execute("CREATE TABLE alpha(id INTEGER, v TEXT)")
    con.execute("CREATE TABLE beta(id INTEGER, n INTEGER, r REAL)")
    con.execute("CREATE TABLE gamma(id INTEGER, b BLOB)")
    con.execute("CREATE INDEX idx_beta_n ON beta(n)")
    con.executemany("INSERT INTO alpha VALUES (?, ?)",
                    [(i, f"a-{i}-" + "x" * 40) for i in range(1, 6001)])
    con.executemany("INSERT INTO beta VALUES (?, ?, ?)",
                    [(i, (i * 7) % 1000, i * 0.5) for i in range(1, 4001)])
    con.executemany("INSERT INTO gamma VALUES (?, ?)",
                    [(i, bytes([i % 256]) * 20) for i in range(1, 1001)])
    marker_blob = (b"OVERFLOW-MARKER-" * 1250)[:20000]
    con.execute("INSERT INTO gamma VALUES (?, ?)", (1001, marker_blob))
    con.commit()
    pages = []
    for name in ("alpha", "gamma"):
        pages.append([r[0] for r in con.execute(
            "SELECT pageno FROM dbstat WHERE name=? AND pagetype='leaf'", (name,))])
    roots = {r[1]: r[0] for r in con.execute(
        "SELECT rootpage, name FROM sqlite_master WHERE type='table'")}
    con.close()
    return pages[0], pages[1], roots  # alpha leaf pages, gamma leaf pages, table roots


def cli_dump(db, sql):
    rc, out, err = run([SQLITE3_BIN, str(db), sql], timeout=60)
    if rc != 0:
        return None, (err.strip().splitlines() or ["sqlite3 error"])[0][:80]
    lines = out.splitlines()
    # sqlite3 CLI prints errors on stdout rows for some failures; treat a leading
    # "Error:" line as failure.
    if lines and lines[0].startswith("Error:"):
        return None, lines[0][:80]
    return lines, ""


def measure(db, expected):
    """Return (integrity, {table: (recovered_count, matched_count, err)})."""
    rc, out, err = run([SQLITE3_BIN, str(db), "PRAGMA integrity_check;"], timeout=60)
    first = (out.strip().splitlines() or [""])[0]
    integrity = first if rc == 0 and first == "ok" else f"FAIL(exit={rc}): {first[:60]}"
    result = {}
    for t in TABLES:
        lines, e = cli_dump(db, DUMP_SQL[t])
        if lines is None:
            result[t] = (None, None, e)
        else:
            exp_set = set(expected[t])
            matched = sum(1 for ln in lines if ln in exp_set)
            result[t] = (len(lines), matched, "")
    return integrity, result


def _varint(data, pos):
    result = 0
    for _ in range(8):
        b = data[pos]
        pos += 1
        result = (result << 7) | (b & 0x7F)
        if not (b & 0x80):
            return result, pos
    return (result << 8) | data[pos], pos + 1


def _local_size(payload_len, index=False):
    u = PAGE_SIZE
    x = (((u - 12) * 64 // 255) - 23) if index else (u - 35)
    if payload_len <= x:
        return payload_len
    m = ((u - 12) * 32 // 255) - 23
    k = m + ((payload_len - m) % (u - 4))
    return k if k <= x else m


def find_overflow_pointer(data, root_page):
    """Walk the table b-tree and return (file offset of overflow pointer, first overflow page)
    for the cell whose payload spills to overflow (the 20,000-byte BLOB row)."""
    def walk(page):
        off = (page - 1) * PAGE_SIZE
        ptype = data[off]
        hdr = 12 if ptype in (0x02, 0x05) else 8
        ncell = int.from_bytes(data[off + 3:off + 5], "big")
        ptrs = [int.from_bytes(data[off + hdr + 2 * i:off + hdr + 2 * i + 2], "big")
                for i in range(ncell)]
        if ptype == 0x05:  # interior table
            children = [int.from_bytes(data[off + p:off + p + 4], "big") for p in ptrs]
            children.append(int.from_bytes(data[off + 8:off + 12], "big"))
            for child in children:
                found = walk(child)
                if found:
                    return found
            return None
        if ptype == 0x0D:  # leaf table
            for p in ptrs:
                pos = off + p
                payload_len, pos = _varint(data, pos)
                _rowid, pos = _varint(data, pos)
                local = _local_size(payload_len)
                if payload_len > local:
                    ptr_pos = pos + local
                    return ptr_pos, int.from_bytes(data[ptr_pos:ptr_pos + 4], "big")
            return None
        return None

    found = walk(root_page)
    if not found:
        raise RuntimeError("no overflowing cell found in gamma tree")
    ptr_pos, first_ovf = found
    if not (2 <= first_ovf <= len(data) // PAGE_SIZE):
        raise RuntimeError(f"implausible overflow page {first_ovf} at offset {ptr_pos}")
    return ptr_pos, first_ovf


def damage_cases(base_bytes, alpha_leaves, gamma_root):
    cases = {}
    page_count = len(base_bytes) // PAGE_SIZE

    def fresh():
        return bytearray(base_bytes)

    b = fresh(); b[0:16] = b"BAD!MAGIC......."; cases["magic overwritten"] = bytes(b)
    b = fresh(); b[16:18] = b"\x00\x00"; cases["page size zeroed"] = bytes(b)
    b = fresh(); b[16:18] = (3000).to_bytes(2, "big"); cases["page size invalid (3000)"] = bytes(b)
    for frac, label in ((0.25, "25%"), (0.5, "50%"), (0.9, "90%")):
        n = int(page_count * frac) * PAGE_SIZE
        cases[f"file truncated at {label} of pages"] = bytes(base_bytes[:n])
    b = fresh(); b[100] = 0x00; cases["sqlite_master b-tree header byte zeroed"] = bytes(b)
    b = fresh()
    leaf = random.Random(LEAF_DAMAGE_SEED).choice(sorted(alpha_leaves))
    off = (leaf - 1) * PAGE_SIZE + PAGE_SIZE - 256
    b[off:off + 256] = b"\xff" * 256
    cases[f"alpha leaf page {leaf} tail damaged (seeded)"] = bytes(b)
    b = fresh(); b[0:100] = b"\x00" * 100; cases["header fully zeroed"] = bytes(b)

    ptr_pos, first_ovf = find_overflow_pointer(base_bytes, gamma_root)
    ov_off = (first_ovf - 1) * PAGE_SIZE
    b = fresh(); b[ov_off:ov_off + 4] = (999999).to_bytes(4, "big")
    cases["overflow chain next-pointer set to 999999"] = bytes(b)
    b = fresh(); b[ov_off:ov_off + PAGE_SIZE] = b"\x00" * PAGE_SIZE
    cases["first overflow page zeroed"] = bytes(b)
    return cases


def fmt_counts(result):
    parts = []
    for t in TABLES:
        cnt, matched, err = result[t]
        if cnt is None:
            parts.append(f"{t}: err({err})")
        else:
            parts.append(f"{t} {cnt} (matched {matched})")
    total = sum(result[t][0] for t in TABLES if result[t][0] is not None)
    return "; ".join(parts) + f"  [total {total}]"


def main():
    resolve_sqlite3_bin()
    if not JAR.exists():
        sys.exit(f"jar not found at {JAR}; run: mvn -o -DskipTests package")
    cli_rc, cli_ver, _ = run([SQLITE3_BIN, "--version"])
    cli_version = cli_ver.strip() if cli_rc == 0 else "sqlite3 NOT FOUND"
    crc, cout, _ = run([SQLITE3_BIN, ":memory:", "PRAGMA compile_options;"], timeout=30)
    compile_opts = [ln.strip() for ln in cout.splitlines()
                    if any(k in ln for k in ("DBPAGE", "DBSTAT", "THREADSAFE"))] if crc == 0 else []
    jrc, jout, jver = run([java_bin(), "-version"], timeout=30)
    java_version = ((jver or jout).strip().splitlines() or ["unknown"])[0] if jrc == 0 else "java not found"

    work = Path(tempfile.mkdtemp(prefix="recovery-evidence-"))
    try:
        base = work / "base.db"
        alpha_leaves, _gamma_leaves, roots = build_base(base)
        base_bytes = base.read_bytes()
        page_count = len(base_bytes) // PAGE_SIZE
        expected = {}
        original_counts = {}
        for t in TABLES:
            lines, e = cli_dump(base, DUMP_SQL[t])
            if lines is None:
                sys.exit(f"cannot dump original {t}: {e}")
            expected[t] = lines
            original_counts[t] = len(lines)

        cases = damage_cases(base_bytes, alpha_leaves, roots["gamma"])
        rows = []
        for name, data in cases.items():
            damaged = work / "damaged.db"
            damaged.write_bytes(data)
            h0 = sha256(damaged)

            # AeroSQL --recover
            aero_out = work / "aero_recovered.db"
            if aero_out.exists():
                aero_out.unlink()
            rc, so, se = run([java_bin(), "-jar", str(JAR), "--recover", str(damaged), str(aero_out)])
            h_aero = sha256(damaged)
            if rc == 0 and aero_out.exists():
                aero_integrity, aero_res = measure(aero_out, expected)
                aero_exit = "ok"
            else:
                aero_integrity, aero_res = "-", {t: (None, None, "recover failed") for t in TABLES}
                aero_exit = f"exit {rc}: {((se or so).strip().splitlines() or [''])[0][:70]}"

            # sqlite3 .recover
            rc2, so2b, se2b = run_bytes([SQLITE3_BIN, str(damaged), ".recover"], timeout=120)
            so2 = so2b.decode("utf-8", "replace")
            se2 = se2b.decode("utf-8", "replace")
            h_sqlite = sha256(damaged)
            sql_lines = so2.splitlines()
            creates = [ln for ln in sql_lines if ln.upper().startswith("CREATE TABLE")]
            if rc2 == 0 and creates:
                script = work / "sqlite_recovered.sql"
                script.write_bytes(so2b)
                rec_db = work / "sqlite_recovered.db"
                if rec_db.exists():
                    rec_db.unlink()
                prc, pso_b, pse_b = run_bytes([SQLITE3_BIN, str(rec_db)], input_bytes=so2b, timeout=60)
                pso = pso_b.decode("utf-8", "replace")
                pse = pse_b.decode("utf-8", "replace")
                if prc == 0:
                    lite_integrity, lite_res = measure(rec_db, expected)
                    lite_exit = "ok"
                else:
                    lite_integrity, lite_res = "-", {t: (None, None, "apply failed") for t in TABLES}
                    lite_exit = f"apply exit {prc}"
            else:
                lite_integrity = "-"
                lite_res = {t: (None, None, "n/a") for t in TABLES}
                err0 = ((se2.strip().splitlines() or sql_lines[:1] or [""])[0])[:70]
                lite_exit = f"unavailable (exit {rc2}: {err0})"

            unchanged = (h0 == h_aero == h_sqlite)
            rows.append((name, aero_exit, fmt_counts(aero_res), aero_integrity,
                         lite_exit, fmt_counts(lite_res), lite_integrity, unchanged))
            print(f"done: {name}", file=sys.stderr)

        md = []
        md.append("# Recovery evidence\n")
        md.append("Generated by `bench/recovery_evidence.py` (fixed offsets, seed "
                  f"{LEAF_DAMAGE_SEED}). Re-run after `mvn -o -DskipTests package` with "
                  "`python3 bench/recovery_evidence.py`.\n")
        md.append(f"- sqlite3 CLI: `{cli_version}` (binary: `{SQLITE3_BIN}`"
                  + (f", compile options: {', '.join(compile_opts)}" if compile_opts else "") + ")")
        md.append(f"- Python sqlite3 module: `{pysq.sqlite_version}`")
        md.append(f"- Java: `{java_version}`")
        md.append(f"- Base DB: page size {PAGE_SIZE}, {page_count} pages, rows per table: "
                  + ", ".join(f"{t}={original_counts[t]}" for t in TABLES)
                  + f" (total {sum(original_counts.values())}), 1 index, 1 overflow BLOB row (20,000 bytes).\n")
        md.append("Method: each case damages a fresh copy of the base DB. AeroSQL recovery is "
                  "`java -jar target/aerosql.jar --recover damaged.db out.db`; the recovered file is then "
                  "opened with the sqlite3 CLI for `PRAGMA integrity_check`, per-table row counts, and a "
                  "full-content dump comparison against the original rows (\"matched\" = recovered rows whose "
                  "complete contents equal an original row). sqlite3 recovery is `sqlite3 damaged.db .recover` "
                  "piped into a fresh database, measured the same way. The damaged input's SHA-256 is checked "
                  "before/after both attempts.\n")
        md.append("| Damage case | AeroSQL --recover | AeroSQL rows recovered (matched) | AeroSQL integrity_check | sqlite3 .recover | sqlite3 rows recovered (matched) | sqlite3 integrity_check | input unchanged |")
        md.append("|---|---|---|---|---|---|---|---|")
        for r in rows:
            md.append(f"| {r[0]} | {r[1]} | {r[2]} | {r[3]} | {r[4]} | {r[5]} | {r[6]} | {'yes' if r[7] else '**NO**'} |")
        failed = [r[0] for r in rows if not r[7]]
        md.append("")
        md.append("Input-unchanged check: " + ("all cases passed." if not failed else f"FAILED for: {failed}."))
        OUT_MD.write_text("\n".join(md) + "\n")
        print("\n".join(md))
    finally:
        shutil.rmtree(work, ignore_errors=True)


if __name__ == "__main__":
    main()
