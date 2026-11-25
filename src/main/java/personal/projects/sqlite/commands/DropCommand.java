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

/**
 * Handles DROP TABLE and DROP INDEX statements by removing the corresponding
 * entries from sqlite_master (page 1). The pages the dropped b-trees owned are
 * added to the database's free-page set ({@link BTreeWriter#freeTree}) so
 * {@code allocatePage} reuses them instead of leaking pages. Pages are not
 * persisted anywhere yet — see {@link Database#freePages()} for that limitation.
 */
public class DropCommand implements Command {

    @Override
    public String getName() {
        return "DROP";
    }

    /**
     * Legacy entry point: parses the raw command line with {@link SqlParser} and
     * delegates to {@link #execute(CommandContext, Statement)}.
     */
    @Override
    public CommandResult execute(CommandContext context) {
        List<Statement> statements = SqlParser.parse(getName() + " " + String.join(" ", context.parameters()));
        if (statements.size() != 1
                || !(statements.get(0) instanceof DropTableStatement || statements.get(0) instanceof DropIndexStatement)) {
            return CommandResult.FAILURE.output("Invalid DROP syntax. Use: DROP (TABLE | INDEX) [IF EXISTS] <name>");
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
                return CommandResult.SUCCESS.output("Nothing to drop: no such table " + drop.table());
            }
            return CommandResult.FAILURE.output("no such table: " + drop.table());
        }

        // Remove the table's schema entry plus every index entry defined on it.
        Set<Long> doomed = new HashSet<>();
        doomed.add(tableEntry.rowId());
        List<Integer> droppedRoots = new ArrayList<>();
        droppedRoots.add((int) (long) tableEntry.columns().get(3));   // table root page
        for (BTreeReader.Row row : schemaRows) {
            if ("index".equals(row.columns().get(0))
                    && drop.table().equalsIgnoreCase((String) row.columns().get(2))) {
                doomed.add(row.rowId());
                droppedRoots.add((int) (long) row.columns().get(3));  // index root page
            }
        }
        context.writer().deleteRows(1, doomed);
        freeTrees(context, droppedRoots);
        return CommandResult.SUCCESS.output("Table " + drop.table() + " dropped.");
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
                return CommandResult.SUCCESS.output("Nothing to drop: no such index " + drop.name());
            }
            return CommandResult.FAILURE.output("no such index: " + drop.name());
        }

        context.writer().deleteRows(1, Set.of(indexEntry.rowId()));
        freeTrees(context, List.of((int) (long) indexEntry.columns().get(3)));
        return CommandResult.SUCCESS.output("Index " + drop.name() + " dropped.");
    }

    private static void freeTrees(CommandContext context, List<Integer> rootPages) {
        for (int root : rootPages) {
            if (root > 0) {   // root 0/NULL would mean "no tree"
                context.writer().freeTree(root);
            }
        }
    }
}
