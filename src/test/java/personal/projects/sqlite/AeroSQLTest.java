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

import personal.projects.sqlite.exceptions.CommandNotFound;

/**
 * Tests the {@link AeroSQL} entry point: SQL dispatch through the parser,
 * fallback to legacy dot-commands, multi-statement input, and output routing
 * (stdout for results, stderr for errors).
 */
class AeroSQLTest {

    private Path dbFile;
    private AeroSQL app;
    private PrintStream originalOut;
    private PrintStream originalErr;
    private ByteArrayOutputStream capturedOut;
    private ByteArrayOutputStream capturedErr;

    @BeforeEach
    void setUp() throws IOException {
        dbFile = Files.createTempFile("aerosql-entry", ".db");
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

    @Test
    void runCommandExecutesSqlAndPrintsResultsToStdout() {
        app.runCommand("CREATE TABLE people (id INTEGER, name TEXT)");
        app.runCommand("INSERT INTO people VALUES (1, 'ada')");
        app.runCommand("SELECT name FROM people");

        String out = out();
        assertTrue(out.contains("ada"), out);
        assertEquals("", err());
    }

    @Test
    void runCommandFallsBackToLegacyDotCommands() {
        app.runCommand(".tables");
        assertTrue(out().contains("No tables found."), out());

        app.runCommand("CREATE TABLE alpha (x INTEGER)");
        capturedOut.reset();
        app.runCommand(".tables");
        assertTrue(out().contains("alpha"), out());
        assertEquals("", err());
    }

    @Test
    void runCommandExecutesEveryStatementInAMultiStatementLine() {
        app.runCommand("CREATE TABLE t (a INTEGER); INSERT INTO t VALUES (1); INSERT INTO t VALUES (2)");
        capturedOut.reset();
        app.runCommand("SELECT a FROM t");
        String out = out();
        assertTrue(out.contains("1") && out.contains("2"), out);
    }

    @Test
    void runCommandIgnoresBlankInput() {
        app.runCommand(null);
        app.runCommand("");
        app.runCommand("   ");
        assertEquals("", out());
        assertEquals("", err());
    }

    @Test
    void runCommandReportsCommandFailuresOnStderr() {
        app.runCommand("CREATE TABLE t (a INTEGER, b TEXT)");
        capturedOut.reset();

        // Wrong value count -> CommandResult.FAILURE, routed to stderr.
        app.runCommand("INSERT INTO t VALUES (1, 'x', 2)");

        assertTrue(err().contains("Error:"), err());
        assertEquals("", out());
    }

    @Test
    void runCommandReportsSqlExceptionsOnStderrInsteadOfPropagating() {
        // TableNotFoundException used to escape runCommand and crash
        // SingleCommand/PipedInput, which do not catch.
        app.runCommand("SELECT * FROM missing_table");

        assertTrue(err().contains("Error:"), err());
        assertEquals("", out());
    }

    @Test
    void runThrowsCommandNotFoundForUnknownCommand() {
        assertThrows(CommandNotFound.class, () -> app.run(".definitely-not-a-command", java.util.List.of()));
    }

    @Test
    void runAcceptsParametersEmbeddedInTheCommandName() {
        // ".tables extra" -> base command ".tables" with parameter "extra".
        app.run(".tables extra", java.util.List.of());
        assertTrue(out().contains("No tables found."), out());
    }

    @Test
    void exposesPathAndDatabaseAndClosesCleanly() throws IOException {
        assertEquals(dbFile.toString(), app.dbPath());
        assertEquals(1, app.database().pageCount);   // fresh file reserves page 1 (sqlite_master)

        app.runCommand("CREATE TABLE t (a INTEGER)");
        assertTrue(app.database().pageCount > 0);

        AeroSQL reopened = new AeroSQL(dbFile.toString());
        reopened.close();
        assertEquals(dbFile.toString(), reopened.dbPath());
    }
}
