package personal.projects.sqlite.commands;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import personal.projects.sqlite.entities.BTreeReader;
import personal.projects.sqlite.exceptions.TableNotFoundException;
import personal.projects.sqlite.parser.ExprVisitor;
import personal.projects.sqlite.parser.Expr;
import personal.projects.sqlite.parser.Expr.AndExpr;
import personal.projects.sqlite.parser.Expr.ColumnExpr;
import personal.projects.sqlite.parser.Expr.ComparisonExpr;
import personal.projects.sqlite.parser.Expr.IsNullExpr;
import personal.projects.sqlite.parser.Expr.LikeExpr;
import personal.projects.sqlite.parser.Expr.LiteralExpr;
import personal.projects.sqlite.parser.Expr.NotExpr;
import personal.projects.sqlite.parser.Expr.OrExpr;
import personal.projects.sqlite.parser.SelectStatement;
import personal.projects.sqlite.parser.SqlParser;
import personal.projects.sqlite.parser.Statement;
import personal.projects.sqlite.utils.ConsoleTable;

/**
 * A SELECT command: executes a {@link SelectStatement} parsed by
 * {@link SqlParser} and prints the matching rows as a table.
 */
public class SelectCommand implements Command {

    @Override
    public String getName() {
        return "SELECT";
    }

    /**
     * Legacy entry point: parses the raw command line with {@link SqlParser} and
     * delegates to {@link #execute(CommandContext, Statement)}.
     */
    @Override
    public CommandResult execute(CommandContext context) {
        List<Statement> statements = SqlParser.parse(getName() + " " + String.join(" ", context.parameters()));
        if (statements.size() != 1 || !(statements.get(0) instanceof SelectStatement select)) {
            return CommandResult.FAILURE.output("Invalid SELECT syntax. Use: SELECT [columns] FROM <tableName> [WHERE ...]");
        }
        return execute(context, select);
    }

    @Override
    public CommandResult execute(CommandContext context, Statement statement) {
        if (statement instanceof SelectStatement select) {
            return executeSelect(context, select);
        }
        return execute(context);
    }

    private CommandResult executeSelect(CommandContext context, SelectStatement select) {
        String tableName = select.table();
        requireTableExists(context.reader(), tableName);

        List<BTreeReader.Row> schemaRows = context.reader().readTable(1);
        BTreeReader.Row tableEntry = findTableEntry(schemaRows, tableName);

        int rootPage = (int) (long) tableEntry.columns().get(3);
        String createSql = (String) tableEntry.columns().get(4);

        List<String> tableColumns = extractHeaders(createSql);
        // extractHeaders() prefixes a synthetic "rowid"; remove it so indices align
        // with BTreeReader.Row.columns() (CREATE TABLE columns only).
        if (!tableColumns.isEmpty() && "rowid".equalsIgnoreCase(tableColumns.get(0))) {
            tableColumns.remove(0);
        }

        Expr where = select.where();
        IndexCandidate candidate = where instanceof ComparisonExpr cmp
                ? toIndexCandidate(cmp, tableColumns) : null;
        IndexPlan plan = planIndex(context, schemaRows, tableName, tableColumns, candidate);

        List<BTreeReader.Row> dataRows;
        if (plan != null) {
            // Index-driven read: resolve matching rowids via the index, then fetch
            // only those rows from the table b-tree keyed by rowid.
            byte[] key = context.writer().encodeRecord(List.of(plan.value()));
            List<Long> rowIds = context.reader().searchIndex(plan.rootPage(), key, 1, plan.operator());
            List<BTreeReader.Row> matched = new ArrayList<>();
            for (long id : rowIds) {
                BTreeReader.Row row = context.reader().readRowById(rootPage, id);
                if (row != null) matched.add(row);
            }
            matched.sort(Comparator.comparingLong(BTreeReader.Row::rowId));
            dataRows = matched;
        } else {
            dataRows = context.reader().readTable(rootPage);
        }

        boolean allColumns = select.isStarProjection();
        List<Integer> columnIndexes = allColumns ? null : resolveProjection(select.projection(), tableColumns);

        List<String> headers = new ArrayList<>();
        if (allColumns) {
            headers.add("rowid");
            headers.addAll(tableColumns);
        } else {
            headers.addAll(select.projection());
        }

        ConsoleTable table = new ConsoleTable(headers);
        boolean anyOutput = false;
        for (BTreeReader.Row row : dataRows) {
            if (!evalWhere(where, row.rowId(), row.columns(), tableColumns)) {
                continue;
            }
            anyOutput = true;
            List<Object> displayCols = new ArrayList<>();
            if (allColumns) {
                displayCols.add(row.rowId());
                displayCols.addAll(row.columns());
            } else {
                for (int idx : columnIndexes) {
                    displayCols.add(idx < row.columns().size() ? row.columns().get(idx) : null);
                }
            }
            table.addRow(displayCols);
        }

        if (!anyOutput) {
            return CommandResult.SUCCESS.output("Empty set.");
        }
        return CommandResult.SUCCESS.output(table.format());
    }

    /** A single-column point or range predicate derived from the parsed WHERE tree. */
    private record IndexCandidate(int columnIndex, String operator, Object value) {}

    /** A resolved index access path: the index b-tree root plus the value/operator to probe it with. */
    private record IndexPlan(int rootPage, Object value, String operator) {}

