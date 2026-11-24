package personal.projects.sqlite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import personal.projects.sqlite.commands.CommandResult;
import personal.projects.sqlite.entities.BTreeReader;
import personal.projects.sqlite.entities.BTreeWriter;
import personal.projects.sqlite.entities.Database;
import personal.projects.sqlite.parser.SqlParser;
import personal.projects.sqlite.parser.Statement;

/**
 * End-to-end tests: parsed statements executed through
 * {@link Database#execute(Statement)} against a fresh database file.
 */
class ParserIntegrationTest {

    @TempDir
    java.nio.file.Path dbDir;

    private Database openDb() throws IOException {
        return Database.open(Files.createTempFile(dbDir, "aerosql-it", ".db").toString());
    }

    private CommandResult exec(Database db, String sql) {
        List<Statement> statements = SqlParser.parse(sql);
        assertEquals(1, statements.size(), "expected one statement in: " + sql);
        CommandResult result = db.execute(statements.get(0));
        assertTrue(result.isSuccess(), () -> sql + " -> " + result.output());
        return result;
    }

    @Test
    void createInsertAndSelectAll() throws IOException {
        try (Database db = openDb()) {
            assertTrue(exec(db, "CREATE TABLE t (a INTEGER, b TEXT)").isSuccess());
            exec(db, "INSERT INTO t VALUES (1, 'hello')");
            exec(db, "INSERT INTO t VALUES (2, 'world')");

            CommandResult result = exec(db, "SELECT * FROM t");
            assertTrue(result.output().contains("hello"), result.output());
            assertTrue(result.output().contains("world"), result.output());
        }
    }

    @Test
    void selectProjectionAndWhere() throws IOException {
        try (Database db = openDb()) {
            exec(db, "CREATE TABLE t (a INTEGER, b TEXT)");
            exec(db, "INSERT INTO t (a, b) VALUES (10, 'x')");
            exec(db, "INSERT INTO t (a, b) VALUES (20, 'y')");

            CommandResult result = exec(db, "SELECT b FROM t WHERE a = 10");
            assertTrue(result.output().contains("x"), result.output());
            assertFalse(result.output().contains("y"), result.output());
        }
    }

    @Test
    void createIndexAndSelectThroughIndex() throws IOException {
        try (Database db = openDb()) {
            exec(db, "CREATE TABLE t (a INTEGER, b TEXT)");
            exec(db, "INSERT INTO t VALUES (7, 'seven')");

            CommandResult indexResult = exec(db, "CREATE INDEX idx_a ON t (a)");
            assertTrue(indexResult.output().contains("idx_a"), indexResult.output());

            // The index is registered in the schema b-tree.
            BTreeReader reader = new BTreeReader(db.memoryMap, db.pageSize);
            var indexEntry = reader.readTable(1).stream()
                    .filter(row -> "index".equals(row.columns().get(0)))
                    .findFirst().orElseThrow();
            assertEquals("idx_a", indexEntry.columns().get(1));

            CommandResult result = exec(db, "SELECT * FROM t WHERE a = 7");
            assertTrue(result.output().contains("seven"), result.output());

            // The index entry itself resolves the row id (the index-driven read path).
            BTreeWriter writer = new BTreeWriter(db);
            int indexRoot = (int) (long) indexEntry.columns().get(3);
            byte[] key = writer.encodeRecord(List.of(7L));
            List<Long> rowIds = reader.searchIndex(indexRoot, key, 1, "=");
            assertFalse(rowIds.isEmpty(), "expected the index to resolve the row for a = 7");
            var tableEntry = reader.readTable(1).stream()
                    .filter(r -> "table".equals(r.columns().get(0)) && "t".equalsIgnoreCase((String) r.columns().get(1)))
                    .findFirst().orElseThrow();
            BTreeReader.Row row = reader.readRowById((int) (long) tableEntry.columns().get(3), rowIds.get(0));
            assertTrue(row != null, "expected the index-resolved row to exist in the table");
        }
    }

    @Test
    void parseSemicolonSeparatedStatements() throws IOException {
        try (Database db = openDb()) {
            List<Statement> statements = SqlParser.parse("CREATE TABLE t (a); INSERT INTO t VALUES (1)");
            assertEquals(2, statements.size());
            for (Statement statement : statements) {
                assertTrue(db.execute(statement).isSuccess());
            }
            CommandResult result = exec(db, "SELECT * FROM t");
            assertTrue(result.output().contains("1"), result.output());
        }
    }

    @Test
    void insertIntoWithoutColumnListPadsMissingValues() throws IOException {
        try (Database db = openDb()) {
            exec(db, "CREATE TABLE t (a INTEGER, b TEXT)");
            exec(db, "INSERT INTO t VALUES (5)");
            CommandResult result = exec(db, "SELECT * FROM t");
            assertTrue(result.output().contains("5"), result.output());
        }
    }
}
