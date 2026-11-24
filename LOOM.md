# LOOM Video Script — "AeroSQL: A SQLite-Compatible Database Engine in Java"

Record with OBS or the Loom desktop app. Full-screen terminal, mono font, dark theme.
Talking track = what to say. Screen track = what to show/do.

Planned length: ~8–10 minutes.

---

## 0:00 – Cold open (15s)

> "SQLite is the most embedded database in the world, and most of us never think about
> what's actually inside that `.db` file. I built AeroSQL — a database engine in Java
> that writes *real* SQLite files the standard `sqlite3` CLI can open, edit, and pass
> `PRAGMA integrity_check` on."

**Screen:** `tree` of the repo root, then `mvn clean package`.

---

## 0:15 – What this project does (45s)

> "Three things make this interesting:
>
> 1. It reads and writes the on-disk SQLite format directly — pages, varints, b-trees.
> 2. It's pure `java.nio` memory-mapped I/O, zero-copy, no native code, no JNI.
> 3. It's a drop-in: a file I create here can be opened by the real SQLite."

**Screen:**

```bash
git clone https://github.com/AyushDocs/AeroSql.git
cd SqliteClone
make build            # or: mvn clean package
```

---

## 0:45 – Walkthrough: the 100-byte file header

> "Open a database and the first thing we hit is the file header — 100 bytes that
> describe everything about it: page size, schema format, text encoding. This is the
> contract the whole engine lives by."

**Open file:** `src/main/java/personal/projects/sqlite/entities/Database.java`
Point at:

- `initFreshHeader(...)` — writes the magic bytes, page size at offset 16, schema format **4**,
  text encoding **1** (UTF-8), SQLite version `3045001`.
- `open(...)` — maps the file `READ_WRITE` with headroom pages so the db can grow.

> "Notice: this isn't just *our* layout. Format 4 and UTF-8 are exactly what real SQLite
> 3.45 writes, which is the first step toward real interoperability."

**Screen:** highlight the literal `"SQLite format 3\0"` magic and the `header[16..99]` fields.

---

## 1:45 – Walkthrough: the header parser

> "The mirror image of writing a header is reading one. The parser maps every one of
> those 100 bytes onto named fields — and the offsets come straight from SQLite's
> file-format spec."

**Open file:** `src/main/java/personal/projects/sqlite/utils/DatabaseHeaderParser.java`
Point at:

- `magic` at offset 0–15, `pageSize` at 16, `schemaFormat` at 44, `textEncodingId` at 56,
  `sqliteVersion` at 96.

> "If these offsets are wrong by even four bytes, every read after them is garbage.
> Getting them exactly right is what makes the rest possible."

**Screen:** run `.dbinfo` and map output lines back to the `DatabaseHeaderParser` fields:

```bash
make run ARGS="/tmp/loom.db .dbinfo"
# pageSize: 4096, schemaFormat: 4, textEncodingId: 1, sqliteVersion: 3045001
```

---

## 2:45 – Walkthrough: the B-Tree (the heart)

> "Inside the file, data lives in b-trees. Page 1 is always the root of
> `sqlite_master` — the table that lists every table and index in the database.
> Everything we do is a traversal of one of these trees."

**Open file:** `src/main/java/personal/projects/sqlite/entities/BTreeReader.java`
Point at:

- `readTable(rootPage)` — walks the b-tree from an arbitrary root page.
- Table-leaf cell parsing: payload-size varint → rowid varint → payload, in spec order.

**Open file:** `src/main/java/personal/projects/sqlite/entities/BTreeWriter.java`
Point at:

- `newRow(rootPage, ...)` / `insertRowWithId(...)` — appends cells, splits interior pages
  when a leaf fills up.

> "This is where indexes get interesting. A `CREATE INDEX` builds a *second* b-tree, and
> INSERT has to keep it in sync. One of the harder bugs here was backfilling an index
> with rows that already existed before the index was created — SQLite's
> `integrity_check` catches that immediately."

**Screen:** open `src/main/java/personal/projects/sqlite/commands/CreateIndexHandler.java`,
point at `backfillIndex(...)`.

---

## 4:00 – Live demo: identical SQL on both engines

> "Now the fun part — the same SQL, back to back, on the real SQLite CLI and on AeroSQL.
> First, real SQLite writes a database..."

**Screen track A — real `sqlite3`:**

