package personal.projects.sqlite.parser;

import java.util.List;

/**
 * Expression nodes of the WHERE clause of a {@link SelectStatement}.
 *
 * <p>The grammar:
 *
 * <pre>
 *   OrExpr       := AndExpr ("OR" AndExpr)*
 *   AndExpr      := NotExpr ("AND" NotExpr)*
 *   NotExpr      := "NOT" NotExpr | "(" OrExpr ")" | ComparisonExpr
 *   ComparisonExpr := Operand ("IS" ["NOT"] "NULL" | ["NOT"] "LIKE" Operand
 *                     | ["NOT"] "IN" "(" Operand ("," Operand)* ")"
 *                     | ["NOT"] "BETWEEN" Operand "AND" Operand
 *                     | RelOp Operand)
 *   Operand      := Literal | Column
 *   Literal      := STRING | NUMBER | "NULL"
 *   RelOp        := "=" | "!=" | "<>" | "<" | "<=" | ">" | ">="
 * </pre>
 *
 * <p>Node types are nested records implementing {@link Expr#accept(ExprVisitor)};
 * see {@link ExprVisitor} for traversal.
 */
public interface Expr {

    /** Accepts a visitor: double-dispatch entry point of the Visitor pattern. */
    <R> R accept(ExprVisitor<R> visitor);

    /** A column reference by name (or {@code rowid}). */
    record ColumnExpr(String name) implements Expr {
        @Override
        public <R> R accept(ExprVisitor<R> visitor) {
            return visitor.visit(this);
        }
    }

    /** A literal value: {@link String}, {@link Long}, {@link Double} or {@code null} for SQL NULL. */
    record LiteralExpr(Object value) implements Expr {
        @Override
        public <R> R accept(ExprVisitor<R> visitor) {
            return visitor.visit(this);
        }
    }

    /** A comparison between two operands: {@code left op right}. */
    record ComparisonExpr(Expr left, String operator, Expr right) implements Expr {
        @Override
        public <R> R accept(ExprVisitor<R> visitor) {
            return visitor.visit(this);
        }
    }

    /** Boolean conjunction of two expressions. */
    record AndExpr(Expr left, Expr right) implements Expr {
        @Override
        public <R> R accept(ExprVisitor<R> visitor) {
            return visitor.visit(this);
        }
    }

    /** Boolean disjunction of two expressions. */
    record OrExpr(Expr left, Expr right) implements Expr {
        @Override
        public <R> R accept(ExprVisitor<R> visitor) {
            return visitor.visit(this);
        }
    }

    /** Negation of an expression. */
    record NotExpr(Expr inner) implements Expr {
        @Override
        public <R> R accept(ExprVisitor<R> visitor) {
            return visitor.visit(this);
        }
    }

    /** A {@code LIKE} test, optionally negated. */
    record LikeExpr(Expr value, Expr pattern, boolean negated) implements Expr {
        @Override
        public <R> R accept(ExprVisitor<R> visitor) {
            return visitor.visit(this);
        }
    }

    /** An {@code IS [NOT] NULL} test. */
    record IsNullExpr(Expr value, boolean negated) implements Expr {
        @Override
        public <R> R accept(ExprVisitor<R> visitor) {
            return visitor.visit(this);
        }
    }

    /** An {@code [NOT] IN (item, ...)} membership test. */
    record InExpr(Expr value, List<Expr> items, boolean negated) implements Expr {
        public InExpr {
            items = items == null ? List.of() : List.copyOf(items);
        }

        @Override
        public <R> R accept(ExprVisitor<R> visitor) {
            return visitor.visit(this);
        }
    }

    /** An {@code [NOT] BETWEEN low AND high} range test. */
    record BetweenExpr(Expr value, Expr low, Expr high, boolean negated) implements Expr {
        @Override
        public <R> R accept(ExprVisitor<R> visitor) {
            return visitor.visit(this);
        }
    }
}
