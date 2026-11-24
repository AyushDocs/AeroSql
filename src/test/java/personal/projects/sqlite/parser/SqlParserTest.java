package personal.projects.sqlite.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;
import personal.projects.sqlite.parser.Expr;
import personal.projects.sqlite.parser.Expr.AndExpr;
import personal.projects.sqlite.parser.Expr.ColumnExpr;
import personal.projects.sqlite.parser.Expr.ComparisonExpr;
import personal.projects.sqlite.parser.Expr.IsNullExpr;
import personal.projects.sqlite.parser.Expr.LikeExpr;
import personal.projects.sqlite.parser.Expr.LiteralExpr;
import personal.projects.sqlite.parser.Expr.NotExpr;
import personal.projects.sqlite.parser.Expr.OrExpr;
import personal.projects.sqlite.parser.DeleteStatement;
import personal.projects.sqlite.parser.DropIndexStatement;
import personal.projects.sqlite.parser.DropTableStatement;
import personal.projects.sqlite.parser.UpdateStatement;
import org.junit.jupiter.api.Test;

class SqlParserTest {

    private static CreateTableStatement parseCreateTable(String sql) {
        List<Statement> statements = SqlParser.parse(sql);
        assertEquals(1, statements.size(), "expected exactly one statement");
        assertInstanceOf(CreateTableStatement.class, statements.get(0));
        return (CreateTableStatement) statements.get(0);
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
        assertThrows(SqlParseException.class, () -> SqlParser.parse("PRAGMA table_info(t)"));
        assertThrows(SqlParseException.class, () -> SqlParser.parse("VACUUM"));
    }

    @Test
    void throwsOnMalformedCreateTable() {
        assertThrows(SqlParseException.class, () -> SqlParser.parse("CREATE TABLE t"));
        assertThrows(SqlParseException.class, () -> SqlParser.parse("CREATE TABLE (a)"));
        assertThrows(SqlParseException.class, () -> SqlParser.parse("CREATE TABLE t (a INTEGER, )"));
        assertThrows(SqlParseException.class, () -> SqlParser.parse("CREATE TABLE t (a CHECK)"));
    }

    @Test
    void parsesSelectStar() {
        List<Statement> statements = SqlParser.parse("SELECT * FROM t");
        assertEquals(1, statements.size());
        SelectStatement stmt = (SelectStatement) statements.get(0);
        assertEquals("SELECT", stmt.commandName());
        assertEquals(List.of("*"), stmt.projection());
        assertTrue(stmt.isStarProjection());
        assertEquals("t", stmt.table());
        assertNull(stmt.where());
    }

    @Test
    void parsesSelectProjectionAndWhere() {
        SelectStatement stmt = (SelectStatement)
                SqlParser.parse("SELECT a, b FROM t WHERE a = 1 AND b > 'x'").get(0);
        assertEquals(List.of("a", "b"), stmt.projection());
        assertEquals("t", stmt.table());
        AndExpr and = assertInstanceOf(AndExpr.class, stmt.where());
        assertEquals(new ComparisonExpr(new ColumnExpr("a"), "=", new LiteralExpr(1L)), and.left());
        assertEquals(new ComparisonExpr(new ColumnExpr("b"), ">", new LiteralExpr("x")), and.right());
    }

    @Test
    void parsesWhereOrAndNot() {
        Expr where = ((SelectStatement) SqlParser.parse("SELECT * FROM t WHERE a <> 'x' OR b IS NULL").get(0)).where();
        assertInstanceOf(OrExpr.class, where);
        OrExpr or = (OrExpr) where;
        assertEquals(new ComparisonExpr(new ColumnExpr("a"), "<>", new LiteralExpr("x")), or.left());
        assertEquals(new IsNullExpr(new ColumnExpr("b"), false), or.right());

        where = ((SelectStatement) SqlParser.parse("SELECT * FROM t WHERE NOT a = 1").get(0)).where();
        assertEquals(new NotExpr(new ComparisonExpr(new ColumnExpr("a"), "=", new LiteralExpr(1L))), where);

        where = ((SelectStatement) SqlParser.parse("SELECT * FROM t WHERE a LIKE 'a%'").get(0)).where();
        assertEquals(new LikeExpr(new ColumnExpr("a"), new LiteralExpr("a%"), false), where);
    }

