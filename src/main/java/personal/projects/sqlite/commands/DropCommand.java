package personal.projects.sqlite.commands;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import personal.projects.sqlite.entities.BTreeReader;
import personal.projects.sqlite.entities.BTreeWriter;
import personal.projects.sqlite.entities.Database;
import personal.projects.sqlite.parser.DropIndexStatement;
import personal.projects.sqlite.parser.DropTableStatement;
import personal.projects.sqlite.parser.SqlParser;
import personal.projects.sqlite.parser.Statement;

public class DropCommand implements Command {

    @Override
    public String getName() {
        return "DROP";
    }

    @Override
    public CommandResult execute(CommandContext context) {
        List<Statement> statements = SqlParser.parse(getName() + " " + String.join(" ", context.parameters()));
        if (statements.size() != 1
                || !(statements.get(0) instanceof DropTableStatement || statements.get(0) instanceof DropIndexStatement)) {
            return CommandResult.failure("Invalid DROP syntax. Use: DROP (TABLE | INDEX) [IF EXISTS] <name>");
        }
        return execute(context, statements.get(0));
    }

    @Override
    public CommandResult execute(CommandContext context, Statement statement) {
        if (statement instanceof DropTableStatement dropTable) {
            return dropTable(context, dropTable);
        }
        if (statement instanceof DropIndexStatement dropIndex) {
            return dropIndex(context, dropIndex);
        }
        return execute(context);
    }

    private CommandResult dropTable(CommandContext context, DropTableStatement drop) {
        List<BTreeReader.Row> schemaRows = context.reader().readTable(1);
        BTreeReader.Row tableEntry = schemaRows.stream()
                .filter(row -> "table".equals(row.columns().get(0))
                        && drop.table().equalsIgnoreCase((String) row.columns().get(1)))
                .findFirst()
                .orElse(null);

        if (tableEntry == null) {
            if (drop.ifExists()) {
                return CommandResult.success("Nothing to drop: no such table " + drop.table());
            }
            return CommandResult.failure("no such table: " + drop.table());
        }

        Set<Long> doomed = new HashSet<>();
        doomed.add(tableEntry.rowId());
        List<Integer> droppedRoots = new ArrayList<>();
        droppedRoots.add((int) (long) tableEntry.columns().get(3));
        for (BTreeReader.Row row : schemaRows) {
            if ("index".equals(row.columns().get(0))
                    && drop.table().equalsIgnoreCase((String) row.columns().get(2))) {
                doomed.add(row.rowId());
                droppedRoots.add((int) (long) row.columns().get(3));
            }
        }
        context.writer().deleteRows(1, doomed);
        freeTrees(context, droppedRoots);
        context.database().invalidateSchema(drop.table());
        return CommandResult.success("Table " + drop.table() + " dropped.");
    }

    private CommandResult dropIndex(CommandContext context, DropIndexStatement drop) {
        List<BTreeReader.Row> schemaRows = context.reader().readTable(1);
        BTreeReader.Row indexEntry = schemaRows.stream()
                .filter(row -> "index".equals(row.columns().get(0))
                        && drop.name().equalsIgnoreCase((String) row.columns().get(1)))
                .findFirst()
                .orElse(null);

        if (indexEntry == null) {
            if (drop.ifExists()) {
                return CommandResult.success("Nothing to drop: no such index " + drop.name());
            }
            return CommandResult.failure("no such index: " + drop.name());
        }

        context.writer().deleteRows(1, Set.of(indexEntry.rowId()));
        freeTrees(context, List.of((int) (long) indexEntry.columns().get(3)));
        String indexTable = (String) indexEntry.columns().get(2);
        context.database().invalidateSchema(indexTable);
        return CommandResult.success("Index " + drop.name() + " dropped.");
    }

    private static void freeTrees(CommandContext context, List<Integer> rootPages) {
        for (int root : rootPages) {
            if (root > 0) {
                context.writer().freeTree(root);
            }
        }
    }
}
