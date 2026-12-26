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
import personal.projects.sqlite.entities.Database;
import personal.projects.sqlite.parser.SqlParser;
import personal.projects.sqlite.parser.Statement;

class OverflowReadTest {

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
        boolean finished = p.waitFor(30, TimeUnit.SECONDS);
        assertTrue(finished, "sqlite3 timed out: " + sql);
        assertEquals(0, p.exitValue(), "sqlite3 failed (" + sql + "): " + out);
        return out.trim();
    }

    private static void sqlite3Exec(Path db, String sql) throws Exception { sqlite3(db, sql); }

    private static String execOutput(Database database, String sql) {
        List<Statement> statements = SqlParser.parse(sql);
        CommandResult result = database.execute(statements.get(0));
        assertTrue(result.success(), () -> sql + " -> " + result.output());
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

    @Test
    void readsOverflowTextAndBlobFromSqlite3() throws Exception {
        requireSqlite3();
        Path db = dir.resolve("ovr.db");
        String v5000 = "A".repeat(5000);
        String v50000 = "B".repeat(50000);
        byte[] blob1024 = new byte[1024];
        for (int i = 0; i < blob1024.length; i++) blob1024[i] = (byte) (i & 0xFF);
        byte[] blob100000 = new byte[100000];
        for (int i = 0; i < blob100000.length; i++) blob100000[i] = (byte) (i * 31 + 7);

        runPython(
            "import sqlite3,sys\n" +
            "db=sys.argv[1]\n" +
            "con=sqlite3.connect(db)\n" +
            "con.execute('PRAGMA page_size=4096')\n" +
            "con.execute('CREATE TABLE t(id INTEGER, v TEXT, b BLOB)')\n" +
            "con.execute('INSERT INTO t VALUES (1, ?, ?)', ('A'*5000, bytes(range(256))*4))\n" +
            "con.execute('INSERT INTO t VALUES (2, ?, ?)', ('B'*50000, bytes((i*31+7)&255 for i in range(100000))))\n" +
            "con.execute('INSERT INTO t VALUES (3, NULL, NULL)')\n" +
            "con.commit(); con.close()\n", db.toString());

        try (Database database = Database.open(db.toString())) {
            BTreeReader reader = new BTreeReader(database.memoryMap(), database.pageSize());
            List<BTreeReader.Row> rows = reader.readTable(rootPage(database, "t"));
            assertEquals(3, rows.size());

            BTreeReader.Row r1 = rows.get(0);
            assertEquals(1L, ((Number) r1.columns().get(0)).longValue());
            assertEquals(v5000, r1.columns().get(1));
            assertArrayEquals(blob1024, (byte[]) r1.columns().get(2));

            BTreeReader.Row r2 = rows.get(1);
            assertEquals(2L, ((Number) r2.columns().get(0)).longValue());
            assertEquals(v50000, r2.columns().get(1));
            assertArrayEquals(blob100000, (byte[]) r2.columns().get(2));

            BTreeReader.Row r3 = rows.get(2);
            assertNull(r3.columns().get(1));
            assertNull(r3.columns().get(2));

            String out = execOutput(database, "SELECT v FROM t WHERE id = 1");
            assertTrue(out.contains(v5000));
            String out2 = execOutput(database, "SELECT v FROM t WHERE id = 2");
            assertTrue(out2.contains(v50000));
        }
    }

    @Test
    void readsOverflowAtBoundariesAndMixedRows() throws Exception {
        requireSqlite3();
        // page size 4096: table-leaf max local X = 4096-35 = 4061.
        // 1-col TEXT record payload = 1 (hdr) + 2 (serial type varint for large text) + N = N+3.
        String atMax = "M".repeat(4058);      // payload 4061 == X
        String overMax = "O".repeat(4059);    // payload 4062 == X+1
        String twoPages = "T".repeat(9000);   // spans multiple overflow pages

        Path db = dir.resolve("bounds.db");
        runPython(
            "import sqlite3,sys\n" +
            "db=sys.argv[1]\n" +
            "con=sqlite3.connect(db)\n" +
            "con.execute('PRAGMA page_size=4096')\n" +
            "con.execute('CREATE TABLE t(id INTEGER, v TEXT)')\n" +
            "con.execute('INSERT INTO t VALUES (1, ?)', ('M'*4058,))\n" +
            "con.execute('INSERT INTO t VALUES (2, ?)', ('O'*4059,))\n" +
            "con.execute('INSERT INTO t VALUES (3, ?)', ('T'*9000,))\n" +
            "con.execute('INSERT INTO t VALUES (4, ?)', ('small',))\n" +
            "con.execute('INSERT INTO t VALUES (5, NULL)')\n" +
            "con.execute('INSERT INTO t VALUES (6, ?)', ('Z'*50000,))\n" +
            "con.commit(); con.close()\n", db.toString());

        try (Database database = Database.open(db.toString())) {
            BTreeReader reader = new BTreeReader(database.memoryMap(), database.pageSize());
            List<BTreeReader.Row> rows = reader.readTable(rootPage(database, "t"));
            assertEquals(6, rows.size());
            assertEquals(atMax, rows.get(0).columns().get(1));
            assertEquals(overMax, rows.get(1).columns().get(1));
            assertEquals(twoPages, rows.get(2).columns().get(1));
            assertEquals("small", rows.get(3).columns().get(1));
            assertNull(rows.get(4).columns().get(1));
            assertEquals("Z".repeat(50000), rows.get(5).columns().get(1));
        }
    }

    @Test
    void readsOverflowFromDifferentPageSizes() throws Exception {
        requireSqlite3();
        // 1024-byte page: table leaf max local X = 1024-35 = 989.
        Path db1024 = dir.resolve("p1024.db");
        runPython(
            "import sqlite3,sys\n" +
            "db=sys.argv[1]\n" +
            "con=sqlite3.connect(db)\n" +
            "con.execute('PRAGMA page_size=1024')\n" +
            "con.execute('CREATE TABLE t(v TEXT)')\n" +
            "con.execute('INSERT INTO t VALUES (?)', ('P'*2000,))\n" +
            "con.commit(); con.close()\n", db1024.toString());
        try (Database database = Database.open(db1024.toString())) {
            BTreeReader reader = new BTreeReader(database.memoryMap(), database.pageSize());
            List<BTreeReader.Row> rows = reader.readTable(rootPage(database, "t"));
            assertEquals(1, rows.size());
            assertEquals("P".repeat(2000), rows.get(0).columns().get(0));
        }

        Path db64k = dir.resolve("p65536.db");
        runPython(
            "import sqlite3,sys\n" +
            "db=sys.argv[1]\n" +
            "con=sqlite3.connect(db)\n" +
            "con.execute('PRAGMA page_size=65536')\n" +
            "con.execute('CREATE TABLE t(v TEXT)')\n" +
            "con.execute('INSERT INTO t VALUES (?)', ('Q'*70000,))\n" +
            "con.commit(); con.close()\n", db64k.toString());
        try (Database database = Database.open(db64k.toString())) {
            assertEquals(65536, database.pageSize());
            BTreeReader reader = new BTreeReader(database.memoryMap(), database.pageSize());
            List<BTreeReader.Row> rows = reader.readTable(rootPage(database, "t"));
            assertEquals(1, rows.size());
            assertEquals("Q".repeat(70000), rows.get(0).columns().get(0));
        }
    }

    @Test
    void readsIndexedOverflowValueViaWhereLookup() throws Exception {
        requireSqlite3();
        Path db = dir.resolve("idxovr.db");
        runPython(
            "import sqlite3,sys\n" +
            "db=sys.argv[1]\n" +
            "con=sqlite3.connect(db)\n" +
            "con.execute('PRAGMA page_size=4096')\n" +
            "con.execute('CREATE TABLE t(id INTEGER, v TEXT)')\n" +
            "con.execute('CREATE INDEX idx_v ON t(v)')\n" +
            "longv = 'X'*5000\n" +
            "con.execute('INSERT INTO t VALUES (1, ?)', (longv,))\n" +
            "con.execute('INSERT INTO t VALUES (2, ?)', ('short',))\n" +
            "con.execute('INSERT INTO t VALUES (3, ?)', ('Y'*3000,))\n" +
            "con.commit(); con.close()\n", db.toString());

        try (Database database = Database.open(db.toString())) {
            BTreeReader reader = new BTreeReader(database.memoryMap(), database.pageSize());
            List<BTreeReader.Row> rows = reader.readTable(rootPage(database, "t"));
            assertEquals(3, rows.size());
            assertEquals("X".repeat(5000), rows.get(0).columns().get(1));

            String out = execOutput(database, "SELECT id FROM t WHERE v = '" + "X".repeat(5000) + "'");
            assertTrue(out.contains("1"), out);
            assertFalse(out.contains("2"), out);

            String out2 = execOutput(database, "SELECT id FROM t WHERE v = 'short'");
            assertTrue(out2.contains("2"), out2);
        }
    }

    @Test
    void detectsAutoVacuumAsUnsupported() throws Exception {
        requireSqlite3();
        Path db = dir.resolve("autovacuum.db");
        sqlite3Exec(db, "PRAGMA auto_vacuum=FULL; CREATE TABLE t(id INTEGER); INSERT INTO t VALUES (1);");
        try (Database database = Database.open(db.toString())) {
            BTreeReader reader = new BTreeReader(database.memoryMap(), database.pageSize());
            personal.projects.sqlite.exceptions.DatabaseCorruptionException e =
                    assertThrows(personal.projects.sqlite.exceptions.DatabaseCorruptionException.class,
                    () -> reader.readTable(1));
            assertTrue(e.getMessage().toLowerCase().contains("auto-vacuum"), e.getMessage());
        }
    }

    @Test
    void rejectsCorruptedOverflowChains() throws Exception {
        requireSqlite3();
        Path base = dir.resolve("chainbase.db");
        runPython(
            "import sqlite3,sys\n" +
            "db=sys.argv[1]\n" +
            "con=sqlite3.connect(db)\n" +
            "con.execute('PRAGMA page_size=4096')\n" +
            "con.execute('CREATE TABLE t(v TEXT)')\n" +
            "con.execute('INSERT INTO t VALUES (?)', ('V'*10000,))\n" +
            "con.commit(); con.close()\n", base.toString());

        // Sanity
        try (Database database = Database.open(base.toString())) {
            List<BTreeReader.Row> rows = new BTreeReader(database.memoryMap(), database.pageSize()).readTable(rootPage(database, "t"));
            assertEquals("V".repeat(10000), rows.get(0).columns().get(0));
        }

        // Bad page number
        Path badPtr = dir.resolve("badptr.db");
        Files.copy(base, badPtr);
        corruptFirstOverflowPointer(badPtr, 999999);
        try (Database database = Database.open(badPtr.toString())) {
            BTreeReader reader = new BTreeReader(database.memoryMap(), database.pageSize());
            int root = rootPage(database, "t");
            personal.projects.sqlite.exceptions.DatabaseCorruptionException e = assertThrows(personal.projects.sqlite.exceptions.DatabaseCorruptionException.class, () -> reader.readTable(root));
            assertTrue(e.getMessage().toLowerCase().contains("overflow") || e.getMessage().toLowerCase().contains("invalid"), e.getMessage());
        }

        // Cycle
        Path cycle = dir.resolve("cycle.db");
        Files.copy(base, cycle);
        corruptFirstOverflowPointerToSelf(cycle);
        try (Database database = Database.open(cycle.toString())) {
            BTreeReader reader = new BTreeReader(database.memoryMap(), database.pageSize());
            int root = rootPage(database, "t");
            personal.projects.sqlite.exceptions.DatabaseCorruptionException e = assertThrows(personal.projects.sqlite.exceptions.DatabaseCorruptionException.class, () -> reader.readTable(root));
            assertTrue(e.getMessage().toLowerCase().contains("cycle"), e.getMessage());
        }

        // Truncated chain (next pointer 0 too early)
        Path trunc = dir.resolve("trunc.db");
        Files.copy(base, trunc);
        corruptFirstOverflowPointer(trunc, 0);
        try (Database database = Database.open(trunc.toString())) {
            BTreeReader reader = new BTreeReader(database.memoryMap(), database.pageSize());
            int root = rootPage(database, "t");
            personal.projects.sqlite.exceptions.DatabaseCorruptionException e = assertThrows(personal.projects.sqlite.exceptions.DatabaseCorruptionException.class, () -> reader.readTable(root));
            String msg = e.getMessage().toLowerCase();
            assertTrue(msg.contains("overflow") || msg.contains("ended") || msg.contains("invalid"), e.getMessage());
        }
    }

    private static void corruptFirstOverflowPointer(Path db, int newValue) throws Exception {
        byte[] bytes = Files.readAllBytes(db);
        int ptrPos = findOverflowPointer(bytes, 4096);
        bytes[ptrPos] = (byte) (newValue >>> 24);
        bytes[ptrPos + 1] = (byte) (newValue >>> 16);
        bytes[ptrPos + 2] = (byte) (newValue >>> 8);
        bytes[ptrPos + 3] = (byte) newValue;
        Files.write(db, bytes);
    }

    private static void corruptFirstOverflowPointerToSelf(Path db) throws Exception {
        byte[] bytes = Files.readAllBytes(db);
        int ptrPos = findOverflowPointer(bytes, 4096);
        int overflowPage = ((bytes[ptrPos] & 0xff) << 24) | ((bytes[ptrPos + 1] & 0xff) << 16) | ((bytes[ptrPos + 2] & 0xff) << 8) | (bytes[ptrPos + 3] & 0xff);
        int ovOff = (overflowPage - 1) * 4096;
        bytes[ovOff] = (byte) (overflowPage >>> 24);
        bytes[ovOff + 1] = (byte) (overflowPage >>> 16);
        bytes[ovOff + 2] = (byte) (overflowPage >>> 8);
        bytes[ovOff + 3] = (byte) overflowPage;
        Files.write(db, bytes);
    }

    private static int findOverflowPointer(byte[] bytes, int pageSize) {
        // page 2 is the table leaf in this small DB
        int page2 = pageSize;
        int cellContent = ((bytes[page2 + 5] & 0xff) << 8) | (bytes[page2 + 6] & 0xff);
        if (cellContent == 0) cellContent = 65536;
        int cellOff = page2 + cellContent;
        int pos = cellOff;
        long[] vr = readVarint(bytes, pos); long payloadSize = vr[0]; pos = (int) vr[1];
        vr = readVarint(bytes, pos); pos = (int) vr[1];
        int U = pageSize;
        int X = U - 35;
        int M = ((U - 12) * 32 / 255) - 23;
        int local;
        if (payloadSize <= X) local = (int) payloadSize;
        else { int K = M + (int) (((payloadSize - M) % (U - 4))); local = (K <= X) ? K : M; }
        return pos + local;
    }

    private static long[] readVarint(byte[] bytes, int pos) {
        long result = 0;
        for (int i = 0; i < 8; i++) {
            int b = bytes[pos++] & 0xFF;
            result = (result << 7) | (b & 0x7F);
            if ((b & 0x80) == 0) return new long[]{result, pos};
        }
        int b = bytes[pos++] & 0xFF;
        return new long[]{(result << 8) | b, pos};
    }

    private static void runPython(String script, String arg) throws Exception {
        Path tmp = Files.createTempFile("ovr", ".py");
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