    @Test
    void parsesWhereWithNegativeNumbers() {
        SelectStatement stmt = (SelectStatement) SqlParser.parse("SELECT * FROM t WHERE a >= -5").get(0);
        assertEquals(new ComparisonExpr(new ColumnExpr("a"), ">=", new LiteralExpr(-5L)), stmt.where());
    }

    @Test
    void throwsOnMalformedSelect() {
        assertThrows(SqlParseException.class, () -> SqlParser.parse("SELECT FROM t"));
        assertThrows(SqlParseException.class, () -> SqlParser.parse("SELECT a FROM"));
        assertThrows(SqlParseException.class, () -> SqlParser.parse("SELECT a FROM t WHERE"));
        assertThrows(SqlParseException.class, () -> SqlParser.parse("SELECT a FROM t WHERE = 1"));
    }

    @Test
    void parsesInsert() {
        List<Statement> statements = SqlParser.parse("INSERT INTO t VALUES (1, 'x', NULL)");
        assertEquals(1, statements.size());
        InsertStatement stmt = (InsertStatement) statements.get(0);
        assertEquals("INSERT", stmt.commandName());
        assertEquals("t", stmt.table());
        assertEquals(List.of(), stmt.columns());
        assertEquals(Arrays.asList(1L, "x", null), stmt.values());
    }

    @Test
    void parsesInsertWithColumnList() {
        InsertStatement stmt = (InsertStatement) SqlParser.parse("INSERT INTO t (a, b) VALUES (2, 3.5)").get(0);
        assertEquals("t", stmt.table());
        assertEquals(List.of("a", "b"), stmt.columns());
        assertEquals(Arrays.asList(2L, 3.5), stmt.values());
    }

    @Test
    void parsesInsertWithSignedValues() {
        InsertStatement stmt = (InsertStatement) SqlParser.parse("INSERT INTO t VALUES (-1, +2.5)").get(0);
        assertEquals(Arrays.asList(-1L, 2.5), stmt.values());
    }

    @Test
    void parsesMultiRowInsert() {
        InsertStatement stmt = (InsertStatement) SqlParser.parse(
                "INSERT INTO t (a, b) VALUES (1, 'x'), (2, 'y'), (3, NULL)").get(0);
        assertEquals(List.of("a", "b"), stmt.columns());
        assertEquals(3, stmt.rows().size());
        assertEquals(Arrays.asList(1L, "x"), stmt.rows().get(0));
        assertEquals(Arrays.asList(2L, "y"), stmt.rows().get(1));
        assertEquals(Arrays.asList(3L, null), stmt.rows().get(2));
        assertEquals(Arrays.asList(1L, "x"), stmt.values(), "values() is the first tuple");
    }

    @Test
    void throwsOnMalformedMultiRowInsert() {
        assertThrows(SqlParseException.class, () -> SqlParser.parse("INSERT INTO t VALUES (1),"));
        assertThrows(SqlParseException.class, () -> SqlParser.parse("INSERT INTO t VALUES (1), ()"));
        assertThrows(SqlParseException.class, () -> SqlParser.parse("INSERT INTO t VALUES (1) (2)"));
    }

    @Test
    void selectStatementBuilder() {
        Expr where = new ComparisonExpr(new ColumnExpr("a"), "=", new LiteralExpr(1L));
        SelectStatement stmt = SelectStatement.builder()
                .projection(List.of("a", "b"))
                .table("t")
                .where(where)
                .build();
        assertEquals(List.of("a", "b"), stmt.projection());
        assertEquals("t", stmt.table());
        assertEquals(where, stmt.where());
        assertEquals("SELECT", stmt.commandName());

        SelectStatement star = SelectStatement.builder().table("t").build();
        assertEquals(List.of(), star.projection());
        assertTrue(star.isStarProjection() == false);
    }

