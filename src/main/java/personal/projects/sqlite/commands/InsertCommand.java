package personal.projects.sqlite.commands;

import java.util.ArrayList;
import java.util.List;

import personal.projects.sqlite.domain.UserRow;
import personal.projects.sqlite.entities.BTreeWriter;
import personal.projects.sqlite.parser.InsertStatement;
import personal.projects.sqlite.parser.SqlParser;
import personal.projects.sqlite.parser.Statement;

public class InsertCommand implements Command {

    @Override
    public String getName() {
        return "INSERT";
    }

    @Override
    public CommandResult execute(CommandContext context) {
        if (isShorthand(context.parameters())) {
            return executeShorthand(context);
        }
        List<Statement> statements = SqlParser.parse(getName() + " " + String.join(" ", context.parameters()));
        if (statements.size() != 1 || !(statements.get(0) instanceof InsertStatement insert)) {
            return CommandResult.failure("Invalid INSERT syntax. Use: INSERT INTO <table> (cols)? VALUES (values)");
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

    private static boolean isShorthand(List<String> parameters) {
        return !parameters.isEmpty() && !parameters.get(0).equalsIgnoreCase("INTO");
    }

    private CommandResult executeShorthand(CommandContext context) {
        List<String> parameters = context.parameters();
        if (parameters.size() != 3) {
            return CommandResult.failure("Invalid insert syntax. Use: insert <id> <username> <email>");
        }
        UserRow user;
        try {
            user = UserRow.parse(parameters.get(0), parameters.get(1), parameters.get(2));
        } catch (IllegalArgumentException e) {
            return CommandResult.failure(e.getMessage());
        }
        UserRepository users = new UserRepository(context.database());
        users.ensureTable();
        if (users.exists(user.id())) {
            return CommandResult.failure("Duplicate ID: " + user.id());
        }
        users.save(user);
        return CommandResult.success("1 row inserted into users");
    }

    private CommandResult executeInsert(CommandContext context, InsertStatement insert) {
        String tableName = insert.table();

        TableSchema schema = context.database().resolveSchema(context.reader(), tableName);
        int rootPage = schema.rootPage();
        List<String> tableColumns = schema.columns();

        BTreeWriter writer = context.writer();
        List<TableSchema.Index> indexes = schema.indexes();

        int inserted = 0;
        for (List<Object> values : insert.rows()) {
            List<Object> orderedValues;
            if (!insert.columns().isEmpty()) {
                orderedValues = reorderByColumnList(insert.columns(), values, tableColumns);
            } else if (values.size() < tableColumns.size()) {
                List<Object> padded = new ArrayList<>(values);
                while (padded.size() < tableColumns.size()) padded.add(null);
                orderedValues = padded;
            } else if (values.size() > tableColumns.size()) {
                return CommandResult.failure("Table " + tableName + " has " + tableColumns.size()
                        + " columns but " + values.size() + " values were supplied");
            } else {
                orderedValues = values;
            }

            long rowId = writer.nextRowId(rootPage);
            // Validate payload limits before mutating any index, so a rejected row leaves no index entry behind.
            writer.checkPayloadLimit(writer.encodeRecord(orderedValues));
            for (TableSchema.Index index : indexes) {
                java.util.List<Object> probeKey = new java.util.ArrayList<>();
                for (String col : index.columns()) {
                    int idx = ExprEvaluator.indexOfColumn(tableColumns, col);
                    if (idx < 0 || idx >= orderedValues.size()) {
                        return CommandResult.failure("Cannot maintain index " + index.name()
                                + ": column '" + col + "' missing from INSERT.");
                    }
                    probeKey.add(orderedValues.get(idx));
                }
                probeKey.add(rowId);
                writer.checkPayloadLimit(writer.encodeRecord(probeKey));
            }
            for (TableSchema.Index index : indexes) {
                List<Object> keyValues = new ArrayList<>();
                for (String col : index.columns()) {
                    int idx = ExprEvaluator.indexOfColumn(tableColumns, col);
                    if (idx < 0 || idx >= orderedValues.size()) {
                        return CommandResult.failure("Cannot maintain index " + index.name()
                                + ": column '" + col + "' missing from INSERT.");
                    }
                    keyValues.add(orderedValues.get(idx));
                }
                if (index.unique() && writer.indexHasKeyPrefix(index.rootPage(), keyValues)) {
                    return CommandResult.failure("UNIQUE constraint failed: " + index.name());
                }
                writer.insertIndexKey(index.rootPage(), keyValues, rowId);
            }

            writer.insertRowWithId(rootPage, rowId, orderedValues);
            inserted++;
        }

        return CommandResult.success(inserted + (inserted == 1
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
