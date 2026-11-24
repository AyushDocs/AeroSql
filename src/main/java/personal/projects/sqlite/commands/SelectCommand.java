package personal.projects.sqlite.commands;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import personal.projects.sqlite.entities.BTreeReader;
import personal.projects.sqlite.parser.Expr;
import personal.projects.sqlite.parser.Expr.ColumnExpr;
import personal.projects.sqlite.parser.Expr.ComparisonExpr;
import personal.projects.sqlite.parser.Expr.LiteralExpr;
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
        TableSchema schema = TableSchema.resolve(context.reader(), tableName);
        int rootPage = schema.rootPage();
        List<String> tableColumns = schema.columns();

        Expr where = select.where();
        IndexCandidate candidate = where instanceof ComparisonExpr cmp
                ? toIndexCandidate(cmp, tableColumns) : null;
        IndexPlan plan = planIndex(schema, candidate);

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
            if (!ExprEvaluator.matches(where, row.rowId(), row.columns(), tableColumns)) {
                continue;
            }
            anyOutput = true;
            List<Object> displayCols = new ArrayList<>();
            if (allColumns) {
                displayCols.add(row.rowId());
                displayCols.addAll(row.columns());
            } else {
                for (int idx : columnIndexes) {
                    displayCols.add(idx < 0 ? row.rowId()
                            : idx < row.columns().size() ? row.columns().get(idx) : null);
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

    /**
     * Chooses an index to accelerate {@code candidate} on the table. A usable index is one
     * whose FIRST indexed column matches the predicate's column, because the index b-tree orders
     * records by that leading key (composite indexes may still serve a leading-column predicate).
     */
    private IndexPlan planIndex(TableSchema schema, IndexCandidate candidate) {
        if (candidate == null || candidate.columnIndex() < 0 || candidate.columnIndex() >= schema.columns().size()) {
            return null;
        }
        String predColumn = schema.columns().get(candidate.columnIndex());
        for (TableSchema.Index index : schema.indexes()) {
            if (index.columns().isEmpty() || !predColumn.equalsIgnoreCase(index.columns().get(0))) continue;
            return new IndexPlan(index.rootPage(), candidate.value(), candidate.operator());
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
        int columnIndex = ExprEvaluator.indexOfColumn(tableColumns, c.name());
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

    private static boolean isRowId(String name) {
        return "rowid".equalsIgnoreCase(name);
    }

    private List<Integer> resolveProjection(List<String> projection, List<String> tableColumns) {
        List<Integer> indexes = new ArrayList<>();
        for (String col : projection) {
            if ("rowid".equalsIgnoreCase(col)) {
                indexes.add(-1);   // sentinel resolved to BTreeReader.Row::rowId when displaying
                continue;
            }
            int idx = ExprEvaluator.indexOfColumn(tableColumns, col);
            if (idx < 0) {
                throw new IllegalArgumentException("no such column: " + col);
            }
            indexes.add(idx);
        }
        return indexes;
    }
}