    @Test
    void throwsOnMalformedInsert() {
        assertThrows(SqlParseException.class, () -> SqlParser.parse("INSERT INTO t"));
        assertThrows(SqlParseException.class, () -> SqlParser.parse("INSERT INTO t VALUES"));
        assertThrows(SqlParseException.class, () -> SqlParser.parse("INSERT INTO t VALUES (1,)"));
        assertThrows(SqlParseException.class, () -> SqlParser.parse("INSERT INTO t (a) VALUES ('unterminated"));
    }

    @Test
    void parsesSelectWithOrderByAndLimit() {
        SelectStatement stmt = (SelectStatement) SqlParser.parse(
                "SELECT a, b FROM t WHERE a > 0 ORDER BY b DESC, a ASC LIMIT 10 OFFSET 5").get(0);
        assertEquals(List.of(
                new SelectStatement.OrderItem("b", true),
                new SelectStatement.OrderItem("a", false)), stmt.orderBy());
        assertEquals(10L, stmt.limit());
        assertEquals(5L, stmt.offset());
        assertInstanceOf(Expr.ComparisonExpr.class, stmt.where());
    }

    @Test
    void parsesSelectDefaultsAndLegacyLimitCommaForm() {
        SelectStatement plain = (SelectStatement) SqlParser.parse("SELECT * FROM t").get(0);
        assertEquals(List.of(), plain.orderBy());
        assertNull(plain.limit());
        assertNull(plain.offset());

        // SQLite's "LIMIT offset, count" legacy form.
        SelectStatement commaForm = (SelectStatement) SqlParser.parse("SELECT * FROM t LIMIT 5, 10").get(0);
        assertEquals(10L, commaForm.limit());
        assertEquals(5L, commaForm.offset());

        SelectStatement orderOnly = (SelectStatement) SqlParser.parse("SELECT * FROM t ORDER BY a").get(0);
        assertEquals(List.of(new SelectStatement.OrderItem("a", false)), orderOnly.orderBy());
        assertNull(orderOnly.limit());
    }

    @Test
    void throwsOnMalformedSelectClauses() {
        assertThrows(SqlParseException.class, () -> SqlParser.parse("SELECT * FROM t ORDER BY"));
        assertThrows(SqlParseException.class, () -> SqlParser.parse("SELECT * FROM t ORDER a"));
        assertThrows(SqlParseException.class, () -> SqlParser.parse("SELECT * FROM t LIMIT"));
        assertThrows(SqlParseException.class, () -> SqlParser.parse("SELECT * FROM t LIMIT 2.5"));
        assertThrows(SqlParseException.class, () -> SqlParser.parse("SELECT * FROM t LIMIT a"));
    }

    @Test
    void parsesDistinctProjection() {
        SelectStatement stmt = (SelectStatement) SqlParser.parse("SELECT DISTINCT b FROM t").get(0);
        assertTrue(stmt.distinct());
        assertEquals(List.of("b"), stmt.projection());
        assertFalse(((SelectStatement) SqlParser.parse("SELECT b FROM t").get(0)).distinct());
    }

