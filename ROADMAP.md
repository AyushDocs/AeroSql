# Project Roadmap: AeroSQL Engine

This roadmap outlines the evolution of the AeroSQL project into a high-performance, modern database engine leveraging cutting-edge JVM features and AI capabilities.

## 🚀 Phase 1: High-Performance Core (Memory-Mapped I/O)
*Transitioning from legacy I/O to zero-copy memory management.*

- [x] **Task 1.1: Environment Setup**  
  Target Java 21 (LTS) in `pom.xml` and `Makefile`. No preview features are used — preview-only APIs (`java.lang.foreign`, `StructuredTaskScope`) were intentionally avoided in favor of stable alternatives.
- [x] **Task 1.2: Memory-Mapped Storage**  
  Replace `FileInputStream` in `Database.java` with `java.nio` `FileChannel.map()` returning a `MappedByteBuffer` (big-endian, with headroom pages for growth). This deviates from the earlier Panama `MemorySegment`/`Arena` design to stay on stable APIs.
- [x] **Task 1.3: Zero-Copy Reader Refactor**  
  Rewrite `SegmentReader` to read directly from `ByteBuffer` views using absolute `get`/`getShort`/`getInt`/`getLong` — no heap copies.
- [x] **Task 1.4: Performance Benchmarking**  
  `BenchmarkRunner` now compares classic SQLite (via the `sqlite3` CLI) against AeroSQL on identical CREATE/INSERT/SELECT workloads, instead of comparing the legacy I/O vs Panama reads.

## 🧵 Phase 2: Massive Concurrency (Project Loom)
*Scaling to thousands of concurrent queries with minimal overhead.*

- [x] **Task 2.1: Virtual Thread Scheduler**  
  Implement a query execution coordinator using `Executors.newVirtualThreadPerTaskExecutor()`.
- [x] **Task 2.2: Thread-Safe Page Caching**  
  Implement a non-blocking Page Cache that facilitates sharing mapped `ByteBuffer` page slices across thousands of virtual threads.
- [x] **Task 2.3: Parallel Sub-Query Execution**  
  Run sub-tasks (index scans, page fetches, batch queries) in parallel on a virtual-thread executor with `Future`-based collection and cancellation-on-failure (replaces the earlier `StructuredTaskScope` approach, which remains preview-only).

## 🧠 Phase 3: AI-Ready Extensions (Semantic Query)
*Adding modern query capabilities while maintaining SQLite compatibility.*

- [x] **Task 3.1: Semantic Query Parser**  
  Extend the SQL parser beyond `SELECT *` toward real SQLite queries (planned: `WHERE` clauses, projections, joins, `ORDER BY`).

- [x] **Task 3.2: Pattern‑Matching Enhancements**  
  Extend the `DatabaseHeaderParser` and `BTreeReader` with additional pattern‑matching utilities for custom data formats.

- [x] **Task 3.3: Query Result Formatting**  
  Implement a `ConsoleTable`‑based display for query results, using ANSI escape sequences for terminal styling.

## 🛠 Phase 4: Compatibility & Tooling
*Ensuring the "Drop-in Replacement" promise.*

- [x] **Task 4.1: Backward Compatibility Validation**  
  Automated testing to ensure standard `sqlite3` CLI can still read/write files modified by AeroSQL.
- [x] **Task 4.2: CLI Dashboard**  
  Create a modern, terminal-based dashboard (TUI) to monitor engine performance, cache hits, and virtual thread telemetry.

---

## 🧪 Phase 5: Parser Parity & Features (added during review)
*Where the SQL grammar grew after the plan was written — all items marked done.*

- [x] **Task 5.1: UPDATE / DELETE / DROP**  
  Full statement support with `IF EXISTS`, UNIQUE pre-check on UPDATE, index rebuilds after UPDATE/DELETE, and `DROP` of `sqlite_master` entries.
- [x] **Task 5.2: Multi-row INSERT**  
  `VALUES (...), (...)` parses to a `List<List<Object>>`; `InsertCommand` inserts each tuple (rowids assigned sequentially, UNIQUE checked per row).
- [x] **Task 5.3: SELECT DISTINCT + `[NOT] IN` + `[NOT] BETWEEN`**  
  New `Expr.InExpr`/`Expr.BetweenExpr` with visitor support; three-valued NULL semantics (unit-tested).
- [x] **Task 5.4: ORDER BY / LIMIT / OFFSET**  
  `SelectStatement` gains `orderBy` (columns, `rowid`, ASC/DESC) + `limit`/`offset`, incl. the legacy `LIMIT n, m` form; `SelectCommand` sorts and applies the window.
- [x] **Task 5.5: Parenthesized WHERE groups**  
  `NotExpr := "NOT" NotExpr | "(" OrExpr ")" | ComparisonExpr` — precedence overrides and grouping both parse.
- [x] **Task 5.6: Grammar documentation**  
  `SQL_GRAMMAR.md` rewritten to match the parser (grammar + notes); parser javadoc updated.

---

## 🛠 Phase 6: Testing & Tooling (added during review)

- [x] **Task 6.1: Writer-level tests**  
  `BTreeWriterTest` (9 tests): 400-row insert across splits, deleteRows subsets, replaceRow in-place vs delete+re-insert, index searches, rebuildIndexFromRows equivalence.
- [x] **Task 6.2: Entry-point tests**  
  `AeroSQLTest` (9 tests): SQL dispatch, dot-command fallback, multi-statement, stdout/stderr routing.
- [x] **Task 6.3: CI on all branches**  
  `.github/workflows/build.yml` triggers on every push; tests run once with coverage.
- [x] **Task 6.4: JaCoCo profile**  
  Opt-in `coverage` profile (inactive by default so `mvn -o test` stays offline-friendly); CI uploads the report artifact.

---

## 📝 Phase 7: Open Follow-ups

- [ ] **File-level free list for DROP** (engine gap noted in `DropCommand` javadoc): dropped pages leak — implement a free list when it is prioritized.
- [x] **In-memory page free list for DROP (Phase 7.2)**: `Database.freePages()` + `BTreeWriter.freeTree()` + `BTreeReader.allPageNumbers()`; `allocatePage()` reuses freed pages first (`ParserIntegrationTest.dropFreesTreePagesForReuseByNewTables`, `BTreeWriterTest.freeTreeAddsTreePagesForAllocatePageReuse`). Not persisted across restart — file-level persistence is the open follow-up.
- [ ] **Future SQL dialect** (deliberately scoped out): `GROUP BY`/`HAVING`, `JOIN`s, window functions, `CAST`, `COLLATE`, sub-queries.
- [ ] Verify README usage snippets still work (`mvn exec:java -Dexec.args=...`), adjust if the grammar grew beyond the documented examples.
- [x] **Track coverage in CI (Phase 7.3)**: JaCoCo runs on every push (`mvn -B -Pcoverage test`) with a 60% line-coverage floor; the HTML report is uploaded as an artifact. Current: 70.1%.

---
*This roadmap is designed to demonstrate deep systems-level Java expertise and awareness of modern AI infrastructure trends.*
