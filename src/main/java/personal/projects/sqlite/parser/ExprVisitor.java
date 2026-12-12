package personal.projects.sqlite.parser;

public interface ExprVisitor<R> {

    R visit(Expr.ColumnExpr node);

    R visit(Expr.LiteralExpr node);

    default R visit(Expr.ComparisonExpr node) {
        throw new UnsupportedOperationException("Not an operand or unsupported: " + node);
    }

    default R visit(Expr.AndExpr node) {
        throw new UnsupportedOperationException("Not an operand or unsupported: " + node);
    }

    default R visit(Expr.OrExpr node) {
        throw new UnsupportedOperationException("Not an operand or unsupported: " + node);
    }

    default R visit(Expr.NotExpr node) {
        throw new UnsupportedOperationException("Not an operand or unsupported: " + node);
    }

    default R visit(Expr.LikeExpr node) {
        throw new UnsupportedOperationException("Not an operand or unsupported: " + node);
    }

    default R visit(Expr.IsNullExpr node) {
        throw new UnsupportedOperationException("Not an operand or unsupported: " + node);
    }

    default R visit(Expr.InExpr node) {
        throw new UnsupportedOperationException("Not an operand or unsupported: " + node);
    }

    default R visit(Expr.BetweenExpr node) {
        throw new UnsupportedOperationException("Not an operand or unsupported: " + node);
    }
}
