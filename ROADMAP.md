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
*This roadmap is designed to demonstrate deep systems-level Java expertise and awareness of modern AI infrastructure trends.*
