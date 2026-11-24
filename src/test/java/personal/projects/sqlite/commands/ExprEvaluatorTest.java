package personal.projects.sqlite.commands;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import personal.projects.sqlite.parser.Expr;
import personal.projects.sqlite.parser.SelectStatement;
import personal.projects.sqlite.parser.SqlParser;

/**
 * Unit tests for the shared WHERE-clause evaluator used by SELECT, UPDATE and
 * DELETE: comparison operators, AND/OR/NOT, LIKE, IS NULL, three-valued IN and
 * BETWEEN semantics, and operand resolution (columns, rowid, literals).
 */
class ExprEvaluatorTest {

    /** Row under test: a = 1, b = 'abc', n = NULL, rowid = 7. */
    private static final long ROW_ID = 7;
    private static final List<String> TABLE_COLUMNS = List.of("a", "b", "n");
    private static final List<Object> ROW = java.util.Arrays.asList(1L, "abc", null);

    private static Expr where(String condition) {
        SelectStatement stmt = (SelectStatement) SqlParser.parse("SELECT * FROM t WHERE " + condition).get(0);
        return stmt.where();
    }

    private static boolean matches(String condition) {
        return ExprEvaluator.matches(where(condition), ROW_ID, ROW, TABLE_COLUMNS);
    }

    @Test
    void nullWhereMatchesEveryRow() {
        assertTrue(ExprEvaluator.matches(null, ROW_ID, ROW, TABLE_COLUMNS));
    }

    @Test
    void numericComparisonsAcrossIntegerAndFloatingPoint() {
        assertTrue(matches("a = 1"));
        assertFalse(matches("a = 2"));
        assertTrue(matches("a != 2"));
        assertTrue(matches("a <> 2"));
        assertTrue(matches("a < 2"));
        assertFalse(matches("a < 1"));
        assertTrue(matches("a <= 1"));
        assertTrue(matches("a >= 1"));
        assertFalse(matches("a >= 2"));
        // Long vs Double compares numerically, not lexically.
        assertTrue(ExprEvaluator.matches(where("a < 1.5"), ROW_ID, ROW, TABLE_COLUMNS));
    }

    @Test
    void stringComparisons() {
        assertTrue(matches("b = 'abc'"));
        assertFalse(matches("b = 'xyz'"));
        assertTrue(matches("b < 'abd'"));
        assertTrue(matches("b != 'xyz'"));
        // NULL never compares equal or unequal — SQL three-valued logic.
        assertFalse(matches("n = 1"));
        assertFalse(matches("n != 1"));
    }

    @Test
    void andOrNotComposeWithSqlPrecedence() {
        // "a = 1 OR a = 2 AND b = 'x'" parses as OR(a=1, AND(a=2, b='x')): AND binds tighter.
        assertTrue(matches("a = 1 OR a = 2 AND b = 'x'"));              // left side true
        assertFalse(matches("a = 2 AND b = 'x' OR a = 9"));             // a=1 fails both disjuncts
        assertTrue(matches("a = 2 AND b = 'x' OR a = 1"));              // right disjunct true
        assertFalse(matches("NOT a = 1"));
        assertTrue(matches("NOT a = 2"));
        assertTrue(matches("a = 1 AND (b = 'abc' OR n IS NULL)"));
        assertFalse(matches("a = 2 AND (b = 'abc' OR n IS NULL)"));
    }

    @Test
    void likeMatchesWildcardsCaseInsensitively() {
        assertTrue(matches("b LIKE 'abc'"));
        assertTrue(matches("b LIKE 'a%'"));
        assertTrue(matches("b LIKE '%c'"));
        assertTrue(matches("b LIKE 'a_c'"));
        assertTrue(matches("b LIKE '%'"));
        assertTrue(matches("b LIKE 'ABC'"));          // case-insensitive
        assertFalse(matches("b LIKE 'x%'"));
        assertFalse(matches("b LIKE 'ab'"));           // '_' must consume exactly one char
        // NOT LIKE negates, and NULL LIKE anything is no match either way.
        assertTrue(matches("b NOT LIKE 'x%'"));
        assertFalse(matches("b NOT LIKE 'a%'"));
        assertFalse(matches("n LIKE '%'"));
        assertFalse(matches("n NOT LIKE '%'"));
    }

    @Test
    void isNullAndIsNotNull() {
        assertTrue(matches("n IS NULL"));
        assertFalse(matches("a IS NULL"));
        assertTrue(matches("a IS NOT NULL"));
        assertFalse(matches("n IS NOT NULL"));
    }

