package personal.projects.sqlite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import personal.projects.sqlite.domain.UserRow;

class MinimalModeTest {

    private Path dbFile;
    private AeroSQL app;
    private PrintStream originalOut;
    private PrintStream originalErr;
    private ByteArrayOutputStream capturedOut;
    private ByteArrayOutputStream capturedErr;

    @BeforeEach
    void setUp() throws IOException {
        dbFile = Files.createTempFile("aerosql-minimal", ".db");
        app = new AeroSQL(dbFile.toString());

        originalOut = System.out;
        originalErr = System.err;
        capturedOut = new ByteArrayOutputStream();
        capturedErr = new ByteArrayOutputStream();
        System.setOut(new PrintStream(capturedOut, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(capturedErr, true, StandardCharsets.UTF_8));
    }

    @AfterEach
    void tearDown() throws IOException {
        System.setOut(originalOut);
        System.setErr(originalErr);
        if (app != null) {
            app.close();
        }
        Files.deleteIfExists(dbFile);
    }

    private String out() {
        return capturedOut.toString(StandardCharsets.UTF_8);
    }

    private String err() {
        return capturedErr.toString(StandardCharsets.UTF_8);
    }

    private void resetCaptured() {
        capturedOut.reset();
        capturedErr.reset();
    }

    @Test
    void userRowAcceptsValidRow() {
        UserRow user = UserRow.parse("1", "alice", "alice@example.com");
        assertEquals(1, user.id());
        assertEquals("alice", user.username());
        assertEquals("alice@example.com", user.email());
    }

    @Test
    void userRowRejectsNonPositiveOrNonNumericId() {
        assertThrows(IllegalArgumentException.class, () -> UserRow.parse("0", "alice", "a@b.c"));
        assertThrows(IllegalArgumentException.class, () -> UserRow.parse("-3", "alice", "a@b.c"));
        assertThrows(IllegalArgumentException.class, () -> UserRow.parse("abc", "alice", "a@b.c"));
    }

    @Test
    void userRowRejectsOverlongUsernameOrEmail() {
        assertThrows(IllegalArgumentException.class,
                () -> new UserRow(1, "a".repeat(33), "a@b.c"));
        assertThrows(IllegalArgumentException.class,
                () -> new UserRow(1, "alice", "a".repeat(256)));
    }

    @Test
    void userRowAcceptsBoundaryLengths() {
        UserRow user = new UserRow(1, "a".repeat(32), "a".repeat(255));
        assertEquals(32, user.username().length());
        assertEquals(255, user.email().length());
    }

    @Test
    void shorthandInsertThenBareSelectReturnsRow() {
        app.runCommand("insert 1 alice alice@example.com");
        resetCaptured();

        app.runCommand("select");
        String out = out();
        assertTrue(out.contains("alice"), out);
        assertTrue(out.contains("alice@example.com"), out);
        assertEquals("", err());
    }

    @Test
    void shorthandInsertRejectsDuplicateId() {
        app.runCommand("insert 1 alice alice@example.com");
        resetCaptured();

        app.runCommand("insert 1 bob bob@example.com");
        assertTrue(err().contains("Duplicate ID: 1"), err());

        resetCaptured();
        app.runCommand("select");
        assertTrue(out().contains("alice"), out());
    }

    @Test
    void shorthandInsertReportsValidationErrors() {
        app.runCommand("insert 0 alice alice@example.com");
        assertTrue(err().contains("positive integer"), err());
        resetCaptured();

        app.runCommand("insert 2 " + "a".repeat(33) + " a@b.c");
        assertTrue(err().contains("32"), err());
        resetCaptured();

        app.runCommand("insert 3 alice");
        assertTrue(err().contains("insert <id> <username> <email>"), err());
    }

    @Test
    void bareSelectOnEmptyDatabaseReportsEmptySet() {
        app.runCommand("select");
        assertTrue(out().contains("Empty set."), out());
    }

    @Test
    void shorthandRowsPersistAcrossReopen() throws IOException {
        app.runCommand("insert 7 grace grace@example.com");
        app.close();

        AeroSQL reopened = new AeroSQL(dbFile.toString());
        try {
            resetCaptured();
            reopened.runCommand("select");
            assertTrue(out().contains("grace@example.com"), out());
        } finally {
            reopened.close();
            app = null;
        }
    }

    @Test
    void btreePrintsStructureForAllTablesAndOneTable() {
        app.runCommand("insert 1 alice alice@example.com");
        app.runCommand("insert 2 bob bob@example.com");
        resetCaptured();

        app.runCommand(".btree");
        String all = out();
        assertTrue(all.contains("sqlite_master"), all);
        assertTrue(all.contains("users (root page"), all);
        assertTrue(all.contains("LEAF_TABLE"), all);
        assertTrue(all.contains("rowid=1"), all);

        resetCaptured();
        app.runCommand(".btree users");
        assertTrue(out().contains("users (root page"), out());
        assertEquals("", err());

        resetCaptured();
        app.runCommand(".btree missing");
        assertTrue(err().contains("no such table: missing"), err());
    }

    @Test
    void exitCommandSucceedsOutsideRepl() {
        app.runCommand(".exit");
        assertTrue(out().contains("Goodbye!"), out());
        assertEquals("", err());
    }
}
