package personal.projects.sqlite;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import personal.projects.sqlite.commands.CommandResult;
import personal.projects.sqlite.entities.BTreeReader;
import personal.projects.sqlite.entities.BTreeWriter;
import personal.projects.sqlite.entities.Database;
import personal.projects.sqlite.parser.SqlParser;
import personal.projects.sqlite.parser.Statement;

/**
 * Interoperability against the real {@code sqlite3} binary.
 *
 * <p>Locally the tests skip (with a message) when sqlite3 is not on PATH.
 * With {@code REQUIRE_SQLITE3=true} (set in CI) they fail instead.
 *
 * <p>Covered: AeroSQL writes multi-table files with INTEGER/REAL/TEXT/BLOB/NULL,
 * an index, overflow values and thousands of rows (forcing B-tree splits), verified
 * with {@code PRAGMA integrity_check} plus full dump comparison in sqlite3;
 * sqlite3-written files (including 512/1024/8192/65536-byte pages) read back by AeroSQL;
 * and cross-inserts in both directions. AeroSQL currently writes only 4096-byte pages.
 *
 * <p>Parser note: AeroSQL's SQL parser does not accept BLOB literals ({@code X'..'}),
 * function calls in the projection list, JOIN/GROUP BY/aggregates or subqueries, so
 * BLOB rows written by AeroSQL in this test go through the {@link BTreeWriter} API and
 * BLOB coverage in the SQL direction is sqlite3-writes/AeroSQL-reads.
 */
class CompatibilityTest {

    @TempDir
    Path dir;

    private static String sqlite3Version;

    private static void requireSqlite3() throws Exception {
        boolean required = "true".equalsIgnoreCase(System.getenv("REQUIRE_SQLITE3"));
        try {
            Process p = new ProcessBuilder("sqlite3", "--version").redirectErrorStream(true).start();
            boolean finished = p.waitFor(5, TimeUnit.SECONDS);
            if (!finished) { p.destroyForcibly(); skipOrFail(required, "sqlite3 --version timed out"); }
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            if (p.exitValue() != 0) skipOrFail(required, "sqlite3 not usable");
            sqlite3Version = out;
        } catch (IOException e) {
            skipOrFail(required, "sqlite3 not found on PATH: " + e.getMessage());
        }
    }

    private static void skipOrFail(boolean required, String msg) {
        if (required) fail(msg + " (REQUIRE_SQLITE3=true)");
        Assumptions.abort(msg + "; skipping (set REQUIRE_SQLITE3=true to fail)");
    }

