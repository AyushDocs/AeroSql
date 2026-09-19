# AeroSQL Learning Log

This document tracks the advanced architectural and low-level binary concepts implemented during the development of the AeroSQL Database Engine.

## 1. Low-Level Binary Handling (java.nio)

> **Note:** The engine originally used the Panama Foreign Function & Memory API (`MemorySegment`, `ValueLayout`, `Arena`). Because those remained preview-only for too long, we moved to the stable `java.nio` API (`MappedByteBuffer`, `ByteBuffer`, `ByteOrder`). The concepts below survive in `ByteBuffer` form.

### Sign Extension & Masking (`& 0xFF`)
In Java, all primitives are signed. When a 8-bit `byte` (e.g., `0xFF` or -1) is converted to a 32-bit `int`, Java performs **sign extension**, resulting in `0xFFFFFFFF` (-1). 
*   **The Fix:** Using `& 0xFF` masks the upper bits, forcing Java to treat the byte as an unsigned value (`255`). This is essential for reading binary offsets and lengths accurately (e.g., `SegmentReader.readByte()` masks after `get()`).

### Unaligned Access (`ByteBuffer` absolute reads)
CPUs prefer reading data on "natural boundaries" (e.g., a 4-byte `int` at a multiple of 4). However, binary formats like SQLite pack data tightly to save space, often starting fields at "unaligned" offsets.
*   **The Fix:** `ByteBuffer`'s absolute reads (`getShort(int)`, `getInt(int)`, `getLong(int)`) handle unaligned offsets portably. The old Panama approach required `MemoryLayout.withByteAlignment(1)` — with `java.nio` that's no longer needed.

### Endianness (`ByteOrder.BIG_ENDIAN`)
Files written on one CPU (e.g., Big Endian) must be readable on another (e.g., Little Endian). SQLite uses **Big Endian** (Most Significant Byte first).
*   **The Fix:** Calling `.order(ByteOrder.BIG_ENDIAN)` on every mapped/wrapped buffer ensures that the engine correctly reconstructs integers regardless of the host machine's native architecture.

## 2. Memory Management & Performance

### Zero-Copy Memory Mapping (`MMap`)
Traditional Java I/O requires copying data from the disk/kernel into a `byte[]` on the JVM heap. For large databases, this causes high GC pressure and redundant memory movement.
*   **The Fix:** Using `FileChannel.map(READ_WRITE, 0, size)` to create a `MappedByteBuffer` directly from the OS page cache.
*   **The Result:** 
    *   **Zero-Copy:** No intermediate byte array allocations.
    *   **Scale:** Can handle multi-gigabyte files without increasing JVM heap consumption.
    *   **Headroom:** `Database.open()` maps `size + HEADROOM_PAGES * pageSize` bytes so pages can be allocated without remapping mid-command; `close()` truncates the file back to the real page count.

## 3. Architectural Principles

### Open-Closed Principle (OCP) via Pluggable Discovery
To avoid modifying the core `CommandRegistry` every time a new command is added, we implemented a **Pluggable Architecture** using the `java.util.ServiceLoader` API.
*   **The Result:** The registry is "Closed for Modification" (we never touch the code) but "Open for Extension" (new commands are discovered automatically via `META-INF/services`).

### Metadata-Driven Design (then Abandoned)
Hardcoding offsets for file headers makes code brittle — so we first moved the SQLite header specification into an external file (`sqlite_header.spec`) and had a `DynamicLayoutFactory` build a `MemoryLayout` from it at runtime.
*   **The Lesson:** The indirection cost more than it saved: `DynamicLayoutFactory` was deleted, and `DatabaseHeaderParser` now uses a **fixed, documented offset table** (matching `sqlite_header.spec`) over a big-endian `ByteBuffer`. The spec file survives as executable documentation. "Adapt to format changes without recompilation" was over-engineering for a stable file format.

### Static Factory & Single Initialization
Instead of using a complex constructor that performs I/O, we moved initialization to a `static Database open(path)` method.
*   **The Practical Win:** This ensured **Single Initialization**—the database is either fully opened and validated or not created at all. It prevents "half-initialized" objects and practically applies the **Factory Pattern** to keep construction clean and predictable.