```bash
rm -f demo.db
sqlite3 demo.db "CREATE TABLE users (id INTEGER, name TEXT, age INTEGER, email TEXT);"
sqlite3 demo.db "INSERT INTO users VALUES (1,'alice',30,'alice@x.com');"
sqlite3 demo.db "INSERT INTO users VALUES (2,'bob',25,'bob@x.com');"
sqlite3 demo.db ".tables"
sqlite3 demo.db "SELECT * FROM users;"
```

> "Now AeroSQL opens that exact same file and reads the same rows..."

**Screen track B — AeroSQL reads the sqlite3 file:**

```bash
make run ARGS="demo.db .tables"
make run ARGS="demo.db SELECT * FROM users;"
```

> "Same file, same data. Now reverse it — AeroSQL creates the database..."

**Screen track C — AeroSQL creates:**

```bash
rm -f demo2.db
make run ARGS="demo2.db CREATE TABLE users (id INTEGER, name TEXT, age INTEGER, email TEXT); INSERT INTO users VALUES (1,'alice',30,'alice@x.com'); INSERT INTO users VALUES (2,'bob',25,'bob@x.com');"
```

> "...and real SQLite opens *that* file and even runs integrity_check on it."

**Screen track D — sqlite3 verifies the AeroSQL file:**

```bash
sqlite3 demo2.db ".tables"
sqlite3 demo2.db "SELECT * FROM users;"
sqlite3 demo2.db "PRAGMA integrity_check;"   # -> ok
```

> "That's not our file format — that's *the* file format, byte for byte.

---

## 5:30 – Indexes cross-verified

> "Let's prove the index b-tree is real too, not just a label. I'll create an index
> through AeroSQL after data already exists..."

```bash
make run ARGS="demo2.db CREATE INDEX idx_users_name ON users (name);"
make run ARGS="demo2.db .indices"
```

> "...and again let SQLite check the whole thing, index included."

```bash
sqlite3 demo2.db "PRAGMA integrity_check;"   # -> ok
sqlite3 demo2.db "SELECT * FROM users WHERE name = 'alice';"
```

> "Integrity passes — so the index tree matches the table tree exactly. That's the
> strongest proof of format compatibility we have."

---

## 6:30 – Where AeroSQL is thinner (honesty beat)

> "It's worth being clear about what's *not* built. AeroSQL today supports CREATE
> TABLE, INSERT, CREATE INDEX, SELECT *, and the `.tables` / `.indices` / `.dbinfo`
> meta-commands. It does not yet do WHERE filters, joins, or UPDATE/DELETE"

**Screen:** `src/main/java/personal/projects/sqlite/commands/` — show the command list.

> "The point is the plumbing: format-compatible storage, not a full SQL dialect."

---

## 7:15 – The benchmark

> "A quick bonus — there's a benchmark runner that drives both engines over the same
> workload and prints median timings."

**Open file:** `src/main/java/personal/projects/sqlite/benchmark/BenchmarkRunner.java`

```bash
make build
java -cp target/classes personal.projects.sqlite.benchmark.BenchmarkRunner
```

> "Not a fight — a measurement. Seeing memory-mapped I/O move thousands of inserts in
> milliseconds is the satisfying payoff of the zero-copy design."

---

## 8:00 – Commit to it (show the actual git history)

> "And here's the honest trail of how it got here."

```bash
git log --oneline -15
```

> Point out: "semicolon-separated commands", "integrity_check clean", "spec-compliant
> header" — each commit is a real improvement in compatibility.

---

## 8:30 – Wrap up (30s)

> "Building a database engine is the fastest way to actually *understand* databases.
> Everything is here: memory-mapped I/O, varint encoding, b-trees, indexes, and a file
> format that interoperates with the real thing. Star the repo, try the demo, and open
> an issue if you want to see WHERE-clauses land."

**Screen:** final repo view, `make run ARGS="demo.db"` in interactive mode.

---

## Production tips

- Use a screen-recording tool that captures a clean terminal (Loom desktop, or OBS).
- Disable shell prompt coloring if it reads poorly; keep ANSI table colors — they pop nicely.
- Prep a second terminal with `sqlite3` results *already typed*, so you can switch
  windows fast and avoid slow typing.
- Run `make build` once *before* recording to avoid stale-target pauses.
- If you fumble a command, just keep talking; the cut will fix it.
