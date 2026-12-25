package personal.projects.sqlite;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import personal.projects.sqlite.commands.CommandResult;
import personal.projects.sqlite.entities.Database;
import personal.projects.sqlite.parser.SqlParser;
import personal.projects.sqlite.parser.Statement;

class OverflowCapacityTest {

    @TempDir
    Path dir;

    private static void exec(Database database, String sql) {
        List<Statement> statements = SqlParser.parse(sql);
        CommandResult result = database.execute(statements.get(0));
        assertTrue(result.success(), () -> sql + " -> " + result.output());
    }

    private static String execOutput(Database database, String sql) {
        List<Statement> statements = SqlParser.parse(sql);
        CommandResult result = database.execute(statements.get(0));
        assertTrue(result.success(), () -> sql + " -> " + result.output());
        return result.output();
    }

    private static void requireSqlite3() throws Exception {
        boolean required = "true".equalsIgnoreCase(System.getenv("REQUIRE_SQLITE3"));
        try {
            Process p = new ProcessBuilder("sqlite3", "--version").redirectErrorStream(true).start();
            boolean finished = p.waitFor(5, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                if (required) fail("sqlite3 --version timed out but REQUIRE_SQLITE3=true");
                Assumptions.abort("sqlite3 --version timed out; skipping (set REQUIRE_SQLITE3=true to fail)");
            }
            if (p.exitValue() != 0) {
                if (required) fail("sqlite3 is required (REQUIRE_SQLITE3=true) but not usable");
                Assumptions.abort("sqlite3 not usable; skipping (set REQUIRE_SQLITE3=true to fail)");
            }
        } catch (IOException e) {
            if (required) fail("sqlite3 is required (REQUIRE_SQLITE3=true) but not found on PATH: " + e.getMessage());
            Assumptions.abort("sqlite3 not found on PATH; skipping (set REQUIRE_SQLITE3=true to fail)");
        }
    }

