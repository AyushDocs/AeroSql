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

class OverflowWriteTest {

    @TempDir
    Path dir;

    private static void requireSqlite3() throws Exception {
        boolean required = "true".equalsIgnoreCase(System.getenv("REQUIRE_SQLITE3"));
        try {
            Process p = new ProcessBuilder("sqlite3", "--version").redirectErrorStream(true).start();
            boolean finished = p.waitFor(5, TimeUnit.SECONDS);
            if (!finished) { p.destroyForcibly(); skipOrFail(required, "sqlite3 --version timed out"); }
            if (p.exitValue() != 0) skipOrFail(required, "sqlite3 not usable");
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
        assertTrue(finished, "sqlite3 timed out: " + sql);
        assertEquals(0, p.exitValue(), "sqlite3 failed (" + sql + "): " + out);
        return out.trim();
    }

    private static void assertIntegrityOk(Path db) throws Exception {
        assertEquals("ok", sqlite3(db, "PRAGMA integrity_check;"), "integrity_check for " + db);
    }

    private static void exec(Database database, String sql) {
        List<Statement> statements = SqlParser.parse(sql);
        CommandResult result = database.execute(statements.get(0));
        assertTrue(result.success(), () -> sql.substring(0, Math.min(80, sql.length())) + " -> " + result.output());
    }

    private static String execOutput(Database database, String sql) {
        List<Statement> statements = SqlParser.parse(sql);
        CommandResult result = database.execute(statements.get(0));
        assertTrue(result.success(), () -> sql.substring(0, Math.min(80, sql.length())) + " -> " + result.output());
        return result.output();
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
        BTreeReader reader = new BTreeReader(db.memoryMap(), db.pageSize());
        return reader.readTable(rootPage(db, table));
    }

    @Test
    void writesLargeTextAndBlobReadByBothEngines() throws Exception {
        requireSqlite3();
        Path db = dir.resolve("write-large.db");
        String v5000 = "A".repeat(5000);
        String v50000 = "B".repeat(50000);
        String v1m = "C".repeat(1_000_000);
        byte[] blob = new byte[100_000];
        for (int i = 0; i < blob.length; i++) blob[i] = (byte) (i * 17 + 3);

        try (Database database = Database.open(db.toString())) {
            exec(database, "CREATE TABLE t(id INTEGER, v TEXT)");
            exec(database, "INSERT INTO t VALUES (1, '" + v5000 + "')");
            exec(database, "INSERT INTO t VALUES (2, '" + v50000 + "')");
            exec(database, "INSERT INTO t VALUES (3, '" + v1m + "')");

            exec(database, "CREATE TABLE b(id INTEGER, data BLOB)");
            BTreeWriter writer = new BTreeWriter(database);
            writer.insertRowWithId(rootPage(database, "b"), 1L, Arrays.asList(1L, blob));
        }

        assertIntegrityOk(db);
        assertEquals("5000", sqlite3(db, "SELECT length(v) FROM t WHERE id=1;"));
        assertEquals("50000", sqlite3(db, "SELECT length(v) FROM t WHERE id=2;"));
        assertEquals("1000000", sqlite3(db, "SELECT length(v) FROM t WHERE id=3;"));
        assertEquals(v1m, sqlite3(db, "SELECT v FROM t WHERE id=3;"));
        assertEquals("100000", sqlite3(db, "SELECT length(data) FROM b WHERE id=1;"));

        try (Database database = Database.open(db.toString())) {
            List<BTreeReader.Row> rows = readAll(database, "t");
            assertEquals(3, rows.size());
            assertEquals(v5000, rows.get(0).columns().get(1));
            assertEquals(v50000, rows.get(1).columns().get(1));
            assertEquals(v1m, rows.get(2).columns().get(1));

            List<BTreeReader.Row> brows = readAll(database, "b");
            assertEquals(1, brows.size());
            assertArrayEquals(blob, (byte[]) brows.get(0).columns().get(1));

            String out = execOutput(database, "SELECT v FROM t WHERE id = 2");
            assertTrue(out.contains(v50000));
        }
    }

    @Test
    void writesAtMaxLocalAndChainPageBoundaries() throws Exception {
        requireSqlite3();
        // 4096-byte pages, 1-col TEXT: payload P = N+3. Table-leaf X=4061, M=489, overflow page data=4092.
        // N=4058 (P=4061=X, all local), N=4059 (P=4062, overflow), N=4578 (P=4581, spill exactly 4092),
        // N=8670 (P=8673, spill exactly 8184), N=8671 (spill 8185, third page partial).
        int[] lens = {4058, 4059, 4578, 8670, 8671};
        char[] letters = {'a', 'b', 'c', 'd', 'e'};
        Path db = dir.resolve("write-bounds.db");
        try (Database database = Database.open(db.toString())) {
            exec(database, "CREATE TABLE t(v TEXT)");
            for (int i = 0; i < lens.length; i++) {
                exec(database, "INSERT INTO t VALUES ('" + String.valueOf(letters[i]).repeat(lens[i]) + "')");
            }
        }
        assertIntegrityOk(db);
        try (Database database = Database.open(db.toString())) {
            List<BTreeReader.Row> rows = readAll(database, "t");
            assertEquals(lens.length, rows.size());
            for (int i = 0; i < lens.length; i++) {
                assertEquals(String.valueOf(letters[i]).repeat(lens[i]), rows.get(i).columns().get(0),
                        "value mismatch row " + (i + 1));
                assertEquals(String.valueOf(lens[i]),
                        sqlite3(db, "SELECT length(v) FROM t WHERE rowid=" + (i + 1) + ";"));
            }
        }
    }

    @Test
    void manyMixedSizeRowsWithOverflowSplitsRemainIntact() throws Exception {
        requireSqlite3();
        final long seed = 42L;
        final int rowCount = 2000;
        Random rnd = new Random(seed);
        Map<Integer, String> expected = new HashMap<>();
        List<Integer> ids = new ArrayList<>();
        for (int i = 1; i <= rowCount; i++) ids.add(i);
        for (int i = ids.size() - 1; i > 0; i--) {
            int j = rnd.nextInt(i + 1);
            int tmp = ids.get(i); ids.set(i, ids.get(j)); ids.set(j, tmp);
        }
        final String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
        Path db = dir.resolve("write-stress.db");
        try (Database database = Database.open(db.toString())) {
            exec(database, "CREATE TABLE t(id INTEGER, v TEXT)");
            BTreeWriter writer = new BTreeWriter(database);
            int root = rootPage(database, "t");
            for (int id : ids) {
                int len = 1 + rnd.nextInt(12000);
                StringBuilder sb = new StringBuilder(len);
                for (int k = 0; k < len; k++) sb.append(alphabet.charAt(rnd.nextInt(alphabet.length())));
                String v = sb.toString();
                expected.put(id, v);
                writer.insertRowWithId(root, id, Arrays.asList((long) id, v));
            }
        }

        assertIntegrityOk(db);
        assertEquals(String.valueOf(rowCount), sqlite3(db, "SELECT count(*) FROM t;"));

        try (Database database = Database.open(db.toString())) {
            Map<Integer, String> actual = new HashMap<>();
            for (BTreeReader.Row row : readAll(database, "t")) {
                actual.put(((Number) row.columns().get(0)).intValue(), (String) row.columns().get(1));
            }
            assertEquals(expected, actual);
        }

        String dump = sqlite3(db, "SELECT id || char(31) || length(v) || char(31) || v FROM t ORDER BY id;");
        String[] lines = dump.split("\n");
        assertEquals(rowCount, lines.length);
        for (String line : lines) {
            int p1 = line.indexOf('\u001f');
            int p2 = line.indexOf('\u001f', p1 + 1);
            int id = Integer.parseInt(line.substring(0, p1));
            String v = line.substring(p2 + 1);
            assertEquals(expected.get(id), v, "sqlite3 mismatch id=" + id);
        }
    }

    @Test
    void indexedLongTextWhereLookupInBothEngines() throws Exception {
        requireSqlite3();
        Path db = dir.resolve("write-idx.db");
        String longX = "X".repeat(5000);
        String longY = "Y".repeat(3000);
        try (Database database = Database.open(db.toString())) {
            exec(database, "CREATE TABLE t(id INTEGER, v TEXT)");
            exec(database, "CREATE INDEX idx_v ON t(v)");
            exec(database, "INSERT INTO t VALUES (1, '" + longX + "')");
            exec(database, "INSERT INTO t VALUES (2, 'short')");
            exec(database, "INSERT INTO t VALUES (3, '" + longY + "')");

            String out = execOutput(database, "SELECT id FROM t WHERE v = '" + longX + "'");
            assertTrue(out.contains("1"), out);
            assertFalse(out.contains("3"), out);
        }
        assertIntegrityOk(db);
        assertEquals("1", sqlite3(db, "SELECT id FROM t WHERE v = '" + longX + "';"));
        assertEquals("3", sqlite3(db, "SELECT id FROM t WHERE v = '" + longY + "';"));
        assertEquals("2", sqlite3(db, "SELECT id FROM t WHERE v = 'short';"));
    }

    @Test
    void updateTransitionsAndDeleteOfOverflowRows() throws Exception {
        requireSqlite3();
        Path db = dir.resolve("write-upd.db");
        try (Database database = Database.open(db.toString())) {
            exec(database, "CREATE TABLE t(id INTEGER, v TEXT)");
            exec(database, "INSERT INTO t VALUES (1, 'small')");
            exec(database, "INSERT INTO t VALUES (2, '" + "L".repeat(20000) + "')");
            exec(database, "INSERT INTO t VALUES (3, '" + "M".repeat(30000) + "')");

            exec(database, "UPDATE t SET v = '" + "N".repeat(25000) + "' WHERE id = 1"); // small -> large
            exec(database, "UPDATE t SET v = 'tiny' WHERE id = 2");                      // large -> small
            exec(database, "UPDATE t SET v = '" + "P".repeat(40000) + "' WHERE id = 3"); // large -> large

            assertEquals("25000", sqlite3(db, "SELECT length(v) FROM t WHERE id=1;"));
            assertEquals("tiny", sqlite3(db, "SELECT v FROM t WHERE id=2;"));
            assertEquals("40000", sqlite3(db, "SELECT length(v) FROM t WHERE id=3;"));

            exec(database, "DELETE FROM t WHERE id = 1"); // frees a chain
            exec(database, "DELETE FROM t WHERE id = 3"); // frees a chain
        }
        // integrity_check must run after close: the on-disk freelist is persisted on close.
        assertIntegrityOk(db);
        assertEquals("1", sqlite3(db, "SELECT count(*) FROM t;"));
        assertEquals("tiny", sqlite3(db, "SELECT v FROM t WHERE id=2;"));

        try (Database database = Database.open(db.toString())) {
            List<BTreeReader.Row> rows = readAll(database, "t");
            assertEquals(1, rows.size());
            assertEquals("tiny", rows.get(0).columns().get(1));
        }
    }

    @Test
    void dropTableWithOverflowChainsReleasesPages() throws Exception {
        requireSqlite3();
        Path db = dir.resolve("write-drop.db");
        int pagesBefore;
        try (Database database = Database.open(db.toString())) {
            exec(database, "CREATE TABLE t(id INTEGER, v TEXT)");
            BTreeWriter writer = new BTreeWriter(database);
            int root = rootPage(database, "t");
            for (int i = 1; i <= 50; i++) {
                writer.insertRowWithId(root, i, Arrays.asList((long) i, "D".repeat(20000)));
            }
            pagesBefore = database.pageCount();
            exec(database, "DROP TABLE t");
        }
        assertIntegrityOk(db);
        int freelist = Integer.parseInt(sqlite3(db, "PRAGMA freelist_count;"));
        assertTrue(freelist > 0, "expected freed pages on freelist, got " + freelist);

        // Recreate with the same workload in a new session: freelist pages must be reused.
        try (Database database = Database.open(db.toString())) {
            exec(database, "CREATE TABLE t(id INTEGER, v TEXT)");
            BTreeWriter writer = new BTreeWriter(database);
            int root = rootPage(database, "t");
            for (int i = 1; i <= 50; i++) {
                writer.insertRowWithId(root, i, Arrays.asList((long) i, "D".repeat(20000)));
            }
            assertTrue(database.pageCount() <= pagesBefore,
                    "pageCount grew after recreate: " + database.pageCount() + " > " + pagesBefore);
        }
        assertIntegrityOk(db);
        assertEquals("50", sqlite3(db, "SELECT count(*) FROM t;"));
    }

    @Test
    void repeatedInsertDeleteCyclesDoNotGrowPageCount() throws Exception {
        requireSqlite3();
        Path db = dir.resolve("write-cycles.db");
        String big = "Z".repeat(50000);
        int afterFirstCycle;
        try (Database database = Database.open(db.toString())) {
            exec(database, "CREATE TABLE t(v TEXT)");
            exec(database, "INSERT INTO t VALUES ('" + big + "')");
            exec(database, "DELETE FROM t");
            afterFirstCycle = database.pageCount();
            for (int cycle = 0; cycle < 15; cycle++) {
                exec(database, "INSERT INTO t VALUES ('" + big + "')");
                exec(database, "DELETE FROM t");
            }
            assertEquals(afterFirstCycle, database.pageCount(),
                    "pageCount grew across insert/delete cycles");
        }
        assertIntegrityOk(db);
        // Across a reopen the persisted freelist must keep pageCount stable too.
        try (Database database = Database.open(db.toString())) {
            exec(database, "INSERT INTO t VALUES ('" + big + "')");
            exec(database, "DELETE FROM t");
            assertEquals(afterFirstCycle, database.pageCount());
        }
        assertEquals("0", sqlite3(db, "SELECT count(*) FROM t;"));
        assertEquals(String.valueOf(afterFirstCycle), sqlite3(db, "PRAGMA page_count;"));
    }

    @Test
    void sqlite3InsertIntoAeroOverflowFileThenAeroReads() throws Exception {
        requireSqlite3();
        Path db = dir.resolve("write-roundtrip.db");
        try (Database database = Database.open(db.toString())) {
            exec(database, "CREATE TABLE t(id INTEGER, v TEXT)");
            exec(database, "INSERT INTO t VALUES (1, '" + "A".repeat(5000) + "')");
        }
        assertIntegrityOk(db);

        // sqlite3 appends an overflowing row to the AeroSQL-written file.
        sqlite3(db, "INSERT INTO t VALUES (2, '" + "B".repeat(70000) + "');");
        assertIntegrityOk(db);

        try (Database database = Database.open(db.toString())) {
            List<BTreeReader.Row> rows = readAll(database, "t");
            assertEquals(2, rows.size());
            assertEquals("A".repeat(5000), rows.get(0).columns().get(1));
            assertEquals("B".repeat(70000), rows.get(1).columns().get(1));
            String out = execOutput(database, "SELECT v FROM t WHERE id = 2");
            assertTrue(out.contains("B".repeat(70000)));
        }
    }

    @Test
    void payloadLimitIsEnforcedBeforeMutation() throws Exception {
        requireSqlite3();
        byte[] tooBig = new byte[BTreeWriter.MAX_PAYLOAD_BYTES + 1];
        Path db = dir.resolve("limit.db");
        try (Database database = Database.open(db.toString())) {
            exec(database, "CREATE TABLE t(v TEXT)");
            BTreeWriter writer = new BTreeWriter(database);
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> writer.checkPayloadLimit(tooBig));
            assertTrue(e.getMessage().contains("too large"), e.getMessage());
            assertTrue(e.getMessage().contains(String.valueOf(BTreeWriter.MAX_PAYLOAD_BYTES)), e.getMessage());
        }
        assertIntegrityOk(db);
        assertEquals("0", sqlite3(db, "SELECT count(*) FROM t;"));
    }
}