    @Test
    void parsesInAndBetween() {
        SelectStatement in = (SelectStatement) SqlParser.parse("SELECT * FROM t WHERE a IN (1, 2, 'x')").get(0);
        Expr.InExpr inExpr = assertInstanceOf(Expr.InExpr.class, in.where());
        assertEquals(3, inExpr.items().size());
        assertFalse(inExpr.negated());
        assertEquals(1L, ((Expr.LiteralExpr) inExpr.items().get(0)).value());

        SelectStatement notIn = (SelectStatement) SqlParser.parse("SELECT * FROM t WHERE a NOT IN (1)").get(0);
        assertTrue(assertInstanceOf(Expr.InExpr.class, notIn.where()).negated());

        SelectStatement between = (SelectStatement) SqlParser.parse("SELECT * FROM t WHERE a BETWEEN 1 AND 5").get(0);
        Expr.BetweenExpr b = assertInstanceOf(Expr.BetweenExpr.class, between.where());
        assertEquals(1L, ((Expr.LiteralExpr) b.low()).value());
        assertEquals(5L, ((Expr.LiteralExpr) b.high()).value());
        assertFalse(b.negated());

        SelectStatement notBetween = (SelectStatement) SqlParser.parse("SELECT * FROM t WHERE a NOT BETWEEN 1 AND 5").get(0);
        assertTrue(assertInstanceOf(Expr.BetweenExpr.class, notBetween.where()).negated());

        // BETWEEN bounds may be column references.
        SelectStatement cols = (SelectStatement) SqlParser.parse("SELECT * FROM t WHERE a BETWEEN b AND c").get(0);
        Expr.BetweenExpr cb = assertInstanceOf(Expr.BetweenExpr.class, cols.where());
        assertEquals(new ColumnExpr("b"), cb.low());
        assertEquals(new ColumnExpr("c"), cb.high());
    }

    @Test
    void throwsOnMalformedInBetweenDistinct() {
        assertThrows(SqlParseException.class, () -> SqlParser.parse("SELECT * FROM t WHERE a IN"));
        assertThrows(SqlParseException.class, () -> SqlParser.parse("SELECT * FROM t WHERE a IN ()"));
        assertThrows(SqlParseException.class, () -> SqlParser.parse("SELECT * FROM t WHERE a IN (1,"));
        assertThrows(SqlParseException.class, () -> SqlParser.parse("SELECT * FROM t WHERE a BETWEEN 1"));
        assertThrows(SqlParseException.class, () -> SqlParser.parse("SELECT * FROM t WHERE a BETWEEN 1 OR 2"));
        assertThrows(SqlParseException.class, () -> SqlParser.parse("SELECT * FROM t WHERE a NOT FOO"));
        assertThrows(SqlParseException.class, () -> SqlParser.parse("SELECT DISTINCT"));
    }

    @Test
    void parsesParenthesizedWhereGroups() {
        // Parentheses override AND/OR precedence: (a=1 OR a=2) AND b='x'
        SelectStatement grouped = (SelectStatement) SqlParser.parse(
                "SELECT * FROM t WHERE (a = 1 OR a = 2) AND b = 'x'").get(0);
        Expr.AndExpr and = assertInstanceOf(Expr.AndExpr.class, grouped.where());
        assertInstanceOf(Expr.OrExpr.class, and.left());
        assertInstanceOf(Expr.ComparisonExpr.class, and.right());

        // Without the parens the same text parses as OR on top (precedence differs).
        SelectStatement ungrouped = (SelectStatement) SqlParser.parse(
                "SELECT * FROM t WHERE a = 1 OR a = 2 AND b = 'x'").get(0);
        assertInstanceOf(Expr.OrExpr.class, ungrouped.where());

        // Redundant and NOT (...) groupings.
        SelectStatement nested = (SelectStatement) SqlParser.parse(
                "SELECT * FROM t WHERE ((a = 1))").get(0);
        assertInstanceOf(Expr.ComparisonExpr.class, nested.where());

        SelectStatement notGroup = (SelectStatement) SqlParser.parse(
                "SELECT * FROM t WHERE NOT (a = 1 AND b = 'x')").get(0);
        Expr.NotExpr not = assertInstanceOf(Expr.NotExpr.class, notGroup.where());
        assertInstanceOf(Expr.AndExpr.class, not.inner());
    }