    private static final Pattern INDEX_COLUMNS_PATTERN = Pattern.compile(
            "CREATE\\s+(UNIQUE\\s+)?INDEX\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?\\w+\\s+ON\\s+\\w+\\s*\\((.+)\\)",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    /**
     * Chooses an index to accelerate {@code candidate} on {@code tblName}. A usable index is one
     * whose FIRST indexed column matches the predicate's column, because the index b-tree orders
     * records by that leading key (composite indexes may still serve a leading-column predicate).
     */
    private IndexPlan planIndex(CommandContext context, List<BTreeReader.Row> schemaRows, String tblName,
                                List<String> tableColumns, IndexCandidate candidate) {
        if (candidate == null || candidate.columnIndex() < 0 || candidate.columnIndex() >= tableColumns.size()) {
            return null;
        }
        String predColumn = tableColumns.get(candidate.columnIndex());
        for (BTreeReader.Row row : schemaRows) {
            if (!"index".equals(row.columns().get(0))) continue;
            if (!tblName.equalsIgnoreCase((String) row.columns().get(2))) continue;
            Matcher m = INDEX_COLUMNS_PATTERN.matcher((String) row.columns().get(4));
            if (!m.find()) continue;
            List<String> indexColumns = CreateTableHandler.parseColumnNames(m.group(2));
            if (indexColumns.isEmpty() || !predColumn.equalsIgnoreCase(indexColumns.get(0))) continue;
            return new IndexPlan((int) (long) row.columns().get(3), candidate.value(), candidate.operator());
        }
        return null;
    }

    private static IndexCandidate toIndexCandidate(ComparisonExpr cmp, List<String> tableColumns) {
        IndexCandidate forward = candidateFrom(cmp.left(), cmp.operator(), cmp.right(), tableColumns);
        if (forward != null) {
            return forward;
        }
        if (cmp.left() instanceof LiteralExpr && cmp.right() instanceof ColumnExpr) {
            // mirrored comparison: literal op column  ==  column mirrored-op literal
            return candidateFrom(cmp.right(), mirrorOperator(cmp.operator()), cmp.left(), tableColumns);
        }
        return null;
    }

    private static IndexCandidate candidateFrom(Expr columnExpr, String op, Expr literalExpr,
                                               List<String> tableColumns) {
        if (!(columnExpr instanceof ColumnExpr c) || !(literalExpr instanceof LiteralExpr l)) {
            return null;
        }
        if (isRowId(c.name())) {
            return null;              // rowid has no physical index
        }
        int columnIndex = indexOfColumn(tableColumns, c.name());
        if (columnIndex < 0) {
            return null;              // no such column: nothing to probe
        }
        if (l.value() == null) {
            return null;              // index entries never match NULL comparisons
        }
        if (!supportedIndexOp(op)) {
            return null;
        }
        return new IndexCandidate(columnIndex, op, l.value());
    }

    private static boolean supportedIndexOp(String op) {
        return switch (op) {
            case "=", "<", "<=", ">", ">=" -> true;
            default -> false;
        };
    }

    private static String mirrorOperator(String op) {
        return switch (op) {
            case "<" -> ">";
            case ">" -> "<";
            case "<=" -> ">=";
            case ">=" -> "<=";
            default -> op;
        };
    }

    private static int indexOfColumn(List<String> columns, String name) {
        for (int i = 0; i < columns.size(); i++) {
            if (columns.get(i).equalsIgnoreCase(name)) {
                return i;
            }
        }
        return -1;
    }

    private static boolean isRowId(String name) {
        return "rowid".equalsIgnoreCase(name);
    }

    /** Evaluates a parsed WHERE expression against one row, using the {@link ExprVisitor} pattern. */
    private static boolean evalWhere(Expr where, long rowId, List<Object> columns, List<String> tableColumns) {
        return where == null ? true : where.accept(new WhereEvaluator(rowId, columns, tableColumns));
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
            boolean matched = value != null && pattern != null && like(value.toString(), pattern.toString());
            return node.negated() ? !matched : matched;
        }

        @Override
        public Boolean visit(Expr.IsNullExpr node) {
            boolean valueIsNull = node.value().accept(operands) == null;
            return node.negated() ? !valueIsNull : valueIsNull;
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
        if (isRowId(name)) {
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

    private static BTreeReader.Row findTableEntry(List<BTreeReader.Row> schemaRows, String tableName) {
        return schemaRows.stream()
                .filter(row -> "table".equals(row.columns().get(0)) && tableName.equalsIgnoreCase((String) row.columns().get(1)))
                .findFirst()
                .orElseThrow(() -> new TableNotFoundException(tableName));
    }

    private static void requireTableExists(BTreeReader reader, String tableName) {
        boolean exists = reader.readTable(1).stream()
                .filter(row -> "table".equals(row.columns().get(0)))
                .anyMatch(row -> tableName.equalsIgnoreCase((String) row.columns().get(1)));
        if (!exists) throw new TableNotFoundException(tableName);
    }

    private List<Integer> resolveProjection(List<String> projection, List<String> tableColumns) {
        List<Integer> indexes = new ArrayList<>();
        for (String col : projection) {
            int idx = indexOfColumn(tableColumns, col);
            if (idx < 0) {
                throw new IllegalArgumentException("no such column: " + col);
            }
            indexes.add(idx);
        }
        return indexes;
    }

    private List<String> extractHeaders(String sql) {
        List<String> headers = new ArrayList<>();
        headers.add("rowid");

        try {
            Pattern p = Pattern.compile("\\((.*)\\)", Pattern.DOTALL);
            Matcher m = p.matcher(sql);
            if (m.find()) {
                String columnDefs = m.group(1);
                String[] parts = columnDefs.split(",");
                for (String part : parts) {
                    headers.add(part.trim().split("\\s+")[0]);
                }
            }
        } catch (Exception e) {
            headers.add("data...");
        }
        return headers;
    }
}
