package personal.projects.sqlite.parser;

/**
 * Visitor over the {@link Expr} nodes produced by the parser, giving the AST
 * extensible traversal (the classic Visitor pattern: {@code node.accept(visitor)}).
 *
 * <p>Where-clause evaluation in the engine is one implementation:
 * {@code SelectCommand.WhereEvaluator}; operand evaluation is another:
 * {@code OperandEvaluator}.
 *
 * @param <R> the visitor's result type
 */
public interface ExprVisitor<R> {

    /** Visits a {@link Expr.ColumnExpr}. */
    R visit(Expr.ColumnExpr node);

    /** Visits a {@link Expr.LiteralExpr}. */
    R visit(Expr.LiteralExpr node);

    /** Visits a {@link Expr.ComparisonExpr}. */
    default R visit(Expr.ComparisonExpr node) {
        throw new UnsupportedOperationException("Not an operand or unsupported: " + node);
    }

    /** Visits a {@link Expr.AndExpr}. */
    default R visit(Expr.AndExpr node) {
        throw new UnsupportedOperationException("Not an operand or unsupported: " + node);
    }

    /** Visits a {@link Expr.OrExpr}. */
    default R visit(Expr.OrExpr node) {
        throw new UnsupportedOperationException("Not an operand or unsupported: " + node);
    }

    /** Visits a {@link Expr.NotExpr}. */
    default R visit(Expr.NotExpr node) {
        throw new UnsupportedOperationException("Not an operand or unsupported: " + node);
    }

    /** Visits a {@link Expr.LikeExpr}. */
    default R visit(Expr.LikeExpr node) {
        throw new UnsupportedOperationException("Not an operand or unsupported: " + node);
    }

    /** Visits a {@link Expr.IsNullExpr}. */
    default R visit(Expr.IsNullExpr node) {
        throw new UnsupportedOperationException("Not an operand or unsupported: " + node);
    }

    /** Visits a {@link Expr.InExpr}. */
    default R visit(Expr.InExpr node) {
        throw new UnsupportedOperationException("Not an operand or unsupported: " + node);
    }

    /** Visits a {@link Expr.BetweenExpr}. */
    default R visit(Expr.BetweenExpr node) {
        throw new UnsupportedOperationException("Not an operand or unsupported: " + node);
    }
}
