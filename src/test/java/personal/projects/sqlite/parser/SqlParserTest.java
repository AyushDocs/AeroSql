package personal.projects.sqlite.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class SqlParserTest {

    private static CreateTableStatement parseCreateTable(String sql) {
        List<Statement> statements = SqlParser.parse(sql);
        assertEquals(1, statements.size(), "expected exactly one statement");
        assertInstanceOfType(statements.get(0));
        return (CreateTableStatement) statements.get(0);
    }

    private static void assertInstanceOfType(Statement statement) {
        // Helper keeps the casts above readable.
        org.junit.jupiter.api.Assertions.assertTrue(
                statement instanceof CreateTableStatement || statement instanceof CreateIndexStatement,
                "expected a CREATE statement, got: " + statement);
    }

    @Test
    void parsesCreateTable() {
        CreateTableStatement stmt = parseCreateTable("CREATE TABLE t (a INTEGER PRIMARY KEY, b TEXT NOT NULL, c REAL, d)");
        assertEquals("t", stmt.name());
        assertEquals("CREATE", stmt.commandName());
        assertEquals(List.of("a", "b", "c", "d"), stmt.columns().stream().map(ColumnDef::name).toList());
        assertEquals("INTEGER", stmt.columns().get(0).type());
        assertEquals(List.of("PRIMARY KEY"), stmt.columns().get(0).constraints());
        assertEquals("TEXT", stmt.columns().get(1).type());
        assertEquals(List.of("NOT NULL"), stmt.columns().get(1).constraints());
        assertEquals("REAL", stmt.columns().get(2).type());
        assertNull(stmt.columns().get(3).type());
        assertFalse(stmt.ifNotExists());
    }

    @Test
    void parsesCreateTableIfNotExists() {
        CreateTableStatement stmt = parseCreateTable("CREATE TABLE IF NOT EXISTS t (a)");
        assertTrue(stmt.ifNotExists());
    }

    @Test
    void parsesMultipleStatements() {
        List<Statement> statements = SqlParser.parse("CREATE TABLE a (x); CREATE TABLE b (y);");
        assertEquals(2, statements.size());
    }

    @Test
    void parsesCreateIndex() {
        List<Statement> statements = SqlParser.parse("CREATE INDEX idx_name ON t (a, b)");
        assertEquals(1, statements.size());
        CreateIndexStatement stmt = (CreateIndexStatement) statements.get(0);
        assertEquals("idx_name", stmt.name());
        assertEquals("t", stmt.table());
        assertEquals(List.of("a", "b"), stmt.columns());
        assertFalse(stmt.unique());
        assertFalse(stmt.ifNotExists());
        assertEquals("CREATE", stmt.commandName());
    }

    @Test
    void parsesCreateUniqueIndexIfNotExists() {
        CreateIndexStatement stmt = (CreateIndexStatement)
                SqlParser.parse("CREATE UNIQUE INDEX IF NOT EXISTS idx ON t (a)").get(0);
        assertTrue(stmt.unique());
        assertTrue(stmt.ifNotExists());
    }

    @Test
    void parsesCaseInsensitiveKeywords() {
        CreateTableStatement stmt = parseCreateTable("create table IF NOT EXISTS t (a integer)");
        assertTrue(stmt.ifNotExists());
        assertEquals("INTEGER", stmt.columns().get(0).type());
    }

    @Test
    void throwsOnUnsupportedStatement() {
        assertThrows(SqlParseException.class, () -> SqlParser.parse("SELECT * FROM t"));
        assertThrows(SqlParseException.class, () -> SqlParser.parse("INSERT INTO t VALUES (1)"));
    }

    @Test
    void throwsOnMalformedCreateTable() {
        assertThrows(SqlParseException.class, () -> SqlParser.parse("CREATE TABLE t"));
        assertThrows(SqlParseException.class, () -> SqlParser.parse("CREATE TABLE (a)"));
        assertThrows(SqlParseException.class, () -> SqlParser.parse("CREATE TABLE t (a INTEGER, )"));
        assertThrows(SqlParseException.class, () -> SqlParser.parse("CREATE TABLE t (a CHECK)"));
    }
}