    private static String sqlite3(Path db, String sql) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("sqlite3", db.toString(), sql);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        boolean finished = p.waitFor(60, TimeUnit.SECONDS);
        assertTrue(finished, "sqlite3 timed out: " + sql.substring(0, Math.min(80, sql.length())));
        assertEquals(0, p.exitValue(), "sqlite3 failed: " + out);
        return out.trim();
    }

    private static void assertIntegrityOk(Path db) throws Exception {
        assertEquals("ok", sqlite3(db, "PRAGMA integrity_check;"),
                "integrity_check failed for " + db + " (sqlite3 " + sqlite3Version + ")");
    }

    private static void exec(Database database, String sql) {
        List<Statement> statements = SqlParser.parse(sql);
        CommandResult result = database.execute(statements.get(0));
        assertTrue(result.success(), () -> sql.substring(0, Math.min(80, sql.length())) + " -> " + result.output());
    }

    private static int rootPage(Database db, String table) {
        BTreeReader reader = new BTreeReader(db.memoryMap(), db.pageSize());
        for (BTreeReader.Row row : reader.readTable(1)) {
            if (row.columns().size() >= 4 && table.equals(row.columns().get(2))) {
                return ((Number) row.columns().get(3)).intValue();
            }
        }
        throw new IllegalArgumentException("table not found: " + table);
    }

    private static List<BTreeReader.Row> readAll(Database db, String table) {
        return new BTreeReader(db.memoryMap(), db.pageSize()).readTable(rootPage(db, table));
    }

    @Test
    void aeroWritesFilesSqliteReadsAndVerifies() throws Exception {
        requireSqlite3();
        Path db = dir.resolve("aero-writes.db");
        final int userCount = 3000;
        byte[] blob256 = new byte[256];
        for (int i = 0; i < blob256.length; i++) blob256[i] = (byte) i;
        byte[] blob100k = new byte[100_000];
        for (int i = 0; i < blob100k.length; i++) blob100k[i] = (byte) (i * 29 + 5);

        try (Database database = Database.open(db.toString())) {
            assertEquals(4096, database.pageSize(), "AeroSQL writes only 4096-byte pages");
            exec(database, "CREATE TABLE users(id INTEGER, name TEXT, score REAL)");
            exec(database, "CREATE INDEX idx_users_name ON users(name)");
            exec(database, "CREATE TABLE notes(id INTEGER, body TEXT)");
            exec(database, "CREATE INDEX idx_notes_body ON notes(body)");
            exec(database, "CREATE TABLE blobs(id INTEGER, data BLOB)");

            // A few rows through the SQL path, the bulk through the writer API (same file format).
            exec(database, "INSERT INTO users VALUES (1, 'user-1', 0.5)");
            exec(database, "INSERT INTO users VALUES (2, 'user-2', NULL)");
            BTreeWriter writer = new BTreeWriter(database);
            int usersRoot = rootPage(database, "users");
            for (int i = 3; i <= userCount; i++) {
                Object score = (i % 4 == 0) ? null : (double) ((i % 100) * 0.5);
                writer.insertRowWithId(usersRoot, i, Arrays.asList((long) i, "user-" + i, score));
            }
            // Index maintenance for bulk rows goes through insertIndexKey for a sample check via SQL below;
            // rebuild the name index from all rows so sqlite3 sees a complete index.
            List<BTreeReader.Row> userRows = readAll(database, "users");
            int idxRoot = -1;
            BTreeReader reader = new BTreeReader(database.memoryMap(), database.pageSize());
            for (BTreeReader.Row row : reader.readTable(1)) {
                if (row.columns().size() >= 4 && "idx_users_name".equals(row.columns().get(1))) {
                    idxRoot = ((Number) row.columns().get(3)).intValue();
                }
            }
            assertTrue(idxRoot > 0);
            writer.rebuildIndexFromRows(idxRoot, userRows, List.of("name"),
                    List.of("id", "name", "score"));

            exec(database, "INSERT INTO notes VALUES (1, '')");
            exec(database, "INSERT INTO notes VALUES (2, 'ten-chars!')");
            exec(database, "INSERT INTO notes VALUES (3, '" + "n".repeat(5000) + "')");
            exec(database, "INSERT INTO notes VALUES (4, '" + "N".repeat(50000) + "')");
            exec(database, "INSERT INTO notes VALUES (5, NULL)");

            int blobsRoot = rootPage(database, "blobs");
            writer.insertRowWithId(blobsRoot, 1L, Arrays.asList(1L, new byte[0]));
            writer.insertRowWithId(blobsRoot, 2L, Arrays.asList(2L, blob256));
            writer.insertRowWithId(blobsRoot, 3L, Arrays.asList(3L, blob100k));
            writer.insertRowWithId(blobsRoot, 4L, Arrays.asList(4L, null));
        }

        assertIntegrityOk(db);
        assertEquals(String.valueOf(userCount), sqlite3(db, "SELECT count(*) FROM users;"));
        assertEquals("5", sqlite3(db, "SELECT count(*) FROM notes;"));
        assertEquals("4", sqlite3(db, "SELECT count(*) FROM blobs;"));

        // Full dump comparison for users (id, name, score-is-null), built independently here.
        StringBuilder expected = new StringBuilder();
        for (int i = 1; i <= userCount; i++) {
            if (i > 1) expected.append('\n');
            expected.append(i).append('\u001f').append("user-").append(i).append('\u001f')
                    .append((i == 2 || i % 4 == 0) ? '1' : '0');
        }
        String dump = sqlite3(db,
                "SELECT id || char(31) || name || char(31) || (score IS NULL) FROM users ORDER BY id;");
        assertEquals(expected.toString(), dump);

        // Spot-check REAL values and types through sqlite3.
        assertEquals("2.5", sqlite3(db, "SELECT score FROM users WHERE id=5;"));
        assertEquals("0.5", sqlite3(db, "SELECT score FROM users WHERE id=201;"));
        assertEquals("", sqlite3(db, "SELECT score FROM users WHERE id=4;"));
        assertEquals("integer", sqlite3(db, "SELECT typeof(id) FROM users WHERE id=5;"));
        assertEquals("real", sqlite3(db, "SELECT typeof(score) FROM users WHERE id=5;"));
        assertEquals("text", sqlite3(db, "SELECT typeof(name) FROM users WHERE id=5;"));
        assertEquals("null", sqlite3(db, "SELECT typeof(score) FROM users WHERE id=4;"));

        // Notes: exact lengths including overflow rows, plus an indexed lookup in sqlite3.
        assertEquals("1|0\n2|10\n3|5000\n4|50000\n5|-1",
                sqlite3(db, "SELECT id || '|' || coalesce(length(body), -1) FROM notes ORDER BY id;"));
        assertEquals("3", sqlite3(db, "SELECT id FROM notes WHERE body = '" + "n".repeat(5000) + "';"));

        // Blobs: lengths, hex of the 256-byte pattern, typeof.
        assertEquals("1|0\n2|256\n3|100000\n4|-1",
                sqlite3(db, "SELECT id || '|' || coalesce(length(data), -1) FROM blobs ORDER BY id;"));
        StringBuilder hex = new StringBuilder();
        for (byte b : blob256) hex.append(String.format("%02X", b));
        assertEquals(hex.toString(), sqlite3(db, "SELECT hex(data) FROM blobs WHERE id=2;"));
        assertEquals("blob", sqlite3(db, "SELECT typeof(data) FROM blobs WHERE id=2;"));
        assertEquals("null", sqlite3(db, "SELECT typeof(data) FROM blobs WHERE id=4;"));

        // And AeroSQL reads its own file back identically.
        try (Database database = Database.open(db.toString())) {
            assertEquals(userCount, readAll(database, "users").size());
            List<BTreeReader.Row> notes = readAll(database, "notes");
            assertEquals("N".repeat(50000), notes.get(3).columns().get(1));
            assertNull(notes.get(4).columns().get(1));
            List<BTreeReader.Row> blobRows = readAll(database, "blobs");
            assertArrayEquals(blob100k, (byte[]) blobRows.get(2).columns().get(1));
        }
    }

    @Test
    void sqliteWritesFilesAeroReads() throws Exception {
        requireSqlite3();
        Path db = dir.resolve("sqlite-writes.db");
        byte[] blob50k = new byte[50_000];
        for (int i = 0; i < blob50k.length; i++) blob50k[i] = (byte) (i * 13 + 1);

        runPython(
            "import sqlite3,sys\n" +
            "db=sys.argv[1]\n" +
            "con=sqlite3.connect(db)\n" +
            "con.execute('PRAGMA page_size=4096')\n" +
            "con.execute('CREATE TABLE t(id INTEGER, r REAL, s TEXT, b BLOB)')\n" +
            "con.execute('CREATE INDEX idx_t_s ON t(s)')\n" +
            "con.execute('INSERT INTO t VALUES (1, 3.25, ?, ?)', ('A'*60000, bytes((i*13+1)&255 for i in range(50000))))\n" +
            "con.execute('INSERT INTO t VALUES (2, -1.5, NULL, NULL)')\n" +
            "con.execute('INSERT INTO t VALUES (3, NULL, ?, X\\'00FF\\')', ('small',))\n" +
            "con.commit(); con.close()\n", db.toString());

        assertIntegrityOk(db);
        try (Database database = Database.open(db.toString())) {
            List<BTreeReader.Row> rows = readAll(database, "t");
            assertEquals(3, rows.size());
            assertEquals(1L, ((Number) rows.get(0).columns().get(0)).longValue());
            assertEquals(3.25d, ((Number) rows.get(0).columns().get(1)).doubleValue());
            assertEquals("A".repeat(60000), rows.get(0).columns().get(2));
            assertArrayEquals(blob50k, (byte[]) rows.get(0).columns().get(3));

            assertEquals(-1.5d, ((Number) rows.get(1).columns().get(1)).doubleValue());
            assertNull(rows.get(1).columns().get(2));
            assertNull(rows.get(1).columns().get(3));

            assertNull(rows.get(2).columns().get(1));
            assertEquals("small", rows.get(2).columns().get(2));
            assertArrayEquals(new byte[]{0x00, (byte) 0xFF}, (byte[]) rows.get(2).columns().get(3));
        }
    }

    @Test
    void sqliteInsertsIntoAeroFileAndAeroReadsBothDirections() throws Exception {
        requireSqlite3();
        Path db = dir.resolve("cross.db");
        try (Database database = Database.open(db.toString())) {
            exec(database, "CREATE TABLE t(id INTEGER, v TEXT)");
            exec(database, "INSERT INTO t VALUES (1, 'from-aero')");
            exec(database, "INSERT INTO t VALUES (2, '" + "a".repeat(8000) + "')");
        }
        assertIntegrityOk(db);

        sqlite3(db, "INSERT INTO t VALUES (3, '" + "b".repeat(70000) + "');");
        sqlite3(db, "INSERT INTO t VALUES (4, NULL);");
        assertIntegrityOk(db);
        assertEquals("4", sqlite3(db, "SELECT count(*) FROM t;"));

        try (Database database = Database.open(db.toString())) {
            List<BTreeReader.Row> rows = readAll(database, "t");
            assertEquals(4, rows.size());
            assertEquals("from-aero", rows.get(0).columns().get(1));
            assertEquals("a".repeat(8000), rows.get(1).columns().get(1));
            assertEquals("b".repeat(70000), rows.get(2).columns().get(1));
            assertNull(rows.get(3).columns().get(1));
        }
    }

    @Test
    void aeroReadsOtherPageSizesWrittenBySqlite() throws Exception {
        requireSqlite3();
        int[] pageSizes = {512, 1024, 8192, 65536};
        int[] valueLens = {3000, 3000, 20000, 70000};
        for (int i = 0; i < pageSizes.length; i++) {
            Path db = dir.resolve("ps" + pageSizes[i] + ".db");
            String value = "P".repeat(valueLens[i]);
            sqlite3(db, "PRAGMA page_size=" + pageSizes[i] + "; CREATE TABLE t(v TEXT); INSERT INTO t VALUES ('" + value + "'); INSERT INTO t VALUES ('small');");
            try (Database database = Database.open(db.toString())) {
                assertEquals(pageSizes[i], database.pageSize(), "page size " + pageSizes[i]);
                List<BTreeReader.Row> rows = readAll(database, "t");
                assertEquals(2, rows.size(), "page size " + pageSizes[i]);
                assertEquals(value, rows.get(0).columns().get(0), "page size " + pageSizes[i]);
                assertEquals("small", rows.get(1).columns().get(0));
            }
        }
    }

    @Test
    void aeroWritesOnly4096BytePages() throws Exception {
        requireSqlite3();
        Path db = dir.resolve("only4096.db");
        try (Database database = Database.open(db.toString())) {
            assertEquals(4096, database.pageSize());
            exec(database, "CREATE TABLE t(v TEXT)");
            exec(database, "INSERT INTO t VALUES ('" + "x".repeat(9000) + "')");
        }
        byte[] header = Arrays.copyOf(Files.readAllBytes(db), 100);
        int writtenPageSize = ((header[16] & 0xFF) << 8) | (header[17] & 0xFF);
        assertEquals(4096, writtenPageSize);
        assertIntegrityOk(db);
    }

    @Test
    void insertIntoAutoVacuumDatabaseFailsCleanlyAndLeavesFileUnchanged() throws Exception {
        requireSqlite3();
        Path db = dir.resolve("autovacuum.db");
        sqlite3(db, "PRAGMA auto_vacuum=FULL; CREATE TABLE t(id INTEGER, v TEXT); INSERT INTO t VALUES (1, 'one');");
        String hashBefore = sha256(db);

        try (Database database = Database.open(db.toString())) {
            personal.projects.sqlite.exceptions.DatabaseCorruptionException e =
                    assertThrows(personal.projects.sqlite.exceptions.DatabaseCorruptionException.class,
                    () -> exec(database, "INSERT INTO t VALUES (2, 'two')"));
            assertTrue(e.getMessage().toLowerCase().contains("auto-vacuum"), e.getMessage());
        }

        assertEquals(hashBefore, sha256(db), "auto-vacuum file must be byte-identical after a rejected INSERT");
        assertEquals("1", sqlite3(db, "SELECT count(*) FROM t;"));
        assertEquals("ok", sqlite3(db, "PRAGMA integrity_check;"));
    }

    private static String sha256(Path file) throws Exception {
        return java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
    }

    private static void runPython(String script, String arg) throws Exception {
        Path tmp = Files.createTempFile("compat", ".py");
        Files.writeString(tmp, script);
        try {
            ProcessBuilder pb = new ProcessBuilder("python3", tmp.toString(), arg);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            boolean finished = p.waitFor(30, TimeUnit.SECONDS);
            assertTrue(finished, "python3 timed out: " + out);
            assertEquals(0, p.exitValue(), "python3 failed: " + out);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
