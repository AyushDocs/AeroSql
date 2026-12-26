package personal.projects.sqlite.commands;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import personal.projects.sqlite.domain.UserRow;
import personal.projects.sqlite.entities.BTreeReader;
import personal.projects.sqlite.parser.Expr;
import personal.projects.sqlite.parser.Expr.ColumnExpr;
import personal.projects.sqlite.parser.Expr.ComparisonExpr;
import personal.projects.sqlite.parser.Expr.LiteralExpr;
import personal.projects.sqlite.parser.SelectStatement;
import personal.projects.sqlite.parser.SqlParser;
import personal.projects.sqlite.parser.Statement;
import personal.projects.sqlite.utils.ConsoleTable;

public class SelectCommand implements Command {

    @Override
    public String getName() {
        return "SELECT";
    }

    @Override
    public CommandResult execute(CommandContext context) {
        if (context.parameters().isEmpty()) {
            return executeShorthand(context);
        }
        List<Statement> statements = SqlParser.parse(getName() + " " + String.join(" ", context.parameters()));
        if (statements.size() != 1 || !(statements.get(0) instanceof SelectStatement select)) {
            return CommandResult.failure("Invalid SELECT syntax. Use: SELECT [columns] FROM <tableName> [WHERE ...]");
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

    private CommandResult executeShorthand(CommandContext context) {
        List<UserRow> users = new UserRepository(context.database()).findAll();
        if (users.isEmpty()) {
            return CommandResult.success("Empty set.");
        }
        ConsoleTable table = new ConsoleTable(List.of("id", "username", "email"));
        for (UserRow user : users) {
            table.addRow(List.<Object>of(user.id(), user.username(), user.email()));
        }
        return CommandResult.success(table.format());
    }

    private CommandResult executeSelect(CommandContext context, SelectStatement select) {
        String tableName = select.table();
        TableSchema schema = context.database().resolveSchema(context.reader(), tableName);
        int rootPage = schema.rootPage();
        List<String> tableColumns = schema.columns();

        Expr where = select.where();
        IndexCandidate candidate = where instanceof ComparisonExpr cmp
                ? toIndexCandidate(cmp, tableColumns) : null;
        IndexPlan plan = planIndex(schema, candidate);

        List<BTreeReader.Row> dataRows;
        boolean alreadyFiltered = false;
        if (plan != null) {
            byte[] key = context.writer().encodeRecord(List.of(plan.value()));
            List<Long> rowIds = context.reader().searchIndex(plan.rootPage(), key, 1, plan.operator());
            List<BTreeReader.Row> matched = new ArrayList<>();
            for (long id : rowIds) {
                BTreeReader.Row row = context.reader().readRowById(rootPage, id);
                if (row != null) matched.add(row);
            }
            matched.sort(Comparator.comparingLong(BTreeReader.Row::rowId));
            dataRows = matched;
        } else if (canPushWindow(select)) {
            // No sorting/distinct: stream the scan and stop once offset+limit
            // matching rows have been collected, instead of reading the whole table.
            long need = (select.offset() == null ? 0L : Math.max(0L, select.offset())) + select.limit();
            int maxMatches = need >= Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) need;
            dataRows = context.reader().readTableMatching(rootPage,
                    row -> ExprEvaluator.matches(where, row.rowId(), row.columns(), tableColumns), maxMatches);
            alreadyFiltered = true;
        } else {
            dataRows = context.reader().readTable(rootPage);
        }

        List<BTreeReader.Row> matched;
        if (alreadyFiltered) {
            matched = new ArrayList<>(dataRows);
        } else {
            matched = new ArrayList<>();
            for (BTreeReader.Row row : dataRows) {
                if (ExprEvaluator.matches(where, row.rowId(), row.columns(), tableColumns)) {
                    matched.add(row);
                }
            }
        }

        boolean allColumns = select.isStarProjection();
        List<Integer> columnIndexes = allColumns ? null : resolveProjection(select.projection(), tableColumns);
        if (select.distinct()) {
            matched = distinctRows(matched, columnIndexes, allColumns);
        }
        sortRows(matched, select.orderBy(), tableColumns);
        List<BTreeReader.Row> window = applyWindow(matched, select.offset(), select.limit());

        List<String> headers = new ArrayList<>();
        if (allColumns) {
            headers.add("rowid");
            headers.addAll(tableColumns);
        } else {
            headers.addAll(select.projection());
        }

        ConsoleTable table = new ConsoleTable(headers);
        for (BTreeReader.Row row : window) {
            List<Object> projected = projectKey(row, columnIndexes, allColumns);
            if (projected.size() > headers.size()) {
                throw new personal.projects.sqlite.exceptions.DatabaseCorruptionException(-1,
                        "row column count (" + projected.size() + ") exceeds schema column count ("
                                + headers.size() + ")");
            }
            table.addRow(projected);
        }

        if (window.isEmpty()) {
            return CommandResult.success("Empty set.");
        }
        return CommandResult.success(table.format());
    }

    private static boolean canPushWindow(SelectStatement select) {
        return !select.distinct()
                && (select.orderBy() == null || select.orderBy().isEmpty())
                && select.limit() != null && select.limit() > 0;
    }

    private static List<BTreeReader.Row> distinctRows(List<BTreeReader.Row> rows,
                                                      List<Integer> columnIndexes, boolean allColumns) {
        Set<List<Object>> seen = new HashSet<>();
        List<BTreeReader.Row> unique = new ArrayList<>();
        for (BTreeReader.Row row : rows) {
            if (seen.add(projectKey(row, columnIndexes, allColumns))) {
                unique.add(row);
            }
        }
        return unique;
    }

    private static List<Object> projectKey(BTreeReader.Row row, List<Integer> columnIndexes, boolean allColumns) {
        List<Object> key = new ArrayList<>();
        if (allColumns) {
            key.add(row.rowId());
            key.addAll(row.columns());
            return key;
        }
        for (int idx : columnIndexes) {
            key.add(idx < 0 ? row.rowId()
                    : idx < row.columns().size() ? row.columns().get(idx) : null);
        }
        return key;
    }

    private static void sortRows(List<BTreeReader.Row> rows, List<SelectStatement.OrderItem> orderBy,
                                 List<String> tableColumns) {
        if (orderBy == null || orderBy.isEmpty()) {
            return;
        }
        for (SelectStatement.OrderItem item : orderBy) {
            if (!"rowid".equalsIgnoreCase(item.column())
                    && ExprEvaluator.indexOfColumn(tableColumns, item.column()) < 0) {
                throw new IllegalArgumentException("no such column: " + item.column());
            }
        }
        rows.sort((a, b) -> {
            for (SelectStatement.OrderItem item : orderBy) {
                int c = compareOrderValues(
                        orderValue(a, item.column(), tableColumns),
                        orderValue(b, item.column(), tableColumns));
                if (c != 0) {
                    return item.descending() ? -c : c;
                }
            }
            return 0;
        });
    }

    private static Object orderValue(BTreeReader.Row row, String column, List<String> tableColumns) {
        if ("rowid".equalsIgnoreCase(column)) {
            return row.rowId();
        }
        int idx = ExprEvaluator.indexOfColumn(tableColumns, column);
        return idx < row.columns().size() ? row.columns().get(idx) : null;
    }

    private static int compareOrderValues(Object a, Object b) {
        if (a == null || b == null) {
            return a == null ? (b == null ? 0 : -1) : 1;
        }
        if (a instanceof Number x && b instanceof Number y) {
            return Double.compare(x.doubleValue(), y.doubleValue());
        }
        if (a instanceof Number) return -1;
        if (b instanceof Number) return 1;
        return a.toString().compareTo(b.toString());
    }

    private static List<BTreeReader.Row> applyWindow(List<BTreeReader.Row> rows, Long offset, Long limit) {
        int from = offset == null ? 0 : (int) Math.max(0L, Math.min(offset, rows.size()));
        int to = rows.size();
        if (limit != null && limit >= 0) {
            to = (int) Math.min((long) from + limit, rows.size());
        }
        return from == 0 && to == rows.size() ? rows : rows.subList(from, to);
    }

    private record IndexCandidate(int columnIndex, String operator, Object value) {}

    private record IndexPlan(int rootPage, Object value, String operator) {}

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
            return null;
        }
        int columnIndex = ExprEvaluator.indexOfColumn(tableColumns, c.name());
        if (columnIndex < 0) {
            return null;
        }
        if (l.value() == null) {
            return null;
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
                indexes.add(-1);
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
