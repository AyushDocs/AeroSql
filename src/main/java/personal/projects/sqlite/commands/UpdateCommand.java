package personal.projects.sqlite.commands;

import java.util.ArrayList;
import java.util.List;

import personal.projects.sqlite.entities.BTreeReader;
import personal.projects.sqlite.entities.BTreeWriter;
import personal.projects.sqlite.parser.SqlParser;
import personal.projects.sqlite.parser.Statement;
import personal.projects.sqlite.parser.UpdateStatement;

/**
 * Handles UPDATE statements: rewrites the values of every row matching the
 * WHERE clause, then rebuilds each index on the table so it never goes stale.
 */
public class UpdateCommand implements Command {

    @Override
    public String getName() {
        return "UPDATE";
    }

    /**
     * Legacy entry point: parses the raw command line with {@link SqlParser} and
     * delegates to {@link #execute(CommandContext, Statement)}.
     */
    @Override
    public CommandResult execute(CommandContext context) {
        List<Statement> statements = SqlParser.parse(getName() + " " + String.join(" ", context.parameters()));
        if (statements.size() != 1 || !(statements.get(0) instanceof UpdateStatement update)) {
            return CommandResult.FAILURE.output("Invalid UPDATE syntax. Use: UPDATE <table> SET col = value [WHERE ...]");
        }
        return execute(context, update);
    }

    @Override
    public CommandResult execute(CommandContext context, Statement statement) {
        if (statement instanceof UpdateStatement update) {
            return executeUpdate(context, update);
        }
        return execute(context);
    }

    private CommandResult executeUpdate(CommandContext context, UpdateStatement update) {
        TableSchema schema = TableSchema.resolve(context.reader(), update.table());
        List<String> tableColumns = schema.columns();

        // Validate the assignment targets before touching any row.
        for (UpdateStatement.Assignment assignment : update.assignments()) {
            if ("rowid".equalsIgnoreCase(assignment.column())) {
                return CommandResult.FAILURE.output("Updating rowid is not supported");
            }
            if (ExprEvaluator.indexOfColumn(tableColumns, assignment.column()) < 0) {
                return CommandResult.FAILURE.output("no such column: " + assignment.column());
            }
        }

        List<BTreeReader.Row> rows = context.reader().readTable(schema.rootPage());

        // Compute the post-update row set first so UNIQUE constraints can be
        // checked against the final state before anything is written.
        List<BTreeReader.Row> updatedRows = new ArrayList<>(rows.size());
        List<BTreeReader.Row> changedRows = new ArrayList<>();
        for (BTreeReader.Row row : rows) {
            if (!ExprEvaluator.matches(update.where(), row.rowId(), row.columns(), tableColumns)) {
                updatedRows.add(row);
                continue;
            }
            List<Object> newValues = new ArrayList<>(row.columns());
            for (UpdateStatement.Assignment assignment : update.assignments()) {
                int idx = ExprEvaluator.indexOfColumn(tableColumns, assignment.column());
                newValues.set(idx, ExprEvaluator.evaluate(assignment.value(), row.rowId(), row.columns(), tableColumns));
            }
            BTreeReader.Row updatedRow = new BTreeReader.Row(row.rowId(), newValues);
            updatedRows.add(updatedRow);
            changedRows.add(updatedRow);
        }

        String violation = findUniqueViolation(context.writer(), schema, updatedRows);
        if (violation != null) {
            return CommandResult.FAILURE.output(violation);
        }

        for (BTreeReader.Row row : changedRows) {
            context.writer().replaceRow(schema.rootPage(), row.rowId(), row.columns());
        }
        for (TableSchema.Index index : schema.indexes()) {
            context.writer().rebuildIndexFromRows(index.rootPage(), updatedRows, index.columns(), tableColumns);
        }

        int count = changedRows.size();
        return CommandResult.SUCCESS.output(count + (count == 1 ? " row updated" : " rows updated"));
    }

    /** Checks every UNIQUE index against the final row set; returns null when all pass. */
    private String findUniqueViolation(BTreeWriter writer, TableSchema schema, List<BTreeReader.Row> finalRows) {
        for (TableSchema.Index index : schema.indexes()) {
            if (!index.unique()) continue;
            List<byte[]> keys = new ArrayList<>();
            for (BTreeReader.Row row : finalRows) {
                List<Object> key = new ArrayList<>();
                boolean hasNull = false;
                for (String col : index.columns()) {
                    int idx = ExprEvaluator.indexOfColumn(schema.columns(), col);
                    Object value = "rowid".equalsIgnoreCase(col)
                            ? Long.valueOf(row.rowId())
                            : idx >= 0 && idx < row.columns().size() ? row.columns().get(idx) : null;
                    hasNull |= value == null;
                    key.add(value);
                }
                if (hasNull) continue;   // SQL UNIQUE allows multiple NULLs
                keys.add(writer.encodeRecord(key));
            }
            keys.sort(BTreeWriter::compareRecords);
            for (int i = 1; i < keys.size(); i++) {
                if (BTreeWriter.compareRecords(keys.get(i - 1), keys.get(i)) == 0) {
                    return "UNIQUE constraint failed: " + index.name();
                }
            }
        }
        return null;
    }
}