### Resource Lifecycle Management (`AutoCloseable`)
Memory-mapped files are powerful but can lead to file locks and memory leaks if not unmapped correctly.
*   **The Fix:** `Database` implements `AutoCloseable`. `close()` truncates the mapped file to the real page count and closes the `FileChannel`. The earlier Panama design used an `Arena` for explicit unmapping; with `MappedByteBuffer` the OS frees the mapping when the buffer is garbage-collected.
*   **The Result:** Using `try-with-resources` guarantees the database file is properly close-able after the command executes, even if an exception occurs.

### Lazy Loading & Scalability
A naive database engine reads the entire schema into memory at startup. This fails for databases with thousands of tables.
*   **The Fix:** We moved schema parsing into the `.tables` command itself, using an on-demand **B-Tree Traversal** engine.
*   **The Result:** 
    *   **Instant Startup:** The `Database.open()` call is now $O(1)$ regardless of database size.
    *   **Scalability:** The engine only "touches" the pages it needs to answer a specific query, making it highly efficient for massive datasets.

### Session Pattern (Connection-style APIs)
Instead of forcing the application to manage command contexts, we moved execution into the `Database` class itself via `db.execute(command)`.
*   **The Practical Win:** This mimics professional SQL drivers. The `Database` object acts as a **Session**, encapsulating all the state needed for a command to run, leading to cleaner and more intuitive usage in the main application loop.

## 4. Modern Java Features (21+)
*   **Records:** Used for immutable data carriers like `CommandResult` and `QueryTask`. Note: `CommandContext` started as a record but became a mutable class once the command pipeline needed to thread mutable state through it.
*   **Sealed Interfaces:** Used in `HeaderValue` to create a strictly defined type hierarchy.
    *   **Constraint:** Limits which classes can implement an interface, creating a closed domain model.
    *   **Exhaustiveness:** Enables the compiler to verify that all possible types are handled in `switch` expressions, eliminating the need for brittle `default` cases.
*   **Pattern Matching for Switch:** Used in the `DatabaseHeaderParser` to handle heterogeneous layouts cleanly and without casting.
*   **Virtual Threads (`Executors.newVirtualThreadPerTaskExecutor`):** Used for concurrent query execution, batch queries, and parallel page fetching. The earlier `StructuredTaskScope` design was dropped because it remains a **preview API on JDK 26** (JEP 525, sixth preview) and lost its constructor-based API in JDK 25.

## 5. Lessons from the "Endianness Trap"
During the implementation of `DatabaseHeaderParser`, we encountered a critical bug where `pageSize` was read as **16** instead of **4096**.
*   **The Cause:** Relying on the buffer's default byte order (Little-Endian on x86) to read Big-Endian SQLite files.
*   **The Fix:** Explicitly calling `.order(ByteOrder.BIG_ENDIAN)` on every `ByteBuffer` and using absolute big-endian reads throughout (`getShort(int)`, `getInt(int)`, `getLong(int)`).
*   **The Learning:** When working at the byte level, the "defaults" of the host machine can be your biggest enemy. Always define explicit Byte Orders.

## 6. CLI Aesthetics & ANSI Magic
To make the engine feel like a professional tool, we implemented a custom `ConsoleTable` using **ANSI Escape Sequences**.
*   **What they are:** Non-printable char sequences (e.g., `\u001B[36m`) that control terminal behavior.
*   **How they work:**
    *   `\u001B[`: The "Escape" signal.
    *   `36m`: Instruction to change foreground color to Cyan.
    *   `0m`: The "Reset" code to return to standard formatting.
*   **Box Drawing:** We used Unicode characters (`┌`, `─`, `┼`) instead of simple dashes. This significantly improves readability and creates a "premium" feel.
*   **Regex Metadata:** We used `java.util.regex` to extract column names from the `CREATE TABLE` SQL strings stored in the schema, allowing for dynamic headers.
