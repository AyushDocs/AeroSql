package personal.projects.sqlite.commands;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import personal.projects.sqlite.entities.BTreeReader;
import personal.projects.sqlite.parser.DeleteStatement;
import personal.projects.sqlite.parser.SqlParser;
import personal.projects.sqlite.parser.Statement;

public class DeleteCommand implements Command {

    @Override
    public String getName() {
        return "DELETE";
    }

    @Override
    public CommandResult execute(CommandContext context) {
        List<Statement> statements = SqlParser.parse(getName() + " " + String.join(" ", context.parameters()));
        if (statements.size() != 1 || !(statements.get(0) instanceof DeleteStatement delete)) {
            return CommandResult.FAILURE.output("Invalid DELETE syntax. Use: DELETE FROM <table> [WHERE ...]");
        }
        return execute(context, delete);
    }

    @Override
    public CommandResult execute(CommandContext context, Statement statement) {
        if (statement instanceof DeleteStatement delete) {
            return executeDelete(context, delete);
        }
        return execute(context);
    }

    private CommandResult executeDelete(CommandContext context, DeleteStatement delete) {
        TableSchema schema = TableSchema.resolve(context.reader(), delete.table());
        List<String> tableColumns = schema.columns();

        List<BTreeReader.Row> rows = context.reader().readTable(schema.rootPage());

        Set<Long> doomed = new HashSet<>();
        for (BTreeReader.Row row : rows) {
            if (ExprEvaluator.matches(delete.where(), row.rowId(), row.columns(), tableColumns)) {
                doomed.add(row.rowId());
            }
        }

        int removed = doomed.isEmpty() ? 0
                : context.writer().deleteRows(schema.rootPage(), doomed);
        if (removed > 0) {
            List<BTreeReader.Row> remaining = rows.stream()
                    .filter(row -> !doomed.contains(row.rowId()))
                    .toList();
            for (TableSchema.Index index : schema.indexes()) {
                context.writer().rebuildIndexFromRows(index.rootPage(), remaining, index.columns(), tableColumns);
            }
        }

        return CommandResult.SUCCESS.output(removed + (removed == 1 ? " row deleted" : " rows deleted"));
    }
}
