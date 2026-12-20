package personal.projects.sqlite.commands;

import personal.projects.sqlite.entities.BTreeReader;
import java.util.List;
import java.util.stream.Collectors;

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
            return CommandResult.success("No tables found.");
        }

        return CommandResult.success(tableList);
    }
}
