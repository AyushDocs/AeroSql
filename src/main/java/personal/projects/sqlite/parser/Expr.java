package personal.projects.sqlite.parser;

/**
 * Expression nodes of the WHERE clause of a {@link SelectStatement}.
 *
 * <p>The grammar:
 *
 * <pre>
 *   OrExpr       := AndExpr ("OR" AndExpr)*
 *   AndExpr      := NotExpr ("AND" NotExpr)*
 *   NotExpr      := "NOT" NotExpr | ComparisonExpr
 *   ComparisonExpr := Operand ("IS" ["NOT"] "NULL" | ["NOT"] "LIKE" Operand
 *                     | RelOp Operand)
 *   Operand      := Literal | Column
 *   Literal      := STRING | NUMBER | "NULL"
 *   RelOp        := "=" | "!=" | "<>" | "<" | "<=" | ">" | ">="
 * </pre>
 *
 * <p>Node types are package-private; {@link Expr} is the public surface.
 */
public sealed interface Expr
        permits ColumnExpr, LiteralExpr, ComparisonExpr, AndExpr, OrExpr, NotExpr, LikeExpr, IsNullExpr {
}

/** A column reference by name. */
record ColumnExpr(String name) implements Expr {}

/** A literal value: {@link String}, {@link Long}, {@link Double} or {@code null} for SQL NULL. */
record LiteralExpr(Object value) implements Expr {}

/** A comparison between two operands: {@code left op right}. */
record ComparisonExpr(Expr left, String operator, Expr right) implements Expr {}

/** Boolean conjunction of two expressions. */
record AndExpr(Expr left, Expr right) implements Expr {}

/** Boolean disjunction of two expressions. */
record OrExpr(Expr left, Expr right) implements Expr {}

/** Negation of an expression. */
record NotExpr(Expr inner) implements Expr {}

/** A {@code LIKE} test, optionally negated. */
record LikeExpr(Expr value, Expr pattern, boolean negated) implements Expr {}

/** An {@code IS [NOT] NULL} test. */
record IsNullExpr(Expr value, boolean negated) implements Expr {}