    private static String sqlite3(Path db, String sql) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("sqlite3", db.toString(), sql);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        boolean finished = p.waitFor(30, TimeUnit.SECONDS);
        assertTrue(finished, "sqlite3 timed out: " + sql);
        assertEquals(0, p.exitValue(), "sqlite3 failed (" + sql + "): " + out);
        return out;
    }

    private static void assertIntegrityOk(Path db) throws Exception {
        assertEquals("ok", sqlite3(db, "PRAGMA integrity_check;"), "integrity_check for " + db);
    }

    @Test
    void tableLeafRecordAtAndOverMaxLocalPayload() throws Exception {
        requireSqlite3();
        // 4096-byte pages, reserved=0 => table-leaf max local payload = 4061 bytes.
        // For a single TEXT column record, payload = 1 (header size) + 2 (serial type varint) + N (text bytes) = N+3.
        // So N=4058 => payload 4061 (at limit), N=4059 => payload 4062 (over limit).
        Path db = dir.resolve("table-boundary.db");
        try (Database database = Database.open(db.toString())) {
            exec(database, "CREATE TABLE t(v TEXT)");
            exec(database, "INSERT INTO t VALUES ('ok')");

            exec(database, "INSERT INTO t VALUES ('" + "a".repeat(4000) + "')");
            exec(database, "INSERT INTO t VALUES ('" + "b".repeat(4050) + "')");
            exec(database, "INSERT INTO t VALUES ('" + "c".repeat(4058) + "')"); // exactly at max local payload

            String before = execOutput(database, "SELECT v FROM t");
            assertTrue(before.contains("ok"));
            assertTrue(before.contains("a".repeat(4000)));
            assertTrue(before.contains("b".repeat(4050)));
            assertTrue(before.contains("c".repeat(4058)));

            Exception err = assertThrows(Exception.class,
                    () -> exec(database, "INSERT INTO t VALUES ('" + "d".repeat(4059) + "')")); // one byte over
            assertTrue(err.getMessage().contains("too large"), err.getMessage());
            assertTrue(err.getMessage().contains("overflow pages are not supported"), err.getMessage());

            // DB unchanged after failed statement.
            String after = execOutput(database, "SELECT v FROM t");
            assertEquals(before, after);
        }
        assertIntegrityOk(db);
        assertEquals("4", sqlite3(db, "SELECT count(*) FROM t;"));
        assertEquals("4058", sqlite3(db, "SELECT max(length(v)) FROM t;"));
    }

    @Test
    void tableLeafOversizedInsertDoesNotCorruptExistingRows() throws Exception {
        requireSqlite3();
        Path db = dir.resolve("table-unchanged.db");
        try (Database database = Database.open(db.toString())) {
            exec(database, "CREATE TABLE t(v TEXT)");
            exec(database, "INSERT INTO t VALUES ('before')");
            assertThrows(Exception.class, () -> exec(database, "INSERT INTO t VALUES ('" + "x".repeat(5000) + "')"));
            exec(database, "INSERT INTO t VALUES ('after')");
        }
        assertIntegrityOk(db);
        assertEquals("before|after", sqlite3(db, "SELECT group_concat(v,'|') FROM (SELECT v FROM t ORDER BY rowid);"));
    }

    @Test
    void indexRecordAtAndOverMaxLocalPayload() throws Exception {
        requireSqlite3();
        // 4096-byte pages, reserved=0 => index max local payload = ((4096-12)*64/255)-23 = 1002 bytes.
        // For a single TEXT column index key record (text + rowid), N=997 => payload 1002, N=998 => 1003.
        Path db = dir.resolve("index-boundary.db");
        try (Database database = Database.open(db.toString())) {
            exec(database, "CREATE TABLE t(id INTEGER, v TEXT)");
            exec(database, "CREATE INDEX idx_v ON t(v)");
            exec(database, "INSERT INTO t VALUES (1, 'ok')");

            exec(database, "INSERT INTO t VALUES (2, '" + "a".repeat(990) + "')");
            exec(database, "INSERT INTO t VALUES (3, '" + "b".repeat(997) + "')"); // exactly at index max local

            Exception err = assertThrows(Exception.class,
                    () -> exec(database, "INSERT INTO t VALUES (4, '" + "c".repeat(998) + "')")); // one byte over
            assertTrue(err.getMessage().contains("too large"), err.getMessage());
            assertTrue(err.getMessage().contains("overflow pages are not supported"), err.getMessage());

            String out = execOutput(database, "SELECT id FROM t ORDER BY id");
            assertTrue(out.contains("1"));
            assertTrue(out.contains("2"));
            assertTrue(out.contains("3"));
            assertFalse(out.contains("4"));
        }
        assertIntegrityOk(db);
        assertEquals("3", sqlite3(db, "SELECT count(*) FROM t;"));
        assertEquals("ok", sqlite3(db, "SELECT v FROM t WHERE id=1;"));
    }

    @Test
    void updateRejectsOversizedRecordAndKeepsFileValid() throws Exception {
        requireSqlite3();
        Path db = dir.resolve("update-boundary.db");
        try (Database database = Database.open(db.toString())) {
            exec(database, "CREATE TABLE t(id INTEGER, v TEXT)");
            exec(database, "INSERT INTO t VALUES (1, 'small')");
            exec(database, "INSERT INTO t VALUES (2, '" + "b".repeat(4056) + "')"); // at limit for 2-column record (payload 4061)

            Exception err = assertThrows(Exception.class,
                    () -> exec(database, "UPDATE t SET v = '" + "x".repeat(4057) + "' WHERE id = 1"));
            assertTrue(err.getMessage().contains("too large"), err.getMessage());

            String out = execOutput(database, "SELECT id, v FROM t");
            assertTrue(out.contains("small"), out); // unchanged
            assertTrue(out.contains("b".repeat(4056)), out);
        }
        assertIntegrityOk(db);
        assertEquals("small", sqlite3(db, "SELECT v FROM t WHERE id=1;"));
    }
}