    @Test
    void throwsOnUnbalancedParentheses() {
        assertThrows(SqlParseException.class, () -> SqlParser.parse("SELECT * FROM t WHERE (a = 1"));
        assertThrows(SqlParseException.class, () -> SqlParser.parse("SELECT * FROM t WHERE a = 1)"));
        assertThrows(SqlParseException.class, () -> SqlParser.parse("SELECT * FROM t WHERE ()"));
        assertThrows(SqlParseException.class, () -> SqlParser.parse("SELECT * FROM t WHERE (a = 1))"));
    }

    @Test
    void parsesUpdate() {
        List<Statement> statements = SqlParser.parse("UPDATE t SET a = 1, b = 'x' WHERE a > 0");
        assertEquals(1, statements.size());
        UpdateStatement stmt = (UpdateStatement) statements.get(0);
        assertEquals("UPDATE", stmt.commandName());
        assertEquals("t", stmt.table());
        assertEquals(List.of("a", "b"), stmt.assignments().stream().map(UpdateStatement.Assignment::column).toList());
        assertEquals(List.of(1L, "x"),
                stmt.assignments().stream()
                        .map(a -> ((Expr.LiteralExpr) a.value()).value())
                        .toList());
        assertInstanceOf(Expr.ComparisonExpr.class, stmt.where());
    }

    @Test
    void parsesUpdateWithoutWhere() {
        UpdateStatement stmt = (UpdateStatement) SqlParser.parse("UPDATE t SET a = NULL").get(0);
        assertEquals("t", stmt.table());
        assertNull(stmt.where());
        assertEquals(1, stmt.assignments().size());
    }

    @Test
    void parsesUpdateWithColumnOperand() {
        // A bare identifier on the SET right-hand side is a column reference (SQLite semantics).
        UpdateStatement stmt = (UpdateStatement) SqlParser.parse("UPDATE t SET b = a").get(0);
        assertEquals(new ColumnExpr("a"), stmt.assignments().get(0).value());
    }

    @Test
    void parsesDelete() {
        List<Statement> statements = SqlParser.parse("DELETE FROM t");
        assertEquals(1, statements.size());
        DeleteStatement stmt = (DeleteStatement) statements.get(0);
        assertEquals("DELETE", stmt.commandName());
        assertEquals("t", stmt.table());
        assertNull(stmt.where());

        stmt = (DeleteStatement) SqlParser.parse("DELETE FROM t WHERE a = 1").get(0);
        assertInstanceOf(Expr.ComparisonExpr.class, stmt.where());
    }

    @Test
    void parsesDropTableAndIndex() {
        DropTableStatement tableStmt = (DropTableStatement) SqlParser.parse("DROP TABLE t").get(0);
        assertEquals("DROP", tableStmt.commandName());
        assertEquals("t", tableStmt.table());
        assertFalse(tableStmt.ifExists());

        DropTableStatement ifExistsStmt = (DropTableStatement) SqlParser.parse("drop table if exists t").get(0);
        assertTrue(ifExistsStmt.ifExists());

        DropIndexStatement indexStmt = (DropIndexStatement) SqlParser.parse("DROP INDEX idx").get(0);
        assertEquals("idx", indexStmt.name());
        assertFalse(indexStmt.ifExists());
    }

    @Test
    void throwsOnMalformedUpdateAndDelete() {
        assertThrows(SqlParseException.class, () -> SqlParser.parse("UPDATE t"));
        assertThrows(SqlParseException.class, () -> SqlParser.parse("UPDATE t SET"));
        assertThrows(SqlParseException.class, () -> SqlParser.parse("UPDATE t SET a = 1 WHERE"));
        assertThrows(SqlParseException.class, () -> SqlParser.parse("DELETE FROM"));
        assertThrows(SqlParseException.class, () -> SqlParser.parse("DROP"));
        assertThrows(SqlParseException.class, () -> SqlParser.parse("DROP TABLE"));
    }
}