    @Test
    void inMembershipFollowsThreeValuedLogic() {
        assertTrue(matches("a IN (1, 2, 3)"));
        assertFalse(matches("a IN (2, 3)"));
        assertTrue(matches("a NOT IN (2, 3)"));
        assertFalse(matches("a NOT IN (1, 2)"));
        // NULL operand: IN and NOT IN are both "no match".
        assertFalse(matches("n IN (1)"));
        assertFalse(matches("n NOT IN (1)"));
        // NULL inside the list makes non-matches undecidable -> no match either way,
        // while a real match still wins.
        assertTrue(matches("a IN (1, n)"));
        assertFalse(matches("a IN (2, n)"));
        assertFalse(matches("a NOT IN (2, n)"));
        assertTrue(matches("a NOT IN (2, 3)"));
        // Mixed types compare numerically: 1 (Long) equals 1.0 (Double).
        assertTrue(matches("a IN (1.0, 2.0)"));
    }

    @Test
    void betweenIsInclusiveAndHonorsNulls() {
        assertTrue(matches("a BETWEEN 1 AND 5"));
        assertTrue(matches("a BETWEEN 1 AND 1"));      // bounds are inclusive
        assertFalse(matches("a BETWEEN 2 AND 5"));
        assertTrue(matches("a NOT BETWEEN 2 AND 5"));
        assertFalse(matches("a NOT BETWEEN 1 AND 5"));
        // A NULL anywhere makes both BETWEEN and NOT BETWEEN "no match".
        assertFalse(matches("a BETWEEN 1 AND n"));
        assertFalse(matches("a NOT BETWEEN 1 AND n"));
        assertFalse(matches("n BETWEEN 1 AND 5"));
    }

    @Test
    void rowidIsResolvableAsAnOperand() {
        assertTrue(matches("rowid = 7"));
        assertFalse(matches("rowid = 8"));
        assertEquals(ROW_ID, ExprEvaluator.evaluate(new Expr.ColumnExpr("rowid"), ROW_ID, ROW, TABLE_COLUMNS));
    }

    @Test
    void evaluateResolvesColumnsAndLiterals() {
        assertEquals(1L, ExprEvaluator.evaluate(new Expr.ColumnExpr("a"), ROW_ID, ROW, TABLE_COLUMNS));
        assertEquals("abc", ExprEvaluator.evaluate(new Expr.ColumnExpr("b"), ROW_ID, ROW, TABLE_COLUMNS));
        assertNull(ExprEvaluator.evaluate(new Expr.ColumnExpr("n"), ROW_ID, ROW, TABLE_COLUMNS));
        // A missing column is a hard error, not a silent NULL.
        assertThrows(IllegalArgumentException.class,
                () -> ExprEvaluator.evaluate(new Expr.ColumnExpr("missing"), ROW_ID, ROW, TABLE_COLUMNS));
        assertThrows(IllegalArgumentException.class,
                () -> ExprEvaluator.matches(where("missing = 1"), ROW_ID, ROW, TABLE_COLUMNS));
    }

    @Test
    void bareColumnAsPredicateIsNullCheck() {
        // WHERE-style predicates allow a bare column (truthiness = non-NULL).
        assertTrue(ExprEvaluator.matches(new Expr.ColumnExpr("a"), ROW_ID, ROW, TABLE_COLUMNS));
        assertFalse(ExprEvaluator.matches(new Expr.ColumnExpr("n"), ROW_ID, ROW, TABLE_COLUMNS));
        assertTrue(ExprEvaluator.matches(new Expr.LiteralExpr(1), ROW_ID, ROW, TABLE_COLUMNS));
        assertFalse(ExprEvaluator.matches(new Expr.LiteralExpr(null), ROW_ID, ROW, TABLE_COLUMNS));
    }

    @Test
    void indexOfColumnIsCaseInsensitive() {
        assertEquals(0, ExprEvaluator.indexOfColumn(TABLE_COLUMNS, "a"));
        assertEquals(1, ExprEvaluator.indexOfColumn(TABLE_COLUMNS, "B"));
        assertEquals(2, ExprEvaluator.indexOfColumn(TABLE_COLUMNS, "N"));
        assertEquals(-1, ExprEvaluator.indexOfColumn(TABLE_COLUMNS, "missing"));
    }
}
