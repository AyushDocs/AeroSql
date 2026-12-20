# AeroSQL — Frozen Requirements (v1.0)

Status: **FROZEN** on 2026-12-20. Breaking changes to §1 require a major version
bump. §2 is the implemented surface frozen as-is; new features go in §4.

AeroSQL is a from-scratch, SQLite-file-compatible database engine in Java 21.
It writes real SQLite database files readable (and writable) by the standard
`sqlite3` CLI.

## 1. Minimal guaranteed contract (tutorial mode)

These commands must always work, in any execution mode (interactive REPL,
piped stdin, or single command-line invocation). They operate on an implicit
table `users (id INTEGER, username TEXT, email TEXT)`, created automatically
by the first `insert`.

| Command | Behaviour |
|---|---|
| `insert <id> <username> <email>` | Insert one row into `users`. See validation below. |
| `select` | Return every row in `users` (`id`, `username`, `email`), no filtering. Empty/missing table prints `Empty set.` |
| `.btree` | Print the B-tree page structure of `sqlite_master` and every table. |
| `.btree <table>` | Print the B-tree page structure of one table. Unknown table is an error. |
| `.exit` / `.quit` | Flush, close the database, and terminate. Also honoured by the REPLs. |

### Validation rules for `insert`

| Field | Rule | Error |
|---|---|---|
| `id` | Positive integer (`> 0`); becomes the row's rowid | `ID must be a positive integer` |
| `username` | 1–32 characters | `Username exceeds maximum length of 32 characters` |
| `email` | 1–255 characters | `Email exceeds maximum length of 255 characters` |
| duplicate `id` | Rejected; existing row is kept | `Duplicate ID: <id>` |

Example session:

```console
$ java -jar target/aerosql.jar demo.db
aerosql> insert 1 alice alice@example.com
1 row inserted into users
aerosql> insert 1 alice alice@example.com
Error: Duplicate ID: 1
aerosql> select
┌────┬──────────┬─────────────────────┐
...
aerosql> .btree users
users (root page 2):
Page 2 [LEAF_TABLE] cells=1
  rowid=1 columns=[1, alice, alice@example.com]
aerosql> .exit
```

Persistence acceptance: rows written by `insert` survive `.exit`/process exit
and a later reopen of the same file (verified by test).

## 2. Extended SQL surface (implemented, frozen)

Full grammar in [`SQL_GRAMMAR.md`](SQL_GRAMMAR.md). Summary:

- `CREATE TABLE [IF NOT EXISTS]`, `CREATE [UNIQUE] INDEX [IF NOT EXISTS]`
- `INSERT INTO ... VALUES (...), (...)` (multi-row, optional column list)
- `SELECT [DISTINCT] ... FROM ... [WHERE ...] [ORDER BY ...] [LIMIT/OFFSET]`
  with `AND/OR/NOT`, comparisons, `IS [NOT] NULL`, `[NOT] LIKE`,
  `[NOT] IN (...)`, `[NOT] BETWEEN ... AND ...`, parentheses
- `UPDATE ... SET ... [WHERE ...]`, `DELETE FROM ... [WHERE ...]`
- `DROP TABLE|INDEX [IF EXISTS]`
- Meta-commands: `.tables`, `.indices`, `.dbinfo`, `.recover`, `.btree`,
  `.exit`, `.quit`
- `java -jar aerosql.jar --recover <db> [output]` — repairs a malformed
  database into a **new** file; the original is never modified.

## 3. Storage guarantees

- Spec-compliant 100-byte SQLite header (page size, change counter, schema
  format 4, UTF-8); schema lives in the `sqlite_master` B-tree on page 1.
- `sqlite3 demo.db "SELECT ..."` and `PRAGMA integrity_check` pass on files
  written by AeroSQL, and vice-versa.
- Default page size 4096. Databases are capped by the 2 GiB `ByteBuffer`
  memory-mapping limit; exceeding it is a hard error, not corruption.

## 4. Non-goals (v1.0)

Transactions/WAL/journaling, joins, subqueries, `ALTER TABLE`, triggers,
views, concurrent writers, and SQL syntax beyond §2. The engine is
single-process, single-writer by design.

## 5. Known limitations / tech debt (reviewed 2026-12-20)

Deliberately not fixed in the freeze; tracked for later:

- A fresh reader/writer pair is created per statement in `Database.execute`;
  if a write re-maps the file mid-command, a reader captured earlier in that
  command can go stale.
- `AeroSQL.runCommand` falls back from SQL parsing to legacy dispatch by
  swallowing `SqlParseException`, so malformed SQL can surface as a confusing
  "unknown command" error.
- Performance (measured, see README Benchmarking): ~5–6× slower than the
  `sqlite3` CLI on indexed point lookups and ~10–15× on bulk insert. Causes:
  no prepared-statement or schema cache (re-parse + `sqlite_master` scan per
  statement), fresh reader/writer allocation per statement, console-table
  formatting on the result path, and an O(n) `nextRowId` scan per insert
  (O(n²) bulk load). Indexed equality itself is a pruned B-tree descent, so
  the gap is constant-factor, not algorithmic.
- `dashboard/CLIDashboard` is unused dead code (never instantiated).
- `src/main/resources/aerosql.properties` is unused.
- Fixed in this freeze: mutable enum-singleton `CommandResult` (now an
  immutable record), public `Database` fields (now private fluent getters),
  the 919-line `BTreeWriter` (now an 81-line facade over `TableBTree`,
  `IndexBTree`, `RecordCodec`, and shared `PageAccess`), duplicated leaf
  decoding in `BTreeReader` (now one `readTableLeafRows` path, serial-type
  sizing shared via `RecordCodec`),
  naive `;` splitting in piped/single modes (string literals containing `;`
  broke), polluted piped stdout, hard-coded `JAVA_HOME` in the `Makefile`,
  and an undefined `${dir}` assembly output directory in `pom.xml`.

## 6. Acceptance checklist

```bash
mvn test                                   # 107 tests, offline-friendly
make bench ARGS="bench --csv=bench/results.csv"
java -jar target/aerosql.jar demo.db "insert 1 alice alice@example.com"
java -jar target/aerosql.jar demo.db select
java -jar target/aerosql.jar demo.db .btree users
sqlite3 demo.db "SELECT * FROM users;"     # interop check
```
