package personal.projects.sqlite.commands;

import java.util.ArrayList;
import java.util.List;

import personal.projects.sqlite.entities.BTreeWriter;
import personal.projects.sqlite.parser.InsertStatement;
import personal.projects.sqlite.parser.SqlParser;
import personal.projects.sqlite.parser.Statement;

/**
 * Handles INSERT INTO statements.
 */
public class InsertCommand implements Command {

    @Override
    public String getName() {
        return "INSERT";
    }

    /**
     * Legacy entry point: parses the raw command line with {@link SqlParser} and
     * delegates to {@link #execute(CommandContext, Statement)}.
     */
    @Override
    public CommandResult execute(CommandContext context) {
        List<Statement> statements = SqlParser.parse(getName() + " " + String.join(" ", context.parameters()));
        if (statements.size() != 1 || !(statements.get(0) instanceof InsertStatement insert)) {
            return CommandResult.FAILURE.output("Invalid INSERT syntax. Use: INSERT INTO <table> (cols)? VALUES (values)");
        }
        return execute(context, insert);
    }

    @Override
    public CommandResult execute(CommandContext context, Statement statement) {
        if (statement instanceof InsertStatement insert) {
            return executeInsert(context, insert);
        }
        return execute(context);
    }

    private CommandResult executeInsert(CommandContext context, InsertStatement insert) {
        String tableName = insert.table();

        TableSchema schema = TableSchema.resolve(context.reader(), tableName);
        int rootPage = schema.rootPage();
        List<String> tableColumns = schema.columns();

        BTreeWriter writer = context.writer();
        List<TableSchema.Index> indexes = schema.indexes();

        int inserted = 0;
        for (List<Object> values : insert.rows()) {
            // Align values with the table's declared column order.
            List<Object> orderedValues;
            if (!insert.columns().isEmpty()) {
                orderedValues = reorderByColumnList(insert.columns(), values, tableColumns);
            } else if (values.size() < tableColumns.size()) {
                List<Object> padded = new ArrayList<>(values);
                while (padded.size() < tableColumns.size()) padded.add(null);
                orderedValues = padded;
            } else if (values.size() > tableColumns.size()) {
                return CommandResult.FAILURE.output("Table " + tableName + " has " + tableColumns.size()
                        + " columns but " + values.size() + " values were supplied");
            } else {
                orderedValues = values;
            }

            // Assign the rowid up front so index entries can be written first.
            long rowId = writer.nextRowId(rootPage);
            for (TableSchema.Index index : indexes) {
                List<Object> keyValues = new ArrayList<>();
                for (String col : index.columns()) {
                    int idx = ExprEvaluator.indexOfColumn(tableColumns, col);
                    if (idx < 0 || idx >= orderedValues.size()) {
                        return CommandResult.FAILURE.output("Cannot maintain index " + index.name()
                                + ": column '" + col + "' missing from INSERT.");
                    }
                    keyValues.add(orderedValues.get(idx));
                }
                if (index.unique() && writer.indexHasKeyPrefix(index.rootPage(), keyValues)) {
                    return CommandResult.FAILURE.output("UNIQUE constraint failed: " + index.name());
                }
                writer.insertIndexKey(index.rootPage(), keyValues, rowId);
            }

            writer.insertRowWithId(rootPage, rowId, orderedValues);
            inserted++;
        }

        return CommandResult.SUCCESS.output(inserted + (inserted == 1
                ? " row inserted into " : " rows inserted into ") + tableName);
    }

    private List<Object> reorderByColumnList(List<String> namedColumns, List<Object> values, List<String> tableColumns) {
        if (namedColumns.size() != values.size()) {
            throw new IllegalArgumentException("Column list has " + namedColumns.size()
                    + " names but " + values.size() + " values were supplied");
        }
        List<Object> ordered = new ArrayList<>();
        for (String col : tableColumns) {
            int idx = ExprEvaluator.indexOfColumn(namedColumns, col);
            ordered.add(idx < 0 ? null : values.get(idx));
        }
        return ordered;
    }
}
