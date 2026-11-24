package personal.projects.sqlite.commands;

import java.util.List;
import java.util.regex.Pattern;

import personal.projects.sqlite.parser.Expr;
import personal.projects.sqlite.parser.ExprVisitor;

/**
 * Shared WHERE-clause evaluation for commands that consume parsed statements
 * (SELECT, UPDATE, DELETE). Traversal uses the Visitor pattern — each AST node
 * double-dispatches through {@link Expr#accept(ExprVisitor)}.
 */
public final class ExprEvaluator {

    private ExprEvaluator() {}

    /** True when {@code where} matches the row; a null WHERE matches every row. */
    public static boolean matches(Expr where, long rowId, List<Object> columns, List<String> tableColumns) {
        return where == null || where.accept(new WhereEvaluator(rowId, columns, tableColumns));
    }

    /** Evaluates a single expression (e.g. a SET assignment's operand) against the row. */
    public static Object evaluate(Expr expr, long rowId, List<Object> columns, List<String> tableColumns) {
        return expr.accept(new OperandEvaluator(rowId, columns, tableColumns));
    }

    /** Case-insensitive index of {@code name} in {@code columns}, or -1. */
    public static int indexOfColumn(List<String> columns, String name) {
        for (int i = 0; i < columns.size(); i++) {
            if (columns.get(i).equalsIgnoreCase(name)) {
                return i;
            }
        }
        return -1;
    }

    /** Where-clause evaluator: walks the parsed AST via double dispatch. */
    private static final class WhereEvaluator implements ExprVisitor<Boolean> {
        private final OperandEvaluator operands;

        WhereEvaluator(long rowId, List<Object> columns, List<String> tableColumns) {
            this.operands = new OperandEvaluator(rowId, columns, tableColumns);
        }

        @Override
        public Boolean visit(Expr.ColumnExpr node) {
            return node.accept(operands) != null;
        }

        @Override
        public Boolean visit(Expr.LiteralExpr node) {
            return node.value() != null;
        }

        @Override
        public Boolean visit(Expr.ComparisonExpr node) {
            return compareOperands(
                    node.left().accept(operands), node.right().accept(operands), node.operator());
        }

        @Override
        public Boolean visit(Expr.AndExpr node) {
            return node.left().accept(this) && node.right().accept(this);
        }

        @Override
        public Boolean visit(Expr.OrExpr node) {
            return node.left().accept(this) || node.right().accept(this);
        }

        @Override
        public Boolean visit(Expr.NotExpr node) {
            return !node.inner().accept(this);
        }

        @Override
        public Boolean visit(Expr.LikeExpr node) {
            Object value = node.value().accept(operands);
            Object pattern = node.pattern().accept(operands);
            if (value == null || pattern == null) {
                return false;   // NULL LIKE ... is NULL — matches nothing, for NOT LIKE too
            }
            boolean matched = like(value.toString(), pattern.toString());
            return node.negated() ? !matched : matched;
        }

        @Override
        public Boolean visit(Expr.IsNullExpr node) {
            boolean valueIsNull = node.value().accept(operands) == null;
            return node.negated() ? !valueIsNull : valueIsNull;
        }

        @Override
        public Boolean visit(Expr.InExpr node) {
            Object value = node.value().accept(operands);
            if (value == null) {
                return false;   // NULL IN (...) is NULL — matches nothing (same for NOT IN)
            }
            boolean matched = false;
            boolean sawNull = false;
            for (Expr item : node.items()) {
                Object candidate = item.accept(operands);
                if (candidate == null) {
                    sawNull = true;
                    continue;
                }
                if (compareOperands(value, candidate, "=")) {
                    matched = true;
                    break;
                }
            }
            if (matched) {
                return !node.negated();
            }
            if (sawNull) {
                return false;   // membership undecidable (NULL in the list) — no match either way
            }
            return node.negated();
        }

        @Override
        public Boolean visit(Expr.BetweenExpr node) {
            Object value = node.value().accept(operands);
            Object low = node.low().accept(operands);
            Object high = node.high().accept(operands);
            if (value == null || low == null || high == null) {
                return false;   // NULL anywhere makes BETWEEN (and NOT BETWEEN) NULL
            }
            boolean inside = compareOperands(value, low, ">=") && compareOperands(value, high, "<=");
            return node.negated() ? !inside : inside;
        }
    }

    /** Operand evaluator: resolves columns against the table columns and returns literals as-is. */
    private static final class OperandEvaluator implements ExprVisitor<Object> {
        private final long rowId;
        private final List<Object> columns;
        private final List<String> tableColumns;

        OperandEvaluator(long rowId, List<Object> columns, List<String> tableColumns) {
            this.rowId = rowId;
            this.columns = columns;
            this.tableColumns = tableColumns;
        }

        @Override
        public Object visit(Expr.ColumnExpr node) {
            return columnValue(node.name(), rowId, columns, tableColumns);
        }

        @Override
        public Object visit(Expr.LiteralExpr node) {
            return node.value();
        }
    }

    private static Object columnValue(String name, long rowId, List<Object> columns, List<String> tableColumns) {
        if ("rowid".equalsIgnoreCase(name)) {
            return rowId;
        }
        int idx = indexOfColumn(tableColumns, name);
        if (idx < 0) {
            throw new IllegalArgumentException("no such column: " + name);
        }
        return idx < columns.size() ? columns.get(idx) : null;
    }

    private static boolean compareOperands(Object actual, Object expected, String operator) {
        if (actual == null || expected == null) {
            return false;
        }
        int cmp = (actual instanceof Number a && expected instanceof Number b)
                ? Double.compare(a.doubleValue(), b.doubleValue())
                : actual.toString().compareTo(expected.toString());
        return matchResult(operator, cmp);
    }

    private static boolean matchResult(String operator, int comparison) {
        return switch (operator) {
            case "=" -> comparison == 0;
            case "!=", "<>" -> comparison != 0;
            case "<" -> comparison < 0;
            case "<=" -> comparison <= 0;
            case ">" -> comparison > 0;
            case ">=" -> comparison >= 0;
            default -> throw new IllegalArgumentException("Unsupported operator: " + operator);
        };
    }

    private static boolean like(String value, String pattern) {
        StringBuilder regex = new StringBuilder();
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '%') {
                regex.append(".*");
            } else if (c == '_') {
                regex.append(".");
            } else {
                regex.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return Pattern.compile(regex.toString(), Pattern.CASE_INSENSITIVE).matcher(value).matches();
    }
}
