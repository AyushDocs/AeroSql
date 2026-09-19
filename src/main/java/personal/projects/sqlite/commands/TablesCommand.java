package personal.projects.sqlite.commands;

import personal.projects.sqlite.entities.BTreeReader;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Command to list all tables in the database.
 */
public class TablesCommand implements Command {

    @Override
    public String getName() {
        return ".tables";
    }

    @Override
    public CommandResult execute(CommandContext context) {
        BTreeReader reader = context.reader();
        List<BTreeReader.Row> schemaRows = reader.readTable(1);
        
        String tableList = schemaRows.stream()
            .filter(row -> "table".equals(row.columns().get(0)))
            .map(row -> (String) row.columns().get(1))
            .filter(name -> !name.startsWith("sqlite_"))
            .collect(Collectors.joining("  "));

        if (tableList.isEmpty()) {
            return CommandResult.SUCCESS.output("No tables found.");
        }

        return CommandResult.SUCCESS.output(tableList);
    }
}
