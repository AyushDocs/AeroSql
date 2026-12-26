# AeroSQL

A small Java implementation of a SQLite-compatible database engine, built as a learning project around SQLite's on-disk format, B-trees, and a hand-written SQL parser/executor.

![Build](https://github.com/AyushDocs/AeroSql/actions/workflows/build.yml/badge.svg)
![Java](https://img.shields.io/badge/Java-21-orange)
![Maven](https://img.shields.io/badge/Maven-3.x-blue)
![License](https://img.shields.io/badge/License-MIT-green)

> Name note: the code and jar use `AeroSQL` (`aerosql.jar`); the repository is `AyushDocs/AeroSql` and the local folder may be named `SqliteClone`.

## What it does

- Reads and writes real SQLite database files (page headers, varints, table/index B-trees, `sqlite_master` schema records).
- Executes a small SQL subset through a hand-written lexer/parser and AST dispatch: `CREATE TABLE`, `CREATE INDEX`, `SELECT`, `INSERT`, `UPDATE`, `DELETE`, `DROP TABLE/INDEX` (see [`docs/SQL_GRAMMAR.md`](docs/SQL_GRAMMAR.md)).
- Supports indexed equality lookups (`WHERE column = value` on an indexed column), `WHERE` expressions, `ORDER BY`, `LIMIT/OFFSET`, `DISTINCT`, `IN`/`BETWEEN`, and multi-row `VALUES`.
- Can attempt recovery of a damaged database into a **new** file (`--recover`), without modifying the original.
- Exposes a small REPL and a benchmark harness for comparing against SQLite.

## Status / limitations

This is a learning project, not a production database.

| Area | Status |
|---|---|
| SQL | Subset only (no `JOIN`, `GROUP BY`, aggregates, subqueries, `ALTER`, views, triggers) |
| Transactions | No transaction SQL / rollback journal / WAL |
| Concurrency | Single-process oriented; write path is synchronized in-process, no multi-process file locking |
| Crash safety | Guarantee: the freelist header/trunk pages are written through on every page allocation/release, and a page is removed from the persisted freelist *before* live data is written to it — a crash between operations leaves a consistent freelist in the file copy. Non-guarantees: no atomicity across multi-page operations (a crash mid-statement can corrupt tree structure), no power-loss durability (mmap writes are not fsynced; ordering is logical, not physical), no multi-process locking. `--recover` output passed `PRAGMA integrity_check` in all measured cases (see below) |
| Storage | `MappedByteBuffer`-backed pages; Java `MappedByteBuffer` mappings are limited to 2 GB per mapping |
| Constraints | Parsed/handled partially; not full SQLite constraint enforcement |
| Compatibility | Reads/writes SQLite-format files for the supported subset; not a drop-in SQLite replacement |
| Overflow pages | Supported for tables and indexes (read and write); record payloads are capped at 64 MiB. Recovery policy: a row whose overflow chain is unreadable (broken/cyclic/out-of-range) is **dropped and counted** as skipped in the `--recover` report; normal reads of such a row fail with `DatabaseCorruptionException` naming the page and reason. |
| Page sizes | Writes 4096-byte pages only; reads 512–65536-byte pages. |
| Auto-vacuum | Files using auto-vacuum/incremental-vacuum (pointer-map pages) are rejected as unsupported. |
| BLOB literals | Not supported in SQL (`X'..'` not accepted by the parser). |
| Recovery (known open issue) | `--recover` output passed `PRAGMA integrity_check` (real sqlite3) in the measured fixed-corruption and fuzz runs except 2 of 1,500 held-out noIndex corruption cases (500 cases each, seeds 555777999/246801357/112233445), where salvage produced a file that real SQLite reported as malformed: seed `246801357` case `168` (`byte-flips[39527,67493,19575,119971,]`) and seed `112233445` case `222` (`byte-flips[6337,41598,24732,111989,64609,102225,12043,21564,76979,43574,79752,]`). Cause not yet diagnosed. Reproduce: `FUZZ_SEED=<seed> FUZZ_CASES=500 mvn -o -pl . test -Dtest=RecoveryFuzzTest#recoverFuzz_noIndex_seed919191`. |

**Unsupported feature surface (measured against a valid-database corpus with real sqlite3 3.45.1):**

| Feature | Behavior |
|---|---|
| Normal tables, AUTOINCREMENT, many-column tables, empty tables, large (50k+ row, page-size 1024) tables, views/triggers in schema (base tables readable), STRICT/partial-index schemas (table data readable) | Reads OK |
| WITHOUT ROWID, generated columns | Clear `Unsupported feature` error (not corruption) |
| Expression/partial/auto indexes | Skipped during query resolution when not usable; index row cross-check skipped during recovery validation (index b-tree structure still validated) |
| `--recover` on a healthy valid file | Reported undamaged, not rewritten (fast path validates structure; schema SQL treated as opaque) |
| `--recover` salvage (damaged files only) | Rebuilds a fresh DB; regenerates bare `CREATE TABLE` when schema SQL cannot be preserved (drops constraints/views/triggers/defaults/STRICT/generated/PK shape beyond columns); recreates only supported indexes; puts unassignable rows in `lost_and_found(rootpgno,pgno,nfield,id,c0,...)`; refuses WITHOUT ROWID/index-btree storage with a clear message |

## Prerequisites

- Java 21+
- Maven 3.x
- `sqlite3` CLI on `PATH` only if you want to run the `BenchmarkRunner` comparison

## Build

```bash
git clone https://github.com/AyushDocs/AeroSql.git
cd AeroSql
mvn clean package
```

The build produces `target/aerosql.jar`.

## Usage

Run a SQL command against a database file:

```bash
java -jar target/aerosql.jar demo.db "CREATE TABLE users (id INTEGER, name TEXT);"
java -jar target/aerosql.jar demo.db "INSERT INTO users VALUES (1, 'alice'), (2, 'bob');"
java -jar target/aerosql.jar demo.db "SELECT * FROM users WHERE id = 1;"
```

Start the REPL:

```bash
java -jar target/aerosql.jar demo.db
```

Useful REPL/meta commands:

```text
.dbinfo              # database/page header info
.tables              # list tables
.schema [name]       # show schema
.btree [table]       # inspect B-tree pages for a table
.recover <out.db>    # write a recovered copy
.exit                # quit
```

You can also use the Makefile:

```bash
make build
make run ARGS="demo.db .dbinfo"
make test
```

### Minimal tutorial mode (frozen contract)

The project also keeps a small fixed-schema mode used by tests (see [`docs/REQUIREMENTS.md`](docs/REQUIREMENTS.md)):

```console
$ java -jar target/aerosql.jar demo.db
aerosql> insert 1 alice alice@example.com
1 row inserted into users
aerosql> select
... table with id / username / email ...
aerosql> .btree users
users (root page 2):
Page 2 [LEAF_TABLE] cells=1
  rowid=1 columns=[1, alice, alice@example.com]
aerosql> .exit
```

Validation: positive integer ID, username ≤ 32 chars, email ≤ 255 chars, duplicate IDs rejected. Rows persist across restarts and are readable by the standard `sqlite3` CLI.

## SQLite file compatibility

AeroSQL writes SQLite-format database files for the supported subset. A basic interoperability check with the standard `sqlite3` CLI:

```bash
java -jar target/aerosql.jar sample.db "CREATE TABLE users (id INTEGER, name TEXT);"
java -jar target/aerosql.jar sample.db "INSERT INTO users VALUES (1, 'alice');"

sqlite3 sample.db "SELECT * FROM users;"
# 1|alice

sqlite3 sample.db "PRAGMA integrity_check;"
# ok
```

Notes: AeroSQL emits a 100-byte SQLite header (page size, change counter, schema format 4, UTF-8 text encoding) and stores schema in `sqlite_master` on page 1. Compatibility is limited to the features listed above; run `PRAGMA integrity_check;` when validating files produced by AeroSQL.

Compatibility is tested in CI against the real `sqlite3` binary (`.github/workflows/build.yml` installs it and runs the suite with `REQUIRE_SQLITE3=true`; locally the tests skip with a message when `sqlite3` is not on `PATH`). `src/test/java/personal/projects/sqlite/CompatibilityTest.java` checks exactly:

- AeroSQL-written files with multiple tables, INTEGER/REAL/TEXT/BLOB/NULL values, a `CREATE INDEX`, overflow values (5,000 / 50,000-byte TEXT, 100,000-byte BLOB) and 3,000 rows: `PRAGMA integrity_check` must be exactly `ok` in sqlite3, plus full dump comparison (row counts, contents, types, indexed lookups).
- sqlite3-written files read back by AeroSQL with exact row contents, including overflow payloads and BLOBs.
- Cross-inserts: sqlite3 inserts into an AeroSQL-written file (and vice versa) and the other engine reads the new rows.
- Page sizes, read direction only: sqlite3-written 512/1024/8192/65536-byte-page files read exactly in AeroSQL. AeroSQL itself writes only 4096-byte pages.

Not checked: SQL features outside AeroSQL's subset (see limitations), auto-vacuum files, and BLOB literals through AeroSQL SQL (the parser does not accept `X'..'`; in tests AeroSQL-written BLOBs go through the writer API).

## Recovering malformed databases

Recovery writes a **new** file and never modifies the original:

```bash
java -jar target/aerosql.jar --recover broken.db
# or
java -jar target/aerosql.jar --recover broken.db repaired.db
```

Interactive form:

```bash
java -jar target/aerosql.jar some.db ".recover repaired.db"
```

Recovery attempts to:

- restore the SQLite magic string, page size, and header counters (a valid header page size is trusted as-is; inference is only a fallback for unreadable headers, and the real file size caps the page count);
- rebuild the `sqlite_master` page from intact schema records when the B-tree header is damaged, or initialize an empty schema when nothing is salvageable;
- validate the repaired file structurally (every b-tree/overflow/freelist page accounted for); if validation fails, salvage surviving rows table by table — skipping unreadable pages, subtrees and overflow chains — into a freshly built database, rebuild indexes from the salvaged rows, and report per-table rows recovered/skipped and pages skipped;
- report recovered page/table/index/row counts and warnings.

The output file passes `PRAGMA integrity_check` in the standard `sqlite3` CLI in every measured case below: when neither the fast path nor salvage can validate, an empty (valid) database is written and a warning is reported instead of a corrupt file. Seeded fuzz evidence (500 random corruptions per seed — byte flips, zeroed ranges, truncations, header damage — on a database with overflow chains and an index; recovery must finish within 10s, never throw unchecked, keep the input byte-identical, and produce output passing `integrity_check`): seeds `987654321`, `20261225`, `424242`, `777001` each completed 500/500 cases with **0 failures** (fully recovered / partial / empty-valid per seed: 302/187/11, 299/197/4, 302/185/13, 297/188/15 — "fully" = all 1,103 original rows recovered, "partial" = some rows, "empty-valid" = valid empty database). The same 4×500 corrupted files through the normal reader either succeed or fail with `DatabaseCorruptionException` (page + reason) / a failed command result — never an unchecked exception, hang or crash. The fuzz suite is `RecoveryFuzzTest` (50 cases by default, `FUZZ_CASES=500` for full runs; scheduled weekly in `.github/workflows/fuzz.yml`).

Example report shape (actual values depend on the input):

```text
Recovered broken.db -> broken.db.recovered
page size: 4096, pages: 132, tables: 3, indexes: 1, rows: 11001
```

If a database cannot be opened normally, AeroSQL prints the exact `--recover` command to run.

Measured results on a fixed corruption set (3 tables, 1 index, 11,001 rows including one 20,000-byte overflow BLOB; full method and per-table counts in [`docs/RECOVERY.md`](docs/RECOVERY.md), regenerated by `python3 bench/recovery_evidence.py`). Damaged leaf/overflow contents are not repaired in place: AeroSQL salvage drops rows it cannot read back (sqlite3 `.recover` keeps some of them with corrupted contents, noted below):

| Damage | AeroSQL rows recovered (contents matched) | AeroSQL `integrity_check` | `sqlite3 .recover` rows (matched) | sqlite3 `integrity_check` |
|---|---|---|---|---|
| Magic overwritten; page size zeroed; page size invalid; header fully zeroed | 11,001 / 11,001 | `ok` | 11,001 / 11,001 | `ok` |
| `sqlite_master` b-tree header byte zeroed | 11,001 / 11,001 | `ok` | 0 named; 15,001 in `lost_and_found` (11,001 matched) | `ok` (empty) |
| File truncated at 25% of pages | 2,021 (alpha only) | `ok` | 2,021 (alpha only) | `ok` |
| File truncated at 50% of pages | 4,364 (alpha only) | `ok` | 4,364 (alpha only) | `ok` |
| File truncated at 90% of pages | 10,000 (gamma lost) | `ok` | 10,000 (gamma lost) | `ok` |
| One alpha leaf page damaged (seeded) | 10,997 (5,995 matched, 1 altered, 4 missing in alpha) | `ok` | identical | `ok` |
| Overflow chain damaged / first overflow page zeroed | 11,000 (overflow row dropped, counted missing) | `ok` | 11,001 present (11,000 matched, overflow row altered) | `ok` |

The sqlite3 comparison used a locally built sqlite3 3.45.1 (official amalgamation, `-DSQLITE_ENABLE_DBPAGE_VTAB -DSQLITE_ENABLE_DBSTAT_VTAB -DSQLITE_THREADSAFE=0`); the stock binary on that machine has no dbpage vtab and its `.recover` fails immediately. Point the script at any sqlite3 build with `SQLITE3_BIN=/path/to/sqlite3 python3 bench/recovery_evidence.py`. In all cases the damaged input file was verified byte-identical (SHA-256) after both recovery attempts.

## Architecture (high level)

```text
SQL text / REPL command
        |
      Lexer -> SqlParser -> Statement/Expr AST
        |
   CommandRegistry (ServiceLoader) dispatch
        |
     Command (Create/Insert/Select/Update/Delete/Drop/...)
        |
      Database facade
      /            \
 BTreeReader      BTreeWriter
      \            /
       PageAccess / MappedByteBuffer-backed SQLite file
```

Main code areas:

- `src/main/java/personal/projects/sqlite/parser/` — lexer, parser, AST.
- `src/main/java/personal/projects/sqlite/commands/` — SQL/meta commands.
- `src/main/java/personal/projects/sqlite/entities/` — B-tree read/write, record codec, page access.
- `src/main/java/personal/projects/sqlite/execution/` — REPL/script execution modes.
- `src/main/java/personal/projects/sqlite/recovery/` — salvage/recovery logic.
- `src/main/java/personal/projects/sqlite/benchmark/` — benchmark runner.

## Design notes

The code uses a few explicit patterns where they keep dispatch/parsing extensible:

| Pattern | Where | Purpose |
|---|---|---|
| Command + registry | `Command` / `CommandRegistry` / `Database.execute(...)` | Dispatch statements/commands without branching in the engine core |
| Visitor | `Expr` / `ExprVisitor` (`ExprEvaluator`) | Evaluate/filter/project expressions over AST nodes |
| Builder | `SelectStatement.builder()` | Construct the SELECT statement with optional clauses |
| Facade | `Database`, `BTreeWriter` | Keep file/B-tree internals behind a small API |
| Adapter | `SegmentReader` | Adapts `ByteBuffer` reads for B-tree parsing |

## What was hard

- **Overflow pages (read/write).** Table and index payloads can spill across overflow chains; the writer/reader must agree on local/overflow sizing and cap payloads. Proved by `BTreeWriterTest` / overflow cases in `DatabaseRecoveryTest`; real bug caught: overflow-chain read path had to reject broken/cyclic/out-of-range next pointers (would otherwise misread or loop) — fixed by typed `DatabaseCorruptionException` with page/reason (`git log`: `298bef5`, `dfcfa69`).
- **Freelist durability.** Page reuse must not corrupt live data. Proved by `DatabaseRecoveryTest`/writer tests and the crash-safety note in code; real bug caught: freelist trunk/header not written through on allocation/release, and a freed page could be reused before the freelist state was persisted (`ffa643b`, `baea0ea`).
- **B-tree split/index bugs.** Interior/leaf splits and index maintenance had off-by-one/ordering failures. Proved by `BTreeWriterTest` and `ParserIntegrationTest`; real bugs caught during the split/B-tree refactor and index build path (`dfcfa69`, `298bef5` series) surfaced by invariant/integrity checks.
- **Recovery (page-size inference, salvage/lost_and_found).** Damaged headers make page size ambiguous; schema may be unreadable while data pages are intact. Proved by `RecoveryFuzzTest` (seeded corruptions + real `sqlite3` `PRAGMA integrity_check`) and `recovery_evidence.py`/`RecoveryYieldHarness`; real bugs caught: wrong page-size scoring on header-damaged DBs mis-decoded cells (fixed by plausible-page-count scoring, `59fbf63`); silent row loss in lost_and_found grouping by rowid collision (fixed by SQLite-layout lost_and_found, `3939152`); healthy files rewritten by recover and unsupported storage salvaged as empty (fixed `4061b85`).
- **Fuzz and differential testing.** Seeded corruption + real `sqlite3` comparison found reader/salvage edge cases. Proved by `RecoveryFuzzTest` (default/noIndex/page-1024/deep-50k bases, old+new seeds) and `bench/recovery_evidence.py`; real bugs caught: row-width/schema-shape corruption surfaced as unchecked exception (`6ecb90f`), and wrong-corruption classification for WITHOUT ROWID/generated/auto-index forms (`be1e604`).

## Benchmarks

Benchmarks are directional, not resume claims. AeroSQL is slower than SQLite; the useful question is how much, where, and whether indexed lookups scale like an index lookup rather than a scan.

### Small harness (CLI comparison)

`BenchmarkRunner` compares the `sqlite3` CLI against AeroSQL on the same workload (CREATE TABLE + bulk INSERT + SELECT *, plus indexed point lookups). The SQLite side runs with `PRAGMA journal_mode=MEMORY; PRAGMA synchronous=OFF;` to match AeroSQL's no-fsync writes.

Important caveats:

- The indexed-lookup row in this harness times `sqlite3` **process startup per batch**; AeroSQL runs in-process. This makes the lookup comparison unfair to the absolute gap (it understates how much faster SQLite's engine is). The 100K/1M section below uses a fairer in-process JDBC comparison.
- The small run below is a local manual run (not pinned to a specific machine/JDK in this table). Reproduce with the command shown; the 100K/1M section records machine/JDK/SQLite versions.
- Bulk insert cost is O(n^2) overall in this range because AeroSQL does an O(n) `nextRowId` scan per row (a full root-to-leaf descent to find the max rowid) on every insert. The AeroSQL/SQLite ratio therefore grows with table size (it is not a constant factor). The SELECT * ratio also grows over this range; it has not been fully profiled.

```bash
make bench ARGS="bench --runs=3 --rows=500,1000,5000,10000 --lookups=1000 --csv=bench/results.csv"
```

Local run (Dec 2026, `--runs=3 --lookups=1000`, medians, 2 row sizes shown):

| rows | bulk insert ratio | SELECT * ratio | indexed lookup ratio (CLI batch, includes sqlite3 startup) |
|---:|---:|---:|---:|
| 500 | 9.6× slower | 11.7× slower | 5.7× slower |
| 5,000 | 14.9× slower | 37.3× slower | 5.1× slower |

Do not treat these ratios as stable performance claims; they are a local snapshot with known measurement bias.

### Indexed point lookups at 100K / 1M rows (documented, in-process)

This measurement is the evidence for indexed-lookup scaling. Raw per-batch numbers: [`bench_results.csv`](bench_results.csv). Harness: [`bench/BenchHarness.java`](bench/BenchHarness.java), DB builder: [`bench/build_databases.py`](bench/build_databases.py) (measurement only — no engine code was changed).

**Method.** Benchmark tables were built by Python's `sqlite3` module (real SQLite 3.45.1), not by AeroSQL (see `bench/build_databases.py`): `t(id INTEGER PRIMARY KEY, k INTEGER, payload TEXT)`, `k = Random(42).randrange(N)` per row, `payload = "payload-%08d"`, one transaction, then `CREATE INDEX idx_k ON t(k)`; `PRAGMA integrity_check` → `ok` (page size 4096; 986 pages at 100K, 10038 at 1M). No-index copies (`bench_*_noidx.db`, index dropped + `VACUUM`) give the scan cells. Lookup keys: `Random(20261221)` sample of 1000 existing `k` values, identical list for both engines. Correctness first: AeroSQL vs SQLite row sets matched on 100 random lookups at both sizes (and file MD5s were unchanged by AeroSQL reads). Index use was proved with temporary `AtomicLong` counters in `SelectCommand`/`BTreeReader` (indexed DBs: 10/10 lookups took an index plan and `prunedExact`, 30 index pages visited per 10 lookups, at both sizes; no-index copies: 10/10 full scans, 0 pruned calls) — the counters were removed before timing (`git diff src/` clean, all tests pass). Timing is in-process in one JVM per size: AeroSQL via `SqlParser.parse` + `Database.execute` per lookup (database opened once per cell, result string consumed by a sink checksum, no stdout printing); SQLite via sqlite-jdbc 3.47.2.0 (bundled SQLite 3.47.2) with a reused `PreparedStatement`. Per cell: 2 warmup batches discarded, then 7 timed batches — 1,000 lookups/batch indexed, 20/batch for the full scan (first 20 keys); median/min/max over the 7. All timed batches ran with the DB files in the OS page cache (4 MB / 41 MB; a cold-cache run was not done — `drop_caches` needs root). Machine: Intel Core i7-10510U (4 cores / 8 threads), 15.7 GiB RAM, Ubuntu 24.04.5 LTS (kernel 7.0.0-44), OpenJDK 21.0.13.1, JVM flags `-Xms256m -Xmx2g`, desktop machine with background load present.

```bash
python3 bench/build_databases.py
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
mvn -o clean package -DskipTests
CP="target/aerosql.jar:$HOME/.m2/repository/org/xerial/sqlite-jdbc/3.47.2.0/sqlite-jdbc-3.47.2.0.jar:$HOME/.m2/repository/org/slf4j/slf4j-api/2.0.17/slf4j-api-2.0.17.jar"
javac -cp "$CP" -d bench/classes bench/BenchHarness.java
java -cp "bench/classes:$CP" BenchHarness verify bench_100k.db bench/keys_100k.txt 100
java -cp "bench/classes:$CP" BenchHarness verify bench_1m.db  bench/keys_1m.txt 100
java -Xms256m -Xmx2g -cp "bench/classes:$CP" BenchHarness measure 100K bench_100k.db bench_100k_noidx.db bench/keys_100k.txt bench/results_100k.csv
java -Xms256m -Xmx2g -cp "bench/classes:$CP" BenchHarness measure 1M   bench_1m.db   bench_1m_noidx.db   bench/keys_1m.txt   bench/results_1m.csv
```

| Size | AeroSQL indexed | SQLite indexed | AeroSQL full scan |
|---|---:|---:|---:|
| 100K | 188.7 [157.5-265.0] us | 13.7 [11.6-15.7] us | 26909.5 [26615.9-28630.1] us |
| 1M | 223.9 [153.2-354.4] us | 16.4 [13.2-22.1] us | 518954.4 [513702.6-941010.7] us |

(Microseconds per lookup, median [min-max] over 7 timed batches.)

What this supports:

- AeroSQL's indexed path is much faster than its own full scan on the same predicate (~143× at 100K, ~2318× at 1M).
- AeroSQL indexed median grows 188.7 -> 223.9 us from 100K to 1M while the full scan grows ~19×, which is consistent with an index lookup rather than a scan.
- AeroSQL is still ~13.6× slower than SQLite's in-process prepared-statement lookup in this measurement.

What this does **not** support:

- Any claim of parity with SQLite.
- A stable headline/resume latency number (variance is high on this machine; see anomalies).

**Anomalies / limits of this run:** variance across the 7 batches exceeds 20% in five of six cells (AeroSQL indexed spread is 57% at 100K and 90% at 1M; batch 2 spikes at both sizes and later batches trend down, suggesting 2 warmup batches may not fully warm this laptop CPU, whose scaling governor was in powersave). The 1M full-scan batches 5-7 jumped to ~898/941/640 ms per scan after four stable ~514-519 ms batches (unexplained; possibly GC pressure or throttling — the median is unaffected). Keys are uniform-random integers repeated identically every batch, all runs are warm-page-cache on one machine with other desktop processes present, and the SQLite side reuses a prepared statement while AeroSQL re-parses and formats a console table per lookup — that asymmetry is part of AeroSQL's real per-query cost today.

## Testing

```bash
make test
# or
mvn test
```

CI runs the test suite on pushes/PRs and checks JaCoCo line coverage (`.github/workflows/build.yml`).

## Contributing

Small, focused fixes are welcome. Run `mvn -o test` (JDK 21) before and after changes.
If you change behavior, include or update a test. Report only measured results (no estimated numbers).

## License

[LICENSE](LICENSE) (MIT)

---
Built as a deep dive into SQLite file format and database internals.
