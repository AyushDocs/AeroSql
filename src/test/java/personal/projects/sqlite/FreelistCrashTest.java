package personal.projects.sqlite;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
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
 * Crash-simulation regression test for freelist durability.
 *
 * <p>Scenario: a database with freelist pages is reopened, new rows consume some
 * freelist pages, and then the file is copied <em>without</em> closing the database
 * (simulating a crash: the on-disk header/freelist must already reflect every
 * allocation and release). The copy is reopened, more rows are inserted, and the
 * result must pass sqlite3 {@code PRAGMA integrity_check} with all rows intact.
 */
class FreelistCrashTest {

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
        assertEquals(0, p.exitValue(), "sqlite3 failed: " + out);
        return out.trim();
    }

    private static void exec(Database database, String sql) {
        java.util.List<Statement> statements = SqlParser.parse(sql);
        CommandResult result = database.execute(statements.get(0));
        assertTrue(result.success(), () -> sql + " -> " + result.output());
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
    void crashAfterConsumingFreelistPagesKeepsFileValid() throws Exception {
        requireSqlite3();
        Path db = dir.resolve("crash.db");
        String big = "Z".repeat(20000);

        // Session 1: create 40 overflowing rows, delete them all (frees their
        // overflow-chain pages), close cleanly so the freelist is persisted.
        try (Database database = Database.open(db.toString())) {
            exec(database, "CREATE TABLE t(v TEXT)");
            BTreeWriter writer = new BTreeWriter(database);
            int root = rootPage(database, "t");
            Set<Long> ids = new HashSet<>();
            for (long i = 1; i <= 40; i++) {
                writer.insertRowWithId(root, i, Arrays.asList(big));
                ids.add(i);
            }
            writer.deleteRows(root, ids);
        }
        assertEquals("ok", sqlite3(db, "PRAGMA integrity_check;"));
        int freelistAfterDelete = Integer.parseInt(sqlite3(db, "PRAGMA freelist_count;"));
        assertTrue(freelistAfterDelete > 50,
                "expected a substantial freelist after deleting 40 overflow rows, got " + freelistAfterDelete);

        // Session 2: reopen (freelist loaded), insert 5 overflowing rows that
        // consume freelist pages, then copy the file WITHOUT closing (crash).
        Database session = Database.open(db.toString());
        byte[] crashCopy;
        try {
            BTreeWriter writer = new BTreeWriter(session);
            int root = rootPage(session, "t");
            for (long i = 1; i <= 5; i++) {
                writer.insertRowWithId(root, i, Arrays.asList(big));
            }
            crashCopy = Files.readAllBytes(db);
        } finally {
            session.close();
        }
        Path crashDb = dir.resolve("crash-copy.db");
        Files.write(crashDb, crashCopy);

        // Reopen the crash copy, insert more rows, close cleanly.
        try (Database database = Database.open(crashDb.toString())) {
            BTreeWriter writer = new BTreeWriter(database);
            int root = rootPage(database, "t");
            for (long i = 6; i <= 10; i++) {
                writer.insertRowWithId(root, i, Arrays.asList(big));
            }
        }

        assertEquals("ok", sqlite3(crashDb, "PRAGMA integrity_check;"),
                "crash copy must pass integrity_check (freelist header must have been written through)");
        assertEquals("10", sqlite3(crashDb, "SELECT count(*) FROM t;"));
        assertEquals("20000", sqlite3(crashDb, "SELECT length(v) FROM t WHERE rowid=1;"));

        try (Database database = Database.open(crashDb.toString())) {
            BTreeReader reader = new BTreeReader(database.memoryMap(), database.pageSize());
            var rows = reader.readTable(rootPage(database, "t"));
            assertEquals(10, rows.size());
            for (var row : rows) {
                assertEquals(big, row.columns().get(0));
            }
        }
    }
}
