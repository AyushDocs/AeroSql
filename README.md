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
- **Virtual Threads**: Concurrent query execution and page fetching via `Executors.newVirtualThreadPerTaskExecutor()`.
- **Parallel Sub-Queries**: Batch/parallel execution with cancellation-on-failure semantics.
- **Performance Benchmarking**: `BenchmarkRunner` compares classic `sqlite3` CLI against AeroSQL on identical CREATE/INSERT/SELECT workloads.
- **SQL Parser**: Hand-written recursive-descent parser for CREATE/SELECT/INSERT/UPDATE/DELETE/DROP, documented in [`SQL_GRAMMAR.md`](SQL_GRAMMAR.md) and the `SqlParser` javadoc (WHERE, ORDER BY, LIMIT/OFFSET, DISTINCT, IN/BETWEEN, multi-row VALUES).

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

## 🧪 Testing

```bash
make test          # = mvn test (88 tests, offline-friendly)
```

Coverage (opt-in, used by CI):

```bash
mvn -B -Pcoverage test   # runs tests and writes target/site/jacoco/
```

## 🏗️ Project Structure

- `src/main/java`: Core logic for database parsing and SQL handling.
- `src/main/resources`: Configuration files and resources (incl. `sqlite_header.spec`, the header-offset reference).
- `pom.xml`: Dependency management and build configuration.

## 📊 Benchmarking

Compare classic SQLite against AeroSQL on the same workload (CREATE TABLE + bulk INSERT + SELECT *):

```bash
mvn package -DskipTests
java -cp target/classes personal.projects.sqlite.benchmark.BenchmarkRunner [dir]
```

The runner drives the `sqlite3` CLI (executable must be on `$PATH`) and AeroSQL through the public `AeroSQL` API, reporting median timings over multiple runs.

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

## 🤝 Contributing

Contributions are what make the open-source community such an amazing place to learn, inspire, and create. Any contributions you make are **greatly appreciated**.

Please see [CONTRIBUTING.md](CONTRIBUTING.md) for more details.

## 🛡️ Security

If you find any security vulnerabilities, please refer to our [Security Policy](SECURITY.md).

## 📄 License

Distributed under the MIT License. See [LICENSE](LICENSE) for more information.

---
*Built as part of a deep dive into database internals.*
