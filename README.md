# SqliteClone

A lightweight Java implementation of a SQLite-compatible database engine, built with a focus on understanding low-level database internals like binary file parsing, B-Trees, and SQL execution.

![Java](https://img.shields.io/badge/Java-21-orange)
![Maven](https://img.shields.io/badge/Maven-3.x-blue)
![License](https://img.shields.io/badge/License-MIT-green)

## 🚀 Features

- **Binary Data Parsing**: Handles SQLite's binary format, including page headers and cell structures.
- **Variable Length Integers**: Robust handling of SQLite's `varint` encoding.
- **Metadata Management**: Reads table schemas and system information from SQLite's internal master table.
- **Memory-Mapped I/O**: Zero-copy reads via `java.nio` `MappedByteBuffer` (a deviation from the Panama `MemorySegment` API, which the engine previously used).
- **Minimal Tutorial Mode**: `insert <id> <username> <email>` / bare `select` / `.btree` / `.exit` with frozen validation rules (see [`REQUIREMENTS.md`](REQUIREMENTS.md)).
- **B-Tree Inspector**: `.btree [table]` prints the page structure (page types, keys, rowids) of any table.
- **Performance Benchmarking**: `BenchmarkRunner` compares classic `sqlite3` CLI against AeroSQL on identical CREATE/INSERT/SELECT workloads.
- **SQL Parser**: Hand-written recursive-descent parser for CREATE/SELECT/INSERT/UPDATE/DELETE/DROP, documented in [`SQL_GRAMMAR.md`](SQL_GRAMMAR.md) (WHERE, ORDER BY, LIMIT/OFFSET, DISTINCT, IN/BETWEEN, multi-row VALUES).
- **Malformed-Database Recovery**: Repairs damaged headers, infers page size, and rebuilds a salvageable `sqlite_master` page into a clean copy.

## 🛠️ Prerequisites

- **Java 21** or higher
- **Maven 3.x**
- Standard Unix environment (Linux/macOS)

## 📦 Installation & Setup

1. Clone the repository:

   ```bash
   git clone https://github.com/AyushDocs/SqliteClone.git
   cd SqliteClone
   ```

2. Build the project:

   ```bash
   mvn clean package
   ```

## 🖥️ Usage

You can run the application using several methods:

### 1. Using Make (Recommended)
The project includes a `Makefile` for a cleaner CLI experience.

```bash
# Build and run
make run ARGS="sample.db .dbinfo"
```

### 2. Using Maven Exec Plugin
Run directly from the source code without manually handling JARS:

```bash
mvn exec:java -Dexec.args="sample.db .dbinfo"
```

`mvn exec:java -Dexec.mainClass=personal.projects.sqlite.Main -Dexec.args="sample.db CREATE TABLE t (id INTEGER, name TEXT); INSERT INTO t VALUES (1, 'hello');"` runs multiple statements in one invocation.

## 🎓 Minimal Mode (frozen spec)

The guaranteed minimal contract from [`REQUIREMENTS.md`](REQUIREMENTS.md) — no schema setup needed:

```console
$ java -jar target/aerosql.jar demo.db
aerosql> insert 1 alice alice@example.com
1 row inserted into users
aerosql> insert 1 alice alice@example.com
Error: Duplicate ID: 1
aerosql> select
... table with id / username / email ...
aerosql> .btree users
users (root page 2):
Page 2 [LEAF_TABLE] cells=1
  rowid=1 columns=[1, alice, alice@example.com]
aerosql> .exit
```

Validation: positive integer ID, username ≤ 32 chars, email ≤ 255 chars, duplicate IDs rejected. Rows persist across restarts and are readable by the standard `sqlite3` CLI.

## 🧪 Testing

```bash
make test          # = mvn test (107 tests, offline-friendly)
```

Coverage (opt-in, used by CI):

```bash
mvn -B -Pcoverage test   # runs tests and writes target/site/jacoco/
```

## 🧩 Design Patterns (findable in the code)

The codebase deliberately uses textbook patterns so it is easy to learn from:

| Pattern | Where | Why it's there |
|---|---|---|
| **Strategy** | `Command` + `CommandRegistry` + `Database.execute(Statement)` | Adding a statement/behavior = new implementation, no edits to the engine core |
| **Visitor + double dispatch** | `Expr` / `ExprVisitor` (`ExprEvaluator`) | One traversal, many behaviors (filters, assignments, row projection) |
| **Builder** | `SelectStatement.builder()` | The statement with many optional clauses |
| **Factory** | `Database.open(path)`, AST node constructors | Controlled construction, one validation point |
| **Facade** | `Database` | One entry point hides registry + reader + writer + file-growth internals |
| **Facade (internal)** | `BTreeWriter` (81 lines) → `TableBTree` / `IndexBTree` / `RecordCodec` sharing `PageAccess` | Table splits, index rebuilds, and record encoding are separate classes behind one synchronized write API |
| **Template Method** | `Command.execute(context, statement)` | Parsed statements override the hook; legacy text path is the default |
| **Adapter** | `SegmentReader` | Adapts `ByteBuffer` reads to a byte-stream interface for the b-tree layer |
| **Singleton** | `CommandRegistry` (`ServiceLoader` + memoized instance) | Discovered once, shared by all entry points |

See `learning.md` for the long-form versions of each.

## 🏗️ Project Structure

- `src/main/java`: Core logic for database parsing and SQL handling.
- `src/main/resources`: Configuration files and resources (incl. `sqlite_header.spec`, the header-offset reference).
- `pom.xml`: Dependency management and build configuration.

## 📊 Benchmarking

Compare classic SQLite against AeroSQL on the same workloads (CREATE TABLE + bulk INSERT + SELECT *, plus indexed point lookups):

```bash
make bench ARGS="bench --runs=5 --rows=500,1000,5000,10000 --lookups=1000 --csv=bench/results.csv"
# or directly:
java -cp target/aerosql.jar personal.projects.sqlite.benchmark.BenchmarkRunner [dir] [--runs=N] [--rows=a,b,c] [--lookups=N] [--csv=path]
```

The runner drives the `sqlite3` CLI (executable must be on `$PATH`) and AeroSQL through the public `AeroSQL` API, reporting median timings over a warmup + N runs, optionally writing CSV for spreadsheets/charts. The indexed-lookup workload times 1,000 equality lookups (`WHERE name = 'row-<key>'`, keys spread across the table) per batch on a table with `CREATE INDEX` on `name`, one session per batch on both sides (the SQLite side therefore includes CLI process startup per batch).

Local run (Dec 2026, `--runs=3 --lookups=1000`, medians):

| rows | bulk insert ratio | SELECT * ratio | indexed lookup ratio |
|---|---|---|---|
| 500 | 9.6× slower | 11.7× slower | 5.7× slower |
| 5,000 | 14.9× slower | 37.3× slower | 5.1× slower |

**Reading these numbers honestly:** AeroSQL is consistently slower than SQLite — expected, and not hidden. SQLite is a 20+ year-old, heavily optimized C engine with a prepared-statement cache and page cache; AeroSQL re-lexes/re-parses every statement, re-resolves the table schema (a `sqlite_master` scan) on every query, allocates fresh reader/writer objects per statement, and formats results through the console table, all from the JVM. Bulk insert additionally pays an O(n) `nextRowId` scan per row (O(n²) overall; tracked in `REQUIREMENTS.md` §5). The gap is constant-factor overhead, not algorithmic: on indexed equality lookups AeroSQL does a genuine pruned B-tree descent (binary-searching separator keys, then descending by rowid), so its per-lookup cost stays flat (~0.2–0.8 ms/lookup incl. noise) as the table grows 10×, where a full scan would scale linearly. No performance figure from this table belongs on a resume; the honest claim is "correct indexed B-tree execution, ~5× off a mature C engine, gap understood and itemized".

## 🔄 SQLite File Compatibility

AeroSQL writes real SQLite database files that the standard `sqlite3` CLI can open,
query, and continue editing (and vice-versa):

```bash
# AeroSQL writes a database...
mvn exec:java -Dexec.args="sample.db CREATE TABLE users (id INTEGER, name TEXT); INSERT INTO users VALUES (1, 'alice');"

# ...and the standard CLI reads it back (schema, rows, integrity all check out)
sqlite3 sample.db "SELECT * FROM users;"
sqlite3 sample.db "PRAGMA integrity_check;"
```
For standard-format interoperability, AeroSQL emits a fully spec-compliant 100-byte
header (page size, change counter, schema format 4, UTF-8 text encoding) and stores
schema in the `sqlite_master` b-tree on page 1, exactly like SQLite does.

## 🩹 Recovering Malformed Databases

AeroSQL can often salvage a database with a damaged header or schema page. Recovery
always writes a **new** file and never touches the original:

```bash
# Write the repaired copy next to the original (default: <database>.recovered)
java -jar target/aerosql.jar --recover broken.db

# Or choose an explicit output path
java -jar target/aerosql.jar --recover broken.db repaired.db
```

The same operation is available as an interactive command:

```bash
java -jar target/aerosql.jar some.db ".recover repaired.db"
```

Recovery will:

- restore the SQLite magic string, page size, and header counters;
- infer the real page size when the header is unreadable;
- rebuild the `sqlite_master` page from intact schema records when the b-tree
  header is damaged, or initialize an empty schema when nothing is salvageable;
- report the recovered page/table/index/row counts and any warnings.

If the database cannot even be opened normally, AeroSQL prints the exact
`--recover` command to run.

## 🤝 Contributing

Contributions are what make the open-source community such an amazing place to learn, inspire, and create. Any contributions you make are **greatly appreciated**.

Please see [CONTRIBUTING.md](CONTRIBUTING.md) for more details.

## 🛡️ Security

If you find any security vulnerabilities, please refer to our [Security Policy](SECURITY.md).

## 📄 License

Distributed under the MIT License. See [LICENSE](LICENSE) for more information.

---
*Built as part of a deep dive into database internals.*
